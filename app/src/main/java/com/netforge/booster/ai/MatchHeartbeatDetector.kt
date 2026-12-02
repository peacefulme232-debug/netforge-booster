package com.netforge.booster.ai

import android.content.Context
import android.content.pm.PackageManager
import android.net.TrafficStats
import android.os.Build
import com.netforge.booster.net.NetForgeTunnelManager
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

enum class MatchPhase {
    IDLE,
    LOBBY,
    IN_MATCH,
    ANALYZING,
}

enum class HeartbeatTransition {
    NONE,
    MATCH_STARTED,
    MATCH_ENDED,
}

/**
 * Pure, JVM-testable state machine for anti-cheat-safe traffic-cadence match detection.
 *
 * Rules:
 * - LOBBY -> IN_MATCH: >= 3,500 bytes/sec sustained for 20 consecutive seconds.
 * - IN_MATCH -> ANALYZING: < 1,500 bytes/sec sustained for 45 consecutive seconds
 *   (so loading screens, killcams, respawn timers, and round transitions never split one match).
 * - ANALYZING -> LOBBY (or IDLE if boost stopped) via [onAnalysisFinished].
 */
class HeartbeatStateMachine {
    var phase: MatchPhase = MatchPhase.IDLE
        private set
    var liveMatchSeconds: Int = 0
        private set

    private var consecutiveHighSec: Int = 0
    private var consecutiveLowSec: Int = 0

    fun onBoostStarted() {
        if (phase == MatchPhase.IDLE) {
            phase = MatchPhase.LOBBY
            liveMatchSeconds = 0
            consecutiveHighSec = 0
            consecutiveLowSec = 0
        }
    }

    fun onBoostStopped() {
        phase = MatchPhase.IDLE
        liveMatchSeconds = 0
        consecutiveHighSec = 0
        consecutiveLowSec = 0
    }

    fun onTick(bytesPerSec: Long): HeartbeatTransition {
        val safeDelta = bytesPerSec.coerceAtLeast(0L)
        return when (phase) {
            MatchPhase.IDLE, MatchPhase.ANALYZING -> HeartbeatTransition.NONE

            MatchPhase.LOBBY -> {
                if (safeDelta >= IN_MATCH_ENTER_THRESHOLD_BPS) {
                    consecutiveHighSec++
                    if (consecutiveHighSec >= IN_MATCH_CONSECUTIVE_SECONDS) {
                        phase = MatchPhase.IN_MATCH
                        liveMatchSeconds = IN_MATCH_CONSECUTIVE_SECONDS
                        consecutiveHighSec = 0
                        consecutiveLowSec = 0
                        HeartbeatTransition.MATCH_STARTED
                    } else {
                        HeartbeatTransition.NONE
                    }
                } else {
                    consecutiveHighSec = 0
                    HeartbeatTransition.NONE
                }
            }

            MatchPhase.IN_MATCH -> {
                liveMatchSeconds++
                if (safeDelta < MATCH_END_THRESHOLD_BPS) {
                    consecutiveLowSec++
                    if (consecutiveLowSec >= MATCH_END_CONSECUTIVE_SECONDS) {
                        phase = MatchPhase.ANALYZING
                        consecutiveLowSec = 0
                        HeartbeatTransition.MATCH_ENDED
                    } else {
                        HeartbeatTransition.NONE
                    }
                } else {
                    consecutiveLowSec = 0
                    HeartbeatTransition.NONE
                }
            }
        }
    }

    fun onAnalysisFinished(boostActive: Boolean) {
        phase = if (boostActive) MatchPhase.LOBBY else MatchPhase.IDLE
        liveMatchSeconds = 0
        consecutiveHighSec = 0
        consecutiveLowSec = 0
    }

    companion object {
        const val IN_MATCH_ENTER_THRESHOLD_BPS = 3_500L
        const val IN_MATCH_CONSECUTIVE_SECONDS = 20
        const val MATCH_END_THRESHOLD_BPS = 1_500L
        const val MATCH_END_CONSECUTIVE_SECONDS = 45
        const val MIN_PERSIST_DURATION_SEC = 90
    }
}

/**
 * Automatic match-end traffic heartbeat detector.
 * Polls GoBackend.getStatistics(tunnel) (with TrafficStats fallback) once every 1,000ms
 * without touching game memory or processes (100% anti-cheat safe).
 */
class MatchHeartbeatDetector(
    private val appContext: Context,
    private val tunnelManager: NetForgeTunnelManager,
    private val targetPackageProvider: () -> String,
    private val onMatchStarted: () -> Unit,
    private val onMatchTick: (liveSec: Int) -> Unit,
    private val onMatchFinished: suspend (durationSec: Int, isManual: Boolean) -> Unit,
) {
    private val exceptionHandler = CoroutineExceptionHandler { _, _ ->
        // Swallow unexpected async exceptions so background detection never crashes the app.
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)

    private val stateMachine = HeartbeatStateMachine()

    private val _phase = MutableStateFlow(MatchPhase.IDLE)
    val phase: StateFlow<MatchPhase> = _phase.asStateFlow()

    private val _liveMatchSeconds = MutableStateFlow(0)
    val liveMatchSeconds: StateFlow<Int> = _liveMatchSeconds.asStateFlow()

    @Volatile
    private var pollingJob: Job? = null

    @Volatile
    private var boostActive: Boolean = false

    @Volatile
    private var manualAnalysisActive: Boolean = false

    fun startMonitoring() {
        boostActive = true
        if (pollingJob?.isActive == true) return
        stateMachine.onBoostStarted()
        syncFlows()

        pollingJob = scope.launch {
            var lastSampleBytes: Long? = null
            var lastSampleSourceKey = SOURCE_NONE

            while (isActive && boostActive) {
                try {
                    val tunnelBytes = tunnelManager.readTunnelTotalBytes()
                    val currentBytes: Long?
                    val sourceKey: Int

                    if (tunnelBytes != null) {
                        currentBytes = tunnelBytes
                        sourceKey = SOURCE_TUNNEL
                    } else {
                        val uidSample = readTargetUidTrafficStatsBytes()
                        if (uidSample != null) {
                            currentBytes = uidSample.first
                            sourceKey = uidSample.second
                        } else {
                            currentBytes = readFallbackTrafficStatsBytes()
                            sourceKey = SOURCE_TOTAL
                        }
                    }

                    val deltaBytes = if (currentBytes != null && lastSampleBytes != null && sourceKey == lastSampleSourceKey) {
                        (currentBytes - lastSampleBytes).coerceAtLeast(0L)
                    } else {
                        0L
                    }

                    lastSampleBytes = currentBytes
                    lastSampleSourceKey = sourceKey

                    val transition = stateMachine.onTick(deltaBytes)
                    syncFlows()

                    when (transition) {
                        HeartbeatTransition.MATCH_STARTED -> {
                            runCatching { onMatchStarted() }
                            runCatching { onMatchTick(stateMachine.liveMatchSeconds) }
                        }

                        HeartbeatTransition.MATCH_ENDED -> {
                            val finishedDuration = stateMachine.liveMatchSeconds
                            runCatching { onMatchFinished(finishedDuration, false) }
                            stateMachine.onAnalysisFinished(boostActive)
                            syncFlows()
                        }

                        HeartbeatTransition.NONE -> {
                            if (stateMachine.phase == MatchPhase.IN_MATCH) {
                                runCatching { onMatchTick(stateMachine.liveMatchSeconds) }
                            }
                        }
                    }
                } catch (_: Throwable) {
                    // Never crash loop on transient binder/network/stats exceptions.
                }
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    fun stopMonitoring() {
        boostActive = false
        pollingJob?.cancel()
        pollingJob = null
        stateMachine.onBoostStopped()
        syncFlows()
    }

    /**
     * Triggers an immediate Black-Box + AI Coach analysis so the user can test
     * the full pipeline anytime with one tap without waiting for a match.
     */
    suspend fun triggerManualAnalysis() {
        val prevPhase = _phase.value
        val recordedSeconds = _liveMatchSeconds.value
        manualAnalysisActive = true
        _phase.value = MatchPhase.ANALYZING
        try {
            onMatchFinished(recordedSeconds, true)
        } finally {
            manualAnalysisActive = false
            if (prevPhase == MatchPhase.IN_MATCH) {
                stateMachine.onAnalysisFinished(boostActive)
            }
            syncFlows()
        }
    }

    private fun syncFlows() {
        if (!manualAnalysisActive) {
            _phase.value = stateMachine.phase
        }
        _liveMatchSeconds.value = stateMachine.liveMatchSeconds
    }

    private fun readTargetUidTrafficStatsBytes(): Pair<Long, Int>? = runCatching {
        val targetPkg = targetPackageProvider().trim()
        if (targetPkg.isEmpty()) return null
        val pm = appContext.packageManager
        val appInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getApplicationInfo(targetPkg, PackageManager.ApplicationInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.getApplicationInfo(targetPkg, 0)
        }
        val uid = appInfo.uid
        if (uid < 0) return null
        val rx = TrafficStats.getUidRxBytes(uid)
        val tx = TrafficStats.getUidTxBytes(uid)
        if (rx == TrafficStats.UNSUPPORTED.toLong() || tx == TrafficStats.UNSUPPORTED.toLong()) {
            null
        } else {
            (rx + tx).coerceAtLeast(0L) to uid
        }
    }.getOrNull()

    private fun readFallbackTrafficStatsBytes(): Long? = runCatching {
        val rx = TrafficStats.getTotalRxBytes()
        val tx = TrafficStats.getTotalTxBytes()
        if (rx == TrafficStats.UNSUPPORTED.toLong() || tx == TrafficStats.UNSUPPORTED.toLong()) {
            null
        } else {
            (rx + tx).coerceAtLeast(0L)
        }
    }.getOrNull()

    companion object {
        private const val POLL_INTERVAL_MS = 1_000L
        private const val SOURCE_NONE = -3
        private const val SOURCE_TOTAL = -2
        private const val SOURCE_TUNNEL = -1
    }
}
