package io.mhrv.android.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.mhrv.android.config.MhrvConfig
import io.mhrv.android.config.OperatingMode
import io.mhrv.android.nativebridge.DiagnosticStage
import io.mhrv.android.nativebridge.NativeProxyStats
import io.mhrv.android.service.ProxyRunState
import io.mhrv.android.ui.theme.*

@Composable
fun DashboardScreen(
    config: MhrvConfig,
    proxyState: ProxyRunState,
    stats: NativeProxyStats,
    diagnostics: List<DiagnosticStage>,
    isTesting: Boolean,
    caFingerprint: String,
    onToggleStartStop: () -> Unit,
    onSelectMode: (OperatingMode) -> Unit,
    onRunDiagnostics: () -> Unit,
    onToggleExternalProxy: (Boolean) -> Unit
) {
    val isConnected = proxyState == ProxyRunState.RUNNING
    val statusColor = when (proxyState) {
        ProxyRunState.RUNNING -> AccentEmerald
        ProxyRunState.STARTING -> StatusAmber
        ProxyRunState.DEGRADED, ProxyRunState.STOPPED -> StatusCrimson
    }
    val statusText = when (proxyState) {
        ProxyRunState.RUNNING -> "Connected • ${config.listenHost}:${config.listenPort}"
        ProxyRunState.STARTING -> "Starting Rust Core..."
        ProxyRunState.DEGRADED -> "Degraded — Run Diagnostics"
        ProxyRunState.STOPPED -> "Disconnected"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianBg)
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Hero Engine Control Card
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(MhrvCardShape)
                .border(
                    width = 1.dp,
                    color = if (isConnected) AccentEmerald.copy(alpha = 0.45f) else ObsidianBorder,
                    shape = MhrvCardShape
                )
                .background(
                    if (isConnected) {
                        Brush.linearGradient(listOf(ObsidianCard, ObsidianCard.copy(alpha = 0.92f)))
                    } else {
                        Brush.linearGradient(listOf(ObsidianCard, ObsidianCard))
                    }
                )
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(statusColor.copy(alpha = 0.14f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Default.Shield, contentDescription = null, tint = statusColor)
                    }
                    Column {
                        Text(
                            "mhrv-rs Relay Core",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = TextPrimary
                        )
                        Text(statusText, color = statusColor, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    }
                }

                Button(
                    onClick = onToggleStartStop,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isConnected) StatusCrimson else AccentEmerald
                    )
                ) {
                    Icon(
                        if (isConnected) Icons.Default.Stop else Icons.Default.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(if (isConnected) "Stop" else "Start", fontWeight = FontWeight.SemiBold)
                }
            }

            HorizontalDivider(color = ObsidianBorder, thickness = 1.dp)

            Text(
                text = "App-Private Root CA (Zero OS Install): ${caFingerprint.take(36)}...",
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = AccentCyan
            )
        }

        // Operating Mode Quick Selector Grid
        Text("Operating Mode", fontWeight = FontWeight.SemiBold, fontSize = 14.sp, color = TextPrimary)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OperatingMode.entries.chunked(2).forEach { rowModes ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    rowModes.forEach { mode ->
                        val selected = config.mode == mode
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .clip(MhrvCardShape)
                                .border(
                                    width = 1.dp,
                                    color = if (selected) AccentCyan else ObsidianBorder,
                                    shape = MhrvCardShape
                                )
                                .background(if (selected) AccentCyan.copy(alpha = 0.1f) else ObsidianCard)
                                .clickable { onSelectMode(mode) }
                                .padding(12.dp)
                        ) {
                            Text(
                                mode.tomlValue,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 12.sp,
                                color = if (selected) AccentCyan else TextPrimary
                            )
                            Spacer(Modifier.height(3.dp))
                            Text(
                                mode.displayName,
                                fontSize = 11.sp,
                                color = TextMuted,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }

        // 4-Stage Connection Test Card
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(MhrvCardShape)
                .border(1.dp, ObsidianBorder, MhrvCardShape)
                .background(ObsidianCard)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("4-Stage Connection Probe", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                OutlinedButton(
                    onClick = onRunDiagnostics,
                    enabled = !isTesting,
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text(if (isTesting) "Probing..." else "Test Connection", color = AccentCyan)
                }
            }

            if (diagnostics.isEmpty()) {
                Text(
                    "Pinpoints failures across Local Proxy, SNI Fronting, Relay/Apps Script, and Target.",
                    fontSize = 12.sp,
                    color = TextMuted
                )
            } else {
                diagnostics.forEach { stage ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = if (stage.passed) Icons.Default.CheckCircle else Icons.Default.Error,
                            contentDescription = null,
                            tint = if (stage.passed) AccentEmerald else StatusCrimson,
                            modifier = Modifier.size(18.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(stage.stage, fontWeight = FontWeight.Medium, fontSize = 13.sp)
                            Text(stage.detail, fontSize = 11.sp, color = TextMuted)
                        }
                        Text(
                            "${stage.latencyMs}ms",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = TextMuted
                        )
                    }
                }
            }
        }

        // Traffic & DNS Cache Telemetry
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            StatTile("Transferred", "${(stats.bytesRx + stats.bytesTx) / 1024} KB", Modifier.weight(1f))
            StatTile("DNS Cache", "${stats.dnsCacheEntries}/${config.dnsCacheMaxEntries}", Modifier.weight(1f))
            StatTile("Leaf Certs", "${stats.caSignedLeafCount}", Modifier.weight(1f))
        }

        // Optional External Proxy Switch
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(MhrvCardShape)
                .border(1.dp, ObsidianBorder, MhrvCardShape)
                .background(ObsidianCard)
                .padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Expose External Proxy / VpnService", fontWeight = FontWeight.Medium, fontSize = 14.sp)
                Text(
                    "Allow external apps on 127.0.0.1:${config.listenPort}. Built-in browser works without this.",
                    fontSize = 12.sp,
                    color = TextMuted
                )
            }
            Switch(checked = config.exposeExternalProxy, onCheckedChange = onToggleExternalProxy)
        }
    }
}

@Composable
private fun StatTile(label: String, value: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .clip(MhrvCardShape)
            .border(1.dp, ObsidianBorder, MhrvCardShape)
            .background(ObsidianCard)
            .padding(14.dp)
    ) {
        Text(label, fontSize = 11.sp, color = TextMuted)
        Spacer(Modifier.height(4.dp))
        Text(value, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 14.sp, color = TextPrimary)
    }
}
