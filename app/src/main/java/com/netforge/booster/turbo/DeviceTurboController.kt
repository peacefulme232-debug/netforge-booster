package com.netforge.booster.turbo

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
data class ShizukuTweakBackup(
    val angleGlDriverSelectionPkgs: String? = null,
    val angleGlDriverSelectionValues: String? = null,
    val windowAnimationScale: String? = null,
    val transitionAnimationScale: String? = null,
    val animatorDurationScale: String? = null,
    val minRefreshRate: String? = null,
    val peakRefreshRate: String? = null,
    val restrictedPackages: List<String> = emptyList(),
    val targetGamePackage: String? = null,
    val renderScaleApplied: Boolean = false,
    val angleApplied: Boolean = false,
    val displayClarityApplied: Boolean = false,
    val createdAtMs: Long = 0L,
)

data class ShaderWarmupResult(
    val success: Boolean,
    val message: String,
)

data class GraphicsTurboState(
    val activeRenderScale: String = "1.0",
    val angleDriverActive: Boolean = false,
    val displayClarityActive: Boolean = false,
    val detectedMaxHz: Int = 60,
)

/**
 * Phase 6 Graphics & Frame-Pacing Engine with atomic crash-safe Shizuku state backup & rollback.
 * Handles validated render scaling, ANGLE-on-Vulkan driver bridge, AOT shader warmup,
 * dynamic max-Hz + zero-animation clarity lock, and orphaned backup recovery on startup.
 */
class DeviceTurboController(
    context: Context,
    private val shizukuBridge: ShizukuBridge = ShizukuBridge.getInstance(),
    private val backgroundLockdownController: BackgroundLockdownController? = null,
) {
    private val appContext = context.applicationContext
    private val exceptionHandler = CoroutineExceptionHandler { _, _ -> }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)
    private val tweakMutex = Mutex()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val backupFile: File
        get() = File(appContext.filesDir, BACKUP_FILE_NAME)

    private val _graphicsState = MutableStateFlow(
        GraphicsTurboState(detectedMaxHz = detectMaxRefreshRateHz(appContext)),
    )
    val graphicsState: StateFlow<GraphicsTurboState> = _graphicsState.asStateFlow()

    fun hasOrphanedBackup(): Boolean = runCatching { backupFile.exists() }.getOrDefault(false)

    fun launchRestoreAllTweaks() {
        scope.launch {
            restoreAllTweaks()
        }
    }

    /**
     * Called on app startup when Boost is inactive. If an orphaned backup file exists
     * (e.g. app or OS killed the process mid-match), restores all settings as soon as
     * ShizukuStatus == READY and deletes the backup file.
     */
    suspend fun restoreIfOrphanedOnStartup(isBoostActive: Boolean = false): Boolean =
        withContext(Dispatchers.IO) {
            if (isBoostActive || !hasOrphanedBackup()) return@withContext false
            if (shizukuBridge.state.value.status != ShizukuStatus.READY) {
                // Attempt to bind if Shizuku is already authorized; otherwise wait until READY.
                val bound = shizukuBridge.ensureBound(timeoutMs = 2_500L)
                if (bound == null || shizukuBridge.state.value.status != ShizukuStatus.READY) {
                    return@withContext false
                }
            }
            val result = restoreAllTweaks()
            result.success
        }

    /**
     * Validated render-scale control for a target game package.
     * Supports strictly whitelisted scales ("0.75", "0.85", "1.0") and Android 14/15 -> 12/13 fallback.
     */
    suspend fun applyGpuRelief(pkg: String, scale: String): TurboOperationResult =
        withContext(Dispatchers.IO) {
            if (!isValidPackage(pkg)) {
                return@withContext TurboOperationResult(
                    success = false,
                    summary = "Rejected invalid package name: $pkg",
                )
            }
            if (!isValidRenderScale(scale)) {
                return@withContext TurboOperationResult(
                    success = false,
                    summary = "Rejected unsupported render scale: $scale (allowed: 0.75, 0.85, 1.0)",
                )
            }
            if (shizukuBridge.ensureBound() == null) {
                return@withContext TurboOperationResult(
                    success = false,
                    summary = shizukuBridge.state.value.message,
                )
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                return@withContext TurboOperationResult(
                    success = false,
                    summary = "Render scaling requires Android 12+ (API 31+).",
                )
            }

            tweakMutex.withLock {
                if (scale == "1.0") {
                    val resetCmd = buildRenderScaleResetCommand(pkg)
                    val res = shizukuBridge.runShellCommand(resetCmd, timeoutSec = 8)
                    _graphicsState.update { it.copy(activeRenderScale = "1.0") }
                    updateBackupMetadata(targetGamePackage = pkg, renderScaleApplied = false)
                    return@withLock TurboOperationResult(
                        success = res.success,
                        summary = if (res.success) {
                            "Render scale reset to 1.0x (Native) for $pkg"
                        } else {
                            "Render scale reset warning: ${res.error ?: "exit ${res.exitCode}"}"
                        },
                        appliedSteps = listOf(resetCmd),
                    )
                }

                ensureBackupCapturedLocked(targetGamePackage = pkg)
                val primaryCmd = buildRenderScalePrimaryCommand(pkg, scale)
                val primaryRes = shizukuBridge.runShellCommand(primaryCmd, timeoutSec = 8)
                val finalRes = if (primaryRes.exitCode == 0) {
                    primaryRes
                } else {
                    val fallbackCmd = buildRenderScaleFallbackCommand(pkg, scale)
                    shizukuBridge.runShellCommand(fallbackCmd, timeoutSec = 8)
                }

                if (finalRes.success) {
                    _graphicsState.update { it.copy(activeRenderScale = scale) }
                    updateBackupMetadata(targetGamePackage = pkg, renderScaleApplied = true)
                    TurboOperationResult(
                        success = true,
                        summary = "Render scale ${scale}x engaged for $pkg",
                        appliedSteps = listOf(if (primaryRes.exitCode == 0) primaryCmd else buildRenderScaleFallbackCommand(pkg, scale)),
                    )
                } else {
                    TurboOperationResult(
                        success = false,
                        summary = "Render scale ${scale}x rejected by device: ${finalRes.error ?: "exit ${finalRes.exitCode}"}",
                    )
                }
            }
        }

    /**
     * ANGLE-on-Vulkan driver bridge.
     * Routes OpenGL ES over Vulkan for the target package and auto-reverts to backed-up values on disable/stop.
     */
    suspend fun setAngleDriverEnabled(pkg: String, enabled: Boolean): TurboOperationResult =
        withContext(Dispatchers.IO) {
            if (!isValidPackage(pkg)) {
                return@withContext TurboOperationResult(
                    success = false,
                    summary = "Rejected invalid package name for ANGLE: $pkg",
                )
            }
            if (shizukuBridge.ensureBound() == null) {
                return@withContext TurboOperationResult(
                    success = false,
                    summary = shizukuBridge.state.value.message,
                )
            }

            tweakMutex.withLock {
                if (enabled) {
                    ensureBackupCapturedLocked(targetGamePackage = pkg)
                    val cmd = buildAngleEnableCommand(pkg)
                    val res = shizukuBridge.runShellCommand(cmd, timeoutSec = 8)
                    if (res.success) {
                        _graphicsState.update { it.copy(angleDriverActive = true) }
                        updateBackupMetadata(targetGamePackage = pkg, angleApplied = true)
                        TurboOperationResult(
                            success = true,
                            summary = "ANGLE-on-Vulkan enabled for $pkg",
                            appliedSteps = listOf(cmd),
                        )
                    } else {
                        TurboOperationResult(
                            success = false,
                            summary = "ANGLE-on-Vulkan rejected: ${res.error ?: "exit ${res.exitCode}"}",
                        )
                    }
                } else {
                    val backup = readBackupLocked()
                    val restoreCmd = buildAngleRestoreCommand(
                        origPkgs = backup?.angleGlDriverSelectionPkgs,
                        origValues = backup?.angleGlDriverSelectionValues,
                    )
                    val res = shizukuBridge.runShellCommand(restoreCmd, timeoutSec = 8)
                    _graphicsState.update { it.copy(angleDriverActive = false) }
                    updateBackupMetadata(angleApplied = false)
                    TurboOperationResult(
                        success = res.success,
                        summary = if (res.success) {
                            "ANGLE-on-Vulkan restored to system default"
                        } else {
                            "ANGLE restore warning: ${res.error ?: "exit ${res.exitCode}"}"
                        },
                        appliedSteps = listOf(restoreCmd),
                    )
                }
            }
        }

    /**
     * Pre-match AOT shader warmup via ART speed-profile compilation.
     * Runs asynchronously with a 12-second timeout so UI never freezes.
     */
    suspend fun warmupGameShaders(pkg: String): ShaderWarmupResult = withContext(Dispatchers.IO) {
        if (!isValidPackage(pkg)) {
            return@withContext ShaderWarmupResult(
                success = false,
                message = "Invalid game package: $pkg",
            )
        }
        if (shizukuBridge.ensureBound() == null) {
            return@withContext ShaderWarmupResult(
                success = false,
                message = "Shizuku not active — skipped",
            )
        }
        val cmd = buildShaderWarmupCommand(pkg)
        val res = shizukuBridge.runShellCommand(cmd, timeoutSec = 12)
        when {
            res.success -> ShaderWarmupResult(
                success = true,
                message = "Shaders warmed for game ($pkg)",
            )
            res.exitCode == 124 -> ShaderWarmupResult(
                success = false,
                message = "Completed with warning (compile timed out at 12s)",
            )
            else -> ShaderWarmupResult(
                success = false,
                message = "Completed with warning (${res.error ?: "exit ${res.exitCode}"})",
            )
        }
    }

    /**
     * Dynamic Max-Hz Display & Zero-Animation Clarity Lock.
     * Detects the device's true max supported refresh rate via DisplayManager (never hardcoding 120Hz).
     */
    suspend fun applyDisplayClarityLock(context: Context, enabled: Boolean): TurboOperationResult =
        withContext(Dispatchers.IO) {
            val maxHz = detectMaxRefreshRateHz(context)
            _graphicsState.update { it.copy(detectedMaxHz = maxHz) }

            if (shizukuBridge.ensureBound() == null) {
                return@withContext TurboOperationResult(
                    success = false,
                    summary = shizukuBridge.state.value.message,
                )
            }

            tweakMutex.withLock {
                if (enabled) {
                    ensureBackupCapturedLocked()
                    val steps = mutableListOf<String>()

                    val animCmd = buildZeroAnimationCommand()
                    val animRes = shizukuBridge.runShellCommand(animCmd, timeoutSec = 8)
                    if (animRes.success) {
                        steps += "0x animations locked"
                    }

                    // Best-effort refresh rate lock (gracefully handle OEMs blocking system writes)
                    val minHzRes = shizukuBridge.runShellCommand(
                        buildRefreshRatePutCommand("min_refresh_rate", maxHz),
                        timeoutSec = 6,
                    )
                    val peakHzRes = shizukuBridge.runShellCommand(
                        buildRefreshRatePutCommand("peak_refresh_rate", maxHz),
                        timeoutSec = 6,
                    )
                    if (minHzRes.success || peakHzRes.success) {
                        steps += "${maxHz}Hz refresh lock"
                    }

                    val applied = steps.isNotEmpty()
                    if (applied) {
                        _graphicsState.update { it.copy(displayClarityActive = true, detectedMaxHz = maxHz) }
                        updateBackupMetadata(displayClarityApplied = true)
                    }
                    TurboOperationResult(
                        success = applied,
                        summary = if (applied) {
                            "Display Clarity Lock ON (${steps.joinToString(" • ")})"
                        } else {
                            "Display Clarity Lock blocked: ${animRes.error ?: "denied"}"
                        },
                        appliedSteps = steps,
                    )
                } else {
                    val backup = readBackupLocked()
                    val animRestoreCmd = buildAnimationRestoreCommand(
                        windowScale = backup?.windowAnimationScale,
                        transitionScale = backup?.transitionAnimationScale,
                        animatorScale = backup?.animatorDurationScale,
                    )
                    val animRes = shizukuBridge.runShellCommand(animRestoreCmd, timeoutSec = 8)

                    val hzRestoreCmd = buildRefreshRateRestoreCommand(
                        minHz = backup?.minRefreshRate,
                        peakHz = backup?.peakRefreshRate,
                    )
                    shizukuBridge.runShellCommand(hzRestoreCmd, timeoutSec = 8)

                    _graphicsState.update { it.copy(displayClarityActive = false) }
                    updateBackupMetadata(displayClarityApplied = false)
                    TurboOperationResult(
                        success = animRes.success,
                        summary = if (animRes.success) {
                            "Display Clarity Lock OFF — animations & refresh rate restored"
                        } else {
                            "Display Clarity restore warning: ${animRes.error ?: "exit ${animRes.exitCode}"}"
                        },
                        appliedSteps = listOf(animRestoreCmd, hzRestoreCmd),
                    )
                }
            }
        }

    /**
     * Full idempotent restore of all backed-up Shizuku graphics, driver, display, and standby tweaks.
     * Deletes filesDir/shizuku_tweak_backup.json upon completion.
     */
    suspend fun restoreAllTweaks(): TurboOperationResult = withContext(Dispatchers.IO) {
        tweakMutex.withLock {
            val backup = readBackupLocked()
            val hasWork = backup != null ||
                _graphicsState.value.angleDriverActive ||
                _graphicsState.value.displayClarityActive ||
                _graphicsState.value.activeRenderScale != "1.0"

            if (!hasWork) {
                deleteBackupLocked()
                return@withLock TurboOperationResult(
                    success = true,
                    summary = "No active Shizuku graphics tweaks to restore.",
                )
            }

            if (shizukuBridge.ensureBound(timeoutMs = 3_000L) == null) {
                return@withLock TurboOperationResult(
                    success = false,
                    summary = "Shizuku unavailable — backup preserved for startup recovery.",
                )
            }

            val steps = mutableListOf<String>()

            // 1. Restore render scale if a target game package was recorded
            val gamePkg = backup?.targetGamePackage?.takeIf { isValidPackage(it) }
            if (gamePkg != null && (backup.renderScaleApplied || _graphicsState.value.activeRenderScale != "1.0")) {
                val res = shizukuBridge.runShellCommand(buildRenderScaleResetCommand(gamePkg), timeoutSec = 8)
                if (res.success) steps += "Render scale reset ($gamePkg)"
            }

            // 2. Restore ANGLE driver selection keys
            if (backup?.angleApplied == true || _graphicsState.value.angleDriverActive) {
                val cmd = buildAngleRestoreCommand(
                    origPkgs = backup?.angleGlDriverSelectionPkgs,
                    origValues = backup?.angleGlDriverSelectionValues,
                )
                val res = shizukuBridge.runShellCommand(cmd, timeoutSec = 8)
                if (res.success) steps += "ANGLE driver restored"
            }

            // 3. Restore animation scales & refresh-rate keys
            if (backup?.displayClarityApplied == true || _graphicsState.value.displayClarityActive) {
                val animCmd = buildAnimationRestoreCommand(
                    windowScale = backup?.windowAnimationScale,
                    transitionScale = backup?.transitionAnimationScale,
                    animatorScale = backup?.animatorDurationScale,
                )
                val animRes = shizukuBridge.runShellCommand(animCmd, timeoutSec = 8)
                if (animRes.success) steps += "Animation scales restored"

                val hzCmd = buildRefreshRateRestoreCommand(
                    minHz = backup?.minRefreshRate,
                    peakHz = backup?.peakRefreshRate,
                )
                val hzRes = shizukuBridge.runShellCommand(hzCmd, timeoutSec = 8)
                if (hzRes.success) steps += "Refresh rate keys restored"
            }

            // 4. Restore any restricted background packages recorded in backup
            val restricted = backup?.restrictedPackages.orEmpty().filter { isValidPackage(it) }
            if (backgroundLockdownController != null && backgroundLockdownController.isActive()) {
                val lockRes = backgroundLockdownController.restoreLockdown()
                if (lockRes.success) steps += "Background standby restored"
            } else if (restricted.isNotEmpty()) {
                for (chunk in restricted.chunked(8)) {
                    val script = buildString {
                        for (pkg in chunk) {
                            append("cmd appops set ").append(pkg).append(" RUN_IN_BACKGROUND allow >/dev/null 2>&1; ")
                            append("cmd appops set ").append(pkg).append(" RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1; ")
                            append("am set-standby-bucket ").append(pkg).append(" active >/dev/null 2>&1; ")
                        }
                        append("echo RESTORED")
                    }
                    shizukuBridge.runShellCommand(script, timeoutSec = 10)
                }
                steps += "Restored ${restricted.size} standby packages"
            }

            _graphicsState.update {
                it.copy(
                    activeRenderScale = "1.0",
                    angleDriverActive = false,
                    displayClarityActive = false,
                )
            }
            deleteBackupLocked()

            TurboOperationResult(
                success = true,
                summary = if (steps.isNotEmpty()) {
                    "Restored: ${steps.joinToString(" • ")}"
                } else {
                    "Shizuku graphics state cleared."
                },
                appliedSteps = steps,
            )
        }
    }

    /**
     * Records restricted packages into the atomic backup file so crash recovery
     * can restore them even if SharedPreferences or memory state was lost.
     */
    suspend fun recordRestrictedPackagesInBackup(packages: List<String>) = withContext(Dispatchers.IO) {
        tweakMutex.withLock {
            if (packages.isEmpty()) return@withLock
            ensureBackupCapturedLocked()
            val current = readBackupLocked() ?: return@withLock
            val merged = (current.restrictedPackages + packages).distinct().sorted()
            writeBackupAtomicallyLocked(current.copy(restrictedPackages = merged))
        }
    }

    private suspend fun ensureBackupCapturedLocked(targetGamePackage: String? = null) {
        val existing = readBackupLocked()
        if (existing != null) {
            if (targetGamePackage != null && existing.targetGamePackage != targetGamePackage) {
                writeBackupAtomicallyLocked(existing.copy(targetGamePackage = targetGamePackage))
            }
            return
        }

        val anglePkgs = normalizeSettingValue(
            shizukuBridge.runShellCommand("settings get global angle_gl_driver_selection_pkgs", 5).output,
        )
        val angleValues = normalizeSettingValue(
            shizukuBridge.runShellCommand("settings get global angle_gl_driver_selection_values", 5).output,
        )
        val winAnim = normalizeSettingValue(
            shizukuBridge.runShellCommand("settings get global window_animation_scale", 5).output,
        )
        val transAnim = normalizeSettingValue(
            shizukuBridge.runShellCommand("settings get global transition_animation_scale", 5).output,
        )
        val durAnim = normalizeSettingValue(
            shizukuBridge.runShellCommand("settings get global animator_duration_scale", 5).output,
        )
        val minHz = normalizeSettingValue(
            shizukuBridge.runShellCommand("settings get system min_refresh_rate", 5).output,
        )
        val peakHz = normalizeSettingValue(
            shizukuBridge.runShellCommand("settings get system peak_refresh_rate", 5).output,
        )
        val restricted = backgroundLockdownController?.getLockedPackages()?.toList()?.sorted().orEmpty()

        val backup = ShizukuTweakBackup(
            angleGlDriverSelectionPkgs = anglePkgs,
            angleGlDriverSelectionValues = angleValues,
            windowAnimationScale = winAnim,
            transitionAnimationScale = transAnim,
            animatorDurationScale = durAnim,
            minRefreshRate = minHz,
            peakRefreshRate = peakHz,
            restrictedPackages = restricted,
            targetGamePackage = targetGamePackage,
            createdAtMs = System.currentTimeMillis(),
        )
        writeBackupAtomicallyLocked(backup)
    }

    private fun updateBackupMetadata(
        targetGamePackage: String? = null,
        renderScaleApplied: Boolean? = null,
        angleApplied: Boolean? = null,
        displayClarityApplied: Boolean? = null,
    ) {
        val existing = readBackupLocked() ?: return
        val updated = existing.copy(
            targetGamePackage = targetGamePackage ?: existing.targetGamePackage,
            renderScaleApplied = renderScaleApplied ?: existing.renderScaleApplied,
            angleApplied = angleApplied ?: existing.angleApplied,
            displayClarityApplied = displayClarityApplied ?: existing.displayClarityApplied,
        )
        writeBackupAtomicallyLocked(updated)
    }

    private fun readBackupLocked(): ShizukuTweakBackup? = runCatching {
        if (!backupFile.exists()) return null
        val raw = backupFile.readText(Charsets.UTF_8)
        json.decodeFromString<ShizukuTweakBackup>(raw)
    }.getOrNull()

    private fun writeBackupAtomicallyLocked(backup: ShizukuTweakBackup) {
        runCatching {
            val parent = backupFile.parentFile
            if (parent != null && !parent.exists()) {
                parent.mkdirs()
            }
            val tmp = File(backupFile.parentFile, "$BACKUP_FILE_NAME.tmp")
            tmp.writeText(json.encodeToString(backup), Charsets.UTF_8)
            if (!tmp.renameTo(backupFile)) {
                backupFile.writeText(json.encodeToString(backup), Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    private fun deleteBackupLocked() {
        runCatching {
            if (backupFile.exists()) backupFile.delete()
            val tmp = File(backupFile.parentFile, "$BACKUP_FILE_NAME.tmp")
            if (tmp.exists()) tmp.delete()
        }
    }

    companion object {
        const val BACKUP_FILE_NAME = "shizuku_tweak_backup.json"
        val PACKAGE_REGEX = Regex("^[a-zA-Z0-9._]+$")
        val ALLOWED_RENDER_SCALES: Set<String> = setOf("0.75", "0.85", "1.0")

        fun isValidPackage(pkg: String): Boolean {
            if (pkg.isBlank() || pkg.length > 256) return false
            if (pkg.startsWith('.') || pkg.endsWith('.') || pkg.contains("..")) return false
            return PACKAGE_REGEX.matches(pkg)
        }

        fun isValidRenderScale(scale: String): Boolean = scale in ALLOWED_RENDER_SCALES

        val SAFE_SETTING_VALUE_REGEX = Regex("^[a-zA-Z0-9._,:-]+$")

        fun normalizeSettingValue(raw: String?): String? {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty() || trimmed.equals("null", ignoreCase = true)) {
                return null
            }
            return trimmed.takeIf { SAFE_SETTING_VALUE_REGEX.matches(it) }
        }

        fun buildRenderScalePrimaryCommand(pkg: String, scale: String): String {
            require(isValidPackage(pkg)) { "Invalid package: $pkg" }
            require(scale == "0.75" || scale == "0.85") { "Invalid downscale: $scale" }
            return "cmd game set --downscale $scale $pkg && cmd game mode custom $pkg"
        }

        fun buildRenderScaleFallbackCommand(pkg: String, scale: String): String {
            require(isValidPackage(pkg)) { "Invalid package: $pkg" }
            require(scale == "0.75" || scale == "0.85") { "Invalid downscale: $scale" }
            return "cmd game set --mode 2 --downscale $scale $pkg && cmd game mode performance $pkg"
        }

        fun buildRenderScaleResetCommand(pkg: String): String {
            require(isValidPackage(pkg)) { "Invalid package: $pkg" }
            return "cmd game set --downscale disable $pkg ; cmd game reset $pkg ; cmd game mode standard $pkg"
        }

        fun buildAngleEnableCommand(pkg: String): String {
            require(isValidPackage(pkg)) { "Invalid package: $pkg" }
            return "settings put global angle_gl_driver_selection_pkgs $pkg && settings put global angle_gl_driver_selection_values angle"
        }

        fun buildAngleRestoreCommand(origPkgs: String?, origValues: String?): String {
            val safePkgs = normalizeSettingValue(origPkgs)
            val safeValues = normalizeSettingValue(origValues)
            val pkgsCmd = if (safePkgs != null) {
                "settings put global angle_gl_driver_selection_pkgs $safePkgs"
            } else {
                "settings delete global angle_gl_driver_selection_pkgs"
            }
            val valuesCmd = if (safeValues != null) {
                "settings put global angle_gl_driver_selection_values $safeValues"
            } else {
                "settings delete global angle_gl_driver_selection_values"
            }
            return "$pkgsCmd ; $valuesCmd"
        }

        fun buildShaderWarmupCommand(pkg: String): String {
            require(isValidPackage(pkg)) { "Invalid package: $pkg" }
            return "cmd package compile -m speed-profile $pkg"
        }

        fun buildZeroAnimationCommand(): String =
            "settings put global window_animation_scale 0.0 && " +
                "settings put global transition_animation_scale 0.0 && " +
                "settings put global animator_duration_scale 0.0"

        fun buildRefreshRatePutCommand(key: String, maxHz: Int): String {
            require(key == "min_refresh_rate" || key == "peak_refresh_rate") { "Invalid key: $key" }
            val safeHz = maxHz.coerceIn(60, 240)
            return "settings put system $key $safeHz"
        }

        fun buildAnimationRestoreCommand(
            windowScale: String?,
            transitionScale: String?,
            animatorScale: String?,
        ): String {
            val safeWin = normalizeSettingValue(windowScale)
            val safeTrans = normalizeSettingValue(transitionScale)
            val safeDur = normalizeSettingValue(animatorScale)
            val winCmd = if (safeWin != null) {
                "settings put global window_animation_scale $safeWin"
            } else {
                "settings delete global window_animation_scale"
            }
            val transCmd = if (safeTrans != null) {
                "settings put global transition_animation_scale $safeTrans"
            } else {
                "settings delete global transition_animation_scale"
            }
            val durCmd = if (safeDur != null) {
                "settings put global animator_duration_scale $safeDur"
            } else {
                "settings delete global animator_duration_scale"
            }
            return "$winCmd ; $transCmd ; $durCmd"
        }

        fun buildRefreshRateRestoreCommand(minHz: String?, peakHz: String?): String {
            val safeMin = normalizeSettingValue(minHz)
            val safePeak = normalizeSettingValue(peakHz)
            val minCmd = if (safeMin != null) {
                "settings put system min_refresh_rate $safeMin"
            } else {
                "settings delete system min_refresh_rate"
            }
            val peakCmd = if (safePeak != null) {
                "settings put system peak_refresh_rate $safePeak"
            } else {
                "settings delete system peak_refresh_rate"
            }
            return "$minCmd ; $peakCmd"
        }

        fun detectMaxRefreshRateHz(context: Context): Int {
            return runCatching {
                val dm = context.applicationContext.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
                val maxRate = display?.supportedModes?.maxOfOrNull { it.refreshRate }?.toInt()
                if (maxRate != null && maxRate >= 60) maxRate else 60
            }.getOrDefault(60)
        }
    }
}
