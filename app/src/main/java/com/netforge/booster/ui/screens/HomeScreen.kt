package com.netforge.booster.ui.screens

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.BatteryAlert
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CellTower
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.LocalFireDepartment
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.RocketLaunch
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.SportsEsports
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.netforge.booster.net.ScannedEndpoint
import com.netforge.booster.turbo.CellularRadioMode
import com.netforge.booster.turbo.ShizukuStatus
import com.netforge.booster.ui.NetForgeUiState
import com.netforge.booster.ui.PowerMode
import com.netforge.booster.ui.TunnelDisplayState
import com.netforge.booster.ui.theme.NeonAmber
import com.netforge.booster.ui.theme.NeonCrimson
import com.netforge.booster.ui.theme.NeonCyan
import com.netforge.booster.ui.theme.NeonEmerald
import com.netforge.booster.ui.theme.ObsidianBackground
import com.netforge.booster.ui.theme.ObsidianCard
import com.netforge.booster.ui.theme.ObsidianCardBorder
import com.netforge.booster.ui.theme.ObsidianSurfaceElevated
import com.netforge.booster.ui.theme.TextMuted
import com.netforge.booster.ui.theme.TextPrimary
import com.netforge.booster.ui.theme.TextSecondary
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    uiState: NetForgeUiState,
    contentPadding: PaddingValues,
    onSelectPowerMode: (PowerMode) -> Unit,
    onToggleBoost: () -> Unit,
    onLaunchGame: () -> Unit,
    onPanicSwap: () -> Unit,
    onScanRoutes: () -> Unit,
    onSelectRoute: (ScannedEndpoint) -> Unit,
    onToggleGpuRelief: (Boolean) -> Unit,
    onToggleRadioLock: (Boolean) -> Unit,
    onOpenRadioInfo: () -> Unit,
    onToggleFloatingHud: (Boolean) -> Unit,
    onRequestBatteryUnrestrict: () -> Unit,
    onDismissBatteryBanner: () -> Unit,
) {
    var showRouteSheet by remember { mutableStateOf(false) }

    val isConnected = uiState.tunnelState == TunnelDisplayState.CONNECTED ||
        uiState.tunnelState == TunnelDisplayState.REROUTING
    val isConnecting = uiState.tunnelState == TunnelDisplayState.CONNECTING

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianBackground)
            .padding(contentPadding)
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // 1. Header: Glowing cyan NetForge title + live status icons
        CommandDeckHeader(
            isConnected = isConnected,
            shizukuReady = uiState.shizukuStatus == ShizukuStatus.READY,
            thermalGuardTriggered = uiState.thermalGuardTriggered,
            matchPhaseLabel = uiState.matchPhase.name,
        )

        // 2. Dismissible Unrestrict Battery warning strip (only when !isBatteryUnrestricted)
        if (!uiState.isBatteryUnrestricted && !uiState.isBatteryBannerDismissed) {
            BatteryWarningStrip(
                onUnrestrictClick = onRequestBatteryUnrestrict,
                onDismiss = onDismissBatteryBanner,
            )
        }

        // 3. Top 3-Mode Master Switch Segmented Bar
        PowerModeSegmentedBar(
            selectedMode = uiState.powerMode,
            onSelectMode = onSelectPowerMode,
        )

        // 4. Central Glowing Circular Reactor Button + Action Pills
        ReactorHeroSection(
            uiState = uiState,
            isConnected = isConnected,
            isConnecting = isConnecting,
            onToggleBoost = onToggleBoost,
            onLaunchGame = onLaunchGame,
            onPanicSwap = onPanicSwap,
        )

        // 5. 3-Card Monospace Telemetry Row (PING, JITTER + sparkline, TEMP + gauge)
        TelemetryTriRow(uiState = uiState)

        // 5b. Subtle live status chips when ANGLE Vulkan, Max-Hz Lock, or Thermal Guard 0.85x is engaged
        if (uiState.angleDriverActive || uiState.displayClarityLockActive || uiState.thermalGuardTriggered) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (uiState.angleDriverActive) {
                    StatusPillBadge(
                        icon = Icons.Rounded.Memory,
                        label = "ANGLE Vulkan",
                        tint = NeonCyan,
                    )
                }
                if (uiState.displayClarityLockActive) {
                    StatusPillBadge(
                        icon = Icons.Rounded.Bolt,
                        label = "${uiState.detectedMaxHz}Hz Lock",
                        tint = NeonEmerald,
                    )
                }
                if (uiState.thermalGuardTriggered) {
                    StatusPillBadge(
                        icon = Icons.Rounded.LocalFireDepartment,
                        label = "Thermal Guard 0.85x",
                        tint = NeonAmber,
                    )
                }
            }
        }

        // 6. Active Route IP / Trust Badge + Scan Fastest Routes Button
        ActiveRouteCard(
            uiState = uiState,
            onScanClick = {
                showRouteSheet = true
                if (uiState.topScannedRoutes.isEmpty() && !uiState.isScanningRoutes) {
                    onScanRoutes()
                }
            },
        )

        // 7. Quick Turbo Deck
        QuickTurboDeck(
            uiState = uiState,
            onToggleGpuRelief = onToggleGpuRelief,
            onToggleRadioLock = onToggleRadioLock,
            onOpenRadioInfo = onOpenRadioInfo,
            onToggleFloatingHud = onToggleFloatingHud,
        )

        // Subtle live status footer
        Text(
            text = uiState.statusMessage,
            color = TextMuted,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 2.dp),
        )

        Spacer(modifier = Modifier.height(6.dp))
    }

    if (showRouteSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showRouteSheet = false },
            sheetState = sheetState,
            containerColor = ObsidianCard,
            contentColor = TextPrimary,
        ) {
            RouteScannerBottomSheet(
                routes = uiState.topScannedRoutes,
                activeEndpoint = uiState.activeEndpoint,
                isScanning = uiState.isScanningRoutes,
                onRescan = onScanRoutes,
                onSelectRoute = { endpoint ->
                    onSelectRoute(endpoint)
                    showRouteSheet = false
                },
            )
        }
    }
}

@Composable
private fun CommandDeckHeader(
    isConnected: Boolean,
    shizukuReady: Boolean,
    thermalGuardTriggered: Boolean,
    matchPhaseLabel: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(NeonCyan.copy(alpha = 0.14f))
                    .border(1.dp, NeonCyan.copy(alpha = 0.65f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Bolt,
                    contentDescription = "NetForge",
                    tint = NeonCyan,
                    modifier = Modifier.size(18.dp),
                )
            }
            Column {
                Text(
                    text = "NetForge",
                    color = NeonCyan,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 1.sp,
                )
                Text(
                    text = "COMMAND DECK • $matchPhaseLabel",
                    color = TextSecondary,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = 0.8.sp,
                )
            }
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (thermalGuardTriggered) {
                StatusPillBadge(
                    icon = Icons.Rounded.LocalFireDepartment,
                    label = "0.85x",
                    tint = NeonAmber,
                )
            }
            StatusPillBadge(
                icon = Icons.Rounded.SportsEsports,
                label = if (shizukuReady) "TURBO" else "STD",
                tint = if (shizukuReady) NeonEmerald else TextMuted,
            )
            StatusPillBadge(
                icon = Icons.Rounded.Shield,
                label = if (isConnected) "UP" else "OFF",
                tint = if (isConnected) NeonCyan else TextMuted,
            )
        }
    }
}

@Composable
private fun StatusPillBadge(
    icon: ImageVector,
    label: String,
    tint: Color,
) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = tint.copy(alpha = 0.12f),
        border = BorderStroke(1.dp, tint.copy(alpha = 0.45f)),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = tint,
                modifier = Modifier.size(13.dp),
            )
            Text(
                text = label,
                color = tint,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
            )
        }
    }
}

@Composable
private fun BatteryWarningStrip(
    onUnrestrictClick: () -> Unit,
    onDismiss: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = NeonAmber.copy(alpha = 0.10f),
        border = BorderStroke(1.dp, NeonAmber.copy(alpha = 0.45f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.BatteryAlert,
                contentDescription = "Battery restricted",
                tint = NeonAmber,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = "Battery restricted — Android may kill tunnel mid-match.",
                color = TextPrimary,
                fontSize = 11.sp,
                modifier = Modifier.weight(1f),
            )
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = NeonAmber,
                modifier = Modifier.clickable(onClick = onUnrestrictClick),
            ) {
                Text(
                    text = "FIX",
                    color = ObsidianBackground,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                )
            }
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.size(24.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "Dismiss",
                    tint = TextSecondary,
                    modifier = Modifier.size(15.dp),
                )
            }
        }
    }
}

@Composable
private fun PowerModeSegmentedBar(
    selectedMode: PowerMode,
    onSelectMode: (PowerMode) -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = ObsidianCard,
        border = BorderStroke(1.dp, ObsidianCardBorder),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            PowerMode.entries.forEach { mode ->
                val active = mode == selectedMode
                val accent = when (mode) {
                    PowerMode.UNCHAINED -> NeonCyan
                    PowerMode.SMART_COMBAT -> NeonEmerald
                    PowerMode.THERMAL_GUARD -> NeonAmber
                }
                Surface(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { onSelectMode(mode) },
                    shape = RoundedCornerShape(10.dp),
                    color = if (active) accent.copy(alpha = 0.16f) else Color.Transparent,
                    border = if (active) BorderStroke(1.dp, NeonCyan) else null,
                ) {
                    Text(
                        text = mode.displayName,
                        color = if (active) NeonCyan else TextSecondary,
                        fontSize = 10.sp,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                        fontFamily = FontFamily.Monospace,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(vertical = 10.dp, horizontal = 4.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun ReactorHeroSection(
    uiState: NetForgeUiState,
    isConnected: Boolean,
    isConnecting: Boolean,
    onToggleBoost: () -> Unit,
    onLaunchGame: () -> Unit,
    onPanicSwap: () -> Unit,
) {
    val infiniteTransition = rememberInfiniteTransition(label = "reactorPulse")
    val pulseRadius by infiniteTransition.animateFloat(
        initialValue = 0.86f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1500, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "pulseRadius",
    )
    val pulseAlpha by infiniteTransition.animateFloat(
        initialValue = 0.25f,
        targetValue = 0.72f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1500, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "pulseAlpha",
    )

    val ringColor = when (uiState.tunnelState) {
        TunnelDisplayState.CONNECTED -> NeonEmerald
        TunnelDisplayState.CONNECTING -> NeonCyan
        TunnelDisplayState.REROUTING -> NeonAmber
        TunnelDisplayState.DISCONNECTED -> NeonCyan
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(
            modifier = Modifier.size(196.dp),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val maxR = size.minDimension / 2f
                val activeScale = if (isConnected || isConnecting) pulseRadius else 0.92f
                val glowAlpha = if (isConnected || isConnecting) pulseAlpha else 0.22f

                // Outer diffuse halo
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            ringColor.copy(alpha = glowAlpha * 0.45f),
                            ringColor.copy(alpha = 0f),
                        ),
                        center = center,
                        radius = maxR,
                    ),
                    radius = maxR * activeScale,
                )

                // Outer reactor ring
                drawCircle(
                    color = ringColor.copy(alpha = if (isConnected) 0.85f else 0.45f),
                    radius = maxR * 0.82f,
                    style = Stroke(width = 3.dp.toPx()),
                )

                // Secondary emerald arc accent
                drawCircle(
                    color = NeonCyan.copy(alpha = 0.22f),
                    radius = maxR * 0.74f,
                    style = Stroke(width = 1.5.dp.toPx()),
                )
            }

            Surface(
                modifier = Modifier
                    .size(144.dp)
                    .clip(CircleShape)
                    .clickable(enabled = !isConnecting, onClick = onToggleBoost),
                shape = CircleShape,
                color = ObsidianCard,
                border = BorderStroke(
                    width = 1.5.dp,
                    color = ringColor.copy(alpha = if (isConnected) 0.95f else 0.55f),
                ),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(
                                    ObsidianSurfaceElevated,
                                    ObsidianCard,
                                ),
                            ),
                        )
                        .padding(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    if (isConnecting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(28.dp),
                            color = NeonCyan,
                            strokeWidth = 2.5.dp,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Bolt,
                            contentDescription = "Reactor",
                            tint = ringColor,
                            modifier = Modifier.size(30.dp),
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = when (uiState.tunnelState) {
                            TunnelDisplayState.CONNECTED -> "STOP BOOST"
                            TunnelDisplayState.CONNECTING -> "ENGAGING..."
                            TunnelDisplayState.REROUTING -> "SWAPPING..."
                            TunnelDisplayState.DISCONNECTED -> {
                                if (uiState.targetPackage == "com.activision.callofduty.shooter") {
                                    "BOOST COD"
                                } else {
                                    "BOOST GAME"
                                }
                            }
                        },
                        color = if (isConnected) NeonEmerald else NeonCyan,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.ExtraBold,
                        fontFamily = FontFamily.Monospace,
                        letterSpacing = 0.8.sp,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = uiState.targetAppLabel,
                        color = TextSecondary,
                        fontSize = 10.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }

        // Sleek Action Pills right below reactor when connected
        if (isConnected) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    onClick = onLaunchGame,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(24.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = NeonEmerald,
                        contentColor = ObsidianBackground,
                    ),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.RocketLaunch,
                        contentDescription = "Launch Game",
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "Launch Game",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                    )
                }

                Button(
                    onClick = onPanicSwap,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(24.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = NeonCrimson,
                        contentColor = Color.White,
                    ),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SwapHoriz,
                        contentDescription = "Panic Swap",
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "Panic Swap",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
        }
    }
}

@Composable
private fun TelemetryTriRow(uiState: NetForgeUiState) {
    val tempC = uiState.deviceHealth.batteryTempC
    val isHot = tempC >= 41.0f
    val tempColor = when {
        tempC >= 41.0f -> NeonAmber
        tempC >= 38.0f -> NeonCyan
        else -> NeonEmerald
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // PING Card
        Surface(
            modifier = Modifier.weight(1f),
            shape = RoundedCornerShape(16.dp),
            color = ObsidianCard,
            border = BorderStroke(1.dp, ObsidianCardBorder),
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = "PING",
                    color = TextSecondary,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = 0.8.sp,
                )
                Text(
                    text = if (uiState.pingMs > 0.0) "${uiState.pingMs.toInt()}ms" else "--",
                    color = NeonCyan,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.ExtraBold,
                    fontFamily = FontFamily.Monospace,
                )
                Text(
                    text = "Swaps: ${uiState.failoverCount}",
                    color = TextMuted,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }

        // JITTER Card + Sparkline
        Surface(
            modifier = Modifier.weight(1f),
            shape = RoundedCornerShape(16.dp),
            color = ObsidianCard,
            border = BorderStroke(1.dp, ObsidianCardBorder),
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = "JITTER",
                    color = TextSecondary,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = 0.8.sp,
                )
                Text(
                    text = if (uiState.pingMs > 0.0) {
                        String.format(Locale.US, "%.1fms", uiState.jitterMs)
                    } else {
                        "--"
                    },
                    color = if (uiState.jitterMs >= 10.0) NeonAmber else NeonEmerald,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.ExtraBold,
                    fontFamily = FontFamily.Monospace,
                )
                JitterSparkline(
                    points = uiState.jitterHistory,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(18.dp),
                )
            }
        }

        // TEMP Card + Thermal Gauge
        Surface(
            modifier = Modifier.weight(1f),
            shape = RoundedCornerShape(16.dp),
            color = ObsidianCard,
            border = BorderStroke(
                1.dp,
                if (isHot) NeonAmber.copy(alpha = 0.7f) else ObsidianCardBorder,
            ),
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = "TEMP",
                    color = TextSecondary,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = 0.8.sp,
                )
                Text(
                    text = if (tempC > 0f) String.format(Locale.US, "%.1f°C", tempC) else "--",
                    color = tempColor,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.ExtraBold,
                    fontFamily = FontFamily.Monospace,
                )
                val gaugeProgress = ((tempC - 25f) / 25f).coerceIn(0.05f, 1f)
                LinearProgressIndicator(
                    progress = { if (tempC > 0f) gaugeProgress else 0.05f },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(RoundedCornerShape(3.dp)),
                    color = tempColor,
                    trackColor = ObsidianSurfaceElevated,
                )
            }
        }
    }
}

@Composable
private fun JitterSparkline(
    points: List<Double>,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        if (points.size < 2) {
            drawLine(
                color = ObsidianCardBorder,
                start = Offset(0f, h * 0.65f),
                end = Offset(w, h * 0.65f),
                strokeWidth = 1.5.dp.toPx(),
            )
            return@Canvas
        }
        val maxVal = (points.maxOrNull() ?: 10.0).coerceAtLeast(5.0)
        val stepX = w / (points.size - 1).coerceAtLeast(1)
        val path = Path()
        points.forEachIndexed { idx, value ->
            val x = idx * stepX
            val normalized = (value / maxVal).coerceIn(0.0, 1.0).toFloat()
            val y = h - (normalized * (h - 4f)) - 2f
            if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(
            path = path,
            color = NeonCyan,
            style = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round),
        )
    }
}

@Composable
private fun ActiveRouteCard(
    uiState: NetForgeUiState,
    onScanClick: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = ObsidianCard,
        border = BorderStroke(1.dp, ObsidianCardBorder),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "ACTIVE ANYCAST ROUTE",
                        color = TextSecondary,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        letterSpacing = 0.8.sp,
                    )
                    Text(
                        text = uiState.activeEndpoint.ifBlank {
                            uiState.topScannedRoutes.firstOrNull()?.endpoint ?: "Auto-Select on Boost"
                        },
                        color = TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                    )
                }

                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = NeonEmerald.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, NeonEmerald.copy(alpha = 0.45f)),
                ) {
                    Text(
                        text = "TRUST ${uiState.routeTrustScore}%",
                        color = NeonEmerald,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }

            OutlinedButton(
                onClick = onScanClick,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, NeonCyan.copy(alpha = 0.65f)),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Radar,
                    contentDescription = "Scan Fastest Routes",
                    tint = NeonCyan,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (uiState.isScanningRoutes) "Scanning WARP Routes..." else "Scan Fastest Routes",
                    color = NeonCyan,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
    }
}

@Composable
private fun QuickTurboDeck(
    uiState: NetForgeUiState,
    onToggleGpuRelief: (Boolean) -> Unit,
    onToggleRadioLock: (Boolean) -> Unit,
    onOpenRadioInfo: () -> Unit,
    onToggleFloatingHud: (Boolean) -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = ObsidianCard,
        border = BorderStroke(1.dp, ObsidianCardBorder),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "QUICK TURBO DECK",
                    color = NeonCyan,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = 1.sp,
                )
                Text(
                    text = "SHIZUKU: ${uiState.shizukuStatus.name}",
                    color = if (uiState.shizukuStatus == ShizukuStatus.READY) NeonEmerald else TextMuted,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }

            QuickTurboRow(
                icon = Icons.Rounded.Memory,
                title = "Shizuku GPU Relief",
                subtitle = "Scale ${uiState.gpuDownscale}x • Lower compositor load",
                checked = uiState.shizukuGpuEnabled,
                enabled = !uiState.turboBusy,
                onCheckedChange = onToggleGpuRelief,
            )

            HorizontalDivider(color = ObsidianCardBorder, thickness = 1.dp)

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.CellTower,
                    contentDescription = "Cellular Radio Lock",
                    tint = NeonCyan,
                    modifier = Modifier.size(20.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Cellular Radio Lock",
                        color = TextPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = uiState.radioLockMode.label,
                        color = TextSecondary,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                IconButton(
                    onClick = onOpenRadioInfo,
                    modifier = Modifier.size(34.dp),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                        contentDescription = "Open RadioInfo Fallback",
                        tint = TextSecondary,
                        modifier = Modifier.size(18.dp),
                    )
                }
                Switch(
                    checked = uiState.radioLockMode != CellularRadioMode.AUTO_DEFAULT,
                    enabled = !uiState.turboBusy,
                    onCheckedChange = onToggleRadioLock,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = ObsidianBackground,
                        checkedTrackColor = NeonCyan,
                        uncheckedThumbColor = TextSecondary,
                        uncheckedTrackColor = ObsidianSurfaceElevated,
                    ),
                )
            }

            HorizontalDivider(color = ObsidianCardBorder, thickness = 1.dp)

            QuickTurboRow(
                icon = Icons.Rounded.PictureInPictureAlt,
                title = "Floating Pit-Wall HUD",
                subtitle = "Live ping/jitter/temp pill + 1-tap SWAP",
                checked = uiState.floatingHudEnabled,
                enabled = true,
                onCheckedChange = onToggleFloatingHud,
            )
        }
    }
}

@Composable
private fun QuickTurboRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = title,
            tint = if (checked) NeonEmerald else NeonCyan,
            modifier = Modifier.size(20.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = TextPrimary,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = subtitle,
                color = TextSecondary,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Switch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = ObsidianBackground,
                checkedTrackColor = NeonCyan,
                uncheckedThumbColor = TextSecondary,
                uncheckedTrackColor = ObsidianSurfaceElevated,
            ),
        )
    }
}

@Composable
private fun RouteScannerBottomSheet(
    routes: List<ScannedEndpoint>,
    activeEndpoint: String,
    isScanning: Boolean,
    onRescan: () -> Unit,
    onSelectRoute: (ScannedEndpoint) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column {
                Text(
                    text = "TOP WARP ANYCAST ROUTES",
                    color = NeonCyan,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                )
                Text(
                    text = "Tap any route to pin or hot-swap immediately",
                    color = TextSecondary,
                    fontSize = 11.sp,
                )
            }
            OutlinedButton(
                onClick = onRescan,
                enabled = !isScanning,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, NeonCyan),
            ) {
                Text(
                    text = if (isScanning) "Scanning..." else "Rescan",
                    color = NeonCyan,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }

        if (isScanning) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp)),
                color = NeonCyan,
                trackColor = ObsidianSurfaceElevated,
            )
        }

        if (routes.isEmpty() && !isScanning) {
            Text(
                text = "No scanned routes yet. Tap Rescan to probe 25 Cloudflare WARP endpoints.",
                color = TextSecondary,
                fontSize = 12.sp,
                modifier = Modifier.padding(vertical = 16.dp),
            )
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(280.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(routes, key = { it.endpoint }) { ep ->
                    val isSelected = ep.endpoint == activeEndpoint
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { onSelectRoute(ep) },
                        shape = RoundedCornerShape(12.dp),
                        color = if (isSelected) NeonCyan.copy(alpha = 0.12f) else ObsidianSurfaceElevated,
                        border = BorderStroke(
                            1.dp,
                            if (isSelected) NeonCyan else ObsidianCardBorder,
                        ),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column {
                                Text(
                                    text = ep.endpoint,
                                    color = if (isSelected) NeonCyan else TextPrimary,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace,
                                )
                                Text(
                                    text = String.format(
                                        Locale.US,
                                        "RTT %.1fms • JIT %.1fms • LOSS %.0f%% • %s",
                                        ep.avgRttMs,
                                        ep.avgJitterMs,
                                        ep.lossPercent,
                                        ep.method.name,
                                    ),
                                    color = TextSecondary,
                                    fontSize = 10.sp,
                                    fontFamily = FontFamily.Monospace,
                                )
                            }
                            Text(
                                text = "T:${ep.trustScore}",
                                color = NeonEmerald,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                    }
                }
            }
        }
        Spacer(modifier = Modifier.height(16.dp))
    }
}
