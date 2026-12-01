package com.netforge.booster.hud

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.netforge.booster.AppContainer
import com.netforge.booster.MainActivity
import com.netforge.booster.NetForgeApp
import com.netforge.booster.R
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs

/**
 * Ultra-lightweight programmatic WindowManager Pit-Wall HUD overlay.
 * Uses pure Android Views (zero Compose overhead) so RAM and frame-time impact
 * during competitive COD Mobile matches remains negligible.
 */
class FloatingHudService : Service() {

    private val exceptionHandler = CoroutineExceptionHandler { _, _ -> }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + exceptionHandler)

    private lateinit var windowManager: WindowManager
    private lateinit var container: AppContainer

    private var rootPill: LinearLayout? = null
    private var pillBackground: GradientDrawable? = null
    private var telemetryTextView: TextView? = null
    private var swapButton: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var telemetryJob: Job? = null
    private var swapFlashJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        container = (application as NetForgeApp).container
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }

        val notification = buildNotification()
        ServiceCompat.startForeground(
            this,
            HUD_NOTIFICATION_ID,
            notification,
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0,
        )

        _isRunning.value = true
        container.turboManager.start()
        attachOverlayIfNeeded()
        startTelemetryLoop()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        _isRunning.value = false
        runCatching {
            telemetryJob?.cancel()
            swapFlashJob?.cancel()
            serviceScope.cancel()
        }
        runCatching {
            rootPill?.let { view ->
                if (view.isAttachedToWindow) {
                    windowManager.removeViewImmediate(view)
                }
            }
        }
        rootPill = null
        pillBackground = null
        telemetryTextView = null
        swapButton = null
        layoutParams = null
        super.onDestroy()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachOverlayIfNeeded() {
        if (rootPill != null) return

        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(22).toFloat()
            setColor(COLOR_PILL_BG)
            setStroke(dp(1).coerceAtLeast(1), COLOR_NEON_CYAN)
        }
        pillBackground = bg

        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = bg
            setPadding(dp(12), dp(6), dp(6), dp(6))
            elevation = dp(8).toFloat()
        }

        val telemetryTv = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTextColor(COLOR_TEXT_PRIMARY)
            text = "--ms | --j | --°C"
            includeFontPadding = false
            setPadding(0, 0, dp(10), 0)
        }
        telemetryTextView = telemetryTv

        val swapBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(14).toFloat()
            setColor(COLOR_CRIMSON)
        }

        val swapBtn = TextView(this).apply {
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setTextColor(Color.WHITE)
            text = "SWAP"
            includeFontPadding = false
            background = swapBg
            setPadding(dp(10), dp(5), dp(10), dp(5))
            isClickable = true
            setOnClickListener { triggerPanicSwap() }
        }
        swapButton = swapBtn

        pill.addView(telemetryTv)
        pill.addView(swapBtn)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(16)
            y = dp(96)
        }
        layoutParams = params

        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var initialX = 0
        var initialY = 0
        var downRawX = 0f
        var downRawY = 0f
        var isDragging = false

        pill.setOnTouchListener { view, event ->
            val lp = layoutParams ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = lp.x
                    initialY = lp.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    isDragging = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!isDragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        isDragging = true
                    }
                    if (isDragging) {
                        lp.x = initialX + dx.toInt()
                        lp.y = initialY + dy.toInt()
                        runCatching { windowManager.updateViewLayout(view, lp) }
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (!isDragging) {
                        view.performClick()
                    }
                    true
                }

                else -> false
            }
        }

        runCatching {
            windowManager.addView(pill, params)
            rootPill = pill
        }.onFailure {
            stopSelf()
        }
    }

    private fun startTelemetryLoop() {
        telemetryJob?.cancel()
        telemetryJob = serviceScope.launch {
            val density = resources.displayMetrics.density
            val strokePx = (1 * density).toInt().coerceAtLeast(1)

            while (isActive) {
                val telemetry = container.tunnelManager.telemetry.value
                val health = container.turboManager.healthSnapshot.value

                val pingInt = telemetry.pingMs.toInt()
                val jitterVal = telemetry.jitterMs
                val tempVal = health.batteryTempC
                val isHot = tempVal >= THERMAL_WARN_TEMP_C

                val pingStr = if (pingInt > 0) "${pingInt}ms" else "--ms"
                val jitterStr = String.format(Locale.US, "%.1fj", jitterVal)
                val tempStr = if (tempVal > 0f) {
                    String.format(Locale.US, "%.1f°C", tempVal)
                } else {
                    "--°C"
                }

                val builder = SpannableStringBuilder()
                val pingStart = builder.length
                builder.append(pingStr)
                builder.setSpan(
                    ForegroundColorSpan(if (pingInt in 1..90) COLOR_NEON_CYAN else COLOR_TEXT_PRIMARY),
                    pingStart,
                    builder.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )

                builder.append(" | ")
                builder.append(jitterStr)
                builder.append(" | ")

                val tempStart = builder.length
                builder.append(tempStr)
                builder.setSpan(
                    ForegroundColorSpan(if (isHot) COLOR_AMBER else COLOR_EMERALD),
                    tempStart,
                    builder.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )

                telemetryTextView?.text = builder
                pillBackground?.setStroke(strokePx, if (isHot) COLOR_AMBER else COLOR_NEON_CYAN)

                delay(1_000L)
            }
        }
    }

    private fun triggerPanicSwap() {
        val btn = swapButton ?: return
        swapFlashJob?.cancel()
        swapFlashJob = serviceScope.launch {
            btn.isEnabled = false
            btn.text = "..."
            val result = container.tunnelManager.panicReroute()
            btn.text = if (result.isSuccess) "SWAPPED" else "NO SWAP"
            delay(1_400L)
            btn.text = "SWAP"
            btn.isEnabled = true
        }
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "NetForge Pit-Wall HUD",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Floating live telemetry & 1-tap panic route swap overlay"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            1,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = Intent(this, FloatingHudService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            2,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("NetForge Pit-Wall HUD Active")
            .setContentText("Live ping, jitter, temp & instant SWAP overlay")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentPendingIntent)
            .addAction(0, "Hide HUD", stopPendingIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "netforge_hud_channel"
        private const val HUD_NOTIFICATION_ID = 4202
        private const val THERMAL_WARN_TEMP_C = 41.0f

        private val COLOR_PILL_BG = Color.parseColor("#E80B1018")
        private val COLOR_NEON_CYAN = Color.parseColor("#00F0FF")
        private val COLOR_EMERALD = Color.parseColor("#00FF88")
        private val COLOR_AMBER = Color.parseColor("#FFB020")
        private val COLOR_CRIMSON = Color.parseColor("#FF3B5C")
        private val COLOR_TEXT_PRIMARY = Color.parseColor("#EAF6FF")

        const val ACTION_START = "com.netforge.booster.hud.ACTION_START"
        const val ACTION_STOP = "com.netforge.booster.hud.ACTION_STOP"

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        fun start(context: Context): Boolean {
            if (!Settings.canDrawOverlays(context)) return false
            val intent = Intent(context, FloatingHudService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
            return true
        }

        fun stop(context: Context) {
            val intent = Intent(context, FloatingHudService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }
    }
}
