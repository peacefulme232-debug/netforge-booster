package com.netforge.booster.net

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.netforge.booster.MainActivity
import com.netforge.booster.NetForgeApp
import com.netforge.booster.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class NetForgeControlService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var tunnelManager: NetForgeTunnelManager

    override fun onCreate() {
        super.onCreate()
        tunnelManager = (application as? NetForgeApp)?.container?.tunnelManager
            ?: NetForgeTunnelManager.getInstance(applicationContext)
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PANIC_REROUTE -> {
                serviceScope.launch {
                    tunnelManager.panicReroute()
                }
            }
            ACTION_UPDATE_STATUS -> {
                val endpoint = intent.getStringExtra(EXTRA_ENDPOINT).orEmpty()
                val notification = buildNotification(endpoint)
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTIFICATION_ID, notification)
            }
            else -> {
                val endpoint = intent?.getStringExtra(EXTRA_ENDPOINT).orEmpty()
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
        return START_STICKY
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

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
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "netforge_control_channel"
        private const val NOTIFICATION_ID = 4201

        const val ACTION_START = "com.netforge.booster.action.START"
        const val ACTION_STOP = "com.netforge.booster.action.STOP"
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
