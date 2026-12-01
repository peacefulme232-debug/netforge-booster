package com.netforge.booster.ai

import android.content.Context
import com.netforge.booster.data.MatchSessionDao
import com.netforge.booster.data.MatchSessionEntity
import com.netforge.booster.data.RouteScoreDao
import com.netforge.booster.data.RouteScoreEntity
import com.netforge.booster.net.EndpointScanner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.math.roundToInt

@Serializable
data class TimelinePoint(
    val sec: Int,
    val pingMs: Double,
    val jitterMs: Double,
    val tempC: Float,
    val swapped: Boolean,
)

/**
 * In-memory Black-Box Telemetry Recorder for active matches.
 * Records 1-second snapshots, caps/downsamples to max 360 points,
 * updates RouteScoreDao trust, persists MatchSessionEntity BEFORE calling Groq AI,
 * and then updates aiReport in Room.
 */
class BlackBoxRecorder(
    context: Context,
    private val matchSessionDao: MatchSessionDao,
    private val routeScoreDao: RouteScoreDao,
    private val groqCoachClient: GroqCoachClient,
) {
    private val appContext = context.applicationContext
    private val json = Json { encodeDefaults = true }
    private val lock = Any()

    private val recordedPoints = mutableListOf<TimelinePoint>()
    private var matchStartedAtMs: Long = 0L
    private var lastEndpoint: String = ""
    private var baselineFailoverCount: Int = 0
    private var latestFailoverCount: Int = 0
    private var recording: Boolean = false

    fun startRecording(
        initialEndpoint: String,
        initialFailoverCount: Int,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        synchronized(lock) {
            recordedPoints.clear()
            matchStartedAtMs = nowMs
            lastEndpoint = initialEndpoint
            baselineFailoverCount = initialFailoverCount
            latestFailoverCount = initialFailoverCount
            recording = true
        }
    }

    fun recordSecond(
        sec: Int,
        pingMs: Double,
        jitterMs: Double,
        tempC: Float,
        endpoint: String,
        currentFailoverCount: Int,
    ) {
        synchronized(lock) {
            if (!recording) return
            val swapped = (lastEndpoint.isNotBlank() && endpoint.isNotBlank() && endpoint != lastEndpoint) ||
                currentFailoverCount > latestFailoverCount
            if (endpoint.isNotBlank()) {
                lastEndpoint = endpoint
            }
            latestFailoverCount = maxOf(latestFailoverCount, currentFailoverCount)
            recordedPoints.add(
                TimelinePoint(
                    sec = sec,
                    pingMs = roundOneDecimal(pingMs),
                    jitterMs = roundOneDecimal(jitterMs),
                    tempC = roundOneDecimalFloat(tempC),
                    swapped = swapped,
                ),
            )
        }
    }

    suspend fun finalizeMatch(
        targetPackage: String,
        powerMode: String,
        fallbackEndpoint: String,
        fallbackPingMs: Double,
        fallbackJitterMs: Double,
        fallbackTempC: Float,
        fallbackFailovers: Int,
        endedAtMs: Long = System.currentTimeMillis(),
    ): MatchSessionEntity = withContext(Dispatchers.IO) {
        val snapshotPoints: List<TimelinePoint>
        val startedAt: Long
        val resolvedEndpoint: String
        val sessionFailovers: Int

        synchronized(lock) {
            recording = false
            startedAt = if (matchStartedAtMs > 0L) matchStartedAtMs else (endedAtMs - 60_000L)
            resolvedEndpoint = lastEndpoint.ifBlank { fallbackEndpoint.ifBlank { "162.159.192.1:2408" } }
            sessionFailovers = (latestFailoverCount - baselineFailoverCount).coerceAtLeast(0).let {
                if (recordedPoints.isEmpty()) fallbackFailovers.coerceAtLeast(0) else it
            }
            snapshotPoints = if (recordedPoints.isNotEmpty()) {
                recordedPoints.toList()
            } else {
                listOf(
                    TimelinePoint(
                        sec = 0,
                        pingMs = roundOneDecimal(fallbackPingMs),
                        jitterMs = roundOneDecimal(fallbackJitterMs),
                        tempC = roundOneDecimalFloat(fallbackTempC),
                        swapped = false,
                    ),
                )
            }
            recordedPoints.clear()
            matchStartedAtMs = 0L
        }

        val cappedTimeline = downsampleTimeline(snapshotPoints, MAX_TIMELINE_POINTS)
        val durationSec = maxOf(
            ((endedAtMs - startedAt) / 1000L).toInt(),
            cappedTimeline.lastOrNull()?.sec ?: 1,
        ).coerceAtLeast(1)

        val avgPingMs = cappedTimeline.map { it.pingMs }.average().takeIf { !it.isNaN() } ?: fallbackPingMs
        val maxPingMs = cappedTimeline.maxOfOrNull { it.pingMs } ?: fallbackPingMs
        val avgJitterMs = cappedTimeline.map { it.jitterMs }.average().takeIf { !it.isNaN() } ?: fallbackJitterMs
        val startTempC = cappedTimeline.firstOrNull()?.tempC ?: fallbackTempC
        val peakTempC = cappedTimeline.maxOfOrNull { it.tempC } ?: fallbackTempC

        // 1. Update Route Trust in RouteScoreDao for this endpoint + network + hourBucket.
        updateRouteTrust(
            endpoint = resolvedEndpoint,
            avgPingMs = avgPingMs,
            avgJitterMs = avgJitterMs,
            failoverCount = sessionFailovers,
            timestampMs = endedAtMs,
        )

        // 2. Build & immediately persist MatchSessionEntity BEFORE calling Groq AI so stats are never lost.
        val timelineJson = runCatching { json.encodeToString(cappedTimeline) }.getOrDefault("[]")
        val initialEntity = MatchSessionEntity(
            startedAt = startedAt,
            endedAt = endedAtMs,
            durationSec = durationSec,
            targetPackage = targetPackage,
            powerMode = powerMode,
            activeEndpoint = resolvedEndpoint,
            avgPingMs = roundOneDecimal(avgPingMs),
            maxPingMs = roundOneDecimal(maxPingMs),
            avgJitterMs = roundOneDecimal(avgJitterMs),
            failoverCount = sessionFailovers,
            startTempC = roundOneDecimalFloat(startTempC),
            peakTempC = roundOneDecimalFloat(peakTempC),
            timelineJson = timelineJson,
            aiReport = "",
        )
        val initialOfflineReport = GroqCoachClient.buildOfflineRookieReport(initialEntity)
        val entityToSave = initialEntity.copy(aiReport = initialOfflineReport)

        val insertedId = runCatching {
            val id = matchSessionDao.insert(entityToSave)
            matchSessionDao.pruneOldSessions(MAX_STORED_SESSIONS)
            id
        }.getOrDefault(0L)

        val savedEntity = entityToSave.copy(id = insertedId)

        // 3. Call GroqCoachClient (returns Groq AI report or seamless offline fallback) and update Room.
        val finalReport = runCatching {
            groqCoachClient.analyzeMatch(savedEntity)
        }.getOrDefault(initialOfflineReport)

        if (insertedId > 0L && finalReport != savedEntity.aiReport) {
            runCatching {
                matchSessionDao.updateAiReport(insertedId, finalReport)
            }
        }

        savedEntity.copy(aiReport = finalReport)
    }

    private suspend fun updateRouteTrust(
        endpoint: String,
        avgPingMs: Double,
        avgJitterMs: Double,
        failoverCount: Int,
        timestampMs: Long,
    ) {
        if (endpoint.isBlank()) return
        runCatching {
            val networkKey = EndpointScanner.resolveNetworkKey(appContext)
            val hourBucket = EndpointScanner.currentHourBucket()
            val delta = computeTrustDelta(avgJitterMs = avgJitterMs, failoverCount = failoverCount)
            val existing = routeScoreDao.getRoute(endpoint, networkKey, hourBucket)
            if (existing != null) {
                routeScoreDao.adjustTrustScore(
                    endpoint = endpoint,
                    networkKey = networkKey,
                    hourBucket = hourBucket,
                    delta = delta,
                    timestampMs = timestampMs,
                )
            } else {
                val initialTrust = (80 + delta).coerceIn(0, 100)
                routeScoreDao.upsert(
                    RouteScoreEntity(
                        endpoint = endpoint,
                        networkKey = networkKey,
                        hourBucket = hourBucket,
                        trustScore = initialTrust,
                        avgRttMs = avgPingMs,
                        avgJitterMs = avgJitterMs,
                        lossPercent = 0.0,
                        lastTestedAt = timestampMs,
                    ),
                )
            }
        }
    }

    companion object {
        const val MAX_TIMELINE_POINTS = 360
        const val MAX_STORED_SESSIONS = 50

        /**
         * Evenly downsamples a timeline to at most [maxPoints] entries while preserving
         * the first and last points for accurate start/end telemetry.
         */
        fun downsampleTimeline(
            points: List<TimelinePoint>,
            maxPoints: Int = MAX_TIMELINE_POINTS,
        ): List<TimelinePoint> {
            if (maxPoints <= 0) return emptyList()
            if (points.size <= maxPoints) return points
            if (maxPoints == 1) return listOf(points.first())

            val result = ArrayList<TimelinePoint>(maxPoints)
            val step = (points.size - 1).toDouble() / (maxPoints - 1).toDouble()
            for (i in 0 until maxPoints) {
                val index = (i * step).roundToInt().coerceIn(0, points.lastIndex)
                result.add(points[index])
            }
            return result
        }

        /**
         * Computes RouteScore trust adjustment based on post-match stability.
         * Clean matches (avgJitterMs < 8.0 && failoverCount == 0) earn +5 trust (capped at 100).
         * High jitter or failovers deduct trust points.
         */
        fun computeTrustDelta(avgJitterMs: Double, failoverCount: Int): Int {
            return when {
                avgJitterMs < 8.0 && failoverCount == 0 -> 5
                failoverCount > 0 -> -(6 + (failoverCount * 4)).coerceAtMost(25)
                avgJitterMs >= 15.0 -> -10
                else -> -3
            }
        }

        private fun roundOneDecimal(value: Double): Double =
            if (value.isNaN() || value.isInfinite()) 0.0 else (value * 10.0).roundToInt() / 10.0

        private fun roundOneDecimalFloat(value: Float): Float =
            if (value.isNaN() || value.isInfinite()) 0f else (value * 10f).roundToInt() / 10f
    }
}
