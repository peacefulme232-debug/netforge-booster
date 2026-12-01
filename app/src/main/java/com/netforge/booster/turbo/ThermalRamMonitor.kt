package com.netforge.booster.turbo

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

enum class ThermalSeverity(val label: String) {
    COOL("COOL"),
    WARM("WARM"),
    HOT("HOT"),
    THROTTLING("THROTTLING"),
}

data class DeviceHealthSnapshot(
    val batteryTempC: Float = 0f,
    val cpuTempC: Float? = null,
    val thermalStatusLabel: String = "NONE",
    val thermalSeverity: ThermalSeverity = ThermalSeverity.COOL,
    val thermalHeadroom: Float? = null,
    val totalRamMb: Long = 0L,
    val usedRamMb: Long = 0L,
    val availRamMb: Long = 0L,
    val ramUsedPercent: Int = 0,
    val lowMemory: Boolean = false,
    val shizukuEnhanced: Boolean = false,
)

/**
 * Live Thermal & RAM Monitor.
 * Reads RAM via ActivityManager, battery temp via sticky ACTION_BATTERY_CHANGED,
 * Android thermal status/headroom via PowerManager (API 29+/30+), and optionally
 * enriches with SoC/CPU thermal zone readings via Shizuku when bound.
 */
class ThermalRamMonitor(
    private val context: Context,
    private val shizuku: ShizukuBridge = ShizukuBridge.getInstance(),
) {
    private val appContext = context.applicationContext
    private val exceptionHandler = CoroutineExceptionHandler { _, _ -> }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)

    private val _snapshot = MutableStateFlow(DeviceHealthSnapshot())
    val snapshot: StateFlow<DeviceHealthSnapshot> = _snapshot.asStateFlow()

    @Volatile
    private var monitorJob: Job? = null

    fun startMonitoring(intervalMs: Long = 2_500L) {
        if (monitorJob?.isActive == true) return
        monitorJob = scope.launch {
            while (isActive) {
                _snapshot.value = sampleOnce()
                delay(intervalMs.coerceAtLeast(1_000L))
            }
        }
    }

    fun stopMonitoring() {
        monitorJob?.cancel()
        monitorJob = null
    }

    suspend fun sampleOnce(): DeviceHealthSnapshot {
        val (totalMb, availMb, usedMb, usedPct, lowMem) = readRamStats()
        val batteryTempC = readBatteryTempC()
        val (thermalStatusCode, thermalLabel, headroom) = readPowerManagerThermal()

        var cpuTempC: Float? = null
        var shizukuUsed = false
        if (shizuku.state.value.serviceBound) {
            val res = shizuku.execute(
                "cat /sys/class/thermal/thermal_zone*/temp 2>/dev/null | head -n 12",
                timeoutSec = 3,
            )
            if (res.success && res.output.isNotBlank()) {
                cpuTempC = parseMaxThermalZoneTempC(res.output)
                shizukuUsed = cpuTempC != null
            }
        }

        val severity = classifyThermalSeverity(
            batteryTempC = batteryTempC,
            cpuTempC = cpuTempC,
            androidThermalStatus = thermalStatusCode,
        )

        return DeviceHealthSnapshot(
            batteryTempC = batteryTempC,
            cpuTempC = cpuTempC,
            thermalStatusLabel = thermalLabel,
            thermalSeverity = severity,
            thermalHeadroom = headroom,
            totalRamMb = totalMb,
            usedRamMb = usedMb,
            availRamMb = availMb,
            ramUsedPercent = usedPct,
            lowMemory = lowMem,
            shizukuEnhanced = shizukuUsed,
        )
    }

    private data class RamStats(
        val totalMb: Long,
        val availMb: Long,
        val usedMb: Long,
        val usedPercent: Int,
        val lowMemory: Boolean,
    )

    private fun readRamStats(): RamStats {
        return try {
            val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return RamStats(0, 0, 0, 0, false)
            val memInfo = ActivityManager.MemoryInfo()
            am.getMemoryInfo(memInfo)
            val totalMb = memInfo.totalMem / (1024L * 1024L)
            val availMb = memInfo.availMem / (1024L * 1024L)
            val usedMb = (totalMb - availMb).coerceAtLeast(0L)
            val pct = computeRamUsagePercent(totalMb, availMb)
            RamStats(totalMb, availMb, usedMb, pct, memInfo.lowMemory)
        } catch (_: Throwable) {
            RamStats(0, 0, 0, 0, false)
        }
    }

    private fun readBatteryTempC(): Float {
        return try {
            val intent = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val tenthsC = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
            if (tenthsC > 0) tenthsC / 10f else 0f
        } catch (_: Throwable) {
            0f
        }
    }

    private fun readPowerManagerThermal(): Triple<Int, String, Float?> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return Triple(0, "N/A (API < 29)", null)
        }
        return try {
            val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
                ?: return Triple(0, "NONE", null)
            val status = pm.currentThermalStatus
            val label = when (status) {
                PowerManager.THERMAL_STATUS_NONE -> "NONE"
                PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
                PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
                PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
                PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
                PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
                PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
                else -> "UNKNOWN"
            }
            val headroom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    val raw = pm.getThermalHeadroom(10)
                    if (raw.isNaN() || raw < 0f) null else raw
                } catch (_: Throwable) {
                    null
                }
            } else {
                null
            }
            Triple(status, label, headroom)
        } catch (_: Throwable) {
            Triple(0, "NONE", null)
        }
    }

    companion object {
        fun computeRamUsagePercent(totalMb: Long, availMb: Long): Int {
            if (totalMb <= 0L) return 0
            val used = (totalMb - availMb).coerceIn(0L, totalMb)
            return ((used.toDouble() / totalMb.toDouble()) * 100.0).roundToInt().coerceIn(0, 100)
        }

        /**
         * Parses raw lines from `/sys/class/thermal/thermal_zone[N]/temp`.
         * Handles both millidegrees Celsius (e.g. 42500 -> 42.5°C) and whole degrees (e.g. 43 -> 43.0°C),
         * ignoring invalid/negative or unrealistic sensor readings outside [10°C, 115°C].
         */
        fun parseMaxThermalZoneTempC(rawMultilineOutput: String): Float? {
            var maxTemp: Float? = null
            for (line in rawMultilineOutput.lineSequence()) {
                val value = line.trim().toFloatOrNull() ?: continue
                val tempC = if (value > 1_000f) value / 1_000f else value
                if (tempC in 10f..115f) {
                    if (maxTemp == null || tempC > maxTemp) {
                        maxTemp = tempC
                    }
                }
            }
            return maxTemp
        }

        fun classifyThermalSeverity(
            batteryTempC: Float,
            cpuTempC: Float?,
            androidThermalStatus: Int,
        ): ThermalSeverity {
            if (androidThermalStatus >= 3 || batteryTempC >= 43f || (cpuTempC != null && cpuTempC >= 78f)) {
                return ThermalSeverity.THROTTLING
            }
            if (androidThermalStatus == 2 || batteryTempC >= 39.5f || (cpuTempC != null && cpuTempC >= 65f)) {
                return ThermalSeverity.HOT
            }
            if (androidThermalStatus == 1 || batteryTempC >= 36f || (cpuTempC != null && cpuTempC >= 52f)) {
                return ThermalSeverity.WARM
            }
            return ThermalSeverity.COOL
        }
    }
}
