package com.netforge.booster

import android.app.Application
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore
import com.netforge.booster.ai.BlackBoxRecorder
import com.netforge.booster.ai.GroqCoachClient
import com.netforge.booster.ai.MatchHeartbeatDetector
import com.netforge.booster.ai.MatchIntelligenceCoordinator
import com.netforge.booster.data.NetForgeDatabase
import com.netforge.booster.hud.FloatingHudService
import com.netforge.booster.net.EndpointScanner
import com.netforge.booster.net.NetForgeTunnelManager
import com.netforge.booster.net.WarpAccountManager
import com.netforge.booster.turbo.DeviceTurboController
import com.netforge.booster.turbo.ShizukuBridge
import com.netforge.booster.turbo.TurboEngineManager
import com.netforge.booster.util.NetForgeCrashHandler
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val Context.netForgeSettingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "netforge_settings",
)

/**
 * Thread-safe application-wide singleton dependency container.
 * Ensures MainActivity, NetForgeViewModel, NetForgeControlService, and FloatingHudService
 * all share the exact same database, DataStore, tunnel, Shizuku turbo, and AI coach instances.
 */
class AppContainer(context: Context) {
    private val appContext = context.applicationContext

    private val exceptionHandler = CoroutineExceptionHandler { _, _ -> }
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)
    private val cleanupMutex = Mutex()

    val database: NetForgeDatabase by lazy {
        NetForgeDatabase.getInstance(appContext)
    }

    val settingsDataStore: DataStore<Preferences> by lazy {
        appContext.netForgeSettingsDataStore
    }

    val tunnelManager: NetForgeTunnelManager by lazy {
        NetForgeTunnelManager.getInstance(appContext)
    }

    val warpAccountManager: WarpAccountManager
        get() = tunnelManager.warpAccountManager

    val endpointScanner: EndpointScanner
        get() = tunnelManager.endpointScanner

    val turboManager: TurboEngineManager by lazy {
        TurboEngineManager.getInstance(appContext)
    }

    val shizukuBridge: ShizukuBridge
        get() = turboManager.shizukuBridge

    val deviceTurboController: DeviceTurboController
        get() = turboManager.deviceTurboController

    val matchCoordinator: MatchIntelligenceCoordinator by lazy {
        MatchIntelligenceCoordinator.getInstance(appContext)
    }

    val matchHeartbeatDetector: MatchHeartbeatDetector
        get() = matchCoordinator.detector

    val blackBoxRecorder: BlackBoxRecorder
        get() = matchCoordinator.blackBoxRecorder

    val groqCoachClient: GroqCoachClient
        get() = matchCoordinator.groqCoachClient

    /**
     * Full idempotent Boost teardown executed inside runCatching in deterministic order:
     * 1. Stop FloatingHudService
     * 2. Finalize any active BlackBoxRecorder session
     * 3. Stop MatchHeartbeatDetector
     * 4. Release WifiLock
     * 5. Restore all Shizuku graphics/driver/display/standby tweaks (deleting shizuku_tweak_backup.json)
     * 6. Cleanly bring down GoBackend
     */
    suspend fun performFullBoostCleanup(stopControlService: Boolean = true) {
        cleanupMutex.withLock {
            runCatching { FloatingHudService.stop(appContext) }
            runCatching { matchCoordinator.finalizeIfRecording() }
            runCatching { matchHeartbeatDetector.stopMonitoring() }
            runCatching { tunnelManager.releaseWifiLock() }
            runCatching { turboManager.restoreAll() }
            runCatching { tunnelManager.stopBoost(stopControlService = stopControlService) }
        }
    }

    fun launchFullBoostCleanup(stopControlService: Boolean = true) {
        appScope.launch {
            performFullBoostCleanup(stopControlService = stopControlService)
        }
    }
}

class NetForgeApp : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        NetForgeCrashHandler.install(applicationContext)
        container = AppContainer(applicationContext)
    }
}
