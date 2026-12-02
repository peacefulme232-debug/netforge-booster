package com.netforge.booster

import com.netforge.booster.ai.HeartbeatStateMachine
import com.netforge.booster.net.DetourGuard
import com.netforge.booster.turbo.BuiltInAdbManager
import com.netforge.booster.turbo.BuiltInAdbState
import com.netforge.booster.turbo.DeviceTurboController
import com.netforge.booster.turbo.PrivilegedBackend
import com.netforge.booster.turbo.ShizukuState
import com.netforge.booster.turbo.ShizukuStatus
import com.netforge.booster.turbo.ThermalRamMonitor
import com.netforge.booster.turbo.UnifiedShellExecutor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetForgeV2UnitTest {

    @Test
    fun detourGuard_blocksOverseasAndUnreachableWarpAndAllowsLocalOrCustomConf() {
        // Real-world MTN Nigeria scenario: Direct ~45ms vs WARP AMS ~167.7ms
        val mtnDetour = DetourGuard.evaluate(directRttMs = 45.0, warpRttMs = 167.7)
        assertTrue(mtnDetour.blocked)
        assertTrue(mtnDetour.warningMessage.contains("Carrier routes WARP overseas"))
        assertTrue(mtnDetour.warningMessage.contains("Zero-Detour Firewall"))

        // Unreachable WARP (999ms, 0ms, NaN, Infinity) MUST be blocked!
        val unreachableWarp = DetourGuard.evaluate(directRttMs = 45.0, warpRttMs = 999.0)
        assertTrue(unreachableWarp.blocked)
        assertTrue(unreachableWarp.warningMessage.contains("unreachable"))

        val nanWarp = DetourGuard.evaluate(directRttMs = 45.0, warpRttMs = Double.NaN)
        assertTrue(nanWarp.blocked)

        val zeroWarp = DetourGuard.evaluate(directRttMs = 45.0, warpRttMs = 0.0)
        assertTrue(zeroWarp.blocked)

        // Absolute threshold > 85ms blocked even if direct is 75ms
        val absoluteDetour = DetourGuard.evaluate(directRttMs = 75.0, warpRttMs = 92.0)
        assertTrue(absoluteDetour.blocked)

        // Relative threshold > direct + 15ms blocked even if < 85ms
        val relativeDetour = DetourGuard.evaluate(directRttMs = 30.0, warpRttMs = 50.0)
        assertTrue(relativeDetour.blocked)

        // Good local peering (within +15ms and <= 85ms) allowed
        val goodPeering = DetourGuard.evaluate(directRttMs = 35.0, warpRttMs = 42.0)
        assertFalse(goodPeering.blocked)

        // Custom local WireGuard .conf is never blocked by WARP detour guard
        val customConf = DetourGuard.evaluate(directRttMs = 45.0, warpRttMs = 167.7, isCustomConf = true)
        assertFalse(customConf.blocked)
    }

    @Test
    fun unifiedShellExecutor_respectsPriorityAndNeverFakesActive() {
        val adbConnected = BuiltInAdbState(connected = true, paired = true, message = "ADB Active")
        val adbDisconnected = BuiltInAdbState(connected = false, paired = true, message = "ADB Paired")
        val shizukuReady = ShizukuState(status = ShizukuStatus.READY, message = "Shizuku Active", serviceBound = true)
        val shizukuOff = ShizukuState(status = ShizukuStatus.NOT_RUNNING, message = "Shizuku Off")

        // Priority 1: Built-In ADB wins even if Shizuku is also ready
        val p1 = UnifiedShellExecutor.resolveState(adbConnected, shizukuReady)
        assertEquals(PrivilegedBackend.BUILT_IN_ADB, p1.backend)
        assertTrue(p1.isConnected)

        // Priority 2: Shizuku fallback when Built-In ADB is disconnected
        val p2 = UnifiedShellExecutor.resolveState(adbDisconnected, shizukuReady)
        assertEquals(PrivilegedBackend.SHIZUKU, p2.backend)
        assertTrue(p2.isConnected)

        // Priority 3: Honest Standard Mode when neither is connected
        val p3 = UnifiedShellExecutor.resolveState(adbDisconnected, shizukuOff)
        assertEquals(PrivilegedBackend.STANDARD, p3.backend)
        assertFalse(p3.isConnected)
        assertFalse(p3.statusLabel.contains("ACTIVE"))
    }

    @Test
    fun builtInAdbOutputParser_extractsExitCodeAndRejectsTruncatedStreams() {
        val ok = BuiltInAdbManager.parseMarkedShellOutput("uid=2000(shell)\r\n__NF_EXIT__:0\r\n")
        assertTrue(ok.success)
        assertEquals(0, ok.exitCode)
        assertEquals("uid=2000(shell)", ok.output)

        val fail = BuiltInAdbManager.parseMarkedShellOutput("Error: permission denied\n__NF_EXIT__:1\n")
        assertFalse(fail.success)
        assertEquals(1, fail.exitCode)
        assertEquals("Error: permission denied", fail.error)

        // Truncated stream without EXIT_MARKER must NOT be treated as success
        val truncated = BuiltInAdbManager.parseMarkedShellOutput("partial output without marker")
        assertFalse(truncated.success)
        assertEquals(-1, truncated.exitCode)
    }

    @Test
    fun versionAwareGameModeCommands_includeModePerformanceAndNeverEmitInvalidFps() {
        val pkg = "com.activision.callofduty.shooter"

        // API 34/35 without FPS cap (null or 0 must NOT emit --fps, MUST include --mode performance)
        val api35NoFps = DeviceTurboController.buildRenderScaleCommandForApi(pkg, "0.70", fpsCap = 0, apiLevel = 35)
        assertEquals("cmd game set --mode performance --downscale 0.70 $pkg && cmd game mode performance $pkg", api35NoFps)
        assertFalse(api35NoFps.contains("--fps"))

        // API 34/35 with valid FPS cap (60/90/120)
        val api35Fps90 = DeviceTurboController.buildRenderScaleCommandForApi(pkg, "0.75", fpsCap = 90, apiLevel = 35)
        assertEquals("cmd game set --mode performance --downscale 0.75 --fps 90 $pkg && cmd game mode performance $pkg", api35Fps90)

        // API 33 device_config overlay
        val api33 = DeviceTurboController.buildRenderScaleCommandForApi(pkg, "0.85", fpsCap = 60, apiLevel = 33)
        assertEquals("device_config put game_overlay $pkg mode=2,downscaleFactor=0.85,fps=60 && cmd game mode performance $pkg", api33)

        // API 31/32 cmd game downscale
        val api31 = DeviceTurboController.buildRenderScaleCommandForApi(pkg, "0.75", fpsCap = null, apiLevel = 31)
        assertEquals("cmd game downscale 0.75 $pkg", api31)

        // Shader warmup includes -f flag
        assertEquals("cmd package compile -m speed-profile -f $pkg", DeviceTurboController.buildShaderWarmupCommand(pkg))
    }

    @Test
    fun realFpsAndThermalHeadroomParsers_handleValidAndInvalidOutputsHonestly() {
        val sfOutput = """
            SurfaceFlinger TimeStats:
            totalFrames = 1240
            averageFPS = 59.84
        """.trimIndent()
        assertEquals(60, ThermalRamMonitor.parseSurfaceFlingerFps(sfOutput))
        assertNull(ThermalRamMonitor.parseSurfaceFlingerFps("no fps here"))

        // 4 frames spaced 16.666ms apart = 60 FPS
        val gfxOutput = """
            ---PROFILEDATA---
            Flags,IntendedVsync,Vsync
            0,1000000000,1000000000
            0,1016666667,1016666667
            0,1033333333,1033333333
            0,1050000000,1050000000
            ---PROFILEDATA---
        """.trimIndent()
        assertEquals(60, ThermalRamMonitor.parseGfxInfoFramestatsFps(gfxOutput))
        assertNull(ThermalRamMonitor.parseGfxInfoFramestatsFps("empty"))

        // Headroom parser must extract 0.42 (not 10!) and reject error lines
        assertEquals(0.42f, ThermalRamMonitor.parseThermalHeadroomOutput("Headroom (10s): 0.42")!!, 0.001f)
        assertEquals(0.42f, ThermalRamMonitor.parseThermalHeadroomOutput("Thermal headroom: 0.42")!!, 0.001f)
        assertNull(ThermalRamMonitor.parseThermalHeadroomOutput("Error 1: service unavailable"))
        assertNull(ThermalRamMonitor.parseThermalHeadroomOutput("unavailable"))
    }

    @Test
    fun doubleMatchFix_constantsEnforce45sGraceAnd90sMinimumDuration() {
        assertEquals(45, HeartbeatStateMachine.MATCH_END_CONSECUTIVE_SECONDS)
        assertEquals(90, HeartbeatStateMachine.MIN_PERSIST_DURATION_SEC)
    }
}
