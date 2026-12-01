package com.netforge.booster

import com.netforge.booster.turbo.BackgroundLockdownController
import com.netforge.booster.turbo.CellularRadioController
import com.netforge.booster.turbo.GpuReliefController
import com.netforge.booster.turbo.NetForgeShellUserService
import com.netforge.booster.turbo.ShizukuBridge
import com.netforge.booster.turbo.ThermalRamMonitor
import com.netforge.booster.turbo.ThermalSeverity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetForgePhase3UnitTest {

    @Test
    fun shizukuResponseParser_parsesSuccessAndFailureExitCodes() {
        val ok = ShizukuBridge.parseServiceResponse(
            "${NetForgeShellUserService.EXIT_PREFIX}0\nuid=2000(shell) gid=2000(shell)",
        )
        assertTrue(ok.success)
        assertEquals(0, ok.exitCode)
        assertEquals("uid=2000(shell) gid=2000(shell)", ok.output)
        assertNull(ok.error)

        val fail = ShizukuBridge.parseServiceResponse(
            "${NetForgeShellUserService.EXIT_PREFIX}124\nCommand timed out after 8s",
        )
        assertFalse(fail.success)
        assertEquals(124, fail.exitCode)
        assertEquals("Command timed out after 8s", fail.error)

        val nullRes = ShizukuBridge.parseServiceResponse(null)
        assertFalse(nullRes.success)
        assertEquals(-1, nullRes.exitCode)
    }

    @Test
    fun gpuReliefSettingParser_handlesValidNullAndCorruptOutputs() {
        assertEquals("1.0", GpuReliefController.parseSettingFloat("1.0"))
        assertEquals("0.5", GpuReliefController.parseSettingFloat(" 0.5 \n"))
        assertEquals("1.0", GpuReliefController.parseSettingFloat("null"))
        assertEquals("1.0", GpuReliefController.parseSettingFloat(""))
        assertEquals("1.0", GpuReliefController.parseSettingFloat("-2.0"))
        assertEquals("1.0", GpuReliefController.parseSettingFloat("99.0"))
        assertEquals("1.0", GpuReliefController.parseSettingFloat("not_a_number"))
    }

    @Test
    fun backgroundLockdownFilter_protectsCriticalAppsAndRejectsShellInjection() {
        val installed = listOf(
            "com.netforge.booster",
            "moe.shizuku.privileged.api",
            "com.android.systemui",
            "com.google.android.gms",
            "com.android.providers.telephony",
            "com.activision.callofduty.shooter",
            "com.example.socialapp",
            "com.example.shopping",
            "com.bad.pkg; rm -rf /",
            "invalid",
        )

        val filtered = BackgroundLockdownController.filterLockdownCandidates(
            installedPackages = installed,
            protectedPackages = setOf("com.activision.callofduty.shooter"),
            selfPackage = "com.netforge.booster",
        )

        assertEquals(
            listOf("com.example.shopping", "com.example.socialapp"),
            filtered,
        )
        assertFalse(BackgroundLockdownController.isValidPackageName("com.bad.pkg; rm -rf /"))
        assertTrue(BackgroundLockdownController.isValidPackageName("com.example.socialapp"))
    }

    @Test
    fun cellularRadioController_validatesSafeModesAndParsesDualSimSettings() {
        assertTrue(CellularRadioController.isSafeNetworkModeCode(11))
        assertTrue(CellularRadioController.isSafeNetworkModeCode(26))
        assertFalse(CellularRadioController.isSafeNetworkModeCode(999))

        val cmd = CellularRadioController.buildRadioLockCommand(11)
        assertTrue(cmd.contains("preferred_network_mode 11"))
        assertTrue(cmd.contains("preferred_network_mode1 11"))

        assertEquals("26", CellularRadioController.parseNetworkModeSetting("26\n"))
        assertEquals("26,11", CellularRadioController.parseNetworkModeSetting("26,11"))
        assertNull(CellularRadioController.parseNetworkModeSetting("null"))
        assertNull(CellularRadioController.parseNetworkModeSetting("26; reboot"))

        assertEquals("0", CellularRadioController.parseBinarySetting("0"))
        assertEquals("1", CellularRadioController.parseBinarySetting("invalid", "1"))
    }

    @Test
    fun thermalRamMonitor_parsesThermalZonesClassifiesSeverityAndComputesRam() {
        val rawZones = """
            -1000
            34500
            68200
            41
            999999
        """.trimIndent()
        val maxCpu = ThermalRamMonitor.parseMaxThermalZoneTempC(rawZones)
        assertEquals(68.2f, maxCpu!!, 0.01f)

        assertEquals(
            ThermalSeverity.COOL,
            ThermalRamMonitor.classifyThermalSeverity(batteryTempC = 32.0f, cpuTempC = 45.0f, androidThermalStatus = 0),
        )
        assertEquals(
            ThermalSeverity.WARM,
            ThermalRamMonitor.classifyThermalSeverity(batteryTempC = 37.0f, cpuTempC = 54.0f, androidThermalStatus = 0),
        )
        assertEquals(
            ThermalSeverity.HOT,
            ThermalRamMonitor.classifyThermalSeverity(batteryTempC = 40.0f, cpuTempC = 66.0f, androidThermalStatus = 1),
        )
        assertEquals(
            ThermalSeverity.THROTTLING,
            ThermalRamMonitor.classifyThermalSeverity(batteryTempC = 43.5f, cpuTempC = 80.0f, androidThermalStatus = 3),
        )

        assertEquals(75, ThermalRamMonitor.computeRamUsagePercent(totalMb = 8000, availMb = 2000))
        assertEquals(0, ThermalRamMonitor.computeRamUsagePercent(totalMb = 0, availMb = 0))
    }
}
