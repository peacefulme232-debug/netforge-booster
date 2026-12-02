package com.netforge.booster.net

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.netforge.booster.AppContainer
import com.netforge.booster.MainActivity
import com.netforge.booster.NetForgeApp
import com.netforge.booster.R
import com.wireguard.android.backend.Tunnel
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

enum class PhysicalTransport {
    WIFI,
    CELLULAR,
    OTHER,
}

data class PhysicalNetworkSignature(
    val networkHandle: Long,
    val transport: PhysicalTransport,
)

/**
 * Pure, JVM-testable anti-loop physical network change filter.
 * - Rejects VPN networks (requires isNotVpn == true) and unvalidated/non-internet networks.
 * - Ignores the initial callback fired immediately upon NetworkCallback registration.
 * - Deduplicates repeated callbacks for the same active physical network signature.
 * - Returns true ONLY when a genuine physical network or transport change occurs.
 */
class PhysicalNetworkChangeFilter {
    private var initialObserved = false
    private var lastSignature: PhysicalNetworkSignature? = null

    @Synchronized
    fun evaluateEvent(
        hasInternet: Boolean,
        isNotVpn: Boolean,
        isValidated: Boolean,
        signature: PhysicalNetworkSignature,
    ): Boolean {
        if (!hasInternet || !isNotVpn || !isValidated) {
            return false
        }
        if (!initialObserved) {
            initialObserved = true
            lastSignature = signature
            return false
        }
        if (signature == lastSignature) {
            return false
        }
        lastSignature = signature
        return true
    }

    @Synchronized
    fun reset() {
        initialObserved = false
        lastSignature = null
    }
}

class NetForgeControlService : Service() {

    private val exceptionHandler = CoroutineExceptionHandler { _, _ -> }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)

    private var appContainer: AppContainer? = null
    private lateinit var tunnelManager: NetForgeTunnelManager
    private var connectivityManager: ConnectivityManager? = null

    private val networkFilter = PhysicalNetworkChangeFilter()
    private var networkCallbackRegistered = false
    private var debounceHealJob: Job? = null

    @Volatile
    private var stoppedCleanly = false

    private val physicalNetworkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val caps = runCatching { connectivityManager?.getNetworkCapabilities(network) }.getOrNull()
            if (caps != null) {
                handleNetworkCapabilities(network, caps)
            }
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            handleNetworkCapabilities(network, networkCapabilities)
        }
    }

    override fun onCreate() {
        super.onCreate()
        appContainer = (application as? NetForgeApp)?.container
        tunnelManager = appContainer?.tunnelManager ?: NetForgeTunnelManager.getInstance(applicationContext)
        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        ensureNotificationChannel()
        registerAntiLoopNetworkCallback()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            if (!tunnelManager.isBoostActive()) {
                stoppedCleanly = true
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return START_NOT_STICKY
        }

        when (intent.action) {
            ACTION_STOP -> {
                stoppedCleanly = true
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_STOP_FROM_NOTIFICATION -> {
                stoppedCleanly = true
                runFullCleanup()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PANIC_REROUTE -> {
                serviceScope.launch {
                    runCatching { tunnelManager.panicReroute() }
                }
            }
            ACTION_UPDATE_STATUS -> {
                val endpoint = intent.getStringExtra(EXTRA_ENDPOINT).orEmpty()
                val notification = buildNotification(endpoint)
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTIFICATION_ID, notification)
            }
            else -> {
                stoppedCleanly = false
                val endpoint = intent.getStringExtra(EXTRA_ENDPOINT).orEmpty()
                val notification = buildNotification(endpoint)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        runCatching {
            stoppedCleanly = true
            runFullCleanup()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        runCatching { unregisterAntiLoopNetworkCallback() }
        runCatching { debounceHealJob?.cancel() }
        if (!stoppedCleanly) {
            runCatching { runFullCleanup() }
        }
        runCatching { serviceScope.cancel() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun registerAntiLoopNetworkCallback() {
        if (networkCallbackRegistered) return
        val cm = connectivityManager ?: return
        runCatching {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            networkFilter.reset()
            cm.registerNetworkCallback(request, physicalNetworkCallback)
            networkCallbackRegistered = true
        }
    }

    private fun unregisterAntiLoopNetworkCallback() {
        if (!networkCallbackRegistered) return
        networkCallbackRegistered = false
        runCatching {
            connectivityManager?.unregisterNetworkCallback(physicalNetworkCallback)
        }
    }

    private fun handleNetworkCapabilities(network: Network, caps: NetworkCapabilities) {
        val activeNetwork = connectivityManager?.activeNetwork
        if (activeNetwork != null && network != activeNetwork) {
            return
        }
        val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val isNotVpn = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        val isValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        val transport = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> PhysicalTransport.WIFI
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> PhysicalTransport.CELLULAR
            else -> PhysicalTransport.OTHER
        }
        val signature = PhysicalNetworkSignature(
            networkHandle = network.networkHandle,
            transport = transport,
        )

        val shouldHeal = networkFilter.evaluateEvent(
            hasInternet = hasInternet,
            isNotVpn = isNotVpn,
            isValidated = isValidated,
            signature = signature,
        )
        if (!shouldHeal) return

        debounceHealJob?.cancel()
        debounceHealJob = serviceScope.launch {
            delay(NETWORK_CHANGE_DEBOUNCE_MS)
            if (tunnelManager.tunnel.state.value == Tunnel.State.UP) {
                runCatching { tunnelManager.healTunnelOnNetworkChange() }
            }
        }
    }

    private fun runFullCleanup() {
        runCatching {
            val container = appContainer
            if (container != null) {
                container.launchFullBoostCleanup(stopControlService = false)
            } else {
                CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler).launch {
                    runCatching { tunnelManager.stopBoost(stopControlService = false) }
                }
            }
        }
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "NetForge Tunnel Control",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Active WireGuard split-tunnel and route watchdog status"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(activeEndpoint: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val panicIntent = Intent(this, NetForgeControlService::class.java).apply {
            action = ACTION_PANIC_REROUTE
        }
        val panicPendingIntent = PendingIntent.getService(
            this,
            1,
            panicIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = Intent(this, NetForgeControlService::class.java).apply {
            action = ACTION_STOP_FROM_NOTIFICATION
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            2,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val contentText = if (activeEndpoint.isNotBlank()) {
            "Split-tunnel active • $activeEndpoint"
        } else {
            "WireGuard split-tunnel watchdog active"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("NetForge Core Active")
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentPendingIntent)
            .addAction(0, "Panic Swap", panicPendingIntent)
            .addAction(0, "Stop Boost", stopPendingIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "netforge_control_channel"
        private const val NOTIFICATION_ID = 4201
        const val NETWORK_CHANGE_DEBOUNCE_MS = 1_500L

        const val ACTION_START = "com.netforge.booster.action.START"
        const val ACTION_STOP = "com.netforge.booster.action.STOP"
        const val ACTION_STOP_FROM_NOTIFICATION = "com.netforge.booster.action.STOP_FROM_NOTIFICATION"
        const val ACTION_UPDATE_STATUS = "com.netforge.booster.action.UPDATE_STATUS"
        const val ACTION_PANIC_REROUTE = "com.netforge.booster.action.PANIC_REROUTE"
        const val EXTRA_ENDPOINT = "extra_endpoint"

        fun start(context: Context, activeEndpoint: String) {
            val intent = Intent(context, NetForgeControlService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_ENDPOINT, activeEndpoint)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun updateStatus(context: Context, activeEndpoint: String) {
            val intent = Intent(context, NetForgeControlService::class.java).apply {
                action = ACTION_UPDATE_STATUS
                putExtra(EXTRA_ENDPOINT, activeEndpoint)
            }
            runCatching { context.startService(intent) }
        }

        fun stop(context: Context) {
            val intent = Intent(context, NetForgeControlService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }
    }
}
