package com.netforge.booster.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Analytics
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.netforge.booster.net.NetworkMode
import com.netforge.booster.net.ScannedEndpoint
import com.netforge.booster.ui.InstalledAppInfo
import com.netforge.booster.ui.NetForgeUiState
import com.netforge.booster.ui.PowerMode
import com.netforge.booster.ui.theme.NeonCyan
import com.netforge.booster.ui.theme.ObsidianBackground
import com.netforge.booster.ui.theme.ObsidianCard
import com.netforge.booster.ui.theme.ObsidianCardBorder
import com.netforge.booster.ui.theme.TextSecondary

enum class NetForgeTab(val label: String, val icon: ImageVector) {
    HOME("Home", Icons.Rounded.Home),
    MATCH_LAB("Match Lab", Icons.Rounded.Analytics),
    SETTINGS("Settings", Icons.Rounded.Tune),
}

@Composable
fun NetForgeRootScreen(
    uiState: NetForgeUiState,
    onSelectNetworkMode: (NetworkMode) -> Unit,
    onForceWarpAnyway: () -> Unit,
    onDismissDetourWarning: () -> Unit,
    onSelectPowerMode: (PowerMode) -> Unit,
    onToggleBoost: () -> Unit,
    onLaunchGame: () -> Unit,
    onPanicSwap: () -> Unit,
    onPurgeAndRefresh: () -> Unit,
    onScanRoutes: () -> Unit,
    onSelectRoute: (ScannedEndpoint) -> Unit,
    onToggleGpuRelief: (Boolean) -> Unit,
    onToggleRadioLock: (Boolean) -> Unit,
    onOpenRadioInfo: () -> Unit,
    onToggleFloatingHud: (Boolean) -> Unit,
    onRequestBatteryUnrestrict: () -> Unit,
    onDismissBatteryBanner: () -> Unit,
    onAnalyzeNow: () -> Unit,
    onSelectSession: (Long) -> Unit,
    onDeleteSession: (Long) -> Unit,
    onClearAllSessions: () -> Unit,
    onLoadApps: suspend () -> List<InstalledAppInfo>,
    onSaveAndTestAi: (String, String) -> Unit,
    onSelectTargetGame: (String, String) -> Unit,
    onToggleFirewallWhitelist: (String) -> Unit,
    onStartWirelessAdbPairing: () -> Unit,
    onReconnectWirelessAdb: () -> Unit,
    onPairWirelessAdbManual: (String, String) -> Unit,
    onRequestShizukuPermission: () -> Unit,
    onSelectGpuDownscale: (String) -> Unit,
    onSelectFpsCap: (Int?) -> Unit,
    onToggleAngleDriver: (Boolean) -> Unit,
    onToggleDisplayClarityLock: (Boolean) -> Unit,
    onWarmupGameShaders: () -> Unit,
    onOpenAppInfo: () -> Unit,
    onClearCrashLog: () -> Unit,
    onSetMtu: (Int) -> Unit,
    onReregisterWarp: () -> Unit,
    onImportManualConf: (String) -> Unit,
) {
    var selectedTab by rememberSaveable { mutableStateOf(NetForgeTab.HOME) }

    Scaffold(
        containerColor = ObsidianBackground,
        bottomBar = {
            FloatingGlassBottomBar(
                selectedTab = selectedTab,
                onSelectTab = { selectedTab = it },
            )
        },
    ) { innerPadding ->
        when (selectedTab) {
            NetForgeTab.HOME -> HomeScreen(
                uiState = uiState,
                contentPadding = innerPadding,
                onSelectNetworkMode = onSelectNetworkMode,
                onForceWarpAnyway = onForceWarpAnyway,
                onDismissDetourWarning = onDismissDetourWarning,
                onSelectPowerMode = onSelectPowerMode,
                onToggleBoost = onToggleBoost,
                onLaunchGame = onLaunchGame,
                onPanicSwap = onPanicSwap,
                onPurgeAndRefresh = onPurgeAndRefresh,
                onScanRoutes = onScanRoutes,
                onSelectRoute = onSelectRoute,
                onStartWirelessAdbPairing = onStartWirelessAdbPairing,
                onReconnectWirelessAdb = onReconnectWirelessAdb,
                onToggleGpuRelief = onToggleGpuRelief,
                onToggleRadioLock = onToggleRadioLock,
                onOpenRadioInfo = onOpenRadioInfo,
                onToggleFloatingHud = onToggleFloatingHud,
                onRequestBatteryUnrestrict = onRequestBatteryUnrestrict,
                onDismissBatteryBanner = onDismissBatteryBanner,
            )

            NetForgeTab.MATCH_LAB -> MatchLabScreen(
                uiState = uiState,
                contentPadding = innerPadding,
                onAnalyzeNow = onAnalyzeNow,
                onSelectSession = onSelectSession,
                onDeleteSession = onDeleteSession,
                onClearAllSessions = onClearAllSessions,
            )

            NetForgeTab.SETTINGS -> SettingsScreen(
                uiState = uiState,
                contentPadding = innerPadding,
                onLoadApps = onLoadApps,
                onSaveAndTestAi = onSaveAndTestAi,
                onSelectTargetGame = onSelectTargetGame,
                onToggleFirewallWhitelist = onToggleFirewallWhitelist,
                onStartWirelessAdbPairing = onStartWirelessAdbPairing,
                onReconnectWirelessAdb = onReconnectWirelessAdb,
                onPairWirelessAdbManual = onPairWirelessAdbManual,
                onRequestShizukuPermission = onRequestShizukuPermission,
                onSelectGpuDownscale = onSelectGpuDownscale,
                onSelectFpsCap = onSelectFpsCap,
                onToggleAngleDriver = onToggleAngleDriver,
                onToggleDisplayClarityLock = onToggleDisplayClarityLock,
                onWarmupGameShaders = onWarmupGameShaders,
                onRequestBatteryUnrestrict = onRequestBatteryUnrestrict,
                onOpenAppInfo = onOpenAppInfo,
                onClearCrashLog = onClearCrashLog,
                onSetMtu = onSetMtu,
                onReregisterWarp = onReregisterWarp,
                onImportManualConf = onImportManualConf,
            )
        }
    }
}

@Composable
private fun FloatingGlassBottomBar(
    selectedTab: NetForgeTab,
    onSelectTab: (NetForgeTab) -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            color = ObsidianCard.copy(alpha = 0.94f),
            border = BorderStroke(1.dp, ObsidianCardBorder),
            shadowElevation = 10.dp,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                NetForgeTab.entries.forEach { tab ->
                    val active = tab == selectedTab
                    Surface(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(18.dp))
                            .clickable { onSelectTab(tab) },
                        shape = RoundedCornerShape(18.dp),
                        color = if (active) NeonCyan.copy(alpha = 0.14f) else Color.Transparent,
                        border = if (active) BorderStroke(1.dp, NeonCyan.copy(alpha = 0.5f)) else null,
                    ) {
                        Row(
                            modifier = Modifier.padding(vertical = 10.dp, horizontal = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = tab.icon,
                                contentDescription = tab.label,
                                tint = if (active) NeonCyan else TextSecondary,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = tab.label,
                                color = if (active) NeonCyan else TextSecondary,
                                fontSize = 11.sp,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}
