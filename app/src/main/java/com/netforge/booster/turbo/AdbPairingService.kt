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
import java.net.Inet4Address
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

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
    private var discoveredPairingServiceName: String? = null

    private val pairingDiscoveryActive = AtomicBoolean(false)
    private val connectDiscoveryActive = AtomicBoolean(false)

    private val resolveQueue = ConcurrentLinkedQueue<Pair<NsdServiceInfo, (String, Int) -> Unit>>()
    private val resolving = AtomicBoolean(false)
    private val serviceInfoCallbacks = CopyOnWriteArrayList<Any>()
    private val serviceInfoExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    private val pairingDiscoveryListener = object : NsdManager.DiscoveryListener {
        override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
            pairingDiscoveryActive.set(false)
        }

        override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {
            pairingDiscoveryActive.set(false)
        }

        override fun onDiscoveryStarted(serviceType: String?) {
            pairingDiscoveryActive.set(true)
        }

        override fun onDiscoveryStopped(serviceType: String?) {
            pairingDiscoveryActive.set(false)
        }

        override fun onServiceFound(serviceInfo: NsdServiceInfo?) {
            val info = serviceInfo ?: return
            resolveNsdService(info) { host, port ->
                discoveredPairingHost = host
                discoveredPairingPort = port
                discoveredPairingServiceName = info.serviceName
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
            val lostName = serviceInfo?.serviceName
            val currentName = discoveredPairingServiceName
            val lostPort = serviceInfo?.port
            if (currentName == null || lostName == currentName || (lostPort != null && lostPort == discoveredPairingPort)) {
                discoveredPairingPort = null
                discoveredPairingHost = null
                discoveredPairingServiceName = null
            }
        }
    }

    private val connectDiscoveryListener = object : NsdManager.DiscoveryListener {
        override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
            connectDiscoveryActive.set(false)
        }

        override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {
            connectDiscoveryActive.set(false)
        }

        override fun onDiscoveryStarted(serviceType: String?) {
            connectDiscoveryActive.set(true)
        }

        override fun onDiscoveryStopped(serviceType: String?) {
            connectDiscoveryActive.set(false)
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
        runCatching { serviceInfoExecutor.shutdownNow() }
        runCatching { serviceScope.cancel() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startDiscovery() {
        val nsd = nsdManager ?: return
        if (pairingDiscoveryActive.compareAndSet(false, true)) {
            runCatching {
                nsd.discoverServices(SERVICE_TYPE_PAIRING, NsdManager.PROTOCOL_DNS_SD, pairingDiscoveryListener)
            }.onFailure {
                pairingDiscoveryActive.set(false)
            }
        }
        if (connectDiscoveryActive.compareAndSet(false, true)) {
            runCatching {
                nsd.discoverServices(SERVICE_TYPE_CONNECT, NsdManager.PROTOCOL_DNS_SD, connectDiscoveryListener)
            }.onFailure {
                connectDiscoveryActive.set(false)
            }
        }
    }

    private fun stopDiscovery() {
        val nsd = nsdManager ?: return
        if (pairingDiscoveryActive.compareAndSet(true, false)) {
            runCatching { nsd.stopServiceDiscovery(pairingDiscoveryListener) }
        }
        if (connectDiscoveryActive.compareAndSet(true, false)) {
            runCatching { nsd.stopServiceDiscovery(connectDiscoveryListener) }
        }
        resolveQueue.clear()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val callbacks = serviceInfoCallbacks.toList()
            serviceInfoCallbacks.clear()
            for (cb in callbacks) {
                val typed = cb as? NsdManager.ServiceInfoCallback ?: continue
                runCatching { nsd.unregisterServiceInfoCallback(typed) }
            }
        }
    }

    private fun resolveNsdService(
        serviceInfo: NsdServiceInfo,
        onResolved: (host: String, port: Int) -> Unit,
    ) {
        val nsd = nsdManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val callback = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                    serviceInfoCallbacks.remove(this)
                }

                override fun onServiceUpdated(info: NsdServiceInfo) {
                    val port = info.port
                    val addresses = info.hostAddresses
                    val host = addresses.firstOrNull { it is Inet4Address }?.hostAddress
                        ?: addresses.firstOrNull()?.hostAddress
                        ?: "127.0.0.1"
                    if (port in 1..65535) {
                        onResolved(host, port)
                    }
                }

                override fun onServiceLost() = Unit

                override fun onServiceInfoCallbackUnregistered() {
                    serviceInfoCallbacks.remove(this)
                }
            }
            serviceInfoCallbacks.add(callback)
            runCatching {
                nsd.registerServiceInfoCallback(serviceInfo, serviceInfoExecutor, callback)
            }.onFailure {
                serviceInfoCallbacks.remove(callback)
            }
            return
        }

        resolveQueue.offer(serviceInfo to onResolved)
        drainLegacyResolveQueue()
    }

    @Suppress("DEPRECATION")
    private fun drainLegacyResolveQueue() {
        val nsd = nsdManager ?: return
        if (!resolving.compareAndSet(false, true)) return
        val next = resolveQueue.poll()
        if (next == null) {
            resolving.set(false)
            return
        }
        val (serviceInfo, onResolved) = next
        runCatching {
            nsd.resolveService(
                serviceInfo,
                object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo?, errorCode: Int) {
                        resolving.set(false)
                        drainLegacyResolveQueue()
                    }

                    override fun onServiceResolved(info: NsdServiceInfo?) {
                        val resolved = info
                        if (resolved != null) {
                            val port = resolved.port
                            val host = resolved.host?.hostAddress ?: "127.0.0.1"
                            if (port in 1..65535) {
                                onResolved(host, port)
                            }
                        }
                        resolving.set(false)
                        drainLegacyResolveQueue()
                    }
                },
            )
        }.onFailure {
            resolving.set(false)
            drainLegacyResolveQueue()
        }
    }

    private fun handleSubmittedPairingCode(rawCode: String) {
        var port = discoveredPairingPort
        val host = discoveredPairingHost ?: "127.0.0.1"
        var codeToUse = rawCode.trim()

        if (port == null || port !in 1..65535) {
            val match = PORT_AND_CODE_REGEX.matchEntire(codeToUse)
            if (match != null) {
                val parsedPort = match.groupValues[1].toIntOrNull()
                if (parsedPort != null && parsedPort in 1..65535) {
                    port = parsedPort
                    codeToUse = match.groupValues[2]
                }
            }
        }

        if (port == null || port !in 1..65535) {
            updateNotification(
                title = "Pairing Port Not Detected Yet",
                text = "Keep Android's 'Pair device with pairing code' dialog open, or enter '<port> <6-digit-code>' (e.g. 37421 123456).",
                includeReplyAction = true,
            )
            return
        }

        val resolvedPort = port
        updateNotification(
            title = "Pairing NetForge Turbo...",
            text = "Authenticating with Wireless Debugging on port $resolvedPort...",
            includeReplyAction = false,
        )

        // Stop NSD discovery before pairing so it does not contend with connectTls().
        stopDiscovery()

        serviceScope.launch {
            val result = adbManager.pairAndConnect(host = host, port = resolvedPort, pairingCode = codeToUse)
            result.fold(
                onSuccess = { msg ->
                    updateNotification(
                        title = "NetForge Turbo Ready!",
                        text = msg,
                        includeReplyAction = false,
                    )
                    stopForeground(STOP_FOREGROUND_DETACH)
                    stopSelf()
                },
                onFailure = { err ->
                    startDiscovery()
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

        private val PORT_AND_CODE_REGEX = Regex("""^\s*(\d{2,5})\s*[\s:/-]\s*(\d{6})\s*$""")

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
