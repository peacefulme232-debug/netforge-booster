package com.netforge.booster.net

import android.content.Context
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicLong

data class DirectTelemetrySnapshot(
    val active: Boolean = false,
    val directPingMs: Double = 0.0,
    val directJitterMs: Double = 0.0,
    val lossPercent: Double = 0.0,
    val probeHost: String = "",
    val droppedPackets: Long = 0L,
    val droppedBytes: Long = 0L,
    val bypassedSummary: String = "",
)

/**
 * Coordinates the Zero-Detour Local Anti-Bufferbloat Firewall and measures
 * real direct carrier RTT + jitter via lightweight non-VPN TCP handshake probes
 * (never probing overseas WARP tunnel IPs).
 */
class LocalFirewallEngine private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val exceptionHandler = CoroutineExceptionHandler { _, _ -> }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)

    private val _state = MutableStateFlow(DirectTelemetrySnapshot())
    val state: StateFlow<DirectTelemetrySnapshot> = _state.asStateFlow()

    private val droppedPacketsCounter = AtomicLong(0L)
    private val droppedBytesCounter = AtomicLong(0L)

    @Volatile
    private var probeJob: Job? = null

    @Volatile
    private var probeIntervalMs: Long = BoostOptions.DEFAULT_PROBE_INTERVAL_MS

    @Volatile
    private var selectedDirectHost: String = DIRECT_PROBE_HOSTS.first().first

    @Volatile
    private var selectedDirectPort: Int = DIRECT_PROBE_HOSTS.first().second

    private val recentRttWindow = ArrayDeque<Double>(RTT_WINDOW_SIZE)
    private val recentLossWindow = ArrayDeque<Boolean>(LOSS_WINDOW_SIZE)

    fun setProbeIntervalMs(intervalMs: Long) {
        probeIntervalMs = intervalMs.coerceIn(300L, 5_000L)
    }

    fun start(
        targetPackage: String,
        whitelistPackages: List<String>,
        probeIntervalMs: Long = BoostOptions.DEFAULT_PROBE_INTERVAL_MS,
    ) {
        this.probeIntervalMs = probeIntervalMs.coerceIn(300L, 5_000L)
        droppedPacketsCounter.set(0L)
        droppedBytesCounter.set(0L)
        synchronized(recentRttWindow) {
            recentRttWindow.clear()
            recentLossWindow.clear()
        }

        LocalFirewallVpnService.start(
            context = appContext,
            targetPackage = targetPackage,
            whitelistPackages = whitelistPackages,
        )
    }

    fun stop() {
        probeJob?.cancel()
        probeJob = null
        LocalFirewallVpnService.stop(appContext)
        onServiceStopped()
    }

    internal fun onServiceStarted(
        targetPackage: String,
        bypassedApps: List<String>,
    ) {
        val summary = buildString {
            append("Direct: ")
            append(targetPackage)
            val extras = bypassedApps.filterNot { it == targetPackage }
            if (extras.isNotEmpty()) {
                append(" + ")
                append(extras.size)
                append(" whitelisted")
            }
        }
        _state.update {
            it.copy(
                active = true,
                droppedPackets = 0L,
                droppedBytes = 0L,
                bypassedSummary = summary,
            )
        }
        startDirectTelemetryLoop()
    }

    internal fun onServiceStopped() {
        probeJob?.cancel()
        probeJob = null
        synchronized(recentRttWindow) {
            recentRttWindow.clear()
            recentLossWindow.clear()
        }
        _state.value = DirectTelemetrySnapshot(active = false)
    }

    internal fun recordDroppedPacket(byteCount: Int) {
        droppedPacketsCounter.incrementAndGet()
        droppedBytesCounter.addAndGet(byteCount.toLong())
    }

    /**
     * Performs an immediate direct TCP handshake benchmark against regional/anycast
     * HTTPS/DNS hosts (never overseas WARP tunnel IPs). Used both for live telemetry
     * and for the Auto-Detour Guard baseline.
     */
    suspend fun benchmarkDirectRtt(): Pair<String, Double> = withContext(Dispatchers.IO) {
        val results = coroutineScope {
            DIRECT_PROBE_HOSTS.map { (host, port) ->
                async(Dispatchers.IO) {
                    val samples = mutableListOf<Double>()
                    repeat(2) {
                        val rtt = probeSingleTcpHandshake(host, port, DIRECT_TCP_TIMEOUT_MS)
                        if (rtt != null) samples += rtt
                    }
                    val avg = if (samples.isNotEmpty()) samples.average() else EndpointScanner.UNREACHABLE_RTT_MS
                    Triple(host, port, avg)
                }
            }.awaitAll()
        }

        val best = results.minByOrNull { it.third }
            ?: Triple(DIRECT_PROBE_HOSTS.first().first, DIRECT_PROBE_HOSTS.first().second, EndpointScanner.UNREACHABLE_RTT_MS)
        selectedDirectHost = best.first
        selectedDirectPort = best.second
        "${best.first}:${best.second}" to best.third
    }

    /**
     * Triggers an immediate direct ping sample (used by Floating HUD PURGE action).
     */
    suspend fun refreshDirectPingNow(): Double = withContext(Dispatchers.IO) {
        val rtt = probeSingleTcpHandshake(selectedDirectHost, selectedDirectPort, DIRECT_TCP_TIMEOUT_MS)
        if (rtt != null) {
            updateDirectSample(rtt, failed = false)
            rtt
        } else {
            val (_, fallbackRtt) = benchmarkDirectRtt()
            if (fallbackRtt < EndpointScanner.UNREACHABLE_RTT_MS) {
                updateDirectSample(fallbackRtt, failed = false)
            } else {
                updateDirectSample(null, failed = true)
            }
            fallbackRtt
        }
    }

    private fun startDirectTelemetryLoop() {
        probeJob?.cancel()
        probeJob = scope.launch {
            // Select fastest direct anycast host on start
            val (_, initialRtt) = benchmarkDirectRtt()
            if (initialRtt < EndpointScanner.UNREACHABLE_RTT_MS) {
                updateDirectSample(initialRtt, failed = false)
            }

            var consecutiveFailures = 0
            while (isActive && _state.value.active) {
                val rtt = probeSingleTcpHandshake(selectedDirectHost, selectedDirectPort, DIRECT_TCP_TIMEOUT_MS)
                if (rtt != null) {
                    consecutiveFailures = 0
                    updateDirectSample(rtt, failed = false)
                } else {
                    consecutiveFailures++
                    updateDirectSample(null, failed = true)
                    if (consecutiveFailures >= 3) {
                        consecutiveFailures = 0
                        benchmarkDirectRtt()
                    }
                }
                delay(probeIntervalMs)
            }
        }
    }

    private fun updateDirectSample(rttMs: Double?, failed: Boolean) {
        val jitter: Double
        val currentPing: Double
        val lossPercent: Double
        synchronized(recentRttWindow) {
            if (recentLossWindow.size >= LOSS_WINDOW_SIZE) {
                recentLossWindow.removeFirst()
            }
            recentLossWindow.addLast(failed)
            val failedCount = recentLossWindow.count { it }
            lossPercent = if (recentLossWindow.isNotEmpty()) {
                (failedCount.toDouble() / recentLossWindow.size) * 100.0
            } else {
                0.0
            }

            if (rttMs != null) {
                if (recentRttWindow.size >= RTT_WINDOW_SIZE) {
                    recentRttWindow.removeFirst()
                }
                recentRttWindow.addLast(rttMs)
                currentPing = rttMs
                jitter = if (recentRttWindow.size >= 2) {
                    EndpointScanner.computeMeanAbsoluteDeviation(recentRttWindow.toList())
                } else {
                    0.0
                }
            } else {
                currentPing = _state.value.directPingMs
                jitter = _state.value.directJitterMs
            }
        }

        _state.update { prev ->
            prev.copy(
                directPingMs = currentPing,
                directJitterMs = jitter,
                lossPercent = lossPercent,
                probeHost = "DIRECT ($selectedDirectHost)",
                droppedPackets = droppedPacketsCounter.get(),
                droppedBytes = droppedBytesCounter.get(),
            )
        }
    }

    companion object {
        private const val DIRECT_TCP_TIMEOUT_MS = 1_200
        private const val RTT_WINDOW_SIZE = 8
        private const val LOSS_WINDOW_SIZE = 12

        /**
         * Regional/anycast non-WARP HTTPS endpoints for lightweight direct TCP handshake RTT.
         */
        val DIRECT_PROBE_HOSTS = listOf(
            "1.1.1.1" to 443,
            "8.8.8.8" to 443,
            "9.9.9.9" to 443,
            "2606:4700:4700::1111" to 443,
        )

        fun probeSingleTcpHandshake(host: String, port: Int, timeoutMs: Int = DIRECT_TCP_TIMEOUT_MS): Double? {
            val socket = Socket()
            return try {
                val address = InetSocketAddress(host, port)
                socket.tcpNoDelay = true
                runCatching { socket.setSoLinger(true, 0) }
                val startNanos = System.nanoTime()
                socket.connect(address, timeoutMs)
                (System.nanoTime() - startNanos) / 1_000_000.0
            } catch (_: Throwable) {
                null
            } finally {
                runCatching { socket.close() }
            }
        }

        @Volatile
        private var instance: LocalFirewallEngine? = null

        fun getInstance(context: Context): LocalFirewallEngine {
            return instance ?: synchronized(this) {
                instance ?: LocalFirewallEngine(context.applicationContext).also { instance = it }
            }
        }
    }
}
