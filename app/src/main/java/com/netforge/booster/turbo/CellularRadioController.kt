package com.netforge.booster.turbo

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings

enum class CellularRadioMode(
    val label: String,
    val preferredNetworkModeCode: Int?,
    val safetyNote: String,
) {
    AUTO_DEFAULT(
        label = "Auto (Carrier Default)",
        preferredNetworkModeCode = null,
        safetyNote = "Restores original carrier preferred_network_mode and scanning defaults.",
    ),
    LTE_ONLY_SAFE(
        label = "LTE Lock (Anti-5G Ping-Pong)",
        preferredNetworkModeCode = 11,
        safetyNote = "Locks LTE (mode 11) to stop 5G/4G handoff spikes. Requires VoLTE for voice calls; tap Auto to revert anytime.",
    ),
    NR_LTE_STABLE(
        label = "5G + LTE Only (No 3G Drop)",
        preferredNetworkModeCode = 26,
        safetyNote = "Allows 5G NR + LTE (mode 26) and prevents fallback to congested 3G/2G towers.",
    ),
}

/**
 * Safe Cellular Radio Lock & RF Jitter Stabilizer.
 * Never writes raw modem AT/NVRAM commands; uses reversible Android global settings
 * with original-value backup, plus a safe deep-link fallback to Android's hidden RadioInfo menu.
 */
class CellularRadioController(
    context: Context,
    private val shell: PrivilegedShellExecutor,
) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun currentMode(): CellularRadioMode {
        val saved = prefs.getString(KEY_ACTIVE_MODE, CellularRadioMode.AUTO_DEFAULT.name)
        return CellularRadioMode.entries.firstOrNull { it.name == saved } ?: CellularRadioMode.AUTO_DEFAULT
    }

    suspend fun applyRadioMode(mode: CellularRadioMode): TurboOperationResult {
        if (mode == CellularRadioMode.AUTO_DEFAULT) {
            return restoreDefaults()
        }

        if (!shell.isConnected()) {
            return TurboOperationResult(
                success = false,
                summary = shell.state.value.detailMessage,
            )
        }

        // Backup originals once before changing radio settings.
        if (!prefs.getBoolean(KEY_HAS_BACKUP, false)) {
            val origMode = parseNetworkModeSetting(
                shell.execute("settings get global preferred_network_mode").output,
            )
            val origMode1 = parseNetworkModeSetting(
                shell.execute("settings get global preferred_network_mode1").output,
            )
            val origBleScan = parseBinarySetting(
                shell.execute("settings get global ble_scan_always_enabled").output,
                defaultVal = "1",
            )
            val origWifiScan = parseBinarySetting(
                shell.execute("settings get global wifi_scan_always_enabled").output,
                defaultVal = "1",
            )
            prefs.edit()
                .putString(KEY_ORIG_PREF_MODE, origMode)
                .putString(KEY_ORIG_PREF_MODE1, origMode1)
                .putString(KEY_ORIG_BLE_SCAN, origBleScan)
                .putString(KEY_ORIG_WIFI_SCAN, origWifiScan)
                .putBoolean(KEY_HAS_BACKUP, true)
                .apply()
        }

        val modeCode = mode.preferredNetworkModeCode ?: return restoreDefaults()
        val applied = mutableListOf<String>()

        val radioCmd = buildRadioLockCommand(modeCode)
        val radioRes = shell.execute(radioCmd)
        if (radioRes.success) {
            applied += "preferred_network_mode=$modeCode"
        }

        // Disable background BLE/Wi-Fi scan bursts that cause shared-antenna RF jitter.
        val scanRes = shell.execute(
            "settings put global ble_scan_always_enabled 0 && settings put global wifi_scan_always_enabled 0",
        )
        if (scanRes.success) {
            applied += "BLE/Wi-Fi background scan paused"
        }

        return if (applied.isNotEmpty()) {
            prefs.edit().putString(KEY_ACTIVE_MODE, mode.name).apply()
            TurboOperationResult(
                success = true,
                summary = "${mode.label} active (${applied.joinToString(" • ")}). ${mode.safetyNote}",
                appliedSteps = applied,
            )
        } else {
            TurboOperationResult(
                success = false,
                summary = "Radio settings blocked by OEM/carrier (${radioRes.error ?: "denied"}). Use 'Open RadioInfo' fallback.",
            )
        }
    }

    suspend fun restoreDefaults(): TurboOperationResult {
        if (!shell.isConnected()) {
            return TurboOperationResult(
                success = false,
                summary = shell.state.value.detailMessage,
            )
        }

        val steps = mutableListOf<String>()
        val origMode = prefs.getString(KEY_ORIG_PREF_MODE, null)
        val origMode1 = prefs.getString(KEY_ORIG_PREF_MODE1, null)
        val origBle = prefs.getString(KEY_ORIG_BLE_SCAN, "1") ?: "1"
        val origWifi = prefs.getString(KEY_ORIG_WIFI_SCAN, "1") ?: "1"

        val cmd = buildString {
            if (origMode != null) {
                append("settings put global preferred_network_mode ").append(origMode).append("; ")
            } else {
                append("settings delete global preferred_network_mode; ")
            }
            if (origMode1 != null) {
                append("settings put global preferred_network_mode1 ").append(origMode1).append("; ")
            } else {
                append("settings delete global preferred_network_mode1; ")
            }
            append("settings put global ble_scan_always_enabled ").append(origBle).append("; ")
            append("settings put global wifi_scan_always_enabled ").append(origWifi).append("; ")
            append("echo RESTORED")
        }

        val res = shell.execute(cmd)
        val restored = res.success || res.output.contains("RESTORED")
        if (restored) {
            steps += "Restored preferred_network_mode & RF scan defaults"
            prefs.edit()
                .putString(KEY_ACTIVE_MODE, CellularRadioMode.AUTO_DEFAULT.name)
                .putBoolean(KEY_HAS_BACKUP, false)
                .apply()
        }

        return TurboOperationResult(
            success = restored,
            summary = if (restored) {
                "Cellular Radio restored to Auto (Carrier Default)."
            } else {
                "Radio restore failed: ${res.error ?: "Unknown error"}"
            },
            appliedSteps = steps,
        )
    }

    /**
     * Safe fallback launcher for Android's built-in RadioInfo testing screen (equivalent to *#*#4636#*#*),
     * falling back to Network Operator / Wireless Settings if OEM restricts RadioInfo.
     */
    fun openRadioInfoActivity(context: Context): String {
        val candidates = listOf(
            Intent().setComponent(
                ComponentName("com.android.phone", "com.android.phone.settings.RadioInfo"),
            ),
            Intent().setComponent(
                ComponentName("com.android.settings", "com.android.settings.RadioInfo"),
            ),
            Intent(Settings.ACTION_NETWORK_OPERATOR_SETTINGS),
            Intent(Settings.ACTION_WIRELESS_SETTINGS),
        )

        for (intent in candidates) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                return "Opened cellular network configuration (${intent.component?.shortClassName ?: intent.action})."
            } catch (_: Throwable) {
                // Try next fallback cleanly.
            }
        }
        return "Could not open RadioInfo on this device. Open Settings -> SIM / Mobile Network manually."
    }

    companion object {
        private const val PREFS_NAME = "netforge_turbo_radio"
        private const val KEY_ACTIVE_MODE = "active_radio_mode"
        private const val KEY_HAS_BACKUP = "has_radio_backup"
        private const val KEY_ORIG_PREF_MODE = "orig_pref_mode"
        private const val KEY_ORIG_PREF_MODE1 = "orig_pref_mode1"
        private const val KEY_ORIG_BLE_SCAN = "orig_ble_scan"
        private const val KEY_ORIG_WIFI_SCAN = "orig_wifi_scan"

        private val SAFE_MODE_CODES = setOf(9, 10, 11, 20, 22, 26, 27, 33)

        internal fun isSafeNetworkModeCode(code: Int): Boolean = code in SAFE_MODE_CODES

        internal fun buildRadioLockCommand(modeCode: Int): String {
            require(isSafeNetworkModeCode(modeCode)) { "Unsupported network mode code: $modeCode" }
            return "settings put global preferred_network_mode $modeCode && " +
                "settings put global preferred_network_mode1 $modeCode"
        }

        internal fun parseNetworkModeSetting(rawOutput: String?): String? {
            val trimmed = rawOutput?.trim().orEmpty()
            if (trimmed.isEmpty() || trimmed.equals("null", ignoreCase = true)) return null
            // Some dual-SIM devices store comma-separated integers like "26,26"
            return if (trimmed.matches(Regex("^\\d+(,\\d+)*$"))) trimmed else null
        }

        internal fun parseBinarySetting(rawOutput: String?, defaultVal: String = "1"): String {
            val trimmed = rawOutput?.trim().orEmpty()
            return if (trimmed == "0" || trimmed == "1") trimmed else defaultVal
        }
    }
}
