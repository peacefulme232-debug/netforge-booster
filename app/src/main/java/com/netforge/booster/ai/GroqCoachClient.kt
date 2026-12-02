package com.netforge.booster.ai

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.netforge.booster.MainActivity
import com.netforge.booster.R
import com.netforge.booster.data.MatchSessionEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Locale
import java.util.concurrent.TimeUnit

private val Context.groqCoachDataStore by preferencesDataStore(name = "netforge_ai_coach")

@Serializable
internal data class GroqChatMessage(
    val role: String,
    val content: String,
)

@Serializable
internal data class GroqChatRequest(
    val model: String,
    val messages: List<GroqChatMessage>,
    val temperature: Double = 0.3,
    @SerialName("max_tokens")
    val maxTokens: Int = 320,
)

@Serializable
internal data class GroqChoice(
    val message: GroqChatMessage? = null,
)

@Serializable
internal data class GroqChatResponse(
    val choices: List<GroqChoice> = emptyList(),
)

/**
 * Free Groq AI Coach with deterministic offline rookie fallback.
 * Never throws or blocks match persistence; seamlessly falls back to local
 * plain-English diagnostics when offline, unconfigured, or timed out.
 */
class GroqCoachClient(
    context: Context,
) {
    private val appContext = context.applicationContext

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(HTTP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(HTTP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(HTTP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(HTTP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    suspend fun saveConfig(apiKey: String, model: String = DEFAULT_MODEL) {
        runCatching {
            appContext.groqCoachDataStore.edit { prefs ->
                prefs[KEY_GROQ_API_KEY] = apiKey.trim()
                prefs[KEY_GROQ_MODEL] = model.trim().ifBlank { DEFAULT_MODEL }
            }
        }
    }

    suspend fun getSavedApiKey(): String = runCatching {
        appContext.groqCoachDataStore.data.first()[KEY_GROQ_API_KEY].orEmpty().trim()
    }.getOrDefault("")

    suspend fun getSavedModel(): String = runCatching {
        appContext.groqCoachDataStore.data.first()[KEY_GROQ_MODEL]
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: DEFAULT_MODEL
    }.getOrDefault(DEFAULT_MODEL)

    suspend fun analyzeMatch(session: MatchSessionEntity): String = withContext(Dispatchers.IO) {
        val offlineFallback = buildOfflineRookieReport(session)
        val apiKey = getSavedApiKey()
        if (apiKey.isBlank()) {
            postMatchReportNotification(session, usedCloudAi = false)
            return@withContext offlineFallback
        }

        val model = getSavedModel()
        val cloudReport = runCatching {
            requestGroqDiagnosis(apiKey = apiKey, model = model, session = session)
        }.getOrNull()

        val finalReport = cloudReport?.takeIf { it.isNotBlank() } ?: offlineFallback
        postMatchReportNotification(session, usedCloudAi = !cloudReport.isNullOrBlank())
        finalReport
    }

    suspend fun testConnection(apiKey: String, model: String): Result<String> =
        withContext(Dispatchers.IO) {
            val trimmedKey = apiKey.trim()
            val resolvedModel = model.trim().ifBlank { DEFAULT_MODEL }
            saveConfig(trimmedKey, resolvedModel)
            if (trimmedKey.isBlank()) {
                return@withContext Result.failure(
                    IllegalArgumentException("API key cleared — Offline Rookie Analyzer active."),
                )
            }
            runCatching {
                val payload = GroqChatRequest(
                    model = resolvedModel,
                    messages = listOf(
                        GroqChatMessage(
                            role = "user",
                            content = "Reply with OK in 2 words.",
                        ),
                    ),
                    temperature = 0.0,
                    maxTokens = 16,
                )
                val body = json.encodeToString(payload).toRequestBody(JSON_MEDIA_TYPE)
                val request = Request.Builder()
                    .url(GROQ_CHAT_URL)
                    .addHeader("Authorization", "Bearer $trimmedKey")
                    .addHeader("Content-Type", "application/json")
                    .post(body)
                    .build()

                okHttpClient.newCall(request).execute().use { response ->
                    val raw = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        throw IllegalStateException("HTTP ${response.code}: ${response.message.ifBlank { raw.take(120) }}")
                    }
                    val parsed = runCatching { json.decodeFromString<GroqChatResponse>(raw) }.getOrNull()
                    val reply = parsed?.choices?.firstOrNull()?.message?.content?.trim().orEmpty()
                    "HTTP ${response.code} OK ($resolvedModel): ${reply.ifBlank { "Connected" }}"
                }
            }
        }

    private fun requestGroqDiagnosis(
        apiKey: String,
        model: String,
        session: MatchSessionEntity,
    ): String? {
        val prompt = buildString {
            append("Analyze this mobile competitive match telemetry in 4 short, rookie-friendly plain-English bullet points ")
            append("(start each with '• '). Clearly separate network lag/jitter from phone heat throttling, ")
            append("and make bullet #4 one concrete setting tweak.\n")
            append("Stats: ")
            append("duration=${session.durationSec}s, ")
            append("game=${session.targetPackage}, ")
            append("mode=${session.powerMode}, ")
            append("endpoint=${session.activeEndpoint}, ")
            append(String.format(Locale.US, "avgPing=%.1fms, maxPing=%.1fms, avgJitter=%.1fms, ", session.avgPingMs, session.maxPingMs, session.avgJitterMs))
            append("failovers=${session.failoverCount}, ")
            append(String.format(Locale.US, "startTemp=%.1fC, peakTemp=%.1fC", session.startTempC, session.peakTempC))
        }

        val payload = GroqChatRequest(
            model = model,
            messages = listOf(
                GroqChatMessage(
                    role = "system",
                    content = "You are NetForge AI Coach, a concise mobile gaming network & thermal analyst for everyday players. Reply with exactly 4 short plain-English bullet points.",
                ),
                GroqChatMessage(
                    role = "user",
                    content = prompt,
                ),
            ),
            temperature = 0.3,
            maxTokens = 320,
        )

        val body = json.encodeToString(payload).toRequestBody(JSON_MEDIA_TYPE)
        val request = Request.Builder()
            .url(GROQ_CHAT_URL)
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("Content-Type", "application/json")
            .post(body)
            .build()

        okHttpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            val raw = response.body?.string().orEmpty()
            if (raw.isBlank()) return null
            val parsed = json.decodeFromString<GroqChatResponse>(raw)
            return parsed.choices.firstOrNull()?.message?.content?.trim()
        }
    }

    private fun postMatchReportNotification(session: MatchSessionEntity, usedCloudAi: Boolean) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val granted = ContextCompat.checkSelfPermission(
                    appContext,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) return
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                val channel = NotificationChannel(
                    NOTIFICATION_CHANNEL_ID,
                    "NetForge Match Reports",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    description = "Post-match latency, thermal, and AI Coach summaries"
                }
                manager?.createNotificationChannel(channel)
            }

            val sourceLabel = if (usedCloudAi) "Groq AI Coach" else "Offline Coach"
            val summaryText = String.format(
                Locale.US,
                "%s • Avg %.0fms | Jit %.1fms | Peak %.1f°C",
                sourceLabel,
                session.avgPingMs,
                session.avgJitterMs,
                session.peakTempC,
            )

            val openIntent = Intent(appContext, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val contentPendingIntent = PendingIntent.getActivity(
                appContext,
                NOTIFICATION_ID,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

            val notification = NotificationCompat.Builder(appContext, NOTIFICATION_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle("NetForge Match Report Ready")
                .setContentText(summaryText)
                .setContentIntent(contentPendingIntent)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .build()

            NotificationManagerCompat.from(appContext).notify(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        const val GROQ_CHAT_URL = "https://api.groq.com/openai/v1/chat/completions"
        const val DEFAULT_MODEL = "llama-3.3-70b-versatile"
        private const val HTTP_TIMEOUT_SECONDS = 12L
        private const val NOTIFICATION_CHANNEL_ID = "netforge_match_reports"
        private const val NOTIFICATION_ID = 4042
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private val KEY_GROQ_API_KEY = stringPreferencesKey("groq_api_key")
        private val KEY_GROQ_MODEL = stringPreferencesKey("groq_model")

        const val THERMAL_THROTTLE_THRESHOLD_C = 41.0f
        const val NETWORK_JITTER_THRESHOLD_MS = 10.0

        /**
         * Deterministic, plain-English 4-bullet rookie diagnosis that works 100% offline.
         */
        fun buildOfflineRookieReport(session: MatchSessionEntity): String {
            val thermalIssue = session.peakTempC >= THERMAL_THROTTLE_THRESHOLD_C
            val networkIssue = session.avgJitterMs >= NETWORK_JITTER_THRESHOLD_MS || session.failoverCount > 0

            val bullet1 = String.format(
                Locale.US,
                "• Match Pace (%ds): Average ping was %.1fms (peak %.1fms) with %.1fms jitter and %d route failover(s).",
                session.durationSec,
                session.avgPingMs,
                session.maxPingMs,
                session.avgJitterMs,
                session.failoverCount,
            )

            val bullet2 = when {
                thermalIssue && networkIssue -> String.format(
                    Locale.US,
                    "• Double Bottleneck: Your phone hit %.1f°C (thermal throttling zone) AND your connection showed instability (%.1fms jitter / %d failovers).",
                    session.peakTempC,
                    session.avgJitterMs,
                    session.failoverCount,
                )
                thermalIssue -> String.format(
                    Locale.US,
                    "• Heat Caused the Stutters: Your route stayed steady, but battery temp climbed from %.1f°C to %.1f°C, triggering CPU/GPU thermal throttling.",
                    session.startTempC,
                    session.peakTempC,
                )
                networkIssue -> String.format(
                    Locale.US,
                    "• Network Caused the Spikes: Phone temps stayed safe (peak %.1f°C), so lag spikes came from wireless jitter (%.1fms) or tower/route swaps.",
                    session.peakTempC,
                    session.avgJitterMs,
                )
                else -> String.format(
                    Locale.US,
                    "• Clean & Locked In: Both your route (%.1fms jitter, 0 failovers) and phone temperature (peak %.1f°C) stayed in the green.",
                    session.avgJitterMs,
                    session.peakTempC,
                )
            }

            val bullet3 = "• Route Memory: Endpoint ${session.activeEndpoint.ifBlank { "direct/standby" }} was scored for this time window (${session.powerMode} mode)."

            val isZeroDetour = session.activeEndpoint.contains("direct", ignoreCase = true) ||
                session.activeEndpoint.contains("zero-detour", ignoreCase = true) ||
                session.activeEndpoint.contains("firewall", ignoreCase = true)

            val bullet4 = when {
                thermalIssue && networkIssue -> "• Next-Match Tweak: Drop in-game graphics one step, remove your phone case, and enable LTE Lock or Turbo GPU Relief before queueing."
                thermalIssue -> "• Next-Match Tweak: Enable Turbo GPU Relief, lower screen brightness by 15%, and avoid charging while playing to stay under 40°C."
                networkIssue -> if (isZeroDetour) {
                    "• Next-Match Tweak: Turn on Safe LTE Lock (to stop 5G/4G tower ping-pong) and tap 'Purge Background RAM & Refresh Ping' before queueing."
                } else {
                    "• Next-Match Tweak: Turn on Safe LTE Lock (to stop 5G/4G tower ping-pong) and tap 'Scan Fastest Routes' to refresh your top Anycast route."
                }
                else -> if (isZeroDetour) {
                    "• Next-Match Tweak: Keep Zero-Detour Firewall and this Turbo preset—your direct carrier path stayed clean and locked in."
                } else {
                    "• Next-Match Tweak: Keep this exact WARP route and Turbo preset—NetForge boosted its Route Trust score for your next session."
                }
            }

            return listOf(bullet1, bullet2, bullet3, bullet4).joinToString("\n")
        }
    }
}
