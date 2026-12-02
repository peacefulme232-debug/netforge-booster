package com.netforge.booster.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.netforge.booster.NetForgeApp
import com.netforge.booster.ai.GroqCoachClient
import com.netforge.booster.ai.MatchPhase
import com.netforge.booster.data.MatchSessionEntity
import com.netforge.booster.hud.FloatingHudService
import com.netforge.booster.net.BoostOptions
import com.netforge.booster.net.DetourGuard
import com.netforge.booster.net.DetourGuardResult
import com.netforge.booster.net.NetworkMode
import com.netforge.booster.net.ScannedEndpoint
import com.netforge.booster.net.WarpProfile
import com.netforge.booster.turbo.CellularRadioMode
import com.netforge.booster.turbo.DeviceTurboController
import com.netforge.booster.turbo.PrivilegedShellState
import com.netforge.booster.turbo.ShizukuStatus
import com.netforge.booster.turbo.ThermalSeverity
import com.netforge.booster.util.NetForgeCrashHandler
import com.wireguard.android.backend.Tunnel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class PowerMode(val displayName: String, val subtitle: String) {
    UNCHAINED("UNCHAINED", "300ms probes • Fixed Perf (<40.5°C) • Zero throttle"),
    SMART_COMBAT("SMART COMBAT", "300ms in-match • 1500ms in lobby"),
    THERMAL_GUARD("THERMAL GUARD", "Full routing • Auto 0.85x GPU relief >= 41°C"),
}

enum class TunnelDisplayState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    REROUTING,
}

data class DeviceHealthUi(
    val batteryTempC: Float = 0f,
    val liveFps: Int? = null,
    val thermalHeadroom: Float? = null,
    val availableRamMb: Long = 0L,
    val totalRamMb: Long = 0L,
    val usedRamMb: Long = 0L,
    val ramUsedPercent: Int = 0,
    val thermalSeverity: ThermalSeverity = ThermalSeverity.COOL,
    val isThermalWarning: Boolean = false,
)

data class InstalledAppInfo(
    val packageName: String,
    val label: String,
)

data class NetForgeUiState(
    // Network Mode & Auto-Detour Guard (Pillar 1)
    val networkMode: NetworkMode = NetworkMode.ZERO_DETOUR_FIREWALL,
    val firewallWhitelistPackages: Set<String> = emptySet(),
    val droppedBackgroundPackets: Long = 0L,
    val detourGuardWarning: DetourGuardResult? = null,
    val hasCustomManualConf: Boolean = false,

    // Tunnel & Live Telemetry
    val tunnelState: TunnelDisplayState = TunnelDisplayState.DISCONNECTED,
    val activeEndpoint: String = "",
    val pingMs: Double = 0.0,
    val jitterMs: Double = 0.0,
    val jitterHistory: List<Double> = emptyList(),
    val failoverCount: Int = 0,
    val routeTrustScore: Int = 100,
    val topScannedRoutes: List<ScannedEndpoint> = emptyList(),
    val isScanningRoutes: Boolean = false,
    val splitTunnelSummary: String = "",
    val statusMessage: String = "Zero-Detour Firewall ready — tap Reactor for 100% direct carrier routing.",

    // Device Health, Built-In Wireless ADB + Shizuku Fallback & Battery (Pillar 2 & 3)
    val deviceHealth: DeviceHealthUi = DeviceHealthUi(),
    val shellState: PrivilegedShellState = PrivilegedShellState(),
    val shizukuStatus: ShizukuStatus = ShizukuStatus.NOT_RUNNING,
    val shizukuMessage: String = "Shizuku not running.",
    val isBatteryUnrestricted: Boolean = true,
    val isBatteryBannerDismissed: Boolean = false,
    val thermalGuardTriggered: Boolean = false,
    val turboBusy: Boolean = false,

    // Graphics, Render Scaling, Shader & Fixed Performance Engine (Pillar 3)
    val fpsCap: Int? = null,
    val verifiedGameModeReadback: String? = null,
    val fixedPerformanceActive: Boolean = false,
    val angleDriverEnabled: Boolean = false,
    val angleDriverActive: Boolean = false,
    val displayClarityLockEnabled: Boolean = false,
    val displayClarityLockActive: Boolean = false,
    val detectedMaxHz: Int = 60,
    val isWarmingShaders: Boolean = false,
    val shaderWarmupStatus: String? = null,
    val lastCrashLog: String? = null,

    // Persisted Settings
    val powerMode: PowerMode = PowerMode.SMART_COMBAT,
    val targetPackage: String = BoostOptions.DEFAULT_GAME_PACKAGE,
    val targetAppLabel: String = NetForgeViewModel.DEFAULT_GAME_LABEL,
    val gpuDownscale: String = "1.0",
    val shizukuGpuEnabled: Boolean = false,
    val radioLockMode: CellularRadioMode = CellularRadioMode.AUTO_DEFAULT,
    val floatingHudEnabled: Boolean = false,
    val mtu: Int = BoostOptions.DEFAULT_MTU,
    val groqApiKey: String = "",
    val groqModel: String = GroqCoachClient.DEFAULT_MODEL,

    // Match Lab & AI Coach
    val matchPhase: MatchPhase = MatchPhase.IDLE,
    val liveMatchSeconds: Int = 0,
    val matchSessions: List<MatchSessionEntity> = emptyList(),
    val selectedSessionId: Long? = null,
    val isAnalyzingMatch: Boolean = false,
    val isTestingAi: Boolean = false,
    val aiTestResult: String? = null,
    val warpStatusMessage: String? = null,
)

class NetForgeViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val container = (application as NetForgeApp).container

    private val _uiState = MutableStateFlow(
        NetForgeUiState(
            isBatteryUnrestricted = checkBatteryUnrestricted(),
            detectedMaxHz = DeviceTurboController.detectMaxRefreshRateHz(appContext),
            lastCrashLog = NetForgeCrashHandler.readLastCrashLog(appContext),
        ),
    )
    val uiState: StateFlow<NetForgeUiState> = _uiState.asStateFlow()

    private var cachedProfile: WarpProfile? = null
    private var fastestDns: String = "1.1.1.1"
    private var thermalGuardAutoAppliedForBoost = false
    private var pendingHudAfterOverlayGrant = false
    private var hudPreferenceEnabled = false

    init {
        container.turboManager.start()
        container.matchCoordinator.start()
        observeSettings()
        observeGroqCredentials()
        observeTunnelTelemetry()
        observeLocalFirewallStats()
        observeTurboAndHealth()
        observeMatchIntelligence()
        observeHudState()
        checkOrphanedBackupOnStartup()
    }

    private fun observeSettings() {
        viewModelScope.launch {
            container.settingsDataStore.data.collectLatest { prefs ->
                val netModeName = prefs[KEY_NETWORK_MODE] ?: NetworkMode.ZERO_DETOUR_FIREWALL.name
                val networkMode = NetworkMode.entries.firstOrNull { it.name == netModeName }
                    ?: NetworkMode.ZERO_DETOUR_FIREWALL

                val whitelistRaw = prefs[KEY_FIREWALL_WHITELIST].orEmpty()
                val whitelistSet = whitelistRaw.split(',')
                    .map { it.trim() }
                    .filter { it.isNotBlank() }
                    .toSet()

                val modeName = prefs[KEY_POWER_MODE] ?: PowerMode.SMART_COMBAT.name
                val powerMode = PowerMode.entries.firstOrNull { it.name == modeName }
                    ?: PowerMode.SMART_COMBAT
                val targetPkg = prefs[KEY_TARGET_PACKAGE]?.takeIf { it.isNotBlank() }
                    ?: BoostOptions.DEFAULT_GAME_PACKAGE
                val targetLabel = prefs[KEY_TARGET_APP_LABEL]?.takeIf { it.isNotBlank() }
                    ?: resolveAppLabel(targetPkg)
                val gpuDownscale = prefs[KEY_GPU_DOWNSCALE]?.takeIf { it in DeviceTurboController.ALLOWED_RENDER_SCALES }
                    ?: "1.0"
                val fpsCapRaw = prefs[KEY_FPS_CAP] ?: 0
                val fpsCap = DeviceTurboController.sanitizeFpsCap(fpsCapRaw)
                val angleDriverEnabled = prefs[KEY_ANGLE_DRIVER_ENABLED] ?: false
                val displayClarityLockEnabled = prefs[KEY_DISPLAY_CLARITY_LOCK_ENABLED] ?: false
                val radioModeName = prefs[KEY_RADIO_LOCK_MODE] ?: CellularRadioMode.AUTO_DEFAULT.name
                val radioMode = CellularRadioMode.entries.firstOrNull { it.name == radioModeName }
                    ?: CellularRadioMode.AUTO_DEFAULT
                val hudEnabled = prefs[KEY_FLOATING_HUD_ENABLED] ?: false
                hudPreferenceEnabled = hudEnabled
                val mtu = (prefs[KEY_MTU] ?: BoostOptions.DEFAULT_MTU).coerceIn(MIN_MTU, MAX_MTU)
                val hasCustomManualConf = prefs[KEY_HAS_MANUAL_CONF] ?: false

                container.matchCoordinator.activePowerModeLabel = powerMode.name
                container.turboManager.setTargetGamePackage(targetPkg)

                _uiState.update { state ->
                    state.copy(
                        networkMode = networkMode,
                        firewallWhitelistPackages = whitelistSet,
                        hasCustomManualConf = hasCustomManualConf,
                        powerMode = powerMode,
                        targetPackage = targetPkg,
                        targetAppLabel = targetLabel,
                        gpuDownscale = gpuDownscale,
                        fpsCap = fpsCap,
                        angleDriverEnabled = angleDriverEnabled,
                        displayClarityLockEnabled = displayClarityLockEnabled,
                        radioLockMode = radioMode,
                        mtu = mtu,
                    )
                }
                applyDynamicWatchdogInterval(powerMode, _uiState.value.matchPhase)
            }
        }
    }

    private fun observeGroqCredentials() {
        viewModelScope.launch {
            val savedKey = container.groqCoachClient.getSavedApiKey()
            val savedModel = container.groqCoachClient.getSavedModel()
            _uiState.update { state ->
                state.copy(
                    groqApiKey = savedKey,
                    groqModel = savedModel,
                )
            }
        }
    }

    private fun observeLocalFirewallStats() {
        viewModelScope.launch {
            container.localFirewallEngine.state.collect { fw ->
                _uiState.update { prev ->
                    prev.copy(droppedBackgroundPackets = fw.droppedPackets)
                }
            }
        }
    }

    private fun observeTunnelTelemetry() {
        viewModelScope.launch {
            container.tunnelManager.telemetry.collect { telemetry ->
                _uiState.update { prev ->
                    val displayState = when {
                        prev.tunnelState == TunnelDisplayState.REROUTING -> TunnelDisplayState.REROUTING
                        prev.tunnelState == TunnelDisplayState.CONNECTING && telemetry.state != Tunnel.State.UP ->
                            TunnelDisplayState.CONNECTING
                        telemetry.state == Tunnel.State.UP -> TunnelDisplayState.CONNECTED
                        else -> TunnelDisplayState.DISCONNECTED
                    }

                    val updatedHistory = if (telemetry.state == Tunnel.State.UP && telemetry.pingMs > 0.0) {
                        (prev.jitterHistory + telemetry.jitterMs).takeLast(MAX_JITTER_HISTORY)
                    } else if (telemetry.state != Tunnel.State.UP) {
                        emptyList()
                    } else {
                        prev.jitterHistory
                    }

                    if (telemetry.state != Tunnel.State.UP) {
                        thermalGuardAutoAppliedForBoost = false
                    }

                    prev.copy(
                        tunnelState = displayState,
                        activeEndpoint = telemetry.activeEndpoint,
                        pingMs = telemetry.pingMs,
                        jitterMs = telemetry.jitterMs,
                        jitterHistory = updatedHistory,
                        failoverCount = telemetry.failoverCount,
                        routeTrustScore = telemetry.trustScore,
                        splitTunnelSummary = telemetry.splitTunnelSummary,
                        thermalGuardTriggered = if (telemetry.state != Tunnel.State.UP) {
                            false
                        } else {
                            prev.thermalGuardTriggered
                        },
                    )
                }
            }
        }
    }

    private fun checkOrphanedBackupOnStartup() {
        viewModelScope.launch {
            val isBoostActive = container.tunnelManager.isBoostActive()
            if (!isBoostActive) {
                val restored = container.deviceTurboController.restoreIfOrphanedOnStartup(isBoostActive = false)
                if (restored) {
                    _uiState.update {
                        it.copy(statusMessage = "Recovered & restored orphaned Turbo settings from previous session.")
                    }
                }
            }
        }
    }

    private fun observeTurboAndHealth() {
        viewModelScope.launch {
            container.turboManager.shellState.collect { shell ->
                _uiState.update { prev ->
                    prev.copy(shellState = shell)
                }
                if (shell.isConnected &&
                    _uiState.value.tunnelState == TunnelDisplayState.DISCONNECTED &&
                    container.deviceTurboController.hasOrphanedBackup()
                ) {
                    val restored = container.deviceTurboController.restoreIfOrphanedOnStartup(isBoostActive = false)
                    if (restored) {
                        _uiState.update {
                            it.copy(statusMessage = "Auto-restored orphaned Turbo graphics settings.")
                        }
                    }
                }
            }
        }

        viewModelScope.launch {
            container.turboManager.shizukuState.collect { shizuku ->
                _uiState.update { prev ->
                    prev.copy(
                        shizukuStatus = shizuku.status,
                        shizukuMessage = shizuku.message,
                    )
                }
            }
        }

        viewModelScope.launch {
            container.turboManager.graphicsState.collect { graphics ->
                _uiState.update { prev ->
                    prev.copy(
                        angleDriverActive = graphics.angleDriverActive,
                        displayClarityLockActive = graphics.displayClarityActive,
                        fixedPerformanceActive = graphics.fixedPerformanceActive,
                        verifiedGameModeReadback = graphics.verifiedGameModeReadback,
                        detectedMaxHz = graphics.detectedMaxHz,
                    )
                }
            }
        }

        viewModelScope.launch {
            container.turboManager.turboState.collect { turbo ->
                _uiState.update { prev ->
                    prev.copy(
                        shizukuGpuEnabled = turbo.gpuReliefActive,
                        radioLockMode = turbo.radioMode,
                        turboBusy = turbo.isBusy,
                    )
                }
            }
        }

        viewModelScope.launch {
            container.turboManager.healthSnapshot.collect { health ->
                val isWarning = health.batteryTempC >= THERMAL_GUARD_TRIGGER_C ||
                    health.thermalSeverity == ThermalSeverity.HOT ||
                    health.thermalSeverity == ThermalSeverity.THROTTLING

                _uiState.update { prev ->
                    prev.copy(
                        deviceHealth = DeviceHealthUi(
                            batteryTempC = health.batteryTempC,
                            liveFps = health.liveFps,
                            thermalHeadroom = health.thermalHeadroom,
                            availableRamMb = health.availRamMb,
                            totalRamMb = health.totalRamMb,
                            usedRamMb = health.usedRamMb,
                            ramUsedPercent = health.ramUsedPercent,
                            thermalSeverity = health.thermalSeverity,
                            isThermalWarning = isWarning,
                        ),
                    )
                }

                val snapshot = _uiState.value
                if (snapshot.tunnelState == TunnelDisplayState.CONNECTED && snapshot.shellState.isConnected) {
                    // Fixed performance mode thermal safety:
                    // Revert immediately at >= 41.0°C (or in THERMAL_GUARD); only engage < 40.5°C.
                    if (snapshot.fixedPerformanceActive &&
                        (health.batteryTempC >= THERMAL_GUARD_TRIGGER_C || snapshot.powerMode == PowerMode.THERMAL_GUARD)
                    ) {
                        viewModelScope.launch {
                            container.turboManager.setFixedPerformanceMode(false)
                        }
                    }

                    // Automatic THERMAL_GUARD protection with 3°C hysteresis:
                    // Engage 0.85x render scale when batteryTempC >= 41.0°C;
                    // only restore user's selected scale after cooling to <= 38.0°C.
                    if (snapshot.powerMode == PowerMode.THERMAL_GUARD) {
                        if (health.batteryTempC >= THERMAL_GUARD_TRIGGER_C && !thermalGuardAutoAppliedForBoost) {
                            thermalGuardAutoAppliedForBoost = true
                            triggerThermalGuardAutoRelief(snapshot.targetPackage)
                        } else if (health.batteryTempC > 0f &&
                            health.batteryTempC <= THERMAL_GUARD_RECOVERY_C &&
                            thermalGuardAutoAppliedForBoost
                        ) {
                            thermalGuardAutoAppliedForBoost = false
                            restoreThermalGuardRelief(snapshot.targetPackage, snapshot.gpuDownscale)
                        }
                    }
                }
            }
        }
    }

    private fun observeMatchIntelligence() {
        viewModelScope.launch {
            container.matchCoordinator.phase.collect { phase ->
                _uiState.update { prev ->
                    prev.copy(
                        matchPhase = phase,
                        isAnalyzingMatch = phase == MatchPhase.ANALYZING,
                    )
                }
                applyDynamicWatchdogInterval(_uiState.value.powerMode, phase)
            }
        }

        viewModelScope.launch {
            container.matchCoordinator.liveMatchSeconds.collect { secs ->
                _uiState.update { it.copy(liveMatchSeconds = secs) }
            }
        }

        viewModelScope.launch {
            container.database.matchSessionDao().observeAllSessions().collect { sessions ->
                _uiState.update { prev ->
                    val resolvedSelection = prev.selectedSessionId?.takeIf { selId ->
                        sessions.any { it.id == selId }
                    } ?: sessions.firstOrNull()?.id
                    prev.copy(
                        matchSessions = sessions,
                        selectedSessionId = resolvedSelection,
                    )
                }
            }
        }
    }

    private fun observeHudState() {
        viewModelScope.launch {
            FloatingHudService.isRunning.collect { running ->
                _uiState.update { it.copy(floatingHudEnabled = running) }
            }
        }
    }

    private fun applyDynamicWatchdogInterval(mode: PowerMode, phase: MatchPhase) {
        val intervalMs = when (mode) {
            PowerMode.UNCHAINED -> 300L
            PowerMode.SMART_COMBAT -> if (phase == MatchPhase.IN_MATCH) 300L else 1_500L
            PowerMode.THERMAL_GUARD -> 1_000L
        }
        container.tunnelManager.setWatchdogIntervalMs(intervalMs)
    }

    private fun triggerThermalGuardAutoRelief(targetPackage: String) {
        viewModelScope.launch {
            container.turboManager.setFixedPerformanceMode(false)
            val result = container.deviceTurboController.applyGpuRelief(
                pkg = targetPackage,
                scale = "0.85",
                fpsCap = _uiState.value.fpsCap,
            )
            _uiState.update { prev ->
                prev.copy(
                    thermalGuardTriggered = true,
                    statusMessage = "Thermal Guard (≥41°C): ${result.summary}",
                )
            }
        }
    }

    private fun restoreThermalGuardRelief(targetPackage: String, userSelectedScale: String) {
        viewModelScope.launch {
            val result = container.deviceTurboController.applyGpuRelief(
                pkg = targetPackage,
                scale = userSelectedScale,
                fpsCap = _uiState.value.fpsCap,
            )
            _uiState.update { prev ->
                prev.copy(
                    thermalGuardTriggered = false,
                    statusMessage = "Thermal Guard cooled (≤38°C): ${result.summary}",
                )
            }
        }
    }

    fun prepareVpnIntent(context: Context): Intent? = container.tunnelManager.prepareVpnIntent(context)

    fun setNetworkMode(mode: NetworkMode) {
        viewModelScope.launch {
            container.settingsDataStore.edit { it[KEY_NETWORK_MODE] = mode.name }
            _uiState.update {
                it.copy(
                    networkMode = mode,
                    detourGuardWarning = null,
                    statusMessage = "Network Mode -> ${mode.displayName} (${mode.subtitle})",
                )
            }
        }
    }

    fun dismissDetourWarning() {
        _uiState.update { it.copy(detourGuardWarning = null) }
    }

    fun toggleFirewallWhitelistApp(packageName: String) {
        if (!DeviceTurboController.isValidPackage(packageName)) return
        viewModelScope.launch {
            val current = _uiState.value.firewallWhitelistPackages
            val updated = if (packageName in current) current - packageName else current + packageName
            container.settingsDataStore.edit {
                it[KEY_FIREWALL_WHITELIST] = updated.sorted().joinToString(",")
            }
            _uiState.update {
                it.copy(
                    firewallWhitelistPackages = updated,
                    statusMessage = if (packageName in updated) {
                        "Whitelisted $packageName to bypass Zero-Detour Firewall."
                    } else {
                        "Removed $packageName from Zero-Detour bypass list."
                    },
                )
            }
        }
    }

    fun setPowerMode(mode: PowerMode) {
        viewModelScope.launch {
            container.settingsDataStore.edit { it[KEY_POWER_MODE] = mode.name }
            container.matchCoordinator.activePowerModeLabel = mode.name
            applyDynamicWatchdogInterval(mode, _uiState.value.matchPhase)
            if (mode == PowerMode.THERMAL_GUARD && _uiState.value.fixedPerformanceActive) {
                container.turboManager.setFixedPerformanceMode(false)
            }
            if (mode != PowerMode.THERMAL_GUARD) {
                thermalGuardAutoAppliedForBoost = false
                _uiState.update { it.copy(thermalGuardTriggered = false) }
            }
            _uiState.update {
                it.copy(
                    powerMode = mode,
                    statusMessage = "Power Mode -> ${mode.displayName} (${mode.subtitle})",
                )
            }
        }
    }

    fun startBoost(forceWarpBypassDetourGuard: Boolean = false) {
        val state = _uiState.value
        if (state.tunnelState == TunnelDisplayState.CONNECTING ||
            state.tunnelState == TunnelDisplayState.CONNECTED
        ) {
            return
        }

        viewModelScope.launch {
            thermalGuardAutoAppliedForBoost = false
            _uiState.update { it.copy(detourGuardWarning = null) }

            if (state.networkMode == NetworkMode.ZERO_DETOUR_FIREWALL) {
                startZeroDetourMode(state)
            } else {
                startWarpOrCustomTunnelMode(state, forceWarpBypassDetourGuard)
            }
        }
    }

    private suspend fun startZeroDetourMode(current: NetForgeUiState) {
        _uiState.update {
            it.copy(
                tunnelState = TunnelDisplayState.CONNECTING,
                statusMessage = "Engaging Zero-Detour Firewall (direct carrier route for ${current.targetAppLabel})...",
            )
        }

        val options = BoostOptions(
            targetPackages = listOf(current.targetPackage),
            mtu = 1500,
            unchainedMode = current.powerMode == PowerMode.UNCHAINED,
            enableLowLatencyWifiLock = true,
            enableCellularKeepalive = false,
        )

        val result = container.tunnelManager.startZeroDetourFirewall(
            targetPackage = current.targetPackage,
            whitelistPackages = current.firewallWhitelistPackages.toList(),
            options = options,
        )

        result.fold(
            onSuccess = {
                applyPostBoostEnhancements(current)
                _uiState.update {
                    it.copy(
                        tunnelState = TunnelDisplayState.CONNECTED,
                        statusMessage = "Zero-Detour Firewall UP • 100% direct carrier route for ${current.targetAppLabel}",
                    )
                }
            },
            onFailure = { err ->
                _uiState.update {
                    it.copy(
                        tunnelState = TunnelDisplayState.DISCONNECTED,
                        statusMessage = "Zero-Detour Firewall failed: ${err.message}",
                    )
                }
            },
        )
    }

    private suspend fun startWarpOrCustomTunnelMode(
        current: NetForgeUiState,
        forceBypassDetourGuard: Boolean,
    ) {
        _uiState.update {
            it.copy(
                tunnelState = TunnelDisplayState.CONNECTING,
                statusMessage = "Benchmarking Direct RTT vs. WARP route (Auto-Detour Guard)...",
            )
        }

        val profile = cachedProfile ?: container.warpAccountManager
            .getOrRegisterProfile()
            .getOrElse { err ->
                _uiState.update {
                    it.copy(
                        tunnelState = TunnelDisplayState.DISCONNECTED,
                        statusMessage = "WARP registration failed: ${err.message}",
                    )
                }
                return
            }.also { cachedProfile = it }

        val routes = _uiState.value.topScannedRoutes.ifEmpty {
            val dnsResults = container.endpointScanner.raceDnsServers()
            fastestDns = dnsResults.firstOrNull { it.reachable }?.serverIp ?: "1.1.1.1"
            val scanned = container.endpointScanner.scanTopEndpoints(appContext, topCount = 5)
            _uiState.update { it.copy(topScannedRoutes = scanned) }
            scanned
        }

        // Mandatory Auto-Detour Guard before enabling Cloudflare WARP
        if (!forceBypassDetourGuard && !current.hasCustomManualConf) {
            val (_, directRttMs) = container.localFirewallEngine.benchmarkDirectRtt()
            val bestWarpRttMs = routes.firstOrNull()?.avgRttMs ?: 0.0
            val guard = DetourGuard.evaluate(
                directRttMs = directRttMs,
                warpRttMs = bestWarpRttMs,
                isCustomConf = false,
            )
            if (guard.blocked) {
                _uiState.update {
                    it.copy(
                        tunnelState = TunnelDisplayState.DISCONNECTED,
                        detourGuardWarning = guard,
                        statusMessage = guard.warningMessage,
                    )
                }
                return
            }
        }

        val options = BoostOptions(
            targetPackages = listOf(current.targetPackage),
            mtu = current.mtu,
            unchainedMode = current.powerMode == PowerMode.UNCHAINED,
            enableLowLatencyWifiLock = true,
            enableCellularKeepalive = current.powerMode == PowerMode.UNCHAINED,
        )

        val result = container.tunnelManager.startBoost(
            profile = profile,
            rankedEndpoints = routes,
            fastestDns = fastestDns,
            options = options,
        )

        result.fold(
            onSuccess = { telemetry ->
                applyPostBoostEnhancements(current)
                _uiState.update {
                    it.copy(
                        tunnelState = TunnelDisplayState.CONNECTED,
                        statusMessage = "Tunnel active • ${telemetry.activeEndpoint}",
                    )
                }
            },
            onFailure = { err ->
                _uiState.update {
                    it.copy(
                        tunnelState = TunnelDisplayState.DISCONNECTED,
                        statusMessage = "Boost failed: ${err.message}",
                    )
                }
            },
        )
    }

    private suspend fun applyPostBoostEnhancements(current: NetForgeUiState) {
        applyDynamicWatchdogInterval(current.powerMode, _uiState.value.matchPhase)

        // Apply configured Turbo Engine settings if PrivilegedShellExecutor is connected
        runCatching {
            if (container.shellExecutor.ensureReady(timeoutMs = 2_000L)) {
                // Safe background RAM relief on Boost start (ideal for 4GB devices like Tecno Spark 40)
                container.turboManager.purgeBackgroundRam()

                if (current.gpuDownscale != "1.0" || current.fpsCap != null) {
                    container.deviceTurboController.applyGpuRelief(
                        pkg = current.targetPackage,
                        scale = current.gpuDownscale,
                        fpsCap = current.fpsCap,
                    )
                }
                if (current.angleDriverEnabled) {
                    container.deviceTurboController.setAngleDriverEnabled(
                        pkg = current.targetPackage,
                        enabled = true,
                    )
                }
                if (current.displayClarityLockEnabled) {
                    container.deviceTurboController.applyDisplayClarityLock(
                        context = appContext,
                        enabled = true,
                    )
                }
                val tempC = container.turboManager.healthSnapshot.value.batteryTempC
                if ((current.powerMode == PowerMode.UNCHAINED || current.powerMode == PowerMode.SMART_COMBAT) &&
                    tempC in 1f..FIXED_PERF_MAX_ENABLE_TEMP_C
                ) {
                    container.deviceTurboController.setFixedPerformanceMode(true)
                } else {
                    container.deviceTurboController.setFixedPerformanceMode(false)
                }
                if (current.powerMode == PowerMode.UNCHAINED) {
                    val lockRes = container.turboManager.backgroundLockdownController.engageLockdown(
                        protectedGamePackages = setOf(current.targetPackage) + current.firewallWhitelistPackages,
                    )
                    if (lockRes.lockedPackages.isNotEmpty()) {
                        container.deviceTurboController.recordRestrictedPackagesInBackup(lockRes.lockedPackages)
                    }
                }
                if (current.radioLockMode != CellularRadioMode.AUTO_DEFAULT) {
                    container.turboManager.setCellularRadioMode(current.radioLockMode)
                }
            }
        }

        // Start MatchHeartbeatDetector & BlackBoxRecorder
        runCatching { container.matchHeartbeatDetector.startMonitoring() }

        // Start FloatingHudService if toggle enabled and overlay permission granted
        runCatching {
            if (hudPreferenceEnabled && Settings.canDrawOverlays(appContext)) {
                FloatingHudService.start(appContext)
            }
        }
    }

    fun stopBoost() {
        viewModelScope.launch {
            runCatching { container.performFullBoostCleanup(stopControlService = true) }
            thermalGuardAutoAppliedForBoost = false
            _uiState.update {
                it.copy(
                    tunnelState = TunnelDisplayState.DISCONNECTED,
                    thermalGuardTriggered = false,
                    statusMessage = "Boost disengaged — firewall/tunnel closed & all tweaks restored.",
                )
            }
        }
    }

    fun purgeBackgroundRamAndRefresh() {
        viewModelScope.launch {
            val ramRes = if (container.shellExecutor.isConnected()) {
                container.turboManager.purgeBackgroundRam()
            } else {
                null
            }
            val directPing = container.localFirewallEngine.refreshDirectPingNow()
            val pingPart = if (directPing < 900.0) "Direct RTT ${directPing.toInt()}ms" else "Direct probe refreshed"
            val ramPart = ramRes?.summary ?: "Connect Wireless ADB for RAM purge"
            _uiState.update {
                it.copy(statusMessage = "$pingPart • $ramPart")
            }
        }
    }

    fun panicReroute() {
        if (_uiState.value.tunnelState != TunnelDisplayState.CONNECTED) return
        if (_uiState.value.networkMode == NetworkMode.ZERO_DETOUR_FIREWALL) {
            purgeBackgroundRamAndRefresh()
            return
        }
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    tunnelState = TunnelDisplayState.REROUTING,
                    statusMessage = "Executing instant route swap...",
                )
            }
            val result = container.tunnelManager.panicReroute()
            _uiState.update { prev ->
                prev.copy(
                    tunnelState = if (container.tunnelManager.telemetry.value.state == Tunnel.State.UP) {
                        TunnelDisplayState.CONNECTED
                    } else {
                        TunnelDisplayState.DISCONNECTED
                    },
                    statusMessage = result.fold(
                        onSuccess = { ep -> "Hot-swapped to $ep" },
                        onFailure = { err -> "Swap failed: ${err.message}" },
                    ),
                )
            }
        }
    }

    fun scanFastestRoutes() {
        if (_uiState.value.isScanningRoutes) return
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isScanningRoutes = true,
                    statusMessage = "Racing DNS & probing 25 WARP Anycast routes...",
                )
            }
            try {
                val dns = container.endpointScanner.raceDnsServers()
                fastestDns = dns.firstOrNull { it.reachable }?.serverIp ?: "1.1.1.1"
                val topRoutes = container.endpointScanner.scanTopEndpoints(appContext, topCount = 5)
                val best = topRoutes.firstOrNull()
                _uiState.update {
                    it.copy(
                        topScannedRoutes = topRoutes,
                        isScanningRoutes = false,
                        statusMessage = if (best != null) {
                            "Top route: ${best.endpoint} (${best.avgRttMs.toInt()}ms • Trust ${best.trustScore})"
                        } else {
                            "No reachable WARP endpoints found."
                        },
                    )
                }
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        isScanningRoutes = false,
                        statusMessage = "Route scan error: ${t.message}",
                    )
                }
            }
        }
    }

    fun selectRoute(endpoint: ScannedEndpoint) {
        viewModelScope.launch {
            _uiState.update { prev ->
                val reordered = listOf(endpoint) + prev.topScannedRoutes.filterNot { it.endpoint == endpoint.endpoint }
                prev.copy(topScannedRoutes = reordered)
            }

            if (_uiState.value.tunnelState == TunnelDisplayState.CONNECTED &&
                _uiState.value.networkMode == NetworkMode.CUSTOM_TUNNEL_WARP
            ) {
                _uiState.update { it.copy(tunnelState = TunnelDisplayState.REROUTING) }
                val res = container.tunnelManager.selectEndpoint(endpoint)
                _uiState.update { prev ->
                    prev.copy(
                        tunnelState = if (container.tunnelManager.telemetry.value.state == Tunnel.State.UP) {
                            TunnelDisplayState.CONNECTED
                        } else {
                            TunnelDisplayState.DISCONNECTED
                        },
                        statusMessage = res.fold(
                            onSuccess = { ep -> "Switched active route to $ep" },
                            onFailure = { err -> "Route switch failed: ${err.message}" },
                        ),
                    )
                }
            } else {
                _uiState.update {
                    it.copy(statusMessage = "Pinned ${endpoint.endpoint} as primary WARP route.")
                }
            }
        }
    }

    // Pillar 2: Built-In Wireless ADB Pairing & Reconnect
    fun startWirelessAdbPairing(context: Context) {
        container.turboManager.startWirelessAdbPairing()
        _uiState.update {
            it.copy(
                statusMessage = "Pairing notification active — open Wireless Debugging -> Pair device with pairing code.",
            )
        }
        runCatching {
            val devIntent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(devIntent)
        }
    }

    fun reconnectWirelessAdb() {
        viewModelScope.launch {
            _uiState.update { it.copy(statusMessage = "Connecting to Built-In Wireless ADB...") }
            val msg = container.turboManager.reconnectWirelessAdb()
            _uiState.update { it.copy(statusMessage = msg) }
        }
    }

    fun pairWirelessAdbManual(portText: String, code: String) {
        val port = portText.trim().toIntOrNull()
        val cleanCode = code.filter { it.isDigit() }
        if (port == null || port !in 1..65535) {
            _uiState.update { it.copy(statusMessage = "Invalid Wireless ADB pairing port (enter 1–65535).") }
            return
        }
        if (cleanCode.length != 6) {
            _uiState.update { it.copy(statusMessage = "Invalid Wireless ADB pairing code (enter 6 digits).") }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(statusMessage = "Pairing manually with Wireless ADB on 127.0.0.1:$port...") }
            val result = container.builtInAdbManager.pairAndConnect("127.0.0.1", port, cleanCode)
            _uiState.update {
                it.copy(
                    statusMessage = result.fold(
                        onSuccess = { msg -> msg },
                        onFailure = { err -> "Manual pairing failed: ${err.message}" },
                    ),
                )
            }
        }
    }

    fun toggleShizukuGpuRelief(enable: Boolean) {
        viewModelScope.launch {
            val state = _uiState.value
            val targetPkg = state.targetPackage
            val currentlyActive = container.turboManager.gpuReliefController.isActive()
            val result = if (enable && !currentlyActive) {
                container.turboManager.toggleGpuRelief(targetPkg)
            } else if (!enable && currentlyActive) {
                container.turboManager.toggleGpuRelief(targetPkg)
            } else {
                null
            }
            if (state.shellState.isConnected) {
                val targetScale = if (enable) state.gpuDownscale else "1.0"
                if (enable && (targetScale != "1.0" || state.fpsCap != null)) {
                    container.deviceTurboController.applyGpuRelief(targetPkg, targetScale, state.fpsCap)
                } else if (!enable) {
                    container.deviceTurboController.applyGpuRelief(targetPkg, "1.0", null)
                }
            }
            val nowActive = container.turboManager.gpuReliefController.isActive()
            container.settingsDataStore.edit { it[KEY_SHIZUKU_GPU_ENABLED] = nowActive }
            _uiState.update { prev ->
                prev.copy(
                    shizukuGpuEnabled = nowActive,
                    statusMessage = result?.summary ?: prev.statusMessage,
                )
            }
        }
    }

    fun setGpuDownscale(scale: String) {
        if (!DeviceTurboController.isValidRenderScale(scale)) return
        viewModelScope.launch {
            container.settingsDataStore.edit { it[KEY_GPU_DOWNSCALE] = scale }
            _uiState.update { it.copy(gpuDownscale = scale) }
            if (_uiState.value.shellState.isConnected) {
                val res = container.deviceTurboController.applyGpuRelief(
                    pkg = _uiState.value.targetPackage,
                    scale = scale,
                    fpsCap = _uiState.value.fpsCap,
                )
                _uiState.update { it.copy(statusMessage = res.summary) }
            } else {
                _uiState.update {
                    it.copy(statusMessage = "Render scale ${scale}x saved — applies once Built-In Turbo connects.")
                }
            }
        }
    }

    fun setFpsCap(cap: Int?) {
        val safeCap = DeviceTurboController.sanitizeFpsCap(cap)
        viewModelScope.launch {
            container.settingsDataStore.edit { it[KEY_FPS_CAP] = safeCap ?: 0 }
            _uiState.update { it.copy(fpsCap = safeCap) }
            if (_uiState.value.shellState.isConnected) {
                val res = container.deviceTurboController.applyGpuRelief(
                    pkg = _uiState.value.targetPackage,
                    scale = _uiState.value.gpuDownscale,
                    fpsCap = safeCap,
                )
                _uiState.update { it.copy(statusMessage = res.summary) }
            } else {
                val capLabel = safeCap?.let { "${it} FPS cap" } ?: "Auto FPS"
                _uiState.update {
                    it.copy(statusMessage = "$capLabel saved — applies once Built-In Turbo connects.")
                }
            }
        }
    }

    fun setAngleDriverEnabled(enabled: Boolean) {
        viewModelScope.launch {
            container.settingsDataStore.edit { it[KEY_ANGLE_DRIVER_ENABLED] = enabled }
            _uiState.update { it.copy(angleDriverEnabled = enabled) }
            val state = _uiState.value
            if (state.shellState.isConnected &&
                (state.tunnelState == TunnelDisplayState.CONNECTED || !enabled)
            ) {
                val res = container.deviceTurboController.setAngleDriverEnabled(
                    pkg = state.targetPackage,
                    enabled = enabled,
                )
                _uiState.update { it.copy(statusMessage = res.summary) }
            } else {
                _uiState.update {
                    it.copy(
                        statusMessage = if (enabled) {
                            "ANGLE-on-Vulkan enabled — engages on Boost when Built-In Turbo is connected."
                        } else {
                            "ANGLE-on-Vulkan disabled."
                        },
                    )
                }
            }
        }
    }

    fun setDisplayClarityLockEnabled(enabled: Boolean) {
        viewModelScope.launch {
            container.settingsDataStore.edit { it[KEY_DISPLAY_CLARITY_LOCK_ENABLED] = enabled }
            _uiState.update { it.copy(displayClarityLockEnabled = enabled) }
            val state = _uiState.value
            if (state.shellState.isConnected &&
                (state.tunnelState == TunnelDisplayState.CONNECTED || !enabled)
            ) {
                val res = container.deviceTurboController.applyDisplayClarityLock(
                    context = appContext,
                    enabled = enabled,
                )
                _uiState.update { it.copy(statusMessage = res.summary) }
            } else {
                _uiState.update {
                    it.copy(
                        statusMessage = if (enabled) {
                            "Max-Hz & Zero-Anim Clarity Lock enabled — engages on Boost when Built-In Turbo is connected."
                        } else {
                            "Max-Hz & Zero-Anim Clarity Lock disabled."
                        },
                    )
                }
            }
        }
    }

    fun warmupGameShaders() {
        if (_uiState.value.isWarmingShaders) return
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isWarmingShaders = true,
                    shaderWarmupStatus = "Warming AOT shaders (speed-profile -f)...",
                )
            }
            val result = container.deviceTurboController.warmupGameShaders(_uiState.value.targetPackage)
            _uiState.update {
                it.copy(
                    isWarmingShaders = false,
                    shaderWarmupStatus = result.message,
                    statusMessage = result.message,
                )
            }
        }
    }

    fun clearLastCrashLog() {
        NetForgeCrashHandler.clearLastCrashLog(appContext)
        _uiState.update {
            it.copy(
                lastCrashLog = null,
                statusMessage = "Crash log cleared.",
            )
        }
    }

    fun requestShizukuPermission() {
        viewModelScope.launch {
            val msg = container.turboManager.connectShizuku()
            _uiState.update { it.copy(statusMessage = msg) }
        }
    }

    fun setRadioLockMode(mode: CellularRadioMode) {
        viewModelScope.launch {
            val res = container.turboManager.setCellularRadioMode(mode)
            val currentMode = container.turboManager.cellularRadioController.currentMode()
            container.settingsDataStore.edit { it[KEY_RADIO_LOCK_MODE] = currentMode.name }
            _uiState.update {
                it.copy(
                    radioLockMode = currentMode,
                    statusMessage = res.summary,
                )
            }
        }
    }

    fun openRadioInfo(context: Context) {
        val msg = container.turboManager.openRadioInfo(context)
        _uiState.update { it.copy(statusMessage = msg) }
    }

    fun toggleFloatingHud(enable: Boolean): Boolean {
        if (!enable) {
            pendingHudAfterOverlayGrant = false
            FloatingHudService.stop(appContext)
            viewModelScope.launch {
                container.settingsDataStore.edit { it[KEY_FLOATING_HUD_ENABLED] = false }
            }
            _uiState.update {
                it.copy(
                    floatingHudEnabled = false,
                    statusMessage = "Floating Pit-Wall HUD hidden.",
                )
            }
            return false
        }

        if (!Settings.canDrawOverlays(appContext)) {
            pendingHudAfterOverlayGrant = true
            _uiState.update {
                it.copy(statusMessage = "Grant 'Display over other apps' permission to enable Pit-Wall HUD.")
            }
            return true
        }

        val started = FloatingHudService.start(appContext)
        viewModelScope.launch {
            container.settingsDataStore.edit { it[KEY_FLOATING_HUD_ENABLED] = started }
        }
        _uiState.update {
            it.copy(
                floatingHudEnabled = started,
                statusMessage = if (started) "Floating Pit-Wall HUD active (auto-hides inside NetForge)." else "Overlay permission required.",
            )
        }
        return false
    }

    fun onOverlayPermissionReturned() {
        val granted = Settings.canDrawOverlays(appContext)
        if (granted && pendingHudAfterOverlayGrant) {
            pendingHudAfterOverlayGrant = false
            toggleFloatingHud(true)
        } else if (!granted) {
            pendingHudAfterOverlayGrant = false
            _uiState.update {
                it.copy(
                    floatingHudEnabled = false,
                    statusMessage = "Overlay permission not granted.",
                )
            }
        }
    }

    fun setTargetGame(packageName: String, label: String) {
        viewModelScope.launch {
            container.settingsDataStore.edit { prefs ->
                prefs[KEY_TARGET_PACKAGE] = packageName
                prefs[KEY_TARGET_APP_LABEL] = label
            }
            container.turboManager.setTargetGamePackage(packageName)
            _uiState.update {
                it.copy(
                    targetPackage = packageName,
                    targetAppLabel = label,
                    statusMessage = "Target game set to $label ($packageName)",
                )
            }
        }
    }

    fun setMtu(mtu: Int) {
        val clamped = mtu.coerceIn(MIN_MTU, MAX_MTU)
        viewModelScope.launch {
            container.settingsDataStore.edit { it[KEY_MTU] = clamped }
            _uiState.update { it.copy(mtu = clamped) }
        }
    }

    fun saveAndTestGroqAi(apiKey: String, model: String) {
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    groqApiKey = apiKey.trim(),
                    groqModel = model,
                    isTestingAi = true,
                    aiTestResult = "Testing Groq API...",
                )
            }
            val result = container.groqCoachClient.testConnection(apiKey, model)
            _uiState.update {
                it.copy(
                    isTestingAi = false,
                    aiTestResult = result.fold(
                        onSuccess = { msg -> "PASS • $msg" },
                        onFailure = { err -> "ERROR • ${err.message}" },
                    ),
                )
            }
        }
    }

    fun reregisterFreeWarp() {
        viewModelScope.launch {
            _uiState.update { it.copy(warpStatusMessage = "Re-registering free Cloudflare WARP profile...") }
            val result = container.warpAccountManager.getOrRegisterProfile(forceReregister = true)
            result.fold(
                onSuccess = { profile ->
                    cachedProfile = profile
                    container.settingsDataStore.edit { it[KEY_HAS_MANUAL_CONF] = false }
                    _uiState.update {
                        it.copy(
                            hasCustomManualConf = false,
                            warpStatusMessage = "WARP ready • Client IP ${profile.clientV4}",
                            statusMessage = "Free WARP profile refreshed (${profile.clientV4}).",
                        )
                    }
                },
                onFailure = { err ->
                    _uiState.update {
                        it.copy(warpStatusMessage = "WARP registration failed: ${err.message}")
                    }
                },
            )
        }
    }

    fun importManualWireGuardConf(rawConfig: String) {
        viewModelScope.launch {
            val result = container.warpAccountManager.importManualWireGuardConf(rawConfig)
            result.fold(
                onSuccess = { profile ->
                    cachedProfile = profile
                    container.settingsDataStore.edit { it[KEY_HAS_MANUAL_CONF] = true }
                    _uiState.update {
                        it.copy(
                            hasCustomManualConf = true,
                            detourGuardWarning = null,
                            warpStatusMessage = "Imported manual WireGuard profile (${profile.clientV4} -> ${profile.defaultEndpointHost}:${profile.defaultEndpointPort})",
                            statusMessage = "Manual WireGuard .conf imported.",
                        )
                    }
                },
                onFailure = { err ->
                    _uiState.update {
                        it.copy(warpStatusMessage = "Import failed: ${err.message}")
                    }
                },
            )
        }
    }

    fun analyzeNow() {
        if (_uiState.value.isAnalyzingMatch) return
        viewModelScope.launch {
            _uiState.update { it.copy(isAnalyzingMatch = true) }
            try {
                val saved = container.matchCoordinator.simulateMatchSummary()
                if (saved != null) {
                    _uiState.update { it.copy(selectedSessionId = saved.id) }
                }
            } finally {
                _uiState.update { it.copy(isAnalyzingMatch = false) }
            }
        }
    }

    fun selectMatchSession(sessionId: Long) {
        _uiState.update { it.copy(selectedSessionId = sessionId) }
    }

    fun deleteMatchSession(sessionId: Long) {
        viewModelScope.launch {
            runCatching {
                container.database.matchSessionDao().deleteById(sessionId)
            }
            _uiState.update { it.copy(statusMessage = "Deleted match session #$sessionId.") }
        }
    }

    fun clearAllMatchSessions() {
        viewModelScope.launch {
            runCatching {
                container.database.matchSessionDao().deleteAll()
            }
            _uiState.update {
                it.copy(
                    selectedSessionId = null,
                    statusMessage = "Cleared all match history.",
                )
            }
        }
    }

    fun refreshSystemStatuses() {
        container.shizukuBridge.refreshStatus()
        _uiState.update {
            it.copy(
                isBatteryUnrestricted = checkBatteryUnrestricted(),
                detectedMaxHz = DeviceTurboController.detectMaxRefreshRateHz(appContext),
                lastCrashLog = NetForgeCrashHandler.readLastCrashLog(appContext),
            )
        }
    }

    fun dismissBatteryBanner() {
        _uiState.update { it.copy(isBatteryBannerDismissed = true) }
    }

    suspend fun loadLaunchableApps(): List<InstalledAppInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val pm = appContext.packageManager
            val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(launcherIntent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(launcherIntent, 0)
            }
            resolved
                .mapNotNull { info ->
                    val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
                    val label = info.loadLabel(pm)?.toString()?.trim().orEmpty().ifBlank { pkg }
                    InstalledAppInfo(packageName = pkg, label = label)
                }
                .distinctBy { it.packageName }
                .sortedWith(
                    compareByDescending<InstalledAppInfo> {
                        it.packageName == BoostOptions.DEFAULT_GAME_PACKAGE
                    }.thenBy { it.label.lowercase() },
                )
        }.getOrDefault(
            listOf(
                InstalledAppInfo(
                    packageName = BoostOptions.DEFAULT_GAME_PACKAGE,
                    label = DEFAULT_GAME_LABEL,
                ),
            ),
        )
    }

    private fun resolveAppLabel(packageName: String): String {
        if (packageName == BoostOptions.DEFAULT_GAME_PACKAGE) return DEFAULT_GAME_LABEL
        return runCatching {
            val pm = appContext.packageManager
            val appInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(packageName, 0)
            }
            pm.getApplicationLabel(appInfo).toString()
        }.getOrDefault(packageName.substringAfterLast('.').replaceFirstChar { it.uppercase() })
    }

    private fun checkBatteryUnrestricted(): Boolean {
        return runCatching {
            val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.isIgnoringBatteryOptimizations(appContext.packageName) ?: true
        }.getOrDefault(true)
    }

    companion object {
        const val DEFAULT_GAME_LABEL = "COD Mobile"
        const val MIN_MTU = 1280
        const val MAX_MTU = 1420
        private const val MAX_JITTER_HISTORY = 20
        private const val FIXED_PERF_MAX_ENABLE_TEMP_C = 40.4f
        private const val THERMAL_GUARD_TRIGGER_C = 41.0f
        private const val THERMAL_GUARD_RECOVERY_C = 38.0f

        val COMMON_VOICE_APPS = listOf(
            "com.discord" to "Discord",
            "com.whatsapp" to "WhatsApp",
            "org.telegram.messenger" to "Telegram",
        )

        val GROQ_MODELS = listOf(
            "llama-3.3-70b-versatile",
            "llama-3.1-8b-instant",
            "openai/gpt-oss-20b",
        )

        private val KEY_NETWORK_MODE = stringPreferencesKey("network_mode")
        private val KEY_FIREWALL_WHITELIST = stringPreferencesKey("firewall_whitelist")
        private val KEY_POWER_MODE = stringPreferencesKey("power_mode")
        private val KEY_TARGET_PACKAGE = stringPreferencesKey("target_package")
        private val KEY_TARGET_APP_LABEL = stringPreferencesKey("target_app_label")
        private val KEY_GPU_DOWNSCALE = stringPreferencesKey("gpu_downscale")
        private val KEY_FPS_CAP = intPreferencesKey("fps_cap")
        private val KEY_SHIZUKU_GPU_ENABLED = booleanPreferencesKey("shizuku_gpu_enabled")
        private val KEY_ANGLE_DRIVER_ENABLED = booleanPreferencesKey("angle_driver_enabled")
        private val KEY_DISPLAY_CLARITY_LOCK_ENABLED = booleanPreferencesKey("display_clarity_lock_enabled")
        private val KEY_RADIO_LOCK_MODE = stringPreferencesKey("radio_lock_mode")
        private val KEY_FLOATING_HUD_ENABLED = booleanPreferencesKey("floating_hud_enabled")
        private val KEY_MTU = intPreferencesKey("mtu")
        private val KEY_HAS_MANUAL_CONF = booleanPreferencesKey("has_manual_conf")
    }
}
