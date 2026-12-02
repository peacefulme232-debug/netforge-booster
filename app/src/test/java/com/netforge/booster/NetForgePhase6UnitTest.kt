package com.netforge.booster

import com.netforge.booster.ai.ActiveMatchDraft
import com.netforge.booster.ai.BlackBoxRecorder
import com.netforge.booster.ai.TimelinePoint
import com.netforge.booster.net.PhysicalNetworkChangeFilter
import com.netforge.booster.net.PhysicalNetworkSignature
import com.netforge.booster.net.PhysicalTransport
import com.netforge.booster.turbo.DeviceTurboController
import com.netforge.booster.util.NetForgeCrashHandler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetForgePhase6UnitTest {

    @Test
    fun renderScaleWhitelistAndPackageValidation_acceptsSafeValuesAndRejectsInjection() {
        // Strict render scale whitelist (V2 includes 0.70x Max FPS)
        assertTrue(DeviceTurboController.isValidRenderScale("0.70"))
        assertTrue(DeviceTurboController.isValidRenderScale("0.75"))
        assertTrue(DeviceTurboController.isValidRenderScale("0.85"))
        assertTrue(DeviceTurboController.isValidRenderScale("1.0"))

        assertFalse(DeviceTurboController.isValidRenderScale("1.10"))
        assertFalse(DeviceTurboController.isValidRenderScale("1.5"))
        assertFalse(DeviceTurboController.isValidRenderScale("0.5"))
        assertFalse(DeviceTurboController.isValidRenderScale("0.85; rm -rf /"))
        assertFalse(DeviceTurboController.isValidRenderScale(""))

        // Package name regex validation
        assertTrue(DeviceTurboController.isValidPackage("com.activision.callofduty.shooter"))
        assertTrue(DeviceTurboController.isValidPackage("com.example.game_v2"))
        assertFalse(DeviceTurboController.isValidPackage("com.bad.pkg; reboot"))
        assertFalse(DeviceTurboController.isValidPackage("com.bad.pkg && id"))
        assertFalse(DeviceTurboController.isValidPackage(""))
        assertFalse(DeviceTurboController.isValidPackage("..invalid"))

        // Primary Android 14/15 (--mode performance required), fallback Android 13, and reset commands
        val pkg = "com.activision.callofduty.shooter"
        assertEquals(
            "cmd game set --mode performance --downscale 0.85 $pkg && cmd game mode performance $pkg",
            DeviceTurboController.buildRenderScalePrimaryCommand(pkg, "0.85"),
        )
        assertEquals(
            "device_config put game_overlay $pkg mode=2,downscaleFactor=0.75 && cmd game mode performance $pkg",
            DeviceTurboController.buildRenderScaleFallbackCommand(pkg, "0.75"),
        )
        assertEquals(
            "cmd game reset $pkg ; device_config delete game_overlay $pkg ; cmd game mode standard $pkg",
            DeviceTurboController.buildRenderScaleResetCommand(pkg),
        )
    }

    @Test
    fun angleAndDisplayClarityBuilders_handleEnableRestoreAndNullDeletions() {
        val pkg = "com.activision.callofduty.shooter"

        // ANGLE enable & restore (previously unset -> settings delete)
        assertEquals(
            "settings put global angle_gl_driver_selection_pkgs $pkg && settings put global angle_gl_driver_selection_values angle",
            DeviceTurboController.buildAngleEnableCommand(pkg),
        )
        assertEquals(
            "settings delete global angle_gl_driver_selection_pkgs ; settings delete global angle_gl_driver_selection_values",
            DeviceTurboController.buildAngleRestoreCommand(origPkgs = null, origValues = null),
        )
        assertEquals(
            "settings put global angle_gl_driver_selection_pkgs com.prev.game ; settings put global angle_gl_driver_selection_values native",
            DeviceTurboController.buildAngleRestoreCommand(origPkgs = "com.prev.game", origValues = "native"),
        )
        assertEquals(
            "settings delete global angle_gl_driver_selection_pkgs ; settings delete global angle_gl_driver_selection_values",
            DeviceTurboController.buildAngleRestoreCommand(origPkgs = "com.prev; rm -rf /", origValues = "angle && id"),
        )

        // Zero-animation lock & Display Clarity restore
        val zeroAnim = DeviceTurboController.buildZeroAnimationCommand()
        assertTrue(zeroAnim.contains("window_animation_scale 0.0"))
        assertTrue(zeroAnim.contains("transition_animation_scale 0.0"))
        assertTrue(zeroAnim.contains("animator_duration_scale 0.0"))

        assertEquals(
            "settings put system min_refresh_rate 90",
            DeviceTurboController.buildRefreshRatePutCommand("min_refresh_rate", 90),
        )
        assertEquals(
            "settings put system peak_refresh_rate 120",
            DeviceTurboController.buildRefreshRatePutCommand("peak_refresh_rate", 120),
        )

        val animRestore = DeviceTurboController.buildAnimationRestoreCommand(
            windowScale = "1.0",
            transitionScale = null,
            animatorScale = "0.5",
        )
        assertEquals(
            "settings put global window_animation_scale 1.0 ; settings delete global transition_animation_scale ; settings put global animator_duration_scale 0.5",
            animRestore,
        )

        val hzRestoreNull = DeviceTurboController.buildRefreshRateRestoreCommand(minHz = null, peakHz = null)
        assertEquals(
            "settings delete system min_refresh_rate ; settings delete system peak_refresh_rate",
            hzRestoreNull,
        )
        val hzRestoreSaved = DeviceTurboController.buildRefreshRateRestoreCommand(minHz = "60", peakHz = "90")
        assertEquals(
            "settings put system min_refresh_rate 60 ; settings put system peak_refresh_rate 90",
            hzRestoreSaved,
        )
    }

    @Test
    fun physicalNetworkAntiLoopFilter_ignoresVpnInitialAndDuplicatesAndTriggersOnRealSwitch() {
        val filter = PhysicalNetworkChangeFilter()
        val wifiSig = PhysicalNetworkSignature(networkHandle = 101L, transport = PhysicalTransport.WIFI)
        val cellSig = PhysicalNetworkSignature(networkHandle = 202L, transport = PhysicalTransport.CELLULAR)
        val vpnSig = PhysicalNetworkSignature(networkHandle = 999L, transport = PhysicalTransport.OTHER)

        // VPN network (isNotVpn = false) must always be ignored
        assertFalse(
            filter.evaluateEvent(hasInternet = true, isNotVpn = false, isValidated = true, signature = vpnSig),
        )

        // Unvalidated network must be ignored
        assertFalse(
            filter.evaluateEvent(hasInternet = true, isNotVpn = true, isValidated = false, signature = wifiSig),
        )

        // Initial callback on registration must be ignored (records baseline)
        assertFalse(
            filter.evaluateEvent(hasInternet = true, isNotVpn = true, isValidated = true, signature = wifiSig),
        )

        // Duplicate callback for same Wi-Fi network must be ignored
        assertFalse(
            filter.evaluateEvent(hasInternet = true, isNotVpn = true, isValidated = true, signature = wifiSig),
        )

        // Real physical switch from Wi-Fi -> Cellular must trigger healing
        assertTrue(
            filter.evaluateEvent(hasInternet = true, isNotVpn = true, isValidated = true, signature = cellSig),
        )

        // Repeated callback on same Cellular network must be ignored
        assertFalse(
            filter.evaluateEvent(hasInternet = true, isNotVpn = true, isValidated = true, signature = cellSig),
        )

        // Switching back to Wi-Fi must trigger healing again
        assertTrue(
            filter.evaluateEvent(hasInternet = true, isNotVpn = true, isValidated = true, signature = wifiSig),
        )
    }

    @Test
    fun activeMatchDraft_roundTripSerializationAndRecoveredEntityBuild() {
        val draft = ActiveMatchDraft(
            startedAt = 1_700_000_000_000L,
            lastUpdatedAt = 1_700_000_090_000L,
            durationSec = 90,
            targetPackage = "com.activision.callofduty.shooter",
            powerMode = "THERMAL_GUARD",
            activeEndpoint = "162.159.192.1:2408",
            failoverCount = 1,
            points = listOf(
                TimelinePoint(sec = 15, pingMs = 28.0, jitterMs = 3.2, tempC = 37.0f, swapped = false),
                TimelinePoint(sec = 45, pingMs = 34.0, jitterMs = 5.4, tempC = 40.5f, swapped = true),
                TimelinePoint(sec = 90, pingMs = 31.0, jitterMs = 4.0, tempC = 41.2f, swapped = false),
            ),
        )

        val encoded = BlackBoxRecorder.serializeDraft(draft)
        val decoded = BlackBoxRecorder.deserializeDraft(encoded)
        assertNotNull(decoded)
        assertEquals(draft, decoded)

        val entity = BlackBoxRecorder.buildRecoveredSessionEntity(decoded!!)
        assertEquals(90, entity.durationSec)
        assertEquals("com.activision.callofduty.shooter", entity.targetPackage)
        assertEquals("THERMAL_GUARD", entity.powerMode)
        assertEquals("162.159.192.1:2408", entity.activeEndpoint)
        assertEquals(1, entity.failoverCount)
        assertEquals(31.0, entity.avgPingMs, 0.1)
        assertEquals(34.0, entity.maxPingMs, 0.1)
        assertEquals(37.0f, entity.startTempC, 0.05f)
        assertEquals(41.2f, entity.peakTempC, 0.05f)
        assertTrue(entity.timelineJson.contains("\"sec\":90"))
    }

    @Test
    fun crashLogFormatter_includesMetadataAndEnforces16KbTruncationGuard() {
        val sampleException = IllegalStateException("Simulated mid-match failure")
        val smallReport = NetForgeCrashHandler.formatCrashReport(
            timestampIso = "2026-12-01T12:00:00Z",
            appVersion = "1.0.0 (1)",
            sdkInt = 35,
            deviceModel = "TECNO POVA 6",
            threadName = "main",
            throwable = sampleException,
        )
        assertTrue(smallReport.contains("Timestamp: 2026-12-01T12:00:00Z"))
        assertTrue(smallReport.contains("App Version: 1.0.0 (1)"))
        assertTrue(smallReport.contains("Android SDK: 35"))
        assertTrue(smallReport.contains("Device: TECNO POVA 6"))
        assertTrue(smallReport.contains("Simulated mid-match failure"))
        assertTrue(smallReport.toByteArray(Charsets.UTF_8).size <= NetForgeCrashHandler.MAX_CRASH_LOG_BYTES)

        // Verify 16 KB truncation guard on oversized payload
        val hugeMessage = "X".repeat(40_000)
        val hugeException = RuntimeException(hugeMessage)
        val truncatedReport = NetForgeCrashHandler.formatCrashReport(
            timestampIso = "2026-12-01T12:00:00Z",
            appVersion = "1.0.0 (1)",
            sdkInt = 35,
            deviceModel = "TECNO POVA 6",
            threadName = "worker-1",
            throwable = hugeException,
            maxBytes = NetForgeCrashHandler.MAX_CRASH_LOG_BYTES,
        )
        val byteLen = truncatedReport.toByteArray(Charsets.UTF_8).size
        assertTrue("Expected <= 16384 bytes, got $byteLen", byteLen <= NetForgeCrashHandler.MAX_CRASH_LOG_BYTES)
        assertTrue(truncatedReport.endsWith("...[TRUNCATED AT 16 KB]"))
    }
}
