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
import com.netforge.booster.net.EndpointScanner
import com.netforge.booster.net.NetForgeTunnelManager
import com.netforge.booster.net.WarpAccountManager
import com.netforge.booster.turbo.ShizukuBridge
import com.netforge.booster.turbo.TurboEngineManager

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

    val matchCoordinator: MatchIntelligenceCoordinator by lazy {
        MatchIntelligenceCoordinator.getInstance(appContext)
    }

    val matchHeartbeatDetector: MatchHeartbeatDetector
        get() = matchCoordinator.detector

    val blackBoxRecorder: BlackBoxRecorder
        get() = matchCoordinator.blackBoxRecorder

    val groqCoachClient: GroqCoachClient
        get() = matchCoordinator.groqCoachClient
}

class NetForgeApp : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(applicationContext)
    }
}
