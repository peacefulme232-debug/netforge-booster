package com.netforge.booster

import com.netforge.booster.ai.BlackBoxRecorder
import com.netforge.booster.ai.GroqCoachClient
import com.netforge.booster.ai.HeartbeatStateMachine
import com.netforge.booster.ai.HeartbeatTransition
import com.netforge.booster.ai.MatchPhase
import com.netforge.booster.ai.TimelinePoint
import com.netforge.booster.data.MatchSessionEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NetForgePhase4UnitTest {

    @Test
    fun heartbeatStateMachine_transitionsLobbyToInMatchToMatchEnded() {
        val sm = HeartbeatStateMachine()
        assertEquals(MatchPhase.IDLE, sm.phase)

        sm.onBoostStarted()
        assertEquals(MatchPhase.LOBBY, sm.phase)

        // 19 seconds of active traffic should stay in LOBBY
        repeat(19) {
            assertEquals(HeartbeatTransition.NONE, sm.onTick(4_000L))
            assertEquals(MatchPhase.LOBBY, sm.phase)
        }

        // 20th consecutive second >= 3,500 B/s enters IN_MATCH
        assertEquals(HeartbeatTransition.MATCH_STARTED, sm.onTick(3_500L))
        assertEquals(MatchPhase.IN_MATCH, sm.phase)
        assertEquals(20, sm.liveMatchSeconds)

        // Brief 20-second loading screen / killcam dip below 1,500 B/s should NOT end the match
        repeat(20) {
            assertEquals(HeartbeatTransition.NONE, sm.onTick(500L))
            assertEquals(MatchPhase.IN_MATCH, sm.phase)
        }
        // Recovery resets low counter
        assertEquals(HeartbeatTransition.NONE, sm.onTick(5_000L))
        assertEquals(MatchPhase.IN_MATCH, sm.phase)

        // 44 consecutive low seconds still stay in IN_MATCH
        repeat(44) {
            assertEquals(HeartbeatTransition.NONE, sm.onTick(1_200L))
            assertEquals(MatchPhase.IN_MATCH, sm.phase)
        }

        // 45th consecutive low second triggers MATCH_ENDED -> ANALYZING
        assertEquals(HeartbeatTransition.MATCH_ENDED, sm.onTick(1_499L))
        assertEquals(MatchPhase.ANALYZING, sm.phase)

        // After analysis completes with boost still active -> LOBBY
        sm.onAnalysisFinished(boostActive = true)
        assertEquals(MatchPhase.LOBBY, sm.phase)
        assertEquals(0, sm.liveMatchSeconds)
    }

    @Test
    fun blackBoxTimelineDownsampler_capsAt360PointsAndPreservesEndpoints() {
        val shortMatch = (0 until 120).map { sec ->
            TimelinePoint(sec = sec, pingMs = 25.0, jitterMs = 2.0, tempC = 36.0f, swapped = false)
        }
        assertEquals(120, BlackBoxRecorder.downsampleTimeline(shortMatch, 360).size)

        val longMatch = (0 until 900).map { sec ->
            TimelinePoint(sec = sec, pingMs = 25.0 + (sec % 10), jitterMs = 3.0, tempC = 38.5f, swapped = sec == 450)
        }
        val downsampled = BlackBoxRecorder.downsampleTimeline(longMatch, 360)
        assertEquals(360, downsampled.size)
        assertEquals(0, downsampled.first().sec)
        assertEquals(899, downsampled.last().sec)

        // Route trust delta verification
        assertTrue(BlackBoxRecorder.computeTrustDelta(avgJitterMs = 4.2, failoverCount = 0) > 0)
        assertTrue(BlackBoxRecorder.computeTrustDelta(avgJitterMs = 16.0, failoverCount = 0) < 0)
        assertTrue(BlackBoxRecorder.computeTrustDelta(avgJitterMs = 5.0, failoverCount = 2) < 0)
    }

    @Test
    fun offlineRookieAnalyzer_separatesThermalThrottlingFromNetworkInstability() {
        val thermalSession = sampleSession(
            avgJitterMs = 4.0,
            failoverCount = 0,
            startTempC = 36.0f,
            peakTempC = 42.5f,
        )
        val thermalReport = GroqCoachClient.buildOfflineRookieReport(thermalSession)
        assertEquals(4, thermalReport.lines().size)
        assertTrue(thermalReport.contains("Heat Caused the Stutters"))
        assertTrue(thermalReport.contains("GPU Relief"))

        val networkSession = sampleSession(
            avgJitterMs = 14.5,
            failoverCount = 2,
            startTempC = 34.0f,
            peakTempC = 37.0f,
        )
        val networkReport = GroqCoachClient.buildOfflineRookieReport(networkSession)
        assertEquals(4, networkReport.lines().size)
        assertTrue(networkReport.contains("Network Caused the Spikes"))
        assertTrue(networkReport.contains("LTE Lock"))

        val cleanSession = sampleSession(
            avgJitterMs = 3.1,
            failoverCount = 0,
            startTempC = 34.0f,
            peakTempC = 37.5f,
        )
        val cleanReport = GroqCoachClient.buildOfflineRookieReport(cleanSession)
        assertEquals(4, cleanReport.lines().size)
        assertTrue(cleanReport.contains("Clean & Locked In"))
    }

    private fun sampleSession(
        avgJitterMs: Double,
        failoverCount: Int,
        startTempC: Float,
        peakTempC: Float,
    ): MatchSessionEntity = MatchSessionEntity(
        id = 1L,
        startedAt = 1_700_000_000_000L,
        endedAt = 1_700_000_300_000L,
        durationSec = 300,
        targetPackage = "com.activision.callofduty.shooter",
        powerMode = "STANDARD",
        activeEndpoint = "162.159.192.1:2408",
        avgPingMs = 28.5,
        maxPingMs = 52.0,
        avgJitterMs = avgJitterMs,
        failoverCount = failoverCount,
        startTempC = startTempC,
        peakTempC = peakTempC,
        timelineJson = "[]",
        aiReport = "",
    )
}
