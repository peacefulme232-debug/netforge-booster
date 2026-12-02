package com.netforge.booster.net

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import com.netforge.booster.data.NetForgeDatabase
import com.netforge.booster.data.RouteScoreDao
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import com.wireguard.config.Interface
import com.wireguard.config.Peer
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

data class TunnelTelemetry(
    val state: Tunnel.State = Tunnel.State.DOWN,
    val pingMs: Double = 0.0,
    val jitterMs: Double = 0.0,
    val lossPercent: Double = 0.0,
    val rxBytes: Long = 0L,
    val txBytes: Long = 0L,
    val activeEndpoint: String = "",
    val failoverCount: Int = 0,
    val splitTunnelSummary: String = "",
    val trustScore: Int = EndpointScanner.DEFAULT_TRUST_SCORE,
)

data class BoostOptions(
    val targetPackages: List<String> = listOf(DEFAULT_GAME_PACKAGE),
    val mtu: Int = DEFAULT_MTU,
    val unchainedMode: Boolean = false,
    val enableLowLatencyWifiLock: Boolean = true,
    val enableCellularKeepalive: Boolean = false,
) {
    val probeIntervalMs: Long
        get() = if (unchainedMode) UNCHAINED_PROBE_INTERVAL_MS else DEFAULT_PROBE_INTERVAL_MS

    companion object {
        const val DEFAULT_GAME_PACKAGE = "com.activision.callofduty.shooter"
        const val DEFAULT_MTU = 1280
        const val DEFAULT_PROBE_INTERVAL_MS = 1000L
        const val UNCHAINED_PROBE_INTERVAL_MS = 300L
    }
}

class NetForgeTunnelManager private constructor(
    context: Context,
) {
    private val appContext = context.applicationContext
    private val database = NetForgeDatabase.getInstance(appContext)
    val routeScoreDao: RouteScoreDao = database.routeScoreDao()
    val warpAccountManager = WarpAccountManager(appContext)
    val endpointScanner = EndpointScanner(routeScoreDao)
    val localFirewallEngine = LocalFirewallEngine.getInstance(appContext)

    val tunnel = NetForgeTunnel()
    private val goBackend = GoBackend(appContext)

    private val exceptionHandler = CoroutineExceptionHandler { _, _ -> }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)
    private val stateMutex = Mutex()

    private val _telemetry = MutableStateFlow(TunnelTelemetry())
    val telemetry: StateFlow<TunnelTelemetry> = _telemetry.asStateFlow()

    private var watchdogJob: Job? = null
    private var firewallTelemetryJob: Job? = null
    private var cellularPulseJob: Job? = null
    private var wifiLock: WifiManager.WifiLock? = null

    @Volatile
    private var watchdogIntervalMs: Long = BoostOptions.DEFAULT_PROBE_INTERVAL_MS

    @Volatile
    var activeNetworkMode: NetworkMode = NetworkMode.ZERO_DETOUR_FIREWALL
        private set

    @Volatile
    private var activeProfile: WarpProfile? = null

    @Volatile
    private var activeDns: String = DEFAULT_DNS

    @Volatile
    private var activeOptions: BoostOptions = BoostOptions()

    @Volatile
    private var activeEndpoint: ScannedEndpoint? = null

    @Volatile
    private var standbyEndpoints: List<ScannedEndpoint> = emptyList()

    fun setWatchdogIntervalMs(intervalMs: Long) {
        val clamped = intervalMs.coerceIn(300L, 5_000L)
        watchdogIntervalMs = clamped
        localFirewallEngine.setProbeIntervalMs(clamped)
    }

    fun prepareVpnIntent(context: Context): Intent? {
        return android.net.VpnService.prepare(context)
    }

    fun isBoostActive(): Boolean {
        return tunnel.state.value == Tunnel.State.UP || localFirewallEngine.state.value.active
    }

    fun readTunnelTotalBytes(): Long? = runCatching {
        if (activeNetworkMode == NetworkMode.ZERO_DETOUR_FIREWALL) return null
        if (tunnel.state.value != Tunnel.State.UP) return null
        val stats = goBackend.getStatistics(tunnel)
        stats.totalRx() + stats.totalTx()
    }.getOrNull()

    fun currentActiveOptions(): BoostOptions = activeOptions

    suspend fun startZeroDetourFirewall(
        targetPackage: String,
        whitelistPackages: List<String>,
        options: BoostOptions = BoostOptions(targetPackages = listOf(targetPackage)),
    ): Result<TunnelTelemetry> = stateMutex.withLock {
        withContext(Dispatchers.IO) {
            runCatching {
                // Ensure WireGuard tunnel is stopped before starting local firewall
                watchdogJob?.cancel()
                watchdogJob = null
                runCatching {
                    if (tunnel.state.value == Tunnel.State.UP) {
                        goBackend.setState(tunnel, Tunnel.State.DOWN, null)
                        tunnel.onStateChange(Tunnel.State.DOWN)
                    }
                }
                NetForgeControlService.stop(appContext)

                activeNetworkMode = NetworkMode.ZERO_DETOUR_FIREWALL
                activeOptions = options
                watchdogIntervalMs = options.probeIntervalMs

                if (options.enableLowLatencyWifiLock) {
                    acquireWifiLock()
                } else {
                    releaseWifiLock()
                }

                localFirewallEngine.start(
                    targetPackage = targetPackage,
                    whitelistPackages = whitelistPackages,
                    probeIntervalMs = options.probeIntervalMs,
                )

                val initialTelemetry = TunnelTelemetry(
                    state = Tunnel.State.UP,
                    pingMs = 0.0,
                    jitterMs = 0.0,
                    lossPercent = 0.0,
                    rxBytes = 0L,
                    txBytes = 0L,
                    activeEndpoint = "ZERO-DETOUR (Direct Carrier)",
                    failoverCount = 0,
                    splitTunnelSummary = "Direct: $targetPackage",
                    trustScore = 100,
                )
                _telemetry.value = initialTelemetry
                observeLocalFirewallTelemetry()
                initialTelemetry
            }
        }
    }

    private fun observeLocalFirewallTelemetry() {
        firewallTelemetryJob?.cancel()
        firewallTelemetryJob = scope.launch {
            var sawActive = false
            localFirewallEngine.state.collect { fw ->
                if (activeNetworkMode != NetworkMode.ZERO_DETOUR_FIREWALL) return@collect
                if (fw.active) {
                    sawActive = true
                    _telemetry.update { prev ->
                        prev.copy(
                            state = Tunnel.State.UP,
                            pingMs = fw.directPingMs,
                            jitterMs = fw.directJitterMs,
                            lossPercent = fw.lossPercent,
                            rxBytes = fw.droppedBytes,
                            txBytes = fw.droppedPackets,
                            activeEndpoint = fw.probeHost.ifBlank { "ZERO-DETOUR (Direct Carrier)" },
                            splitTunnelSummary = fw.bypassedSummary,
                            trustScore = 100,
                        )
                    }
                } else if (sawActive) {
                    sawActive = false
                    _telemetry.update { prev ->
                        prev.copy(
                            state = Tunnel.State.DOWN,
                            pingMs = 0.0,
                            jitterMs = 0.0,
                            lossPercent = 0.0,
                        )
                    }
                }
            }
        }
    }

    fun buildSplitTunnelConfig(
        profile: WarpProfile,
        endpointIp: String,
        endpointPort: Int,
        fastestDns: String,
        targetPackages: List<String> = listOf(BoostOptions.DEFAULT_GAME_PACKAGE),
        mtu: Int = BoostOptions.DEFAULT_MTU,
    ): Pair<Config, String> {
        val addresses = buildString {
            append(profile.clientV4)
            append("/32")
            if (profile.clientV6.isNotBlank()) {
                append(", ")
                append(profile.clientV6)
                append("/128")
            }
        }

        val interfaceBuilder = Interface.Builder()
            .parsePrivateKey(profile.privateKey)
            .parseAddresses(addresses)
            .parseDnsServers(fastestDns.ifBlank { DEFAULT_DNS })
            .setMtu(mtu)

        val installedTargets = targetPackages.filter { isPackageInstalled(it) }
        val splitSummary = if (installedTargets.isNotEmpty()) {
            installedTargets.forEach { pkg -> interfaceBuilder.includeApplication(pkg) }
            "Split-Include: ${installedTargets.joinToString(", ")}"
        } else {
            interfaceBuilder.excludeApplication(appContext.packageName)
            "Fallback Exclude: ${appContext.packageName}"
        }

        val formattedEndpoint = if (endpointIp.contains(':') && !endpointIp.startsWith('[')) {
            "[$endpointIp]:$endpointPort"
        } else {
            "$endpointIp:$endpointPort"
        }
        val peer = Peer.Builder()
            .parsePublicKey(profile.peerPublicKey)
            .parseEndpoint(formattedEndpoint)
            .parseAllowedIPs("0.0.0.0/0, ::/0")
            .setPersistentKeepalive(PERSISTENT_KEEPALIVE_SECONDS)
            .build()

        val config = Config.Builder()
            .setInterface(interfaceBuilder.build())
            .addPeer(peer)
            .build()

        return config to splitSummary
    }

    suspend fun startBoost(
        profile: WarpProfile,
        rankedEndpoints: List<ScannedEndpoint>,
        fastestDns: String,
        options: BoostOptions = BoostOptions(),
    ): Result<TunnelTelemetry> = stateMutex.withLock {
        withContext(Dispatchers.IO) {
            runCatching {
                val primary = rankedEndpoints.firstOrNull() ?: ScannedEndpoint(
                    ip = profile.defaultEndpointHost,
                    port = profile.defaultEndpointPort,
                    avgRttMs = 0.0,
                    avgJitterMs = 0.0,
                    lossPercent = 0.0,
                    trustScore = EndpointScanner.DEFAULT_TRUST_SCORE,
                    score = 0.0,
                    method = ProbeMethod.ICMP,
                )
                val standbys = rankedEndpoints.drop(1).take(2)

                firewallTelemetryJob?.cancel()
                firewallTelemetryJob = null
                localFirewallEngine.stop()
                activeNetworkMode = NetworkMode.CUSTOM_TUNNEL_WARP

                activeProfile = profile
                activeDns = fastestDns.ifBlank { DEFAULT_DNS }
                activeOptions = options
                activeEndpoint = primary
                standbyEndpoints = standbys

                val (wgConfig, splitSummary) = buildSplitTunnelConfig(
                    profile = profile,
                    endpointIp = primary.ip,
                    endpointPort = primary.port,
                    fastestDns = activeDns,
                    targetPackages = options.targetPackages,
                    mtu = options.mtu,
                )

                val newState = goBackend.setState(tunnel, Tunnel.State.UP, wgConfig)
                tunnel.onStateChange(newState)

                NetForgeControlService.start(appContext, primary.endpoint)

                if (options.enableLowLatencyWifiLock) {
                    acquireWifiLock()
                } else {
                    releaseWifiLock()
                }
                if (options.enableCellularKeepalive) {
                    startCellularKeepalivePulse()
                } else {
                    cellularPulseJob?.cancel()
                    cellularPulseJob = null
                }

                _telemetry.value = TunnelTelemetry(
                    state = newState,
                    pingMs = primary.avgRttMs,
                    jitterMs = primary.avgJitterMs,
                    lossPercent = primary.lossPercent,
                    rxBytes = 0L,
                    txBytes = 0L,
                    activeEndpoint = primary.endpoint,
                    failoverCount = 0,
                    splitTunnelSummary = splitSummary,
                    trustScore = primary.trustScore,
                )

                watchdogIntervalMs = options.probeIntervalMs
                startWatchdog()
                _telemetry.value
            }
        }
    }

    suspend fun selectEndpoint(endpoint: ScannedEndpoint): Result<String> = stateMutex.withLock {
        withContext(Dispatchers.IO) {
            runCatching {
                val profile = activeProfile
                    ?: throw IllegalStateException("No active WARP profile")
                if (tunnel.state.value != Tunnel.State.UP) {
                    activeEndpoint = endpoint
                    return@runCatching endpoint.endpoint
                }

                val previous = activeEndpoint
                val (nextConfig, splitSummary) = buildSplitTunnelConfig(
                    profile = profile,
                    endpointIp = endpoint.ip,
                    endpointPort = endpoint.port,
                    fastestDns = activeDns,
                    targetPackages = activeOptions.targetPackages,
                    mtu = activeOptions.mtu,
                )

                val newState = goBackend.setState(tunnel, Tunnel.State.UP, nextConfig)
                tunnel.onStateChange(newState)

                activeEndpoint = endpoint
                if (previous != null && previous.endpoint != endpoint.endpoint) {
                    standbyEndpoints = (listOf(previous) + standbyEndpoints)
                        .distinctBy { it.endpoint }
                        .filterNot { it.endpoint == endpoint.endpoint }
                        .take(2)
                }

                NetForgeControlService.updateStatus(appContext, endpoint.endpoint)

                _telemetry.update { prev ->
                    prev.copy(
                        state = newState,
                        pingMs = endpoint.avgRttMs,
                        jitterMs = endpoint.avgJitterMs,
                        lossPercent = endpoint.lossPercent,
                        activeEndpoint = endpoint.endpoint,
                        splitTunnelSummary = splitSummary,
                        trustScore = endpoint.trustScore,
                    )
                }
                endpoint.endpoint
            }
        }
    }

    suspend fun panicReroute(): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val (profile, current, initialStandbys) = stateMutex.withLock {
                if (tunnel.state.value != Tunnel.State.UP) {
                    throw IllegalStateException("Tunnel is not active for reroute")
                }
                val p = activeProfile
                    ?: throw IllegalStateException("No active WARP profile for reroute")
                if (p.isManualImport) {
                    throw IllegalStateException("Custom WireGuard .conf uses a fixed peer — no WARP standby to swap.")
                }
                val c = activeEndpoint
                    ?: throw IllegalStateException("No active endpoint to reroute from")
                Triple(p, c, standbyEndpoints)
            }

            // Scan outside stateMutex so stopBoost() and other transitions are never blocked.
            val scannedCandidates = if (initialStandbys.isEmpty()) {
                endpointScanner.scanTopEndpoints(appContext, topCount = 5)
                    .filterNot { it.endpoint == current.endpoint }
            } else {
                emptyList()
            }

            stateMutex.withLock {
                if (tunnel.state.value != Tunnel.State.UP) {
                    throw IllegalStateException("Tunnel stopped during failover scan")
                }
                val lockedProfile = activeProfile ?: profile
                if (lockedProfile.isManualImport) {
                    throw IllegalStateException("Custom WireGuard .conf uses a fixed peer — no WARP standby to swap.")
                }
                val lockedCurrent = activeEndpoint ?: current

                val candidates = standbyEndpoints.ifEmpty { scannedCandidates }
                    .filterNot { it.endpoint == lockedCurrent.endpoint }
                val nextBest = candidates.firstOrNull()
                    ?: throw IllegalStateException("No standby route available for failover")

                val networkKey = EndpointScanner.resolveNetworkKey(appContext)
                val hourBucket = EndpointScanner.currentHourBucket()
                routeScoreDao.adjustTrustScore(
                    endpoint = lockedCurrent.endpoint,
                    networkKey = networkKey,
                    hourBucket = hourBucket,
                    delta = FAILOVER_TRUST_PENALTY,
                )

                val (nextConfig, splitSummary) = buildSplitTunnelConfig(
                    profile = lockedProfile,
                    endpointIp = nextBest.ip,
                    endpointPort = nextBest.port,
                    fastestDns = activeDns,
                    targetPackages = activeOptions.targetPackages,
                    mtu = activeOptions.mtu,
                )

                val newState = goBackend.setState(tunnel, Tunnel.State.UP, nextConfig)
                tunnel.onStateChange(newState)

                val rotatedStandbys = (candidates.drop(1) + lockedCurrent).distinctBy { it.endpoint }.take(2)
                activeEndpoint = nextBest
                standbyEndpoints = rotatedStandbys

                NetForgeControlService.updateStatus(appContext, nextBest.endpoint)

                _telemetry.update { prev ->
                    prev.copy(
                        state = newState,
                        pingMs = nextBest.avgRttMs,
                        jitterMs = nextBest.avgJitterMs,
                        lossPercent = nextBest.lossPercent,
                        activeEndpoint = nextBest.endpoint,
                        failoverCount = prev.failoverCount + 1,
                        splitTunnelSummary = splitSummary,
                        trustScore = nextBest.trustScore,
                    )
                }
                nextBest.endpoint
            }
        }
    }

    /**
     * Re-selects the highest-trust endpoint for the newly active physical network
     * and verifies/re-binds the WireGuard GoBackend tunnel after a debounced transport switch.
     */
    suspend fun healTunnelOnNetworkChange(): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val initialProfile = stateMutex.withLock {
                if (tunnel.state.value != Tunnel.State.UP) {
                    return@runCatching "Tunnel inactive"
                }
                activeProfile
                    ?: throw IllegalStateException("No active WARP profile for network self-heal")
            }

            // Never scan or overwrite a manual WireGuard .conf with Cloudflare WARP endpoints.
            val scanned = if (initialProfile.isManualImport) {
                emptyList()
            } else {
                runCatching {
                    endpointScanner.scanTopEndpoints(appContext, topCount = 5)
                }.getOrDefault(emptyList())
            }

            stateMutex.withLock {
                if (tunnel.state.value != Tunnel.State.UP) {
                    return@runCatching "Tunnel inactive"
                }
                val profile = activeProfile
                    ?: throw IllegalStateException("No active WARP profile for network self-heal")

                val best = if (profile.isManualImport) {
                    activeEndpoint?.copy(
                        ip = profile.defaultEndpointHost,
                        port = profile.defaultEndpointPort,
                    ) ?: ScannedEndpoint(
                        ip = profile.defaultEndpointHost,
                        port = profile.defaultEndpointPort,
                        avgRttMs = 0.0,
                        avgJitterMs = 0.0,
                        lossPercent = 0.0,
                        trustScore = EndpointScanner.DEFAULT_TRUST_SCORE,
                        score = 0.0,
                        method = ProbeMethod.ICMP,
                    )
                } else {
                    scanned.maxByOrNull { it.trustScore }
                        ?.takeIf { scanned.isNotEmpty() }
                        ?.let { highestTrust ->
                            // Prefer highest-trust route if its latency is reasonable, otherwise lowest score
                            val topByScore = scanned.first()
                            if (highestTrust.trustScore - topByScore.trustScore >= 10 && highestTrust.lossPercent < 15.0) {
                                highestTrust
                            } else {
                                topByScore
                            }
                        } ?: activeEndpoint
                        ?: throw IllegalStateException("No endpoint available to re-bind")
                }

                val (nextConfig, splitSummary) = buildSplitTunnelConfig(
                    profile = profile,
                    endpointIp = best.ip,
                    endpointPort = best.port,
                    fastestDns = activeDns,
                    targetPackages = activeOptions.targetPackages,
                    mtu = activeOptions.mtu,
                )

                val newState = goBackend.setState(tunnel, Tunnel.State.UP, nextConfig)
                tunnel.onStateChange(newState)

                activeEndpoint = best
                if (!profile.isManualImport && scanned.size > 1) {
                    standbyEndpoints = scanned.filterNot { it.endpoint == best.endpoint }.take(2)
                }

                NetForgeControlService.updateStatus(appContext, best.endpoint)
                _telemetry.update { prev ->
                    prev.copy(
                        state = newState,
                        pingMs = if (best.avgRttMs > 0.0) best.avgRttMs else prev.pingMs,
                        jitterMs = if (best.avgJitterMs > 0.0) best.avgJitterMs else prev.jitterMs,
                        lossPercent = best.lossPercent,
                        activeEndpoint = best.endpoint,
                        splitTunnelSummary = splitSummary,
                        trustScore = best.trustScore,
                    )
                }
                best.endpoint
            }
        }
    }

    suspend fun stopBoost(stopControlService: Boolean = true) = stateMutex.withLock {
        withContext(Dispatchers.IO) {
            watchdogJob?.cancel()
            watchdogJob = null

            firewallTelemetryJob?.cancel()
            firewallTelemetryJob = null

            cellularPulseJob?.cancel()
            cellularPulseJob = null

            releaseWifiLock()

            runCatching { localFirewallEngine.stop() }

            runCatching {
                val state = goBackend.setState(tunnel, Tunnel.State.DOWN, null)
                tunnel.onStateChange(state)
            }.onFailure {
                tunnel.onStateChange(Tunnel.State.DOWN)
            }

            if (stopControlService) {
                NetForgeControlService.stop(appContext)
            }

            _telemetry.update { prev ->
                prev.copy(
                    state = Tunnel.State.DOWN,
                    pingMs = 0.0,
                    jitterMs = 0.0,
                    lossPercent = 0.0,
                )
            }
        }
    }

    private fun startWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            var consecutiveBadProbes = 0

            while (isActive && tunnel.state.value == Tunnel.State.UP) {
                val current = activeEndpoint
                if (current != null) {
                    val standbys = standbyEndpoints.take(2)
                    val probeTargets = listOf(current) + standbys

                    val results = coroutineScope {
                        probeTargets.map { target ->
                            async(Dispatchers.IO) {
                                target to endpointScanner.probeHost(target.ip)
                            }
                        }.awaitAll()
                    }

                    val activeProbe = results.firstOrNull()?.second
                    val standbyUpdated = results.drop(1).map { (ep, probe) ->
                        ep.copy(
                            avgRttMs = probe.avgRttMs,
                            avgJitterMs = probe.avgJitterMs,
                            lossPercent = probe.lossPercent,
                            score = EndpointScanner.computeEndpointScore(
                                avgRttMs = probe.avgRttMs,
                                avgJitterMs = probe.avgJitterMs,
                                lossPercent = probe.lossPercent,
                                historicalTrustScore = ep.trustScore,
                            ),
                            method = probe.method,
                        )
                    }.sortedBy { it.score }

                    if (standbyUpdated.isNotEmpty()) {
                        standbyEndpoints = standbyUpdated
                    }

                    val stats = runCatching { goBackend.getStatistics(tunnel) }.getOrNull()
                    val rx = stats?.totalRx() ?: _telemetry.value.rxBytes
                    val tx = stats?.totalTx() ?: _telemetry.value.txBytes

                    if (activeProbe != null) {
                        _telemetry.update { prev ->
                            prev.copy(
                                pingMs = activeProbe.avgRttMs,
                                jitterMs = activeProbe.avgJitterMs,
                                lossPercent = activeProbe.lossPercent,
                                rxBytes = rx,
                                txBytes = tx,
                                activeEndpoint = current.endpoint,
                                trustScore = current.trustScore,
                            )
                        }

                        val degraded = activeProbe.lossPercent >= DEGRADED_LOSS_PERCENT ||
                            activeProbe.avgJitterMs >= DEGRADED_JITTER_MS ||
                            activeProbe.avgRttMs >= DEGRADED_RTT_MS

                        if (degraded) {
                            consecutiveBadProbes++
                            if (consecutiveBadProbes >= CONSECUTIVE_FAILOVER_THRESHOLD) {
                                consecutiveBadProbes = 0
                                panicReroute()
                            }
                        } else {
                            consecutiveBadProbes = 0
                            runCatching {
                                val networkKey = EndpointScanner.resolveNetworkKey(appContext)
                                val hourBucket = EndpointScanner.currentHourBucket()
                                routeScoreDao.adjustTrustScore(
                                    endpoint = current.endpoint,
                                    networkKey = networkKey,
                                    hourBucket = hourBucket,
                                    delta = HEALTHY_TRUST_REWARD,
                                )
                                val updatedTrust = (current.trustScore + HEALTHY_TRUST_REWARD).coerceIn(0, 100)
                                if (updatedTrust != current.trustScore && activeEndpoint?.endpoint == current.endpoint) {
                                    activeEndpoint = current.copy(trustScore = updatedTrust)
                                }
                            }
                        }
                    }
                }
                delay(watchdogIntervalMs)
            }
        }
    }

    private fun acquireWifiLock() {
        releaseWifiLock()
        runCatching {
            val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                ?: return
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wifiManager.createWifiLock(mode, "NetForge:LowLatencyWifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    internal fun releaseWifiLock() {
        runCatching {
            wifiLock?.let { lock ->
                if (lock.isHeld) {
                    lock.release()
                }
            }
        }
        wifiLock = null
    }

    private fun startCellularKeepalivePulse() {
        cellularPulseJob?.cancel()
        cellularPulseJob = scope.launch {
            val pulsePayload = byteArrayOf(0x00)
            while (isActive && tunnel.state.value == Tunnel.State.UP) {
                runCatching {
                    DatagramSocket().use { socket ->
                        val target = InetAddress.getByName(activeDns)
                        socket.send(DatagramPacket(pulsePayload, pulsePayload.size, target, 53))
                    }
                }
                delay(CELLULAR_KEEPALIVE_INTERVAL_MS)
            }
        }
    }

    private fun isPackageInstalled(packageName: String): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.packageManager.getPackageInfo(
                    packageName,
                    PackageManager.PackageInfoFlags.of(0),
                )
            } else {
                @Suppress("DEPRECATION")
                appContext.packageManager.getPackageInfo(packageName, 0)
            }
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }

    companion object {
        private const val DEFAULT_DNS = "1.1.1.1"
        private const val PERSISTENT_KEEPALIVE_SECONDS = 25
        private const val CONSECUTIVE_FAILOVER_THRESHOLD = 3
        private const val DEGRADED_LOSS_PERCENT = 25.0
        private const val DEGRADED_JITTER_MS = 35.0
        private const val DEGRADED_RTT_MS = 250.0
        private const val FAILOVER_TRUST_PENALTY = -15
        private const val HEALTHY_TRUST_REWARD = 1
        private const val CELLULAR_KEEPALIVE_INTERVAL_MS = 12_000L

        @Volatile
        private var instance: NetForgeTunnelManager? = null

        fun getInstance(context: Context): NetForgeTunnelManager {
            return instance ?: synchronized(this) {
                instance ?: NetForgeTunnelManager(context.applicationContext).also { instance = it }
            }
        }
    }
}
