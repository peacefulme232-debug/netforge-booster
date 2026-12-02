package com.netforge.booster.net

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.netforge.booster.MainActivity
import com.netforge.booster.NetForgeApp
import com.netforge.booster.R
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.FileInputStream

/**
 * Zero-Detour Local Anti-Bufferbloat Firewall VpnService.
 *
 * Uses Android VpnService.Builder.addDisallowedApplication() for the target game,
 * NetForge itself, and user-whitelisted voice apps so game traffic travels 100% directly
 * over native carrier routing with ZERO VPN hop and ZERO overseas detour.
 *
 * All other background apps are routed into the local TUN interface (10.215.173.1/32, MTU 1500)
 * and cleanly drained/discarded in a low-CPU coroutine loop to eliminate cellular 4G/5G
 * uplink/downlink bufferbloat during competitive matches.
 */
class LocalFirewallVpnService : VpnService() {

    private val exceptionHandler = CoroutineExceptionHandler { _, _ -> }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)

    private val tunLock = Any()

    @Volatile
    private var tunInterface: ParcelFileDescriptor? = null

    @Volatile
    private var drainJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent.action == ACTION_STOP_FROM_NOTIFICATION) {
            intentionalStop = true
            teardownFirewall()
            runCatching {
                (application as? NetForgeApp)?.container?.launchFullBoostCleanup(stopControlService = true)
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent.action == ACTION_STOP) {
            intentionalStop = true
            teardownFirewall()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val targetPackage = intent.getStringExtra(EXTRA_TARGET_PACKAGE)
            ?.takeIf { it.isNotBlank() }
            ?: BoostOptions.DEFAULT_GAME_PACKAGE
        val whitelistPackages = intent.getStringArrayListExtra(EXTRA_WHITELIST_PACKAGES)
            .orEmpty()
            .filter { it.isNotBlank() }

        val notification = buildNotification(targetPackage)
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

        val started = establishLocalFirewall(targetPackage, whitelistPackages)
        if (!started) {
            LocalFirewallEngine.getInstance(applicationContext).onServiceStopped()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        return START_REDELIVER_INTENT
    }

    override fun onRevoke() {
        teardownFirewall()
        val shouldCleanup = !intentionalStop &&
            (application as? NetForgeApp)?.container?.tunnelManager?.activeNetworkMode == NetworkMode.ZERO_DETOUR_FIREWALL
        if (shouldCleanup) {
            runCatching {
                (application as? NetForgeApp)?.container?.launchFullBoostCleanup(stopControlService = true)
            }
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        super.onRevoke()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        intentionalStop = true
        teardownFirewall()
        runCatching {
            (application as? NetForgeApp)?.container?.launchFullBoostCleanup(stopControlService = true)
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        teardownFirewall()
        runCatching { serviceScope.cancel() }
        super.onDestroy()
    }

    private fun establishLocalFirewall(
        targetPackage: String,
        whitelistPackages: List<String>,
    ): Boolean = synchronized(tunLock) {
        intentionalStop = false
        teardownFirewall(notifyEngine = false)

        try {
            val builder = Builder()
                .setSession("NetForge Zero-Detour Firewall")
                .addAddress(TUN_ADDRESS, TUN_PREFIX_LENGTH)
                .addRoute("0.0.0.0", 0)
                .setMtu(TUN_MTU)

            runCatching {
                builder.addAddress(TUN_ADDRESS_V6, TUN_PREFIX_LENGTH_V6)
                builder.addRoute("::", 0)
            }
            runCatching {
                builder.addDnsServer(TUN_SINKHOLE_DNS)
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                builder.setMetered(false)
            }

            // Always bypass NetForge itself so direct telemetry probes & AI Coach work cleanly.
            runCatching { builder.addDisallowedApplication(packageName) }

            // Bypass target game so it travels 100% directly over native carrier routing.
            val allowedApps = mutableListOf<String>()
            runCatching {
                builder.addDisallowedApplication(targetPackage)
                allowedApps += targetPackage
            }

            // Bypass optional user-whitelisted voice/comms apps (e.g. Discord, WhatsApp).
            for (pkg in whitelistPackages.distinct()) {
                if (pkg != packageName && pkg != targetPackage) {
                    runCatching {
                        builder.addDisallowedApplication(pkg)
                        allowedApps += pkg
                    }
                }
            }

            val established = builder.establish() ?: return false
            tunInterface = established

            val engine = LocalFirewallEngine.getInstance(applicationContext)
            engine.onServiceStarted(
                targetPackage = targetPackage,
                bypassedApps = allowedApps,
            )

            drainJob = serviceScope.launch {
                val buffer = ByteArray(DRAIN_BUFFER_SIZE)
                runCatching {
                    FileInputStream(established.fileDescriptor).use { input ->
                        while (isActive) {
                            val bytesRead = input.read(buffer)
                            if (bytesRead < 0) break
                            if (bytesRead > 0) {
                                engine.recordDroppedPacket(bytesRead)
                            }
                        }
                    }
                }
            }
            true
        } catch (_: Throwable) {
            teardownFirewall(notifyEngine = true)
            false
        }
    }

    private fun teardownFirewall(notifyEngine: Boolean = true) = synchronized(tunLock) {
        val fd = tunInterface
        tunInterface = null
        runCatching { fd?.close() }
        drainJob?.cancel()
        drainJob = null
        if (notifyEngine) {
            LocalFirewallEngine.getInstance(applicationContext).onServiceStopped()
        }
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "NetForge Zero-Detour Firewall",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Local anti-bufferbloat firewall keeping background apps off your cellular uplink"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(targetPackage: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            10,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = Intent(this, LocalFirewallVpnService::class.java).apply {
            action = ACTION_STOP_FROM_NOTIFICATION
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            11,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Zero-Detour Firewall Active")
            .setContentText("Direct carrier route for $targetPackage • Background traffic blocked")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentPendingIntent)
            .addAction(0, "Stop Firewall", stopPendingIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    companion object {
        const val TUN_ADDRESS = "10.215.173.1"
        const val TUN_PREFIX_LENGTH = 32
        const val TUN_ADDRESS_V6 = "fd00:215:173::1"
        const val TUN_PREFIX_LENGTH_V6 = 128
        const val TUN_SINKHOLE_DNS = "10.215.173.2"
        const val TUN_MTU = 1500
        private const val DRAIN_BUFFER_SIZE = 32_767

        private const val CHANNEL_ID = "netforge_zero_detour_channel"
        private const val NOTIFICATION_ID = 4203

        const val ACTION_START = "com.netforge.booster.firewall.ACTION_START"
        const val ACTION_STOP = "com.netforge.booster.firewall.ACTION_STOP"
        const val ACTION_STOP_FROM_NOTIFICATION = "com.netforge.booster.firewall.ACTION_STOP_FROM_NOTIFICATION"
        const val EXTRA_TARGET_PACKAGE = "extra_target_package"
        const val EXTRA_WHITELIST_PACKAGES = "extra_whitelist_packages"

        @Volatile
        var intentionalStop: Boolean = false

        fun prepare(context: Context): Intent? = VpnService.prepare(context)

        fun start(
            context: Context,
            targetPackage: String,
            whitelistPackages: List<String>,
        ) {
            val intent = Intent(context, LocalFirewallVpnService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_TARGET_PACKAGE, targetPackage)
                putStringArrayListExtra(EXTRA_WHITELIST_PACKAGES, ArrayList(whitelistPackages))
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            intentionalStop = true
            runCatching { context.stopService(Intent(context, LocalFirewallVpnService::class.java)) }
        }
    }
}
