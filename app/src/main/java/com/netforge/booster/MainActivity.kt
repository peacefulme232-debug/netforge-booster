package com.netforge.booster

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import com.netforge.booster.turbo.CellularRadioMode
import com.netforge.booster.ui.NetForgeViewModel
import com.netforge.booster.ui.TunnelDisplayState
import com.netforge.booster.ui.screens.NetForgeRootScreen
import com.netforge.booster.ui.theme.NetForgeTheme

class MainActivity : ComponentActivity() {

    private val viewModel: NetForgeViewModel by viewModels()

    // 1. WireGuard GoBackend.VpnService.prepare(context) launcher
    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            viewModel.startBoost()
        } else {
            Toast.makeText(this, "VPN permission is required to start split-tunnel boost.", Toast.LENGTH_SHORT).show()
        }
    }

    // 2. Android 13+ POST_NOTIFICATIONS runtime permission launcher
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* Notification channel silently adapts if denied */ }

    // 3. Settings.ACTION_MANAGE_OVERLAY_PERMISSION launcher (Floating Pit-Wall HUD)
    private val overlayPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        viewModel.onOverlayPermissionReturned()
    }

    // 4. Battery optimization unrestriction launcher
    private val batteryOptimizationLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        viewModel.refreshSystemStatuses()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
        )

        requestNotificationPermissionIfNeeded()

        setContent {
            NetForgeTheme {
                val uiState by viewModel.uiState.collectAsState()

                NetForgeRootScreen(
                    uiState = uiState,
                    onSelectNetworkMode = viewModel::setNetworkMode,
                    onForceWarpAnyway = { viewModel.startBoost(forceWarpBypassDetourGuard = true) },
                    onDismissDetourWarning = viewModel::dismissDetourWarning,
                    onSelectPowerMode = viewModel::setPowerMode,
                    onToggleBoost = { handleBoostToggle(uiState.tunnelState) },
                    onLaunchGame = { launchTargetGame(uiState.targetPackage) },
                    onPanicSwap = viewModel::panicReroute,
                    onPurgeAndRefresh = viewModel::purgeBackgroundRamAndRefresh,
                    onScanRoutes = viewModel::scanFastestRoutes,
                    onSelectRoute = viewModel::selectRoute,
                    onToggleGpuRelief = viewModel::toggleShizukuGpuRelief,
                    onToggleRadioLock = { enable ->
                        val nextMode = if (enable) {
                            CellularRadioMode.LTE_ONLY_SAFE
                        } else {
                            CellularRadioMode.AUTO_DEFAULT
                        }
                        viewModel.setRadioLockMode(nextMode)
                    },
                    onOpenRadioInfo = { viewModel.openRadioInfo(this) },
                    onToggleFloatingHud = { enable ->
                        val needsOverlayPermission = viewModel.toggleFloatingHud(enable)
                        if (needsOverlayPermission) {
                            launchOverlayPermissionSettings()
                        }
                    },
                    onRequestBatteryUnrestrict = ::requestIgnoreBatteryOptimizations,
                    onDismissBatteryBanner = viewModel::dismissBatteryBanner,
                    onAnalyzeNow = viewModel::analyzeNow,
                    onSelectSession = viewModel::selectMatchSession,
                    onDeleteSession = viewModel::deleteMatchSession,
                    onClearAllSessions = viewModel::clearAllMatchSessions,
                    onLoadApps = viewModel::loadLaunchableApps,
                    onSaveAndTestAi = viewModel::saveAndTestGroqAi,
                    onSelectTargetGame = viewModel::setTargetGame,
                    onToggleFirewallWhitelist = viewModel::toggleFirewallWhitelistApp,
                    onStartWirelessAdbPairing = { viewModel.startWirelessAdbPairing(this) },
                    onReconnectWirelessAdb = viewModel::reconnectWirelessAdb,
                    onPairWirelessAdbManual = viewModel::pairWirelessAdbManual,
                    onRequestShizukuPermission = viewModel::requestShizukuPermission,
                    onSelectGpuDownscale = viewModel::setGpuDownscale,
                    onSelectFpsCap = viewModel::setFpsCap,
                    onToggleAngleDriver = viewModel::setAngleDriverEnabled,
                    onToggleDisplayClarityLock = viewModel::setDisplayClarityLockEnabled,
                    onWarmupGameShaders = viewModel::warmupGameShaders,
                    onOpenAppInfo = ::openAppInfoSettings,
                    onClearCrashLog = viewModel::clearLastCrashLog,
                    onSetMtu = viewModel::setMtu,
                    onReregisterWarp = viewModel::reregisterFreeWarp,
                    onImportManualConf = viewModel::importManualWireGuardConf,
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshSystemStatuses()
    }

    private fun handleBoostToggle(currentState: TunnelDisplayState) {
        if (currentState == TunnelDisplayState.CONNECTED ||
            currentState == TunnelDisplayState.REROUTING
        ) {
            viewModel.stopBoost()
            return
        }
        val prepareIntent = viewModel.prepareVpnIntent(this)
        if (prepareIntent != null) {
            vpnPermissionLauncher.launch(prepareIntent)
        } else {
            viewModel.startBoost()
        }
    }

    private fun launchTargetGame(packageName: String) {
        runCatching {
            val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(launchIntent)
            } else {
                Toast.makeText(this, "Game not installed: $packageName", Toast.LENGTH_SHORT).show()
            }
        }.onFailure {
            Toast.makeText(this, "Unable to launch $packageName", Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun launchOverlayPermissionSettings() {
        runCatching {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName"),
            )
            overlayPermissionLauncher.launch(intent)
        }.onFailure {
            Toast.makeText(this, "Open Settings -> Display over other apps for NetForge.", Toast.LENGTH_LONG).show()
        }
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimizations() {
        runCatching {
            val directIntent = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName"),
            )
            batteryOptimizationLauncher.launch(directIntent)
        }.onFailure {
            runCatching {
                batteryOptimizationLauncher.launch(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }.onFailure {
                Toast.makeText(this, "Set NetForge battery usage to Unrestricted in Android Settings.", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun openAppInfoSettings() {
        runCatching {
            val intent = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$packageName"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        }.onFailure {
            Toast.makeText(this, "Open App Info -> Battery & Auto-Start for NetForge.", Toast.LENGTH_LONG).show()
        }
    }
}
