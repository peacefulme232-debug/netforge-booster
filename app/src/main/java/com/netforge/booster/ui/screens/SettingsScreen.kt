package com.netforge.booster.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DisplaySettings
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SettingsEthernet
import androidx.compose.material.icons.rounded.SportsEsports
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.netforge.booster.turbo.ShizukuStatus
import com.netforge.booster.ui.InstalledAppInfo
import com.netforge.booster.ui.NetForgeUiState
import com.netforge.booster.ui.NetForgeViewModel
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
import kotlin.math.roundToInt

@Composable
fun SettingsScreen(
    uiState: NetForgeUiState,
    contentPadding: PaddingValues,
    onLoadApps: suspend () -> List<InstalledAppInfo>,
    onSaveAndTestAi: (apiKey: String, model: String) -> Unit,
    onSelectTargetGame: (packageName: String, label: String) -> Unit,
    onToggleFirewallWhitelist: (String) -> Unit,
    onStartWirelessAdbPairing: () -> Unit,
    onReconnectWirelessAdb: () -> Unit,
    onPairWirelessAdbManual: (portText: String, code: String) -> Unit,
    onRequestShizukuPermission: () -> Unit,
    onSelectGpuDownscale: (String) -> Unit,
    onSelectFpsCap: (Int?) -> Unit,
    onToggleAngleDriver: (Boolean) -> Unit,
    onToggleDisplayClarityLock: (Boolean) -> Unit,
    onWarmupGameShaders: () -> Unit,
    onRequestBatteryUnrestrict: () -> Unit,
    onOpenAppInfo: () -> Unit,
    onClearCrashLog: () -> Unit,
    onSetMtu: (Int) -> Unit,
    onReregisterWarp: () -> Unit,
    onImportManualConf: (String) -> Unit,
) {
    val context = LocalContext.current
    var apiKeyDraft by remember(uiState.groqApiKey) { mutableStateOf(uiState.groqApiKey) }
    var selectedModelDraft by remember(uiState.groqModel) { mutableStateOf(uiState.groqModel) }
    var mtuDraft by remember(uiState.mtu) { mutableFloatStateOf(uiState.mtu.toFloat()) }
    var showApiKey by remember { mutableStateOf(false) }
    var crashLogExpanded by remember { mutableStateOf(false) }

    var showGamePickerDialog by remember { mutableStateOf(false) }
    var showManualConfDialog by remember { mutableStateOf(false) }
    var showManualPairDialog by remember { mutableStateOf(false) }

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
        Column {
            Text(
                text = "Settings",
                color = NeonCyan,
                fontSize = 20.sp,
                fontWeight = FontWeight.ExtraBold,
            )
            Text(
                text = "SETUP, AI COACH & TUNNEL TUNING",
                color = TextSecondary,
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
                letterSpacing = 0.8.sp,
            )
        }

        // 1. Groq AI Coach
        SettingsGlassCard(
            title = "GROQ AI COACH",
            icon = {
                Icon(
                    imageVector = Icons.Rounded.AutoAwesome,
                    contentDescription = "Groq AI",
                    tint = NeonCyan,
                    modifier = Modifier.size(16.dp),
                )
            },
        ) {
            OutlinedTextField(
                value = apiKeyDraft,
                onValueChange = { apiKeyDraft = it },
                label = { Text("Groq API Key (gsk_...)", fontSize = 12.sp) },
                placeholder = { Text("Leave blank for 100% Offline Coach", fontSize = 12.sp) },
                singleLine = true,
                visualTransformation = if (showApiKey) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    IconButton(onClick = { showApiKey = !showApiKey }) {
                        Icon(
                            imageVector = if (showApiKey) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                            contentDescription = if (showApiKey) "Hide API key" else "Show API key",
                            tint = TextSecondary,
                        )
                    }
                },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = NeonCyan,
                    unfocusedBorderColor = ObsidianCardBorder,
                    focusedTextColor = TextPrimary,
                    unfocusedTextColor = TextPrimary,
                    focusedLabelColor = NeonCyan,
                    unfocusedLabelColor = TextSecondary,
                    cursorColor = NeonCyan,
                ),
                modifier = Modifier.fillMaxWidth(),
            )

            Text(
                text = "Model",
                color = TextSecondary,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                NetForgeViewModel.GROQ_MODELS.forEach { model ->
                    val selected = selectedModelDraft == model
                    FilterChip(
                        selected = selected,
                        onClick = { selectedModelDraft = model },
                        label = {
                            Text(
                                text = model,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                            )
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = NeonCyan.copy(alpha = 0.18f),
                            selectedLabelColor = NeonCyan,
                            containerColor = ObsidianSurfaceElevated,
                            labelColor = TextSecondary,
                        ),
                        border = FilterChipDefaults.filterChipBorder(
                            enabled = true,
                            selected = selected,
                            borderColor = ObsidianCardBorder,
                            selectedBorderColor = NeonCyan,
                        ),
                    )
                }
            }

            Button(
                onClick = { onSaveAndTestAi(apiKeyDraft, selectedModelDraft) },
                enabled = !uiState.isTestingAi,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = NeonCyan,
                    contentColor = ObsidianBackground,
                ),
            ) {
                if (uiState.isTestingAi) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(15.dp),
                        color = ObsidianBackground,
                        strokeWidth = 2.dp,
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Testing Groq API...",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                    )
                } else {
                    Text(
                        text = "Save & Test AI",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }

            uiState.aiTestResult?.let { result ->
                val isPass = result.startsWith("PASS")
                Text(
                    text = result,
                    color = if (isPass) NeonEmerald else NeonAmber,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }

        // 2. Target Game Picker
        SettingsGlassCard(
            title = "TARGET GAME SPLIT-TUNNEL",
            icon = {
                Icon(
                    imageVector = Icons.Rounded.SportsEsports,
                    contentDescription = "Target Game",
                    tint = NeonEmerald,
                    modifier = Modifier.size(16.dp),
                )
            },
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = uiState.targetAppLabel,
                        color = TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = uiState.targetPackage,
                        color = TextSecondary,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                OutlinedButton(
                    onClick = { showGamePickerDialog = true },
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, NeonCyan),
                ) {
                    Text(
                        text = "Change",
                        color = NeonCyan,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }

            HorizontalDivider(color = ObsidianCardBorder, thickness = 1.dp)

            Text(
                text = "Zero-Detour Voice App Whitelist (Bypass Firewall)",
                color = TextSecondary,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                NetForgeViewModel.COMMON_VOICE_APPS.forEach { (pkg, label) ->
                    val whitelisted = pkg in uiState.firewallWhitelistPackages
                    FilterChip(
                        selected = whitelisted,
                        onClick = { onToggleFirewallWhitelist(pkg) },
                        label = {
                            Text(
                                text = label,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                            )
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = NeonEmerald.copy(alpha = 0.18f),
                            selectedLabelColor = NeonEmerald,
                            containerColor = ObsidianSurfaceElevated,
                            labelColor = TextSecondary,
                        ),
                        border = FilterChipDefaults.filterChipBorder(
                            enabled = true,
                            selected = whitelisted,
                            borderColor = ObsidianCardBorder,
                            selectedBorderColor = NeonEmerald,
                        ),
                    )
                }
            }
        }

        // 3. Built-In NetForge Turbo Engine (Native Wireless ADB + Shizuku Fallback)
        SettingsGlassCard(
            title = "BUILT-IN TURBO ENGINE (WIRELESS ADB)",
            icon = {
                Icon(
                    imageVector = Icons.Rounded.Memory,
                    contentDescription = "Built-In Turbo Engine",
                    tint = NeonCyan,
                    modifier = Modifier.size(16.dp),
                )
            },
        ) {
            val statusColor = when {
                uiState.shellState.isConnected -> NeonEmerald
                uiState.shellState.isPairingActive || uiState.shellState.isPaired -> NeonAmber
                else -> NeonCrimson
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = statusColor.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, statusColor.copy(alpha = 0.5f)),
                ) {
                    Text(
                        text = uiState.shellState.statusLabel,
                        color = statusColor,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }

                Text(
                    text = uiState.shellState.backend.displayName,
                    color = TextSecondary,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }

            Text(
                text = uiState.shellState.detailMessage,
                color = TextSecondary,
                fontSize = 11.sp,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = onStartWirelessAdbPairing,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = NeonCyan,
                        contentColor = ObsidianBackground,
                    ),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                ) {
                    Text(
                        text = "Pair Wireless ADB",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                if (uiState.shellState.isPaired && !uiState.shellState.isConnected) {
                    OutlinedButton(
                        onClick = onReconnectWirelessAdb,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, NeonEmerald),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                    ) {
                        Text(
                            text = "Reconnect",
                            color = NeonEmerald,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            OutlinedButton(
                onClick = { showManualPairDialog = true },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, NeonCyan.copy(alpha = 0.6f)),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
            ) {
                Text(
                    text = "Manual Pair (Port + Code)",
                    color = NeonCyan,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            HorizontalDivider(color = ObsidianCardBorder, thickness = 1.dp)

            Text(
                text = "1-Tap Built-In Setup (No External Shizuku Needed):\n" +
                    "1. Tap 'Pair Wireless ADB' above to open Developer Options.\n" +
                    "2. Enable Wireless Debugging -> Pair device with pairing code.\n" +
                    "3. Pull down the notification shade and enter the 6-digit code in NetForge's notification.",
                color = TextMuted,
                fontSize = 11.sp,
                lineHeight = 16.sp,
            )

            OutlinedButton(
                onClick = onRequestShizukuPermission,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, ObsidianCardBorder),
            ) {
                Text(
                    text = "Shizuku Fallback (${uiState.shizukuStatus.name})",
                    color = TextSecondary,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }

        // 3b. Graphics & Frame-Pacing Engine Card
        SettingsGlassCard(
            title = "GRAPHICS & FRAME-PACING",
            icon = {
                Icon(
                    imageVector = Icons.Rounded.DisplaySettings,
                    contentDescription = "Graphics & Frame-Pacing",
                    tint = NeonCyan,
                    modifier = Modifier.size(16.dp),
                )
            },
        ) {
            Text(
                text = "Render Scale Preset",
                color = TextSecondary,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                listOf(
                    "0.70" to "0.70x\nMax FPS",
                    "0.75" to "0.75x\nTurbo",
                    "0.85" to "0.85x\nCrisp",
                    "1.0" to "1.0x\nNative",
                ).forEach { (value, label) ->
                    val active = uiState.gpuDownscale == value
                    Surface(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { onSelectGpuDownscale(value) },
                        shape = RoundedCornerShape(10.dp),
                        color = if (active) NeonCyan.copy(alpha = 0.16f) else ObsidianSurfaceElevated,
                        border = BorderStroke(1.dp, if (active) NeonCyan else ObsidianCardBorder),
                    ) {
                        Text(
                            text = label,
                            color = if (active) NeonCyan else TextSecondary,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            textAlign = TextAlign.Center,
                            maxLines = 2,
                            modifier = Modifier.padding(vertical = 8.dp, horizontal = 4.dp),
                        )
                    }
                }
            }

            Text(
                text = "Optional FPS Cap (Android 13–15 Game Mode)",
                color = TextSecondary,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                listOf<Pair<Int?, String>>(
                    null to "Auto",
                    60 to "60 FPS",
                    90 to "90 FPS",
                    120 to "120 FPS",
                ).forEach { (cap, label) ->
                    val active = uiState.fpsCap == cap
                    Surface(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { onSelectFpsCap(cap) },
                        shape = RoundedCornerShape(10.dp),
                        color = if (active) NeonEmerald.copy(alpha = 0.16f) else ObsidianSurfaceElevated,
                        border = BorderStroke(1.dp, if (active) NeonEmerald else ObsidianCardBorder),
                    ) {
                        Text(
                            text = label,
                            color = if (active) NeonEmerald else TextSecondary,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            modifier = Modifier.padding(vertical = 7.dp, horizontal = 4.dp),
                        )
                    }
                }
            }

            uiState.verifiedGameModeReadback?.let { readback ->
                Text(
                    text = "Verified: $readback",
                    color = NeonEmerald,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            HorizontalDivider(color = ObsidianCardBorder, thickness = 1.dp)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                    Text(
                        text = "ANGLE-on-Vulkan Driver",
                        color = TextPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "Experimental — routes OpenGL over Vulkan; auto-reverts on stop",
                        color = TextSecondary,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                    )
                }
                Switch(
                    checked = uiState.angleDriverEnabled,
                    onCheckedChange = onToggleAngleDriver,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = ObsidianBackground,
                        checkedTrackColor = NeonCyan,
                        uncheckedThumbColor = TextSecondary,
                        uncheckedTrackColor = ObsidianSurfaceElevated,
                    ),
                )
            }

            HorizontalDivider(color = ObsidianCardBorder, thickness = 1.dp)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                    Text(
                        text = "Max-Hz & Zero-Anim Clarity Lock",
                        color = TextPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "Lock ${uiState.detectedMaxHz}Hz + 0x animations while boosting",
                        color = TextSecondary,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                    )
                }
                Switch(
                    checked = uiState.displayClarityLockEnabled,
                    onCheckedChange = onToggleDisplayClarityLock,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = ObsidianBackground,
                        checkedTrackColor = NeonEmerald,
                        uncheckedThumbColor = TextSecondary,
                        uncheckedTrackColor = ObsidianSurfaceElevated,
                    ),
                )
            }

            HorizontalDivider(color = ObsidianCardBorder, thickness = 1.dp)

            OutlinedButton(
                onClick = onWarmupGameShaders,
                enabled = !uiState.isWarmingShaders,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, NeonCyan),
            ) {
                if (uiState.isWarmingShaders) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(15.dp),
                        color = NeonCyan,
                        strokeWidth = 2.dp,
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Warming Game Shaders...",
                        color = NeonCyan,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                    )
                } else {
                    Text(
                        text = "Warm Up Game Shaders",
                        color = NeonCyan,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }

            uiState.shaderWarmupStatus?.let { status ->
                val isSuccess = status.startsWith("Shaders warmed")
                Text(
                    text = status,
                    color = if (isSuccess) NeonEmerald else NeonAmber,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }

        // 4. Tunnel & WARP
        SettingsGlassCard(
            title = "TUNNEL & CLOUDFLARE WARP",
            icon = {
                Icon(
                    imageVector = Icons.Rounded.SettingsEthernet,
                    contentDescription = "Tunnel & WARP",
                    tint = NeonCyan,
                    modifier = Modifier.size(16.dp),
                )
            },
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "WireGuard MTU",
                    color = TextPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "${mtuDraft.roundToInt()} bytes",
                    color = NeonCyan,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                )
            }

            Slider(
                value = mtuDraft,
                onValueChange = { mtuDraft = it },
                onValueChangeFinished = { onSetMtu(mtuDraft.roundToInt()) },
                valueRange = NetForgeViewModel.MIN_MTU.toFloat()..NetForgeViewModel.MAX_MTU.toFloat(),
                steps = 13,
                colors = SliderDefaults.colors(
                    thumbColor = NeonCyan,
                    activeTrackColor = NeonCyan,
                    inactiveTrackColor = ObsidianSurfaceElevated,
                ),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = onReregisterWarp,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, NeonCyan),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = null,
                        tint = NeonCyan,
                        modifier = Modifier.size(15.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "Re-register WARP",
                        color = NeonCyan,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                OutlinedButton(
                    onClick = { showManualConfDialog = true },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, ObsidianCardBorder),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.UploadFile,
                        contentDescription = null,
                        tint = TextPrimary,
                        modifier = Modifier.size(15.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "Import .conf",
                        color = TextPrimary,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            uiState.warpStatusMessage?.let { msg ->
                val isError = msg.contains("failed", ignoreCase = true) ||
                    msg.contains("error", ignoreCase = true)
                Text(
                    text = msg,
                    color = if (isError) NeonCrimson else NeonEmerald,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }

        // 5. Reliability & Diagnostics Card
        SettingsGlassCard(
            title = "RELIABILITY & DIAGNOSTICS",
            icon = {
                Icon(
                    imageVector = Icons.Rounded.BugReport,
                    contentDescription = "Reliability & Diagnostics",
                    tint = NeonCyan,
                    modifier = Modifier.size(16.dp),
                )
            },
        ) {
            val batteryColor = if (uiState.isBatteryUnrestricted) NeonEmerald else NeonAmber
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.BatteryChargingFull,
                        contentDescription = "Battery Exemption",
                        tint = batteryColor,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = "Battery Exemption",
                        color = TextPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = batteryColor.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, batteryColor.copy(alpha = 0.5f)),
                ) {
                    Text(
                        text = if (uiState.isBatteryUnrestricted) "UNRESTRICTED" else "RESTRICTED",
                        color = batteryColor,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = onRequestBatteryUnrestrict,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, NeonAmber),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                ) {
                    Text(
                        text = "Unrestrict Battery",
                        color = NeonAmber,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                OutlinedButton(
                    onClick = onOpenAppInfo,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, ObsidianCardBorder),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                        contentDescription = null,
                        tint = TextPrimary,
                        modifier = Modifier.size(14.dp),
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        text = "App Info (HiOS)",
                        color = TextPrimary,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            HorizontalDivider(color = ObsidianCardBorder, thickness = 1.dp)

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable { crashLogExpanded = !crashLogExpanded }
                    .padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Last Crash Log",
                        color = TextPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = if (uiState.lastCrashLog != null) {
                            "Crash trace captured — tap to inspect"
                        } else {
                            "No crashes recorded"
                        },
                        color = if (uiState.lastCrashLog != null) NeonAmber else TextSecondary,
                        fontSize = 11.sp,
                    )
                }
                Icon(
                    imageVector = if (crashLogExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = if (crashLogExpanded) "Collapse" else "Expand",
                    tint = TextSecondary,
                )
            }

            if (crashLogExpanded) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    color = ObsidianSurfaceElevated,
                    border = BorderStroke(1.dp, ObsidianCardBorder),
                ) {
                    Text(
                        text = uiState.lastCrashLog ?: "No crashes recorded",
                        color = if (uiState.lastCrashLog != null) TextPrimary else TextMuted,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        lineHeight = 14.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(10.dp),
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = {
                            val textToCopy = uiState.lastCrashLog ?: return@OutlinedButton
                            runCatching {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cm?.setPrimaryClip(ClipData.newPlainText("NetForge Crash Log", textToCopy))
                                Toast.makeText(context, "Crash log copied to clipboard.", Toast.LENGTH_SHORT).show()
                            }
                        },
                        enabled = uiState.lastCrashLog != null,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, NeonCyan),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ContentCopy,
                            contentDescription = "Copy",
                            tint = NeonCyan,
                            modifier = Modifier.size(14.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "Copy",
                            color = NeonCyan,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }

                    OutlinedButton(
                        onClick = onClearCrashLog,
                        enabled = uiState.lastCrashLog != null,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, NeonCrimson),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.DeleteOutline,
                            contentDescription = "Clear",
                            tint = NeonCrimson,
                            modifier = Modifier.size(14.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "Clear",
                            color = NeonCrimson,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(6.dp))
    }

    if (showGamePickerDialog) {
        TargetGamePickerDialog(
            currentPackage = uiState.targetPackage,
            onLoadApps = onLoadApps,
            onSelect = { app ->
                onSelectTargetGame(app.packageName, app.label)
                showGamePickerDialog = false
            },
            onDismiss = { showGamePickerDialog = false },
        )
    }

    if (showManualConfDialog) {
        ImportManualConfDialog(
            onImport = { raw ->
                onImportManualConf(raw)
                showManualConfDialog = false
            },
            onDismiss = { showManualConfDialog = false },
        )
    }

    if (showManualPairDialog) {
        ManualPairAdbDialog(
            onPair = { portText, code ->
                onPairWirelessAdbManual(portText, code)
                showManualPairDialog = false
            },
            onDismiss = { showManualPairDialog = false },
        )
    }
}

@Composable
private fun SettingsGlassCard(
    title: String,
    icon: @Composable () -> Unit,
    content: @Composable () -> Unit,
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
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                icon()
                Text(
                    text = title,
                    color = NeonCyan,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = 0.9.sp,
                )
            }
            content()
        }
    }
}

@Composable
private fun TargetGamePickerDialog(
    currentPackage: String,
    onLoadApps: suspend () -> List<InstalledAppInfo>,
    onSelect: (InstalledAppInfo) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var apps by remember { mutableStateOf<List<InstalledAppInfo>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }

    LaunchedEffect(Unit) {
        loading = true
        apps = onLoadApps()
        loading = false
    }

    val filtered = remember(apps, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) apps
        else apps.filter {
            it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ObsidianCard,
        titleContentColor = NeonCyan,
        textContentColor = TextPrimary,
        title = {
            Text(
                text = "Select Target Game",
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
            )
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text("Search game or package...", fontSize = 12.sp) },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Rounded.Search,
                            contentDescription = "Search",
                            tint = TextSecondary,
                        )
                    },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = NeonCyan,
                        unfocusedBorderColor = ObsidianCardBorder,
                        focusedTextColor = TextPrimary,
                        unfocusedTextColor = TextPrimary,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )

                if (loading) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 20.dp),
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        CircularProgressIndicator(
                            color = NeonCyan,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(260.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(filtered, key = { it.packageName }) { app ->
                            val selected = app.packageName == currentPackage
                            Surface(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable { onSelect(app) },
                                shape = RoundedCornerShape(10.dp),
                                color = if (selected) NeonCyan.copy(alpha = 0.14f) else ObsidianSurfaceElevated,
                                border = BorderStroke(
                                    1.dp,
                                    if (selected) NeonCyan else Color.Transparent,
                                ),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = app.label,
                                            color = if (selected) NeonCyan else TextPrimary,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = app.packageName,
                                            color = TextSecondary,
                                            fontSize = 10.sp,
                                            fontFamily = FontFamily.Monospace,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    if (selected) {
                                        Icon(
                                            imageVector = Icons.Rounded.CheckCircle,
                                            contentDescription = "Selected",
                                            tint = NeonEmerald,
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Close", color = NeonCyan)
            }
        },
    )
}

@Composable
private fun ImportManualConfDialog(
    onImport: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var confText by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ObsidianCard,
        titleContentColor = NeonCyan,
        textContentColor = TextPrimary,
        title = {
            Text(
                text = "Import Manual WireGuard .conf",
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
            )
        },
        text = {
            OutlinedTextField(
                value = confText,
                onValueChange = { confText = it },
                placeholder = {
                    Text(
                        "[Interface]\nPrivateKey = ...\nAddress = 172.16.0.2/32\n\n[Peer]\nPublicKey = ...\nEndpoint = 162.159.192.1:2408",
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                },
                minLines = 7,
                maxLines = 12,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = NeonCyan,
                    unfocusedBorderColor = ObsidianCardBorder,
                    focusedTextColor = TextPrimary,
                    unfocusedTextColor = TextPrimary,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            Button(
                onClick = { onImport(confText) },
                enabled = confText.isNotBlank(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = NeonCyan,
                    contentColor = ObsidianBackground,
                ),
            ) {
                Text("Import", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = TextSecondary)
            }
        },
    )
}

@Composable
private fun ManualPairAdbDialog(
    onPair: (portText: String, code: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var portText by remember { mutableStateOf("") }
    var codeText by remember { mutableStateOf("") }
    val cleanCode = codeText.filter { it.isDigit() }
    val validPort = portText.trim().toIntOrNull()?.let { it in 1..65535 } == true

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ObsidianCard,
        titleContentColor = NeonCyan,
        textContentColor = TextPrimary,
        title = {
            Text(
                text = "Manual Wireless ADB Pair",
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
            )
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "Open Developer Options -> Wireless Debugging -> Pair device with pairing code, then enter the port and 6-digit code shown on screen.",
                    color = TextSecondary,
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                )
                OutlinedTextField(
                    value = portText,
                    onValueChange = { input -> portText = input.filter { it.isDigit() }.take(5) },
                    label = { Text("Pairing Port (e.g. 37123)", fontSize = 12.sp) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = NeonCyan,
                        unfocusedBorderColor = ObsidianCardBorder,
                        focusedTextColor = TextPrimary,
                        unfocusedTextColor = TextPrimary,
                        focusedLabelColor = NeonCyan,
                        unfocusedLabelColor = TextSecondary,
                        cursorColor = NeonCyan,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = codeText,
                    onValueChange = { input -> codeText = input.filter { it.isDigit() }.take(6) },
                    label = { Text("6-Digit Pairing Code", fontSize = 12.sp) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = NeonCyan,
                        unfocusedBorderColor = ObsidianCardBorder,
                        focusedTextColor = TextPrimary,
                        unfocusedTextColor = TextPrimary,
                        focusedLabelColor = NeonCyan,
                        unfocusedLabelColor = TextSecondary,
                        cursorColor = NeonCyan,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onPair(portText, cleanCode) },
                enabled = validPort && cleanCode.length == 6,
                colors = ButtonDefaults.buttonColors(
                    containerColor = NeonCyan,
                    contentColor = ObsidianBackground,
                ),
            ) {
                Text("Pair & Connect", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = TextSecondary)
            }
        },
    )
}
