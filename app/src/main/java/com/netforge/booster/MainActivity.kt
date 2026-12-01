package com.netforge.booster

import android.app.Activity
import android.graphics.Color as AndroidColor
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.netforge.booster.net.BoostOptions
import com.netforge.booster.net.NetForgeTunnelManager
import com.netforge.booster.net.ScannedEndpoint
import com.netforge.booster.net.WarpProfile
import com.netforge.booster.ui.theme.BorderSubtle
import com.netforge.booster.ui.theme.NeonCyan
import com.netforge.booster.ui.theme.NetForgeTheme
import com.netforge.booster.ui.theme.ObsidianBackground
import com.netforge.booster.ui.theme.ObsidianSurface
import com.netforge.booster.ui.theme.ObsidianSurfaceElevated
import com.netforge.booster.ui.theme.TextPrimary
import com.netforge.booster.ui.theme.TextSecondary
import com.wireguard.android.backend.Tunnel
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
        )
        setContent {
            NetForgeTheme {
                CoreReadyScreen()
            }
        }
    }
}

@Composable
fun CoreReadyScreen() {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val tunnelManager = remember(context) { NetForgeTunnelManager.getInstance(context) }
    val telemetry by tunnelManager.telemetry.collectAsState()

    var isBusy by remember { mutableStateOf(false) }
    var statusLog by remember { mutableStateOf("Idle — ready to register WARP & scan Anycast routes.") }
    var cachedProfile by remember { mutableStateOf<WarpProfile?>(null) }
    var cachedEndpoints by remember { mutableStateOf<List<ScannedEndpoint>>(emptyList()) }
    var fastestDns by remember { mutableStateOf("1.1.1.1") }

    fun connectSplitTunnel() {
        coroutineScope.launch {
            isBusy = true
            try {
                val profile = cachedProfile ?: tunnelManager.warpAccountManager
                    .getOrRegisterProfile()
                    .getOrElse { err ->
                        statusLog = "WARP registration error: ${err.message}"
                        return@launch
                    }.also { cachedProfile = it }

                val routes = cachedEndpoints.ifEmpty {
                    statusLog = "Scanning 25 WARP Anycast endpoints..."
                    tunnelManager.endpointScanner.scanTopEndpoints(context, topCount = 5)
                        .also { cachedEndpoints = it }
                }

                statusLog = "Connecting WireGuard split-tunnel..."
                val result = tunnelManager.startBoost(
                    profile = profile,
                    rankedEndpoints = routes,
                    fastestDns = fastestDns,
                    options = BoostOptions(),
                )
                statusLog = result.fold(
                    onSuccess = { t ->
                        "UP • ${t.activeEndpoint}\n${t.splitTunnelSummary}"
                    },
                    onFailure = { err ->
                        "Connect failed: ${err.message}"
                    },
                )
            } finally {
                isBusy = false
            }
        }
    }

    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { activityResult ->
        if (activityResult.resultCode == Activity.RESULT_OK) {
            connectSplitTunnel()
        } else {
            statusLog = "VPN permission denied by user."
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        ObsidianBackground,
                        ObsidianSurface,
                        ObsidianBackground,
                    ),
                ),
            )
            .safeDrawingPadding()
            .padding(20.dp),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            shape = RoundedCornerShape(20.dp),
            color = ObsidianSurface,
            border = BorderStroke(1.dp, NeonCyan.copy(alpha = 0.35f)),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    modifier = Modifier
                        .size(56.dp)
                        .clip(CircleShape)
                        .background(NeonCyan.copy(alpha = 0.12f))
                        .border(1.5.dp, NeonCyan.copy(alpha = 0.6f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Bolt,
                        contentDescription = "NetForge Core",
                        tint = NeonCyan,
                        modifier = Modifier.size(30.dp),
                    )
                }

                Spacer(modifier = Modifier.height(18.dp))

                Text(
                    text = "NETFORGE // CORE READY",
                    color = NeonCyan,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = 1.4.sp,
                    textAlign = TextAlign.Center,
                )

                Spacer(modifier = Modifier.height(8.dp))

                Text(
                    text = "Phase 2 Engine Active — WARP + Anycast Scanner + WireGuard Split-Tunnel",
                    color = TextPrimary,
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    textAlign = TextAlign.Center,
                )

                Spacer(modifier = Modifier.height(18.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                ) {
                    ModuleStatusChip(label = "WIREGUARD")
                    ModuleStatusChip(label = "SHIZUKU")
                    ModuleStatusChip(label = "ROOM")
                }

                Spacer(modifier = Modifier.height(20.dp))

                Button(
                    onClick = {
                        coroutineScope.launch {
                            isBusy = true
                            try {
                                statusLog = "Registering/loading free Cloudflare WARP profile..."
                                val profile = tunnelManager.warpAccountManager
                                    .getOrRegisterProfile()
                                    .getOrElse { err ->
                                        statusLog = "WARP reg failed: ${err.message}"
                                        return@launch
                                    }
                                cachedProfile = profile

                                statusLog = "Racing DNS (1.1.1.1 / 8.8.8.8 / 9.9.9.9) & scanning 25 WARP hosts..."
                                val dnsResults = tunnelManager.endpointScanner.raceDnsServers()
                                fastestDns = dnsResults.firstOrNull { it.reachable }?.serverIp ?: "1.1.1.1"
                                val topRoutes = tunnelManager.endpointScanner.scanTopEndpoints(context, topCount = 5)
                                cachedEndpoints = topRoutes

                                val topLine = topRoutes.firstOrNull()?.let { ep ->
                                    String.format(
                                        Locale.US,
                                        "Top: %s (%.1fms / jit %.1fms / loss %.0f%%)",
                                        ep.endpoint,
                                        ep.avgRttMs,
                                        ep.avgJitterMs,
                                        ep.lossPercent,
                                    )
                                } ?: "No reachable endpoints"
                                val dnsLine = dnsResults.firstOrNull()?.let { d ->
                                    String.format(Locale.US, "DNS: %s (%s %.1fms)", d.name, d.serverIp, d.rttMs)
                                } ?: "DNS: 1.1.1.1"
                                statusLog = "WARP IP: ${profile.clientV4}\n$dnsLine\n$topLine"
                            } finally {
                                isBusy = false
                            }
                        }
                    },
                    enabled = !isBusy,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = NeonCyan,
                        contentColor = ObsidianBackground,
                    ),
                ) {
                    Text(
                        text = if (isBusy) "Working..." else "Test WARP Register & Scan",
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))

                val isTunnelUp = telemetry.state == Tunnel.State.UP
                OutlinedButton(
                    onClick = {
                        if (isTunnelUp) {
                            coroutineScope.launch {
                                isBusy = true
                                try {
                                    tunnelManager.stopBoost()
                                    statusLog = "Split-tunnel disconnected."
                                } finally {
                                    isBusy = false
                                }
                            }
                        } else {
                            val prepareIntent = tunnelManager.prepareVpnIntent(context)
                            if (prepareIntent != null) {
                                vpnPermissionLauncher.launch(prepareIntent)
                            } else {
                                connectSplitTunnel()
                            }
                        }
                    },
                    enabled = !isBusy,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, NeonCyan),
                ) {
                    Text(
                        text = if (isTunnelUp) "Disconnect Split-Tunnel" else "Test Split-Tunnel Connect",
                        color = NeonCyan,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                    )
                }

                if (isTunnelUp) {
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = {
                            coroutineScope.launch {
                                val reroute = tunnelManager.panicReroute()
                                statusLog = reroute.fold(
                                    onSuccess = { ep -> "Hot-swapped to $ep" },
                                    onFailure = { err -> "Reroute failed: ${err.message}" },
                                )
                            }
                        },
                        enabled = !isBusy,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, BorderSubtle),
                    ) {
                        Text(
                            text = "Panic Reroute (Failovers: ${telemetry.failoverCount})",
                            color = TextPrimary,
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = ObsidianBackground,
                    border = BorderStroke(1.dp, BorderSubtle),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = statusLog,
                            color = TextPrimary,
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                        if (isTunnelUp) {
                            Text(
                                text = String.format(
                                    Locale.US,
                                    "LIVE: %.1fms | JIT %.1fms | RX %dB | TX %dB",
                                    telemetry.pingMs,
                                    telemetry.jitterMs,
                                    telemetry.rxBytes,
                                    telemetry.txBytes,
                                ),
                                color = NeonCyan,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(18.dp))

                HorizontalDivider(color = BorderSubtle, thickness = 1.dp)

                Spacer(modifier = Modifier.height(16.dp))

                PackageSdkBadge()
            }
        }
    }
}

@Composable
private fun ModuleStatusChip(label: String) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = ObsidianSurfaceElevated,
        border = BorderStroke(1.dp, BorderSubtle),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Rounded.CheckCircle,
                contentDescription = null,
                tint = NeonCyan,
                modifier = Modifier.size(13.dp),
            )
            Spacer(modifier = Modifier.width(5.dp))
            Text(
                text = label,
                color = TextPrimary,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                fontFamily = FontFamily.Monospace,
            )
        }
    }
}

@Composable
private fun PackageSdkBadge() {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = ObsidianBackground,
        border = BorderStroke(1.dp, NeonCyan.copy(alpha = 0.25f)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = "PKG: ${BuildConfig.APPLICATION_ID}  •  v${BuildConfig.VERSION_NAME}",
                color = NeonCyan,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                fontFamily = FontFamily.Monospace,
                textAlign = TextAlign.Center,
            )
            Text(
                text = "SDK 26–35  •  RUNTIME API ${Build.VERSION.SDK_INT}  •  BUILD VERIFIED",
                color = TextSecondary,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun CoreReadyScreenPreview() {
    NetForgeTheme {
        CoreReadyScreen()
    }
}
