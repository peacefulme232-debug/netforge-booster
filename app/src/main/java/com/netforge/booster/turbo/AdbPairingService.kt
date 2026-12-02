package com.netforge.booster.turbo

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.netforge.booster.MainActivity
import com.netforge.booster.R
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Foreground service that discovers Android's loopback Wireless Debugging mDNS
 * services (`_adb-tls-pairing._tcp` and `_adb-tls-connect._tcp`) and posts a
 * persistent notification with an inline RemoteInput field so the user can enter
 * the 6-digit pairing code directly from the notification shade without closing
 * Developer Options -> Wireless Debugging.
 */
class AdbPairingService : Service() {

    private val exceptionHandler = CoroutineExceptionHandler { _, _ -> }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)

    private lateinit var adbManager: BuiltInAdbManager
    private var nsdManager: NsdManager? = null

    @Volatile
    private var discoveredPairingHost: String? = null

    @Volatile
    private var discoveredPairingPort: Int? = null

    @Volatile
    private var pairingDiscoveryActive = false

    @Volatile
    private var connectDiscoveryActive = false

    private val pairingDiscoveryListener = object : NsdManager.DiscoveryListener {
        override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
            pairingDiscoveryActive = false
        }

        override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {
            pairingDiscoveryActive = false
        }

        override fun onDiscoveryStarted(serviceType: String?) {
            pairingDiscoveryActive = true
        }

        override fun onDiscoveryStopped(serviceType: String?) {
            pairingDiscoveryActive = false
        }

        override fun onServiceFound(serviceInfo: NsdServiceInfo?) {
            val info = serviceInfo ?: return
            resolveNsdService(info) { host, port ->
                discoveredPairingHost = host
                discoveredPairingPort = port
                adbManager.onPairingServiceStateChanged(
                    active = true,
                    host = host,
                    port = port,
                    message = "Pairing service found ($host:$port). Enter 6-digit code in notification!",
                )
                updateNotification(
                    title = "Pairing Service Ready (Port $port)",
                    text = "Tap 'Enter Code' below and type the 6-digit Wireless Debugging code.",
                    includeReplyAction = true,
                )
            }
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo?) {
            // Keep last discovered port until replaced or service stops.
        }
    }

    private val connectDiscoveryListener = object : NsdManager.DiscoveryListener {
        override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
            connectDiscoveryActive = false
        }

        override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {
            connectDiscoveryActive = false
        }

        override fun onDiscoveryStarted(serviceType: String?) {
            connectDiscoveryActive = true
        }

        override fun onDiscoveryStopped(serviceType: String?) {
            connectDiscoveryActive = false
        }

        override fun onServiceFound(serviceInfo: NsdServiceInfo?) {
            val info = serviceInfo ?: return
            resolveNsdService(info) { host, port ->
                adbManager.onConnectServiceDiscovered(host, port)
            }
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo?) = Unit
    }

    override fun onCreate() {
        super.onCreate()
        adbManager = BuiltInAdbManager.getInstance(applicationContext)
        nsdManager = getSystemService(Context.NSD_SERVICE) as? NsdManager
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopDiscovery()
                adbManager.onPairingServiceStateChanged(active = false)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_SUBMIT_CODE -> {
                val remoteResults = RemoteInput.getResultsFromIntent(intent)
                val code = remoteResults?.getCharSequence(KEY_PAIRING_CODE)?.toString().orEmpty()
                handleSubmittedPairingCode(code)
                return START_NOT_STICKY
            }

            else -> {
                val notification = buildPairingNotification(
                    title = "NetForge Wireless ADB Pairing",
                    text = "Open Developer Options -> Wireless Debugging -> Pair device with pairing code.",
                    includeReplyAction = true,
                )
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    } else {
                        0
                    },
                )
                adbManager.onPairingServiceStateChanged(
                    active = true,
                    message = "Scanning for Wireless Debugging pairing service... Open Pair device with pairing code.",
                )
                startDiscovery()
                return START_STICKY
            }
        }
    }

    override fun onDestroy() {
        stopDiscovery()
        runCatching { serviceScope.cancel() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startDiscovery() {
        val nsd = nsdManager ?: return
        if (!pairingDiscoveryActive) {
            runCatching {
                nsd.discoverServices(SERVICE_TYPE_PAIRING, NsdManager.PROTOCOL_DNS_SD, pairingDiscoveryListener)
            }
        }
        if (!connectDiscoveryActive) {
            runCatching {
                nsd.discoverServices(SERVICE_TYPE_CONNECT, NsdManager.PROTOCOL_DNS_SD, connectDiscoveryListener)
            }
        }
    }

    private fun stopDiscovery() {
        val nsd = nsdManager ?: return
        if (pairingDiscoveryActive) {
            pairingDiscoveryActive = false
            runCatching { nsd.stopServiceDiscovery(pairingDiscoveryListener) }
        }
        if (connectDiscoveryActive) {
            connectDiscoveryActive = false
            runCatching { nsd.stopServiceDiscovery(connectDiscoveryListener) }
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveNsdService(
        serviceInfo: NsdServiceInfo,
        onResolved: (host: String, port: Int) -> Unit,
    ) {
        val nsd = nsdManager ?: return
        runCatching {
            nsd.resolveService(
                serviceInfo,
                object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo?, errorCode: Int) = Unit

                    override fun onServiceResolved(info: NsdServiceInfo?) {
                        val resolved = info ?: return
                        val port = resolved.port
                        val host = resolved.host?.hostAddress ?: "127.0.0.1"
                        if (port in 1..65535) {
                            onResolved(host, port)
                        }
                    }
                },
            )
        }
    }

    private fun handleSubmittedPairingCode(rawCode: String) {
        val port = discoveredPairingPort
        val host = discoveredPairingHost ?: "127.0.0.1"
        if (port == null || port !in 1..65535) {
            updateNotification(
                title = "Pairing Port Not Detected Yet",
                text = "Keep Android's 'Pair device with pairing code' dialog open, then retry.",
                includeReplyAction = true,
            )
            return
        }

        updateNotification(
            title = "Pairing NetForge Turbo...",
            text = "Authenticating with Wireless Debugging on port $port...",
            includeReplyAction = false,
        )

        serviceScope.launch {
            val result = adbManager.pairAndConnect(host = host, port = port, pairingCode = rawCode)
            result.fold(
                onSuccess = { msg ->
                    updateNotification(
                        title = "NetForge Turbo Ready!",
                        text = msg,
                        includeReplyAction = false,
                    )
                    stopDiscovery()
                    stopForeground(STOP_FOREGROUND_DETACH)
                    stopSelf()
                },
                onFailure = { err ->
                    updateNotification(
                        title = "Pairing Failed — Retry",
                        text = err.message ?: "Check the 6-digit code and try again.",
                        includeReplyAction = true,
                    )
                },
            )
        }
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "NetForge Wireless ADB Pairing",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "Inline 6-digit Wireless Debugging pairing code entry"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun updateNotification(
        title: String,
        text: String,
        includeReplyAction: Boolean,
    ) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildPairingNotification(title, text, includeReplyAction))
    }

    private fun buildPairingNotification(
        title: String,
        text: String,
        includeReplyAction: Boolean,
    ): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            20,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = Intent(this, AdbPairingService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            21,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(includeReplyAction)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentPendingIntent)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)

        if (includeReplyAction) {
            val remoteInput = RemoteInput.Builder(KEY_PAIRING_CODE)
                .setLabel("Enter 6-digit Wireless Debugging pairing code")
                .build()

            val replyIntent = Intent(this, AdbPairingService::class.java).apply {
                action = ACTION_SUBMIT_CODE
            }
            val replyFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val replyPendingIntent = PendingIntent.getService(
                this,
                22,
                replyIntent,
                replyFlags,
            )

            val replyAction = NotificationCompat.Action.Builder(
                R.drawable.ic_launcher_foreground,
                "Enter Code",
                replyPendingIntent,
            )
                .addRemoteInput(remoteInput)
                .setAllowGeneratedReplies(false)
                .build()

            builder.addAction(replyAction)
            builder.addAction(0, "Cancel", stopPendingIntent)
        }

        return builder.build()
    }

    companion object {
        const val SERVICE_TYPE_PAIRING = "_adb-tls-pairing._tcp."
        const val SERVICE_TYPE_CONNECT = "_adb-tls-connect._tcp."

        private const val CHANNEL_ID = "netforge_adb_pairing_channel"
        private const val NOTIFICATION_ID = 4204

        const val ACTION_START = "com.netforge.booster.adb.ACTION_START_PAIRING"
        const val ACTION_STOP = "com.netforge.booster.adb.ACTION_STOP_PAIRING"
        const val ACTION_SUBMIT_CODE = "com.netforge.booster.adb.ACTION_SUBMIT_CODE"
        const val KEY_PAIRING_CODE = "key_wireless_adb_pairing_code"

        fun start(context: Context) {
            val intent = Intent(context, AdbPairingService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, AdbPairingService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }
    }
}
