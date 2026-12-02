package com.netforge.booster.turbo

import android.content.Context
import android.os.Build

data class GpuReliefSnapshot(
    val windowAnimationScale: String = "1.0",
    val transitionAnimationScale: String = "1.0",
    val animatorDurationScale: String = "1.0",
    val active: Boolean = false,
)

data class TurboOperationResult(
    val success: Boolean,
    val summary: String,
    val appliedSteps: List<String> = emptyList(),
)

/**
 * Non-root Shizuku GPU & Rendering Relief controller.
 * Reduces compositor overhead (animation scales, fixed performance mode, and
 * Android 12+ Game Mode performance hint) while snapshotting original values
 * for exact 1-tap restoration.
 */
class GpuReliefController(
    context: Context,
    private val shell: PrivilegedShellExecutor,
) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isActive(): Boolean = prefs.getBoolean(KEY_ACTIVE, false)

    suspend fun enableGpuRelief(
        targetGamePackage: String? = null,
        allowFixedPerformanceMode: Boolean = false,
    ): TurboOperationResult {
        if (!shell.isConnected()) {
            return TurboOperationResult(
                success = false,
                summary = shell.state.value.detailMessage,
            )
        }

        // Snapshot originals only if not already active so repeated enables don't overwrite defaults.
        if (!isActive()) {
            val origWin = parseSettingFloat(shell.execute("settings get global window_animation_scale").output)
            val origTrans = parseSettingFloat(shell.execute("settings get global transition_animation_scale").output)
            val origAnim = parseSettingFloat(shell.execute("settings get global animator_duration_scale").output)
            prefs.edit()
                .putString(KEY_ORIG_WINDOW_SCALE, origWin)
                .putString(KEY_ORIG_TRANSITION_SCALE, origTrans)
                .putString(KEY_ORIG_ANIMATOR_SCALE, origAnim)
                .apply()
        }

        val applied = mutableListOf<String>()

        val animCmd = buildString {
            append("settings put global window_animation_scale 0.0 && ")
            append("settings put global transition_animation_scale 0.0 && ")
            append("settings put global animator_duration_scale 0.5")
        }
        val animRes = shell.execute(animCmd)
        if (animRes.success) {
            applied += "Animation scales reduced (0.0 / 0.0 / 0.5)"
        }

        // Fixed performance mode only when thermally safe (< 40.5°C)
        if (allowFixedPerformanceMode && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val perfRes = shell.execute("cmd power set-fixed-performance-mode-enabled true")
            if (perfRes.success) {
                applied += "Fixed performance mode enabled"
            }
        }

        // Best-effort Game Mode performance profile (Android 12+)
        val sanitizedPkg = targetGamePackage?.takeIf { BackgroundLockdownController.isValidPackageName(it) }
        if (sanitizedPkg != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val gameRes = shell.execute("cmd game mode performance $sanitizedPkg")
            if (gameRes.success) {
                applied += "Game Mode -> performance ($sanitizedPkg)"
                prefs.edit().putString(KEY_LAST_GAME_PKG, sanitizedPkg).apply()
            }
        }

        return if (applied.isNotEmpty()) {
            prefs.edit().putBoolean(KEY_ACTIVE, true).apply()
            TurboOperationResult(
                success = true,
                summary = "GPU Relief ON: ${applied.joinToString(" • ")}",
                appliedSteps = applied,
            )
        } else {
            TurboOperationResult(
                success = false,
                summary = "GPU Relief failed: ${animRes.error ?: "No GPU relief commands accepted"}",
            )
        }
    }

    suspend fun restoreGpuRelief(targetGamePackage: String? = null): TurboOperationResult {
        if (!shell.isConnected()) {
            return TurboOperationResult(
                success = false,
                summary = shell.state.value.detailMessage,
            )
        }

        val origWin = prefs.getString(KEY_ORIG_WINDOW_SCALE, "1.0") ?: "1.0"
        val origTrans = prefs.getString(KEY_ORIG_TRANSITION_SCALE, "1.0") ?: "1.0"
        val origAnim = prefs.getString(KEY_ORIG_ANIMATOR_SCALE, "1.0") ?: "1.0"

        val restoreCmd = buildString {
            append("settings put global window_animation_scale $origWin && ")
            append("settings put global transition_animation_scale $origTrans && ")
            append("settings put global animator_duration_scale $origAnim")
        }
        val animRes = shell.execute(restoreCmd)

        val steps = mutableListOf<String>()
        if (animRes.success) {
            steps += "Animation scales restored ($origWin / $origTrans / $origAnim)"
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val perfRes = shell.execute("cmd power set-fixed-performance-mode-enabled false")
            if (perfRes.success) {
                steps += "Fixed performance mode off"
            }
        }

        val gamePkg = (targetGamePackage ?: prefs.getString(KEY_LAST_GAME_PKG, null))
            ?.takeIf { BackgroundLockdownController.isValidPackageName(it) }
        if (gamePkg != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val gameRes = shell.execute("cmd game mode standard $gamePkg")
            if (gameRes.success) {
                steps += "Game Mode -> standard ($gamePkg)"
            }
        }

        prefs.edit()
            .putBoolean(KEY_ACTIVE, false)
            .remove(KEY_LAST_GAME_PKG)
            .apply()

        return TurboOperationResult(
            success = animRes.success || steps.isNotEmpty(),
            summary = if (steps.isNotEmpty()) {
                "GPU Relief OFF: ${steps.joinToString(" • ")}"
            } else {
                "GPU Relief restore failed: ${animRes.error ?: "Unknown error"}"
            },
            appliedSteps = steps,
        )
    }

    suspend fun applyGameDownscale(
        targetGamePackage: String,
        scale: String,
    ): TurboOperationResult {
        if (!BackgroundLockdownController.isValidPackageName(targetGamePackage)) {
            return TurboOperationResult(
                success = false,
                summary = "Invalid target game package: $targetGamePackage",
            )
        }
        if (scale !in VALID_DOWNSCALES) {
            return TurboOperationResult(
                success = false,
                summary = "Unsupported GPU downscale value: $scale",
            )
        }
        if (!shell.isConnected()) {
            return TurboOperationResult(
                success = false,
                summary = shell.state.value.detailMessage,
            )
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return TurboOperationResult(
                success = false,
                summary = "Game GPU downscale requires Android 12+ (API 31+).",
            )
        }
        val cmd = if (scale == "1.0") {
            DeviceTurboController.buildRenderScaleResetCommandForApi(targetGamePackage, Build.VERSION.SDK_INT)
        } else {
            DeviceTurboController.buildRenderScaleCommandForApi(targetGamePackage, scale, null, Build.VERSION.SDK_INT)
        }
        val res = shell.execute(cmd)
        return if (res.success) {
            TurboOperationResult(
                success = true,
                summary = if (scale == "1.0") {
                    "GPU downscale reset to 1.0x (native) for $targetGamePackage"
                } else {
                    "GPU downscale ${scale}x applied to $targetGamePackage"
                },
                appliedSteps = listOf(cmd),
            )
        } else {
            TurboOperationResult(
                success = false,
                summary = "GPU downscale ${scale}x rejected by device: ${res.error ?: "unsupported"}",
            )
        }
    }

    companion object {
        private const val PREFS_NAME = "netforge_turbo_gpu"
        private const val KEY_ACTIVE = "gpu_relief_active"
        private const val KEY_ORIG_WINDOW_SCALE = "orig_window_scale"
        private const val KEY_ORIG_TRANSITION_SCALE = "orig_transition_scale"
        private const val KEY_ORIG_ANIMATOR_SCALE = "orig_animator_scale"
        private const val KEY_LAST_GAME_PKG = "last_game_pkg"
        val VALID_DOWNSCALES = setOf("1.0", "0.85", "0.75", "0.70")

        /**
         * Safely parses output of `settings get global <scale>` into a valid float string.
         * Falls back to "1.0" if the setting was unset ("null"), empty, or out of safe bounds.
         */
        internal fun parseSettingFloat(rawOutput: String?, defaultVal: String = "1.0"): String {
            val trimmed = rawOutput?.trim().orEmpty()
            if (trimmed.isEmpty() || trimmed.equals("null", ignoreCase = true)) {
                return defaultVal
            }
            val parsed = trimmed.toFloatOrNull() ?: return defaultVal
            if (parsed.isNaN() || parsed.isInfinite() || parsed < 0f || parsed > 10f) {
                return defaultVal
            }
            return parsed.toString()
        }
    }
}
