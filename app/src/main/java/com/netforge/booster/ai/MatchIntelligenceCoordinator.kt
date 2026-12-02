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
        appContext = appContext,
        tunnelManager = tunnelManager,
        targetPackageProvider = {
            tunnelManager.currentActiveOptions().targetPackages.firstOrNull()
                ?: BoostOptions.DEFAULT_GAME_PACKAGE
        },
        onMatchStarted = {
            if (!blackBoxRecorder.isRecording()) {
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
            }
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
        onMatchFinished = { durationSec, isManual ->
            val t = tunnelManager.telemetry.value
            val h = turboManager.healthSnapshot.value
            val opts = tunnelManager.currentActiveOptions()
            val targetPkg = opts.targetPackages.firstOrNull() ?: BoostOptions.DEFAULT_GAME_PACKAGE
            val powerMode = activePowerModeLabel.ifBlank {
                if (opts.unchainedMode) "UNCHAINED" else "SMART_COMBAT"
            }

            // For auto-detected sessions, discard brief lobby/menu blips under 90s.
            if (!isManual && durationSec < HeartbeatStateMachine.MIN_PERSIST_DURATION_SEC) {
                blackBoxRecorder.discardRecording()
                _statusMessage.value = "Discarded brief lobby/menu activity (${durationSec}s < 90s)."
                return@MatchHeartbeatDetector
            }

            // On manual analysis when no live match is currently being recorded,
            // capture a single live telemetry/thermal snapshot (zero fabricated numbers).
            if (isManual && !blackBoxRecorder.isRecording()) {
                val now = System.currentTimeMillis()
                blackBoxRecorder.startRecording(
                    initialEndpoint = t.activeEndpoint.ifBlank { "direct/standby" },
                    initialFailoverCount = t.failoverCount,
                    nowMs = now,
                    targetPackage = targetPkg,
                    powerMode = powerMode,
                )
                blackBoxRecorder.recordSecond(
                    sec = 1,
                    pingMs = t.pingMs,
                    jitterMs = t.jitterMs,
                    tempC = h.batteryTempC,
                    endpoint = t.activeEndpoint.ifBlank { "direct/standby" },
                    currentFailoverCount = t.failoverCount,
                )
            }

            val saved = blackBoxRecorder.finalizeMatch(
                targetPackage = targetPkg,
                powerMode = powerMode,
                fallbackEndpoint = t.activeEndpoint.ifBlank { "direct/standby" },
                fallbackPingMs = t.pingMs,
                fallbackJitterMs = t.jitterMs,
                fallbackTempC = h.batteryTempC,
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

    private val _statusMessage = MutableStateFlow("AI Coach ready — auto-detects matches when boost is UP.")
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
        val elapsedSec = blackBoxRecorder.currentRecordedDurationSec()
        if (elapsedSec < HeartbeatStateMachine.MIN_PERSIST_DURATION_SEC) {
            blackBoxRecorder.discardRecording()
            return null
        }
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
                fallbackEndpoint = t.activeEndpoint.ifBlank { "direct/standby" },
                fallbackPingMs = t.pingMs,
                fallbackJitterMs = t.jitterMs,
                fallbackTempC = h.batteryTempC,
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
