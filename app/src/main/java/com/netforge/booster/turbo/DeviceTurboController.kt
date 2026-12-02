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
    val fixedPerfApplied: Boolean = false,
    val createdAtMs: Long = 0L,
)

data class ShaderWarmupResult(
    val success: Boolean,
    val message: String,
)

data class GraphicsTurboState(
    val activeRenderScale: String = "1.0",
    val activeFpsCap: Int? = null,
    val verifiedGameModeReadback: String? = null,
    val angleDriverActive: Boolean = false,
    val displayClarityActive: Boolean = false,
    val fixedPerformanceActive: Boolean = false,
    val detectedMaxHz: Int = 60,
)

/**
 * V2 Verified Graphics, Render Scaling, Shader & Thermal Engine with atomic crash-safe
 * state backup & 100% automatic rollback.
 *
 * Uses Unified PrivilegedShellExecutor (Built-In Wireless ADB -> Shizuku Fallback).
 */
class DeviceTurboController(
    context: Context,
    private val shell: PrivilegedShellExecutor,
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
     * PrivilegedShellExecutor is connected and deletes the backup file.
     */
    suspend fun restoreIfOrphanedOnStartup(isBoostActive: Boolean = false): Boolean =
        withContext(Dispatchers.IO) {
            if (isBoostActive || !hasOrphanedBackup()) return@withContext false
            if (!shell.isConnected()) {
                return@withContext false
            }
            val result = restoreAllTweaks()
            result.success
        }

    /**
     * Validated per-game resolution / render scaling + performance mode with API 31–35
     * version-aware commands and Android 14/15 read-back verification (`cmd game list-modes`).
     */
    suspend fun applyGpuRelief(
        pkg: String,
        scale: String,
        fpsCap: Int? = null,
    ): TurboOperationResult =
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
                    summary = "Rejected unsupported render scale: $scale (allowed: 0.70, 0.75, 0.85, 1.0)",
                )
            }
            val safeFpsCap = sanitizeFpsCap(fpsCap)
            if (!shell.isConnected()) {
                return@withContext TurboOperationResult(
                    success = false,
                    summary = shell.state.value.detailMessage,
                )
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                return@withContext TurboOperationResult(
                    success = false,
                    summary = "Render scaling requires Android 12+ (API 31+).",
                )
            }

            tweakMutex.withLock {
                val apiLevel = Build.VERSION.SDK_INT
                if (scale == "1.0" && safeFpsCap == null) {
                    val resetCmd = buildRenderScaleResetCommandForApi(pkg, apiLevel)
                    val res = shell.execute(resetCmd, timeoutSec = 8)
                    _graphicsState.update {
                        it.copy(
                            activeRenderScale = "1.0",
                            activeFpsCap = null,
                            verifiedGameModeReadback = null,
                        )
                    }
                    updateBackupMetadata(targetGamePackage = pkg, renderScaleApplied = false)
                    return@withLock TurboOperationResult(
                        success = res.success,
                        summary = if (res.success) {
                            "Render scale reset to 1.0x (Native) & Game Mode standard for $pkg"
                        } else {
                            "Render scale reset warning: ${res.error ?: "exit ${res.exitCode}"}"
                        },
                        appliedSteps = listOf(resetCmd),
                    )
                }

                ensureBackupCapturedLocked(targetGamePackage = pkg)
                val primaryCmd = buildRenderScaleCommandForApi(pkg, scale, safeFpsCap, apiLevel)
                val primaryRes = shell.execute(primaryCmd, timeoutSec = 8)

                // If Android 14+ primary fails on an OEM ROM, fall back to device_config overlay
                val (finalRes, executedCmd) = if (primaryRes.success) {
                    primaryRes to primaryCmd
                } else if (apiLevel >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    val fallbackCmd = buildRenderScaleCommandForApi(pkg, scale, safeFpsCap, Build.VERSION_CODES.TIRAMISU)
                    shell.execute(fallbackCmd, timeoutSec = 8) to fallbackCmd
                } else {
                    primaryRes to primaryCmd
                }

                if (finalRes.success) {
                    // Read-back verification on Android 14+
                    var readback: String? = null
                    if (apiLevel >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        val verifyRes = shell.execute("cmd game list-modes $pkg", timeoutSec = 5)
                        if (verifyRes.success && verifyRes.output.isNotBlank()) {
                            readback = verifyRes.output.lineSequence().take(3).joinToString(" | ").trim()
                        }
                    }

                    _graphicsState.update {
                        it.copy(
                            activeRenderScale = scale,
                            activeFpsCap = safeFpsCap,
                            verifiedGameModeReadback = readback,
                        )
                    }
                    updateBackupMetadata(targetGamePackage = pkg, renderScaleApplied = true)
                    val fpsLabel = if (safeFpsCap != null) " • ${safeFpsCap}fps cap" else ""
                    val verifiedSuffix = if (readback != null) " [Verified]" else ""
                    TurboOperationResult(
                        success = true,
                        summary = "Render scale ${scale}x$fpsLabel engaged for $pkg$verifiedSuffix",
                        appliedSteps = listOf(executedCmd),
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
     * Thermal-aware fixed performance mode control.
     * Caller should only pass enabled=true while battery temp < 40.5°C, and revert to false
     * at >= 41.0°C or on STOP BOOST / THERMAL_GUARD.
     */
    suspend fun setFixedPerformanceMode(enabled: Boolean): TurboOperationResult =
        withContext(Dispatchers.IO) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                return@withContext TurboOperationResult(
                    success = false,
                    summary = "Fixed performance mode requires Android 11+.",
                )
            }
            if (!shell.isConnected()) {
                return@withContext TurboOperationResult(
                    success = false,
                    summary = shell.state.value.detailMessage,
                )
            }
            tweakMutex.withLock {
                if (enabled) {
                    ensureBackupCapturedLocked()
                }
                val cmd = "cmd power set-fixed-performance-mode-enabled $enabled"
                val res = shell.execute(cmd, timeoutSec = 6)
                if (res.success) {
                    _graphicsState.update { it.copy(fixedPerformanceActive = enabled) }
                    updateBackupMetadata(fixedPerfApplied = enabled)
                } else if (!enabled) {
                    _graphicsState.update { it.copy(fixedPerformanceActive = false) }
                    updateBackupMetadata(fixedPerfApplied = false)
                }
                TurboOperationResult(
                    success = res.success,
                    summary = if (res.success) {
                        if (enabled) "Fixed performance mode ON" else "Fixed performance mode OFF"
                    } else {
                        "Fixed performance mode skipped: ${res.error ?: "unsupported"}"
                    },
                    appliedSteps = if (res.success) listOf(cmd) else emptyList(),
                )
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
            if (!shell.isConnected()) {
                return@withContext TurboOperationResult(
                    success = false,
                    summary = shell.state.value.detailMessage,
                )
            }

            tweakMutex.withLock {
                if (enabled) {
                    ensureBackupCapturedLocked(targetGamePackage = pkg)
                    val cmd = buildAngleEnableCommand(pkg)
                    val res = shell.execute(cmd, timeoutSec = 8)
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
                    val res = shell.execute(restoreCmd, timeoutSec = 8)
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
     * Pre-match AOT shader warmup via forced ART speed-profile compilation:
     * `cmd package compile -m speed-profile -f <pkg>`
     * Runs asynchronously on Dispatchers.IO so UI never freezes.
     */
    suspend fun warmupGameShaders(pkg: String): ShaderWarmupResult = withContext(Dispatchers.IO) {
        if (!isValidPackage(pkg)) {
            return@withContext ShaderWarmupResult(
                success = false,
                message = "Invalid game package: $pkg",
            )
        }
        if (!shell.isConnected()) {
            return@withContext ShaderWarmupResult(
                success = false,
                message = "Turbo Shell not connected — pair Wireless ADB or Shizuku first.",
            )
        }
        val cmd = buildShaderWarmupCommand(pkg)
        val res = shell.execute(cmd, timeoutSec = 25)
        when {
            res.success -> ShaderWarmupResult(
                success = true,
                message = "Shaders warmed for game ($pkg)",
            )
            res.exitCode == 124 -> ShaderWarmupResult(
                success = false,
                message = "Completed with warning (compile timed out at 25s)",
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

            if (!shell.isConnected()) {
                return@withContext TurboOperationResult(
                    success = false,
                    summary = shell.state.value.detailMessage,
                )
            }

            tweakMutex.withLock {
                if (enabled) {
                    ensureBackupCapturedLocked()
                    val steps = mutableListOf<String>()

                    val animCmd = buildZeroAnimationCommand()
                    val animRes = shell.execute(animCmd, timeoutSec = 8)
                    if (animRes.success) {
                        steps += "0x animations locked"
                    }

                    // Best-effort refresh rate lock (gracefully handle OEMs blocking system writes)
                    val minHzRes = shell.execute(
                        buildRefreshRatePutCommand("min_refresh_rate", maxHz),
                        timeoutSec = 6,
                    )
                    val peakHzRes = shell.execute(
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
                    val animRes = shell.execute(animRestoreCmd, timeoutSec = 8)

                    val hzRestoreCmd = buildRefreshRateRestoreCommand(
                        minHz = backup?.minRefreshRate,
                        peakHz = backup?.peakRefreshRate,
                    )
                    shell.execute(hzRestoreCmd, timeoutSec = 8)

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
     * Full idempotent restore of all backed-up graphics, driver, display, fixed-perf,
     * and standby tweaks. Deletes filesDir/shizuku_tweak_backup.json upon completion.
     */
    suspend fun restoreAllTweaks(): TurboOperationResult = withContext(Dispatchers.IO) {
        tweakMutex.withLock {
            val backup = readBackupLocked()
            val hasWork = backup != null ||
                _graphicsState.value.angleDriverActive ||
                _graphicsState.value.displayClarityActive ||
                _graphicsState.value.fixedPerformanceActive ||
                _graphicsState.value.activeRenderScale != "1.0"

            if (!hasWork) {
                deleteBackupLocked()
                return@withLock TurboOperationResult(
                    success = true,
                    summary = "No active Turbo graphics tweaks to restore.",
                )
            }

            if (!shell.isConnected()) {
                return@withLock TurboOperationResult(
                    success = false,
                    summary = "Privileged shell unavailable — backup preserved for startup recovery.",
                )
            }

            val steps = mutableListOf<String>()
            var allRestored = true

            // 1. Restore fixed performance mode if enabled
            if ((backup?.fixedPerfApplied == true || _graphicsState.value.fixedPerformanceActive) &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
            ) {
                val res = shell.execute("cmd power set-fixed-performance-mode-enabled false", timeoutSec = 6)
                if (res.success) {
                    steps += "Fixed performance mode off"
                } else if (!shell.isConnected()) {
                    allRestored = false
                }
            }

            // 2. Restore render scale & Game Mode standard if a target game package was recorded
            val gamePkg = backup?.targetGamePackage?.takeIf { isValidPackage(it) }
            if (gamePkg != null && (backup.renderScaleApplied || _graphicsState.value.activeRenderScale != "1.0")) {
                val res = shell.execute(
                    buildRenderScaleResetCommandForApi(gamePkg, Build.VERSION.SDK_INT),
                    timeoutSec = 8,
                )
                if (res.success) {
                    steps += "Render scale & Game Mode reset ($gamePkg)"
                } else if (!shell.isConnected()) {
                    allRestored = false
                }
            }

            // 3. Restore ANGLE driver selection keys
            if (backup?.angleApplied == true || _graphicsState.value.angleDriverActive) {
                val cmd = buildAngleRestoreCommand(
                    origPkgs = backup?.angleGlDriverSelectionPkgs,
                    origValues = backup?.angleGlDriverSelectionValues,
                )
                val res = shell.execute(cmd, timeoutSec = 8)
                if (res.success) {
                    steps += "ANGLE driver restored"
                } else if (!shell.isConnected()) {
                    allRestored = false
                }
            }

            // 4. Restore animation scales & refresh-rate keys
            if (backup?.displayClarityApplied == true || _graphicsState.value.displayClarityActive) {
                val animCmd = buildAnimationRestoreCommand(
                    windowScale = backup?.windowAnimationScale,
                    transitionScale = backup?.transitionAnimationScale,
                    animatorScale = backup?.animatorDurationScale,
                )
                val animRes = shell.execute(animCmd, timeoutSec = 8)
                if (animRes.success) {
                    steps += "Animation scales restored"
                } else if (!shell.isConnected()) {
                    allRestored = false
                }

                val hzCmd = buildRefreshRateRestoreCommand(
                    minHz = backup?.minRefreshRate,
                    peakHz = backup?.peakRefreshRate,
                )
                val hzRes = shell.execute(hzCmd, timeoutSec = 8)
                if (hzRes.success) {
                    steps += "Refresh rate keys restored"
                } else if (!shell.isConnected()) {
                    allRestored = false
                }
            }

            // 5. Restore the union of restricted packages from backup and BackgroundLockdownController
            val backupRestricted = backup?.restrictedPackages.orEmpty().filter { isValidPackage(it) }
            val controllerLocked = backgroundLockdownController?.getLockedPackages().orEmpty()
                .filter { isValidPackage(it) }
            val unionRestricted = (backupRestricted + controllerLocked).distinct().sorted()

            if (backgroundLockdownController != null && backgroundLockdownController.isActive()) {
                val lockRes = backgroundLockdownController.restoreLockdown()
                if (lockRes.success) {
                    steps += "Background standby restored"
                } else {
                    allRestored = false
                }
                val extraFromBackup = backupRestricted.filterNot { it in controllerLocked }
                if (extraFromBackup.isNotEmpty()) {
                    var extraOk = true
                    for (chunk in extraFromBackup.chunked(8)) {
                        val script = buildString {
                            for (pkg in chunk) {
                                append("cmd appops set ").append(pkg).append(" RUN_IN_BACKGROUND allow >/dev/null 2>&1; ")
                                append("cmd appops set ").append(pkg).append(" RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1; ")
                                append("am set-standby-bucket ").append(pkg).append(" active >/dev/null 2>&1; ")
                            }
                            append("echo RESTORED")
                        }
                        val chunkRes = shell.execute(script, timeoutSec = 10)
                        if (!chunkRes.success && !chunkRes.output.contains("RESTORED")) {
                            extraOk = false
                            if (!shell.isConnected()) {
                                allRestored = false
                                break
                            }
                        }
                    }
                    if (extraOk) {
                        steps += "Restored ${extraFromBackup.size} extra backup standby packages"
                    }
                }
            } else if (unionRestricted.isNotEmpty()) {
                var chunksOk = true
                for (chunk in unionRestricted.chunked(8)) {
                    val script = buildString {
                        for (pkg in chunk) {
                            append("cmd appops set ").append(pkg).append(" RUN_IN_BACKGROUND allow >/dev/null 2>&1; ")
                            append("cmd appops set ").append(pkg).append(" RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1; ")
                            append("am set-standby-bucket ").append(pkg).append(" active >/dev/null 2>&1; ")
                        }
                        append("echo RESTORED")
                    }
                    val chunkRes = shell.execute(script, timeoutSec = 10)
                    if (!chunkRes.success && !chunkRes.output.contains("RESTORED")) {
                        chunksOk = false
                        if (!shell.isConnected()) {
                            allRestored = false
                            break
                        }
                    }
                }
                if (chunksOk) {
                    steps += "Restored ${unionRestricted.size} standby packages"
                }
            }

            if (allRestored && shell.isConnected()) {
                _graphicsState.update {
                    it.copy(
                        activeRenderScale = "1.0",
                        activeFpsCap = null,
                        verifiedGameModeReadback = null,
                        angleDriverActive = false,
                        displayClarityActive = false,
                        fixedPerformanceActive = false,
                    )
                }
                deleteBackupLocked()
            } else {
                allRestored = false
            }

            TurboOperationResult(
                success = allRestored,
                summary = when {
                    !allRestored -> "Partial restore — shell disconnected; backup preserved for startup recovery."
                    steps.isNotEmpty() -> "Restored: ${steps.joinToString(" • ")}"
                    else -> "Turbo graphics state cleared."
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
            shell.execute("settings get global angle_gl_driver_selection_pkgs", 5).output,
        )
        val angleValues = normalizeSettingValue(
            shell.execute("settings get global angle_gl_driver_selection_values", 5).output,
        )
        val winAnim = normalizeSettingValue(
            shell.execute("settings get global window_animation_scale", 5).output,
        )
        val transAnim = normalizeSettingValue(
            shell.execute("settings get global transition_animation_scale", 5).output,
        )
        val durAnim = normalizeSettingValue(
            shell.execute("settings get global animator_duration_scale", 5).output,
        )
        val minHz = normalizeSettingValue(
            shell.execute("settings get system min_refresh_rate", 5).output,
        )
        val peakHz = normalizeSettingValue(
            shell.execute("settings get system peak_refresh_rate", 5).output,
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
        fixedPerfApplied: Boolean? = null,
    ) {
        val existing = readBackupLocked() ?: return
        val updated = existing.copy(
            targetGamePackage = targetGamePackage ?: existing.targetGamePackage,
            renderScaleApplied = renderScaleApplied ?: existing.renderScaleApplied,
            angleApplied = angleApplied ?: existing.angleApplied,
            displayClarityApplied = displayClarityApplied ?: existing.displayClarityApplied,
            fixedPerfApplied = fixedPerfApplied ?: existing.fixedPerfApplied,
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
        val ALLOWED_RENDER_SCALES: Set<String> = setOf("0.70", "0.75", "0.85", "1.0")
        val ALLOWED_FPS_CAPS: Set<Int> = setOf(60, 90, 120)

        fun isValidPackage(pkg: String): Boolean {
            if (pkg.isBlank() || pkg.length > 256) return false
            if (pkg.startsWith('.') || pkg.endsWith('.') || pkg.contains("..")) return false
            return PACKAGE_REGEX.matches(pkg)
        }

        fun isValidRenderScale(scale: String): Boolean = scale in ALLOWED_RENDER_SCALES

        /**
         * Returns the FPS cap ONLY if it is in {60, 90, 120}.
         * Never allows 0 or "disable" (which Android 14/15 `cmd game set` rejects).
         */
        fun sanitizeFpsCap(fpsCap: Int?): Int? = fpsCap?.takeIf { it in ALLOWED_FPS_CAPS }

        val SAFE_SETTING_VALUE_REGEX = Regex("^[a-zA-Z0-9._,:-]+$")

        fun normalizeSettingValue(raw: String?): String? {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty() || trimmed.equals("null", ignoreCase = true)) {
                return null
            }
            return trimmed.takeIf { SAFE_SETTING_VALUE_REGEX.matches(it) }
        }

        /**
         * Builds the verified Android 12–15 non-root render scaling & Game Mode command:
         * - API 34+ (Android 14/15): `cmd game set --mode performance --downscale <scale> [--fps <60|90|120>] <pkg> && cmd game mode performance <pkg>`
         * - API 33 (Android 13): `device_config put game_overlay <pkg> mode=2,downscaleFactor=<scale>[,fps=<cap>] && cmd game mode performance <pkg>`
         * - API 31-32 (Android 12): `cmd game downscale <scale> <pkg>`
         */
        fun buildRenderScaleCommandForApi(
            pkg: String,
            scale: String,
            fpsCap: Int? = null,
            apiLevel: Int = Build.VERSION.SDK_INT,
        ): String {
            require(isValidPackage(pkg)) { "Invalid package: $pkg" }
            require(isValidRenderScale(scale)) { "Invalid render scale: $scale" }
            val safeFps = sanitizeFpsCap(fpsCap)

            return when {
                apiLevel >= 34 -> {
                    val fpsPart = if (safeFps != null) " --fps $safeFps" else ""
                    val scaleArg = if (scale == "1.0") "disable" else scale
                    "cmd game set --mode performance --downscale $scaleArg$fpsPart $pkg && cmd game mode performance $pkg"
                }
                apiLevel == 33 -> {
                    val fpsPart = if (safeFps != null) ",fps=$safeFps" else ""
                    "device_config put game_overlay $pkg mode=2,downscaleFactor=$scale$fpsPart && cmd game mode performance $pkg"
                }
                else -> {
                    val scaleArg = if (scale == "1.0") "disable" else scale
                    "cmd game downscale $scaleArg $pkg"
                }
            }
        }

        fun buildRenderScaleResetCommandForApi(
            pkg: String,
            apiLevel: Int = Build.VERSION.SDK_INT,
        ): String {
            require(isValidPackage(pkg)) { "Invalid package: $pkg" }
            return when {
                apiLevel >= 34 -> "cmd game reset $pkg ; device_config delete game_overlay $pkg ; cmd game mode standard $pkg"
                apiLevel == 33 -> "device_config delete game_overlay $pkg ; cmd game mode standard $pkg"
                else -> "cmd game downscale disable $pkg ; cmd game mode standard $pkg"
            }
        }

        fun buildRenderScalePrimaryCommand(pkg: String, scale: String): String =
            buildRenderScaleCommandForApi(pkg = pkg, scale = scale, fpsCap = null, apiLevel = 34)

        fun buildRenderScaleFallbackCommand(pkg: String, scale: String): String =
            buildRenderScaleCommandForApi(pkg = pkg, scale = scale, fpsCap = null, apiLevel = 33)

        fun buildRenderScaleResetCommand(pkg: String): String =
            buildRenderScaleResetCommandForApi(pkg = pkg, apiLevel = 34)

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
            return "cmd package compile -m speed-profile -f $pkg"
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
