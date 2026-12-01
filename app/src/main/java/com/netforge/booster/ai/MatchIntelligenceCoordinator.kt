package com.netforge.booster.ai

import android.content.Context
import com.netforge.booster.data.MatchSessionEntity
import com.netforge.booster.data.NetForgeDatabase
import com.netforge.booster.net.BoostOptions
import com.netforge.booster.net.NetForgeTunnelManager
import com.netforge.booster.turbo.TurboEngineManager
import com.wireguard.android.backend.Tunnel
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Coordinates Phase 4: MatchHeartbeatDetector + BlackBoxRecorder + GroqCoachClient
 * alongside Phase 2 (NetForgeTunnelManager) and Phase 3 (TurboEngineManager).
 */
class MatchIntelligenceCoordinator private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val database = NetForgeDatabase.getInstance(appContext)
    private val tunnelManager = NetForgeTunnelManager.getInstance(appContext)
    private val turboManager = TurboEngineManager.getInstance(appContext)

    val groqCoachClient = GroqCoachClient(appContext)
    val blackBoxRecorder = BlackBoxRecorder(
        context = appContext,
        matchSessionDao = database.matchSessionDao(),
        routeScoreDao = database.routeScoreDao(),
        groqCoachClient = groqCoachClient,
    )

    private val exceptionHandler = CoroutineExceptionHandler { _, _ -> }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)

    @Volatile
    var activePowerModeLabel: String = "SMART_COMBAT"

    val detector = MatchHeartbeatDetector(
        tunnelManager = tunnelManager,
        onMatchStarted = {
            val t = tunnelManager.telemetry.value
            val opts = tunnelManager.currentActiveOptions()
            val targetPkg = opts.targetPackages.firstOrNull() ?: BoostOptions.DEFAULT_GAME_PACKAGE
            val powerMode = activePowerModeLabel.ifBlank {
                if (opts.unchainedMode) "UNCHAINED" else "SMART_COMBAT"
            }
            blackBoxRecorder.startRecording(
                initialEndpoint = t.activeEndpoint,
                initialFailoverCount = t.failoverCount,
                targetPackage = targetPkg,
                powerMode = powerMode,
            )
            _statusMessage.value = "Live match detected — recording Black-Box telemetry..."
        },
        onMatchTick = { liveSec ->
            val t = tunnelManager.telemetry.value
            val h = turboManager.healthSnapshot.value
            blackBoxRecorder.recordSecond(
                sec = liveSec,
                pingMs = t.pingMs,
                jitterMs = t.jitterMs,
                tempC = h.batteryTempC,
                endpoint = t.activeEndpoint,
                currentFailoverCount = t.failoverCount,
            )
        },
        onMatchFinished = { _, isManual ->
            val t = tunnelManager.telemetry.value
            val h = turboManager.healthSnapshot.value
            val opts = tunnelManager.currentActiveOptions()
            val targetPkg = opts.targetPackages.firstOrNull() ?: BoostOptions.DEFAULT_GAME_PACKAGE
            val powerMode = activePowerModeLabel.ifBlank {
                if (opts.unchainedMode) "UNCHAINED" else "SMART_COMBAT"
            }

            // If triggered manually while idle (no live match recorded), seed a realistic
            // snapshot from current live telemetry/thermal readings so the user can test immediately.
            if (isManual && t.state != Tunnel.State.UP) {
                val now = System.currentTimeMillis()
                blackBoxRecorder.startRecording(
                    initialEndpoint = t.activeEndpoint.ifBlank { "162.159.192.1:2408" },
                    initialFailoverCount = 0,
                    nowMs = now - 180_000L,
                )
                val baseTemp = if (h.batteryTempC > 15f) h.batteryTempC else 36.5f
                blackBoxRecorder.recordSecond(
                    sec = 0,
                    pingMs = if (t.pingMs > 0.0) t.pingMs else 26.0,
                    jitterMs = if (t.jitterMs > 0.0) t.jitterMs else 3.2,
                    tempC = baseTemp,
                    endpoint = t.activeEndpoint.ifBlank { "162.159.192.1:2408" },
                    currentFailoverCount = 0,
                )
                blackBoxRecorder.recordSecond(
                    sec = 180,
                    pingMs = if (t.pingMs > 0.0) t.pingMs + 4.0 else 31.0,
                    jitterMs = if (t.jitterMs > 0.0) t.jitterMs + 1.0 else 4.5,
                    tempC = baseTemp + 1.2f,
                    endpoint = t.activeEndpoint.ifBlank { "162.159.192.1:2408" },
                    currentFailoverCount = 0,
                )
            }

            val saved = blackBoxRecorder.finalizeMatch(
                targetPackage = targetPkg,
                powerMode = powerMode,
                fallbackEndpoint = t.activeEndpoint.ifBlank { "162.159.192.1:2408" },
                fallbackPingMs = if (t.pingMs > 0.0) t.pingMs else 28.0,
                fallbackJitterMs = if (t.jitterMs > 0.0) t.jitterMs else 4.0,
                fallbackTempC = if (h.batteryTempC > 15f) h.batteryTempC else 36.5f,
                fallbackFailovers = t.failoverCount,
            )
            _latestSession.value = saved
            _statusMessage.value = "Match Report Ready (#${saved.id}) • ${saved.durationSec}s"
        },
    )

    val phase: StateFlow<MatchPhase> = detector.phase
    val liveMatchSeconds: StateFlow<Int> = detector.liveMatchSeconds

    private val _latestSession = MutableStateFlow<MatchSessionEntity?>(null)
    val latestSession: StateFlow<MatchSessionEntity?> = _latestSession.asStateFlow()

    private val _statusMessage = MutableStateFlow("Phase 4 AI Coach ready — auto-detects matches when tunnel is UP.")
    val statusMessage: StateFlow<String> = _statusMessage.asStateFlow()

    @Volatile
    private var started = false

    fun start() {
        if (started) return
        started = true
        scope.launch {
            runCatching {
                val boostActive = tunnelManager.telemetry.value.state == Tunnel.State.UP
                val recovered = blackBoxRecorder.recoverOrphanedMatchIfAny(isBoostActive = boostActive)
                if (recovered != null) {
                    _latestSession.value = recovered
                    _statusMessage.value = "Recovered interrupted match (#${recovered.id}) • ${recovered.durationSec}s"
                } else {
                    _latestSession.value = database.matchSessionDao().getLatestSession()
                }
            }
        }
        scope.launch {
            tunnelManager.telemetry.collect { telemetry ->
                if (telemetry.state == Tunnel.State.UP) {
                    detector.startMonitoring()
                } else {
                    detector.stopMonitoring()
                }
            }
        }
    }

    suspend fun finalizeIfRecording(): MatchSessionEntity? {
        if (!blackBoxRecorder.isRecording()) return null
        return runCatching {
            val t = tunnelManager.telemetry.value
            val h = turboManager.healthSnapshot.value
            val opts = tunnelManager.currentActiveOptions()
            val targetPkg = opts.targetPackages.firstOrNull() ?: BoostOptions.DEFAULT_GAME_PACKAGE
            val powerMode = activePowerModeLabel.ifBlank {
                if (opts.unchainedMode) "UNCHAINED" else "SMART_COMBAT"
            }
            val saved = blackBoxRecorder.finalizeMatch(
                targetPackage = targetPkg,
                powerMode = powerMode,
                fallbackEndpoint = t.activeEndpoint.ifBlank { "162.159.192.1:2408" },
                fallbackPingMs = if (t.pingMs > 0.0) t.pingMs else 28.0,
                fallbackJitterMs = if (t.jitterMs > 0.0) t.jitterMs else 4.0,
                fallbackTempC = if (h.batteryTempC > 15f) h.batteryTempC else 36.5f,
                fallbackFailovers = t.failoverCount,
            )
            _latestSession.value = saved
            saved
        }.getOrNull()
    }

    suspend fun simulateMatchSummary(): MatchSessionEntity? {
        _statusMessage.value = "Running Black-Box + AI Coach analysis..."
        detector.triggerManualAnalysis()
        return _latestSession.value
    }

    companion object {
        @Volatile
        private var instance: MatchIntelligenceCoordinator? = null

        fun getInstance(context: Context): MatchIntelligenceCoordinator {
            return instance ?: synchronized(this) {
                instance ?: MatchIntelligenceCoordinator(context).also { instance = it }
            }
        }
    }
}
