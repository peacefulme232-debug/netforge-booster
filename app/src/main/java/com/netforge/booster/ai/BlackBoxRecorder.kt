package com.netforge.booster.ai

import android.content.Context
import com.netforge.booster.data.MatchSessionDao
import com.netforge.booster.data.MatchSessionEntity
import com.netforge.booster.data.RouteScoreDao
import com.netforge.booster.data.RouteScoreEntity
import com.netforge.booster.net.BoostOptions
import com.netforge.booster.net.EndpointScanner
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import kotlin.math.roundToInt

@Serializable
data class TimelinePoint(
    val sec: Int,
    val pingMs: Double,
    val jitterMs: Double,
    val tempC: Float,
    val swapped: Boolean,
)

@Serializable
data class ActiveMatchDraft(
    val startedAt: Long,
    val lastUpdatedAt: Long,
    val durationSec: Int,
    val targetPackage: String,
    val powerMode: String,
    val activeEndpoint: String,
    val failoverCount: Int,
    val points: List<TimelinePoint>,
)

/**
 * In-memory Black-Box Telemetry Recorder for active matches with 15-second atomic checkpointing.
 * Records 1-second snapshots, caps/downsamples to max 360 points, checkpoints ActiveMatchDraft
 * atomically every 15 seconds for crash/kill recovery, updates RouteScoreDao trust,
 * persists MatchSessionEntity BEFORE calling Groq AI, and then updates aiReport in Room.
 */
class BlackBoxRecorder(
    context: Context,
    private val matchSessionDao: MatchSessionDao,
    private val routeScoreDao: RouteScoreDao,
    private val groqCoachClient: GroqCoachClient,
) {
    private val appContext = context.applicationContext
    private val exceptionHandler = CoroutineExceptionHandler { _, _ -> }
    private val checkpointScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)
    private val lock = Any()

    private val recordedPoints = mutableListOf<TimelinePoint>()
    private var matchStartedAtMs: Long = 0L
    private var lastEndpoint: String = ""
    private var currentTargetPackage: String = BoostOptions.DEFAULT_GAME_PACKAGE
    private var currentPowerMode: String = "SMART_COMBAT"
    private var baselineFailoverCount: Int = 0
    private var latestFailoverCount: Int = 0
    private var lastCheckpointSec: Int = 0
    private var recording: Boolean = false

    private val draftFile: File
        get() = File(appContext.filesDir, ACTIVE_MATCH_DRAFT_FILE)

    fun isRecording(): Boolean = synchronized(lock) { recording }

    fun currentRecordedDurationSec(nowMs: Long = System.currentTimeMillis()): Int = synchronized(lock) {
        if (!recording) return 0
        val elapsedFromStart = if (matchStartedAtMs > 0L) ((nowMs - matchStartedAtMs) / 1000L).toInt() else 0
        val lastPointSec = recordedPoints.lastOrNull()?.sec ?: 0
        maxOf(elapsedFromStart, lastPointSec).coerceAtLeast(0)
    }

    fun discardRecording() {
        synchronized(lock) {
            recording = false
            recordedPoints.clear()
            matchStartedAtMs = 0L
            lastCheckpointSec = 0
        }
        deleteDraftFile(draftFile)
    }

    fun startRecording(
        initialEndpoint: String,
        initialFailoverCount: Int,
        nowMs: Long = System.currentTimeMillis(),
        targetPackage: String = BoostOptions.DEFAULT_GAME_PACKAGE,
        powerMode: String = "SMART_COMBAT",
    ) {
        synchronized(lock) {
            recordedPoints.clear()
            matchStartedAtMs = nowMs
            lastEndpoint = initialEndpoint
            currentTargetPackage = targetPackage.ifBlank { BoostOptions.DEFAULT_GAME_PACKAGE }
            currentPowerMode = powerMode.ifBlank { "SMART_COMBAT" }
            baselineFailoverCount = initialFailoverCount
            latestFailoverCount = initialFailoverCount
            lastCheckpointSec = 0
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
        var draftToPersist: ActiveMatchDraft? = null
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

            // Checkpoint atomically every 15 seconds during IN_MATCH.
            if (sec >= CHECKPOINT_INTERVAL_SEC && (sec - lastCheckpointSec) >= CHECKPOINT_INTERVAL_SEC) {
                lastCheckpointSec = sec
                val nowMs = System.currentTimeMillis()
                val duration = maxOf(
                    ((nowMs - matchStartedAtMs) / 1000L).toInt(),
                    sec,
                ).coerceAtLeast(1)
                draftToPersist = ActiveMatchDraft(
                    startedAt = if (matchStartedAtMs > 0L) matchStartedAtMs else (nowMs - duration * 1000L),
                    lastUpdatedAt = nowMs,
                    durationSec = duration,
                    targetPackage = currentTargetPackage,
                    powerMode = currentPowerMode,
                    activeEndpoint = lastEndpoint.ifBlank { "162.159.192.1:2408" },
                    failoverCount = (latestFailoverCount - baselineFailoverCount).coerceAtLeast(0),
                    points = downsampleTimeline(recordedPoints.toList(), MAX_TIMELINE_POINTS),
                )
            }
        }

        draftToPersist?.let { draft ->
            checkpointScope.launch {
                writeDraftAtomically(draftFile, draft)
            }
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
            lastCheckpointSec = 0
        }

        // Delete active match draft cleanly on normal match completion.
        deleteDraftFile(draftFile)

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
        val timelineJson = runCatching { draftJson.encodeToString(cappedTimeline) }.getOrDefault("[]")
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

    /**
     * On app startup (when Boost is not active), recovers an orphaned ActiveMatchDraft
     * with durationSec >= 15 into MatchSessionDao, runs the Offline/Groq analyzer prefixed
     * with "[Recovered Session]", and deletes the draft file.
     */
    suspend fun recoverOrphanedMatchIfAny(isBoostActive: Boolean): MatchSessionEntity? =
        withContext(Dispatchers.IO) {
            if (isBoostActive || isRecording()) return@withContext null
            if (!draftFile.exists()) return@withContext null

            val raw = runCatching { draftFile.readText(Charsets.UTF_8) }.getOrNull()
            val draft = raw?.let { deserializeDraft(it) }
            if (draft == null || draft.durationSec < MIN_RECOVERABLE_DURATION_SEC) {
                deleteDraftFile(draftFile)
                return@withContext null
            }

            val baseEntity = buildRecoveredSessionEntity(draft)
            val offlineReport = "$RECOVERED_PREFIX\n${GroqCoachClient.buildOfflineRookieReport(baseEntity)}"
            val entityToSave = baseEntity.copy(aiReport = offlineReport)

            val insertedId = runCatching {
                val id = matchSessionDao.insert(entityToSave)
                matchSessionDao.pruneOldSessions(MAX_STORED_SESSIONS)
                id
            }.getOrDefault(0L)

            // Delete draft immediately after persisting to Room so it can never duplicate.
            deleteDraftFile(draftFile)

            val savedEntity = entityToSave.copy(id = insertedId)
            val analyzedReport = runCatching {
                val rawReport = groqCoachClient.analyzeMatch(savedEntity)
                if (rawReport.startsWith(RECOVERED_PREFIX)) rawReport else "$RECOVERED_PREFIX\n$rawReport"
            }.getOrDefault(offlineReport)

            if (insertedId > 0L && analyzedReport != savedEntity.aiReport) {
                runCatching {
                    matchSessionDao.updateAiReport(insertedId, analyzedReport)
                }
            }

            savedEntity.copy(aiReport = analyzedReport)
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
        const val CHECKPOINT_INTERVAL_SEC = 15
        const val MIN_RECOVERABLE_DURATION_SEC = 15
        const val ACTIVE_MATCH_DRAFT_FILE = "active_match_draft.json"
        const val RECOVERED_PREFIX = "[Recovered Session]"

        internal val draftJson = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        fun serializeDraft(draft: ActiveMatchDraft): String = draftJson.encodeToString(draft)

        fun deserializeDraft(raw: String): ActiveMatchDraft? = runCatching {
            draftJson.decodeFromString<ActiveMatchDraft>(raw)
        }.getOrNull()

        fun buildRecoveredSessionEntity(draft: ActiveMatchDraft): MatchSessionEntity {
            val capped = downsampleTimeline(draft.points, MAX_TIMELINE_POINTS)
            val avgPing = capped.map { it.pingMs }.average().takeIf { !it.isNaN() } ?: 0.0
            val maxPing = capped.maxOfOrNull { it.pingMs } ?: 0.0
            val avgJitter = capped.map { it.jitterMs }.average().takeIf { !it.isNaN() } ?: 0.0
            val startTemp = capped.firstOrNull()?.tempC ?: 0f
            val peakTemp = capped.maxOfOrNull { it.tempC } ?: 0f
            val timelineJson = runCatching { draftJson.encodeToString(capped) }.getOrDefault("[]")
            val resolvedEndedAt = if (draft.lastUpdatedAt > draft.startedAt) {
                draft.lastUpdatedAt
            } else {
                draft.startedAt + (draft.durationSec * 1000L)
            }

            return MatchSessionEntity(
                startedAt = draft.startedAt,
                endedAt = resolvedEndedAt,
                durationSec = draft.durationSec.coerceAtLeast(1),
                targetPackage = draft.targetPackage.ifBlank { BoostOptions.DEFAULT_GAME_PACKAGE },
                powerMode = draft.powerMode.ifBlank { "SMART_COMBAT" },
                activeEndpoint = draft.activeEndpoint.ifBlank { "162.159.192.1:2408" },
                avgPingMs = roundOneDecimal(avgPing),
                maxPingMs = roundOneDecimal(maxPing),
                avgJitterMs = roundOneDecimal(avgJitter),
                failoverCount = draft.failoverCount.coerceAtLeast(0),
                startTempC = roundOneDecimalFloat(startTemp),
                peakTempC = roundOneDecimalFloat(peakTemp),
                timelineJson = timelineJson,
                aiReport = "",
            )
        }

        internal fun writeDraftAtomically(target: File, draft: ActiveMatchDraft) {
            runCatching {
                val parent = target.parentFile
                if (parent != null && !parent.exists()) {
                    parent.mkdirs()
                }
                val tmp = File(target.parentFile, "${target.name}.tmp")
                val payload = serializeDraft(draft)
                tmp.writeText(payload, Charsets.UTF_8)
                if (!tmp.renameTo(target)) {
                    target.writeText(payload, Charsets.UTF_8)
                    tmp.delete()
                }
            }
        }

        internal fun deleteDraftFile(target: File) {
            runCatching {
                if (target.exists()) target.delete()
                val tmp = File(target.parentFile, "${target.name}.tmp")
                if (tmp.exists()) tmp.delete()
            }
        }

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
