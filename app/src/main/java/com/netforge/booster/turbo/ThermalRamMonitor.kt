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
    val liveFps: Int? = null,
    val totalRamMb: Long = 0L,
    val usedRamMb: Long = 0L,
    val availRamMb: Long = 0L,
    val ramUsedPercent: Int = 0,
    val lowMemory: Boolean = false,
    val shizukuEnhanced: Boolean = false,
)

/**
 * Live Thermal, RAM & Real FPS Monitor.
 * Reads RAM via ActivityManager, battery temp via sticky ACTION_BATTERY_CHANGED,
 * Android thermal status/headroom via PowerManager / `cmd thermalservice headroom 10` (API 35+),
 * and polls real game FPS every 2s via `dumpsys SurfaceFlinger --timestats -dump`
 * (falling back to `dumpsys gfxinfo <pkg> framestats`) when PrivilegedShellExecutor is connected.
 * Never fabricates FPS values when shell is disconnected.
 */
class ThermalRamMonitor(
    private val context: Context,
    private val shell: PrivilegedShellExecutor,
) {
    private val appContext = context.applicationContext
    private val exceptionHandler = CoroutineExceptionHandler { _, _ -> }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)

    private val _snapshot = MutableStateFlow(DeviceHealthSnapshot())
    val snapshot: StateFlow<DeviceHealthSnapshot> = _snapshot.asStateFlow()

    @Volatile
    private var monitorJob: Job? = null

    @Volatile
    private var sfTimestatsEnabled: Boolean = false

    @Volatile
    private var lastPmHeadroomPollMs: Long = 0L

    @Volatile
    private var cachedPmHeadroom: Float? = null

    @Volatile
    private var lastShellHeadroomPollMs: Long = 0L

    @Volatile
    private var cachedShellHeadroom: Float? = null

    @Volatile
    var targetGamePackage: String = "com.activision.callofduty.shooter"

    fun startMonitoring(intervalMs: Long = 2_000L) {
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
        val (thermalStatusCode, thermalLabel, pmHeadroom) = readPowerManagerThermal()

        var cpuTempC: Float? = null
        var liveFps: Int? = null
        var resolvedHeadroom: Float? = pmHeadroom
        var shellEnhanced = false

        if (shell.isConnected()) {
            // 1. CPU / SoC thermal zones
            val tempRes = shell.execute(
                "cat /sys/class/thermal/thermal_zone*/temp 2>/dev/null | head -n 12",
                timeoutSec = 3,
            )
            if (tempRes.success && tempRes.output.isNotBlank()) {
                cpuTempC = parseMaxThermalZoneTempC(tempRes.output)
                if (cpuTempC != null) shellEnhanced = true
            }

            // 2. Real Live FPS via SurfaceFlinger timestats, fallback to gfxinfo framestats
            liveFps = pollRealLiveFps()
            if (liveFps != null) shellEnhanced = true

            // 3. Android 15 (API 35+) thermal headroom via cmd thermalservice headroom 10 (rate-limited 12s)
            if (Build.VERSION.SDK_INT >= 35) {
                val nowMs = System.currentTimeMillis()
                if (nowMs - lastShellHeadroomPollMs >= HEADROOM_POLL_INTERVAL_MS) {
                    lastShellHeadroomPollMs = nowMs
                    val hrRes = shell.execute("cmd thermalservice headroom 10", timeoutSec = 3)
                    if (hrRes.success && hrRes.output.isNotBlank()) {
                        parseThermalHeadroomOutput(hrRes.output)?.let {
                            cachedShellHeadroom = it
                        }
                    }
                }
                cachedShellHeadroom?.let { resolvedHeadroom = it }
            }
        } else {
            sfTimestatsEnabled = false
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
            thermalHeadroom = resolvedHeadroom,
            liveFps = liveFps,
            totalRamMb = totalMb,
            usedRamMb = usedMb,
            availRamMb = availMb,
            ramUsedPercent = usedPct,
            lowMemory = lowMem,
            shizukuEnhanced = shellEnhanced,
        )
    }

    private suspend fun pollRealLiveFps(): Int? {
        // Primary: SurfaceFlinger --timestats (enable+clear on first poll, dump+clear every 2s after)
        if (!sfTimestatsEnabled) {
            val enableRes = shell.execute("dumpsys SurfaceFlinger --timestats -enable -clear", timeoutSec = 3)
            if (enableRes.success || shell.isConnected()) {
                sfTimestatsEnabled = true
            }
        } else {
            val sfRes = shell.execute("dumpsys SurfaceFlinger --timestats -dump -clear", timeoutSec = 3)
            if (sfRes.success && sfRes.output.isNotBlank()) {
                val sfFps = parseSurfaceFlingerFps(sfRes.output)
                if (sfFps != null) return sfFps
            }
        }

        // Fallback: dumpsys gfxinfo <pkg> framestats reset (clears stale frames after read)
        val pkg = targetGamePackage.takeIf { DeviceTurboController.isValidPackage(it) } ?: return null
        val gfxRes = shell.execute("dumpsys gfxinfo $pkg framestats reset", timeoutSec = 3)
        if (gfxRes.success && gfxRes.output.isNotBlank()) {
            return parseGfxInfoFramestatsFps(gfxRes.output)
        }
        return null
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
                val nowMs = System.currentTimeMillis()
                if (nowMs - lastPmHeadroomPollMs >= HEADROOM_POLL_INTERVAL_MS) {
                    lastPmHeadroomPollMs = nowMs
                    cachedPmHeadroom = try {
                        val raw = pm.getThermalHeadroom(10)
                        if (raw.isNaN() || raw < 0f) null else raw
                    } catch (_: Throwable) {
                        null
                    }
                }
                cachedPmHeadroom
            } else {
                null
            }
            Triple(status, label, headroom)
        } catch (_: Throwable) {
            Triple(0, "NONE", null)
        }
    }

    companion object {
        private const val HEADROOM_POLL_INTERVAL_MS = 12_000L
        private val SF_AVG_FPS_REGEX = Regex("""averageFPS\s*=\s*([0-9]+(?:\.[0-9]+)?)""", RegexOption.IGNORE_CASE)
        private val THERMAL_FLOAT_REGEX = Regex("""([0-9]+(?:\.[0-9]+)?)""")

        fun computeRamUsagePercent(totalMb: Long, availMb: Long): Int {
            if (totalMb <= 0L) return 0
            val used = (totalMb - availMb).coerceIn(0L, totalMb)
            return ((used.toDouble() / totalMb.toDouble()) * 100.0).roundToInt().coerceIn(0, 100)
        }

        /**
         * Parses `averageFPS = 59.84` from `dumpsys SurfaceFlinger --timestats -dump`.
         */
        fun parseSurfaceFlingerFps(rawOutput: String): Int? {
            val match = SF_AVG_FPS_REGEX.find(rawOutput) ?: return null
            val fps = match.groupValues[1].toFloatOrNull() ?: return null
            if (fps.isNaN() || fps <= 0f || fps > 240f) return null
            return fps.roundToInt()
        }

        /**
         * Parses `PROFILEDATA` rows from `dumpsys gfxinfo <pkg> framestats`
         * and computes actual FPS from frame IntendedVsync timestamps (column 1, nanoseconds).
         */
        fun parseGfxInfoFramestatsFps(rawOutput: String): Int? {
            val timestampsNs = mutableListOf<Long>()
            var inProfileData = false
            for (line in rawOutput.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.startsWith("---PROFILEDATA---")) {
                    inProfileData = !inProfileData
                    continue
                }
                if (!inProfileData) continue
                if (trimmed.isEmpty() || trimmed.startsWith("Flags,")) continue
                val parts = trimmed.split(',')
                if (parts.size < 3) continue
                val flags = parts[0].trim().toLongOrNull() ?: continue
                if (flags != 0L) continue
                val intendedVsync = parts[1].trim().toLongOrNull() ?: continue
                if (intendedVsync > 0L) {
                    timestampsNs += intendedVsync
                }
            }
            if (timestampsNs.size < 2) return null
            val spanNs = timestampsNs.last() - timestampsNs.first()
            if (spanNs <= 0L) return null
            val fps = ((timestampsNs.size - 1) * 1_000_000_000.0) / spanNs.toDouble()
            if (fps.isNaN() || fps <= 0.0 || fps > 240.0) return null
            return fps.roundToInt()
        }

        /**
         * Parses output from `cmd thermalservice headroom 10`
         * (e.g. "0.42", "Thermal headroom: 0.42", or "Headroom (10s): 0.42").
         */
        fun parseThermalHeadroomOutput(rawOutput: String): Float? {
            for (line in rawOutput.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                val lower = trimmed.lowercase()
                if ("error" in lower || "exception" in lower) continue
                val candidate = if (':' in trimmed) trimmed.substringAfterLast(':') else trimmed
                val value = THERMAL_FLOAT_REGEX.findAll(candidate)
                    .mapNotNull { it.groupValues[1].toFloatOrNull() }
                    .lastOrNull { !it.isNaN() && it in 0f..5f }
                if (value != null) return value
            }
            return null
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
