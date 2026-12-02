package com.netforge.booster.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.netforge.booster.ai.MatchPhase
import com.netforge.booster.ai.TimelinePoint
import com.netforge.booster.data.MatchSessionEntity
import com.netforge.booster.ui.NetForgeUiState
import com.netforge.booster.ui.theme.NeonAmber
import com.netforge.booster.ui.theme.NeonCyan
import com.netforge.booster.ui.theme.NeonEmerald
import com.netforge.booster.ui.theme.ObsidianBackground
import com.netforge.booster.ui.theme.ObsidianCard
import com.netforge.booster.ui.theme.ObsidianCardBorder
import com.netforge.booster.ui.theme.ObsidianSurfaceElevated
import com.netforge.booster.ui.theme.TextMuted
import com.netforge.booster.ui.theme.TextPrimary
import com.netforge.booster.ui.theme.TextSecondary
import kotlinx.serialization.json.Json
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val timelineJsonParser = Json { ignoreUnknownKeys = true }

@Composable
fun MatchLabScreen(
    uiState: NetForgeUiState,
    contentPadding: PaddingValues,
    onAnalyzeNow: () -> Unit,
    onSelectSession: (Long) -> Unit,
) {
    val selectedSession = remember(uiState.matchSessions, uiState.selectedSessionId) {
        uiState.matchSessions.firstOrNull { it.id == uiState.selectedSessionId }
            ?: uiState.matchSessions.firstOrNull()
    }

    val timelinePoints = remember(selectedSession?.timelineJson) {
        selectedSession?.timelineJson?.let { raw ->
            runCatching { timelineJsonParser.decodeFromString<List<TimelinePoint>>(raw) }
                .getOrDefault(emptyList())
        }.orEmpty()
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianBackground)
            .padding(contentPadding)
            .imePadding(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // Header + Analyze Now
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text(
                        text = "Match Lab",
                        color = NeonCyan,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.ExtraBold,
                    )
                    Text(
                        text = if (uiState.matchPhase == MatchPhase.IN_MATCH) {
                            "LIVE MATCH • ${uiState.liveMatchSeconds}s RECORDING"
                        } else {
                            "BLACK-BOX TELEMETRY & AI COACH"
                        },
                        color = if (uiState.matchPhase == MatchPhase.IN_MATCH) NeonEmerald else TextSecondary,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        letterSpacing = 0.8.sp,
                    )
                }

                Button(
                    onClick = onAnalyzeNow,
                    enabled = !uiState.isAnalyzingMatch,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = NeonCyan,
                        contentColor = ObsidianBackground,
                    ),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                ) {
                    if (uiState.isAnalyzingMatch) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            color = ObsidianBackground,
                            strokeWidth = 2.dp,
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "Analyzing...",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.AutoAwesome,
                            contentDescription = "Analyze Now",
                            modifier = Modifier.size(15.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "Analyze Now",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            }
        }

        // AI Coach Rookie Report Card
        item {
            AiCoachReportCard(
                session = selectedSession,
                hasGroqKey = uiState.groqApiKey.isNotBlank(),
            )
        }

        // Dual-Line Graph: Ping (cyan) vs Battery Temp (amber)
        item {
            DualLineTelemetryGraphCard(
                points = timelinePoints,
                session = selectedSession,
            )
        }

        // Match History Section Header
        item {
            Text(
                text = "PAST MATCH SESSIONS (${uiState.matchSessions.size})",
                color = TextSecondary,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
                letterSpacing = 0.9.sp,
                modifier = Modifier.padding(top = 4.dp),
            )
        }

        if (uiState.matchSessions.isEmpty()) {
            item {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    color = ObsidianCard,
                    border = BorderStroke(1.dp, ObsidianCardBorder),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(18.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Speed,
                            contentDescription = null,
                            tint = TextMuted,
                            modifier = Modifier.size(28.dp),
                        )
                        Text(
                            text = "No matches recorded yet",
                            color = TextPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "Play with Boost active or tap 'Analyze Now' to generate an instant Black-Box + AI Coach report.",
                            color = TextSecondary,
                            fontSize = 11.sp,
                        )
                    }
                }
            }
        } else {
            items(uiState.matchSessions, key = { it.id }) { session ->
                MatchHistoryCard(
                    session = session,
                    selected = session.id == selectedSession?.id,
                    onClick = { onSelectSession(session.id) },
                )
            }
        }
    }
}

@Composable
private fun AiCoachReportCard(
    session: MatchSessionEntity?,
    hasGroqKey: Boolean,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = ObsidianCard,
        border = BorderStroke(1.dp, NeonCyan.copy(alpha = 0.35f)),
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
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.AutoAwesome,
                        contentDescription = "AI Coach",
                        tint = NeonCyan,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = "AI COACH ROOKIE REPORT",
                        color = NeonCyan,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                    )
                }

                Text(
                    text = if (hasGroqKey) "GROQ CLOUD" else "OFFLINE ANALYZER",
                    color = if (hasGroqKey) NeonEmerald else NeonAmber,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                )
            }

            if (session != null && session.aiReport.isNotBlank()) {
                Text(
                    text = session.aiReport,
                    color = TextPrimary,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                )
            } else {
                Text(
                    text = "Tap 'Analyze Now' to inspect your current route latency, jitter, and battery thermals with plain-English coaching.",
                    color = TextSecondary,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                )
            }
        }
    }
}

@Composable
private fun DualLineTelemetryGraphCard(
    points: List<TimelinePoint>,
    session: MatchSessionEntity?,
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
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "PING vs. BATTERY TEMP",
                    color = TextPrimary,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    LegendDot(color = NeonCyan, label = "Ping (ms)")
                    LegendDot(color = NeonAmber, label = "Temp (°C)")
                }
            }

            if (points.size < 2) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(140.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(ObsidianSurfaceElevated),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "No timeline data yet — record a match or tap Analyze Now.",
                        color = TextMuted,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            } else {
                val maxPing = (points.maxOfOrNull { it.pingMs } ?: 100.0).coerceAtLeast(40.0)
                val minTemp = (points.minOfOrNull { it.tempC } ?: 30f).coerceAtMost(35f)
                val maxTemp = (points.maxOfOrNull { it.tempC } ?: 45f).coerceAtLeast(minTemp + 6f)

                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(150.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(ObsidianSurfaceElevated)
                        .padding(horizontal = 10.dp, vertical = 14.dp),
                ) {
                    val w = size.width
                    val h = size.height

                    // Horizontal subtle gridlines
                    for (i in 0..3) {
                        val y = h * (i / 3f)
                        drawLine(
                            color = ObsidianCardBorder,
                            start = Offset(0f, y),
                            end = Offset(w, y),
                            strokeWidth = 1.dp.toPx(),
                        )
                    }

                    val stepX = w / (points.size - 1).coerceAtLeast(1)
                    val pingPath = Path()
                    val tempPath = Path()

                    points.forEachIndexed { idx, pt ->
                        val x = idx * stepX
                        val pingNorm = (pt.pingMs / maxPing).coerceIn(0.0, 1.0).toFloat()
                        val pingY = h - (pingNorm * h)

                        val tempNorm = ((pt.tempC - minTemp) / (maxTemp - minTemp)).coerceIn(0f, 1f)
                        val tempY = h - (tempNorm * h)

                        if (idx == 0) {
                            pingPath.moveTo(x, pingY)
                            tempPath.moveTo(x, tempY)
                        } else {
                            pingPath.lineTo(x, pingY)
                            tempPath.lineTo(x, tempY)
                        }
                    }

                    drawPath(
                        path = pingPath,
                        color = NeonCyan,
                        style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round),
                    )
                    drawPath(
                        path = tempPath,
                        color = NeonAmber,
                        style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round),
                    )
                }

                if (session != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = String.format(Locale.US, "Avg %.1fms • Peak %.1fms", session.avgPingMs, session.maxPingMs),
                            color = NeonCyan,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                        Text(
                            text = String.format(Locale.US, "%.1f°C → %.1f°C", session.startTempC, session.peakTempC),
                            color = NeonAmber,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LegendDot(color: Color, label: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(color),
        )
        Text(
            text = label,
            color = TextSecondary,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace,
        )
    }
}

@Composable
private fun MatchHistoryCard(
    session: MatchSessionEntity,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val dateLabel = remember(session.startedAt) {
        SimpleDateFormat("MMM dd • HH:mm", Locale.US).format(Date(session.startedAt))
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(14.dp),
        color = if (selected) NeonCyan.copy(alpha = 0.08f) else ObsidianCard,
        border = BorderStroke(
            1.dp,
            if (selected) NeonCyan else ObsidianCardBorder,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "$dateLabel • ${session.durationSec}s",
                    color = if (selected) NeonCyan else TextPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                )
                Text(
                    text = session.powerMode,
                    color = NeonEmerald,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                )
            }
            Text(
                text = String.format(
                    Locale.US,
                    "Ping %.1fms • Jit %.1fms • Peak %.1f°C • Swaps %d",
                    session.avgPingMs,
                    session.avgJitterMs,
                    session.peakTempC,
                    session.failoverCount,
                ),
                color = TextSecondary,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "Route: ${session.activeEndpoint}",
                color = TextMuted,
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
