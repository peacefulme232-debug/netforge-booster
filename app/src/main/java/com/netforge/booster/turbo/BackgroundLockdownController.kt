package com.netforge.booster.turbo

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build

data class LockdownResult(
    val success: Boolean,
    val lockedPackages: List<String>,
    val summary: String,
)

/**
 * Non-root Shizuku Background App Lockdown controller.
 * Restricts background execution (AppOps RUN_IN_BACKGROUND / RUN_ANY_IN_BACKGROUND +
 * App Standby Bucket + optional force-stop) for non-essential third-party apps while
 * strictly protecting system components, Shizuku, NetForge, keyboards, GMS, and active games.
 */
class BackgroundLockdownController(
    private val context: Context,
    private val shell: PrivilegedShellExecutor,
) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getLockedPackages(): Set<String> =
        prefs.getStringSet(KEY_LOCKED_PACKAGES, emptySet())?.toSet().orEmpty()

    fun isActive(): Boolean = getLockedPackages().isNotEmpty()

    /**
     * Safe background RAM relief for 4GB devices (e.g. Tecno Spark 40):
     * kills killable background processes and runs idle maintenance without
     * touching NetForge or the foreground target game.
     */
    suspend fun purgeBackgroundRam(): TurboOperationResult {
        if (!shell.isConnected()) {
            return TurboOperationResult(
                success = false,
                summary = shell.state.value.detailMessage,
            )
        }
        val cmd = "am kill-all && cmd activity idle-maintenance"
        val res = shell.execute(cmd, timeoutSec = 10)
        return if (res.success) {
            TurboOperationResult(
                success = true,
                summary = "Background RAM purged (am kill-all + idle-maintenance).",
                appliedSteps = listOf(cmd),
            )
        } else {
            // Try am kill-all alone if idle-maintenance isn't supported on OEM
            val fallback = shell.execute("am kill-all", timeoutSec = 8)
            TurboOperationResult(
                success = fallback.success,
                summary = if (fallback.success) {
                    "Background RAM purged (am kill-all)."
                } else {
                    "RAM purge skipped: ${fallback.error ?: res.error ?: "shell error"}"
                },
                appliedSteps = if (fallback.success) listOf("am kill-all") else emptyList(),
            )
        }
    }

    suspend fun engageLockdown(
        protectedGamePackages: Set<String> = emptySet(),
        forceStopBackground: Boolean = true,
        maxTargets: Int = DEFAULT_MAX_TARGETS,
    ): LockdownResult {
        if (!shell.isConnected()) {
            return LockdownResult(
                success = false,
                lockedPackages = getLockedPackages().toList(),
                summary = shell.state.value.detailMessage,
            )
        }

        val installedThirdParty = discoverThirdPartyPackages()
        val candidates = filterLockdownCandidates(
            installedPackages = installedThirdParty,
            protectedPackages = protectedGamePackages,
            selfPackage = context.packageName,
        ).take(maxTargets.coerceIn(1, 80))

        if (candidates.isEmpty()) {
            return LockdownResult(
                success = true,
                lockedPackages = emptyList(),
                summary = "No eligible background third-party apps to lock down.",
            )
        }

        val bucketName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) "restricted" else "rare"
        val locked = mutableListOf<String>()

        // Batch commands in small chunks to stay fast and avoid shell command length limits.
        for (chunk in candidates.chunked(BATCH_SIZE)) {
            val script = buildString {
                for (pkg in chunk) {
                    append("cmd appops set ").append(pkg).append(" RUN_IN_BACKGROUND deny >/dev/null 2>&1; ")
                    append("cmd appops set ").append(pkg).append(" RUN_ANY_IN_BACKGROUND deny >/dev/null 2>&1; ")
                    append("am set-standby-bucket ").append(pkg).append(' ').append(bucketName).append(" >/dev/null 2>&1; ")
                    if (forceStopBackground) {
                        append("am force-stop ").append(pkg).append(" >/dev/null 2>&1; ")
                    }
                }
                append("echo OK")
            }
            val res = shell.execute(script, timeoutSec = 12)
            if (res.success || res.output.contains("OK")) {
                locked.addAll(chunk)
            }
        }

        val combined = getLockedPackages() + locked
        prefs.edit().putStringSet(KEY_LOCKED_PACKAGES, combined).apply()

        return LockdownResult(
            success = locked.isNotEmpty(),
            lockedPackages = combined.toList().sorted(),
            summary = if (locked.isNotEmpty()) {
                "Background Lockdown ON: ${locked.size} apps restricted (bucket=$bucketName)"
            } else {
                "Background Lockdown failed to apply via privileged shell."
            },
        )
    }

    suspend fun restoreLockdown(): LockdownResult {
        val previouslyLocked = getLockedPackages()
        if (previouslyLocked.isEmpty()) {
            return LockdownResult(
                success = true,
                lockedPackages = emptyList(),
                summary = "Background Lockdown already clear.",
            )
        }

        if (!shell.isConnected()) {
            return LockdownResult(
                success = false,
                lockedPackages = previouslyLocked.toList(),
                summary = shell.state.value.detailMessage,
            )
        }

        val safePackages = previouslyLocked.filter { isValidPackageName(it) }
        val restored = mutableSetOf<String>()
        var allSucceeded = true

        for (chunk in safePackages.chunked(BATCH_SIZE)) {
            val script = buildString {
                for (pkg in chunk) {
                    append("cmd appops set ").append(pkg).append(" RUN_IN_BACKGROUND allow >/dev/null 2>&1; ")
                    append("cmd appops set ").append(pkg).append(" RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1; ")
                    append("am set-standby-bucket ").append(pkg).append(" active >/dev/null 2>&1; ")
                }
                append("echo RESTORED")
            }
            val res = shell.execute(script, timeoutSec = 12)
            if (res.success || res.output.contains("RESTORED")) {
                restored.addAll(chunk)
            } else {
                allSucceeded = false
            }
        }

        val remaining = previouslyLocked - restored
        if (remaining.isEmpty()) {
            prefs.edit().remove(KEY_LOCKED_PACKAGES).apply()
        } else {
            prefs.edit().putStringSet(KEY_LOCKED_PACKAGES, remaining).apply()
        }

        return LockdownResult(
            success = allSucceeded,
            lockedPackages = remaining.toList().sorted(),
            summary = if (allSucceeded) {
                "Background Lockdown OFF: restored ${restored.size} apps to active."
            } else {
                "Background Lockdown partial restore: restored ${restored.size}/${safePackages.size} apps; ${remaining.size} pending."
            },
        )
    }

    private fun discoverThirdPartyPackages(): List<String> {
        return try {
            val pm = context.packageManager
            val apps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledApplications(0)
            }
            apps.filter { info ->
                val isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                val isUpdatedSystem = (info.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                !isSystem && !isUpdatedSystem
            }.map { it.packageName }.sorted()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    companion object {
        private const val PREFS_NAME = "netforge_turbo_lockdown"
        private const val KEY_LOCKED_PACKAGES = "locked_packages"
        private const val DEFAULT_MAX_TARGETS = 35
        private const val BATCH_SIZE = 8

        private val PACKAGE_NAME_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$")

        val CORE_PROTECTED_PACKAGES: Set<String> = setOf(
            "com.netforge.booster",
            "moe.shizuku.privileged.api",
            "android",
            "com.android.systemui",
            "com.android.phone",
            "com.android.settings",
            "com.android.vending",
            "com.google.android.gms",
            "com.google.android.gsf",
            "com.google.android.inputmethod.latin",
            "com.samsung.android.honeyboard",
            "com.touchtype.swiftkey",
            "com.wireguard.android",
        )

        val CORE_PROTECTED_PREFIXES: List<String> = listOf(
            "com.android.providers.",
            "com.android.inputmethod.",
            "com.android.launcher",
            "com.google.android.apps.nexuslauncher",
            "com.sec.android.app.launcher",
            "com.miui.home",
            "com.oneplus.launcher",
        )

        fun isValidPackageName(pkg: String): Boolean = PACKAGE_NAME_REGEX.matches(pkg)

        fun filterLockdownCandidates(
            installedPackages: Collection<String>,
            protectedPackages: Set<String> = emptySet(),
            selfPackage: String = "com.netforge.booster",
        ): List<String> {
            return installedPackages
                .asSequence()
                .map { it.trim() }
                .filter { isValidPackageName(it) }
                .filter { pkg ->
                    pkg != selfPackage &&
                        pkg !in CORE_PROTECTED_PACKAGES &&
                        pkg !in protectedPackages &&
                        CORE_PROTECTED_PREFIXES.none { prefix -> pkg.startsWith(prefix) }
                }
                .distinct()
                .sorted()
                .toList()
        }
    }
}
