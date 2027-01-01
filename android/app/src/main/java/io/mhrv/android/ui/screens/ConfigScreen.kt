package io.mhrv.android.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.mhrv.android.config.MhrvConfig
import io.mhrv.android.config.OperatingMode
import io.mhrv.android.config.TomlSerializer
import io.mhrv.android.ui.theme.*

@Composable
fun ConfigScreen(
    config: MhrvConfig,
    onConfigUpdated: (MhrvConfig) -> Unit,
    onImportToml: () -> Unit,
    onExportToml: () -> Unit
) {
    var rawMode by remember { mutableStateOf(false) }
    var rawTomlText by remember(config) { mutableStateOf(TomlSerializer.toToml(config)) }
    var parseError by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianBg)
            .statusBarsPadding()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            SingleChoiceSegmentedButtonRow {
                SegmentedButton(
                    selected = !rawMode,
                    onClick = { rawMode = false },
                    shape = SegmentedButtonDefaults.itemShape(0, 2)
                ) { Text("Form UI") }
                SegmentedButton(
                    selected = rawMode,
                    onClick = { rawMode = true },
                    shape = SegmentedButtonDefaults.itemShape(1, 2)
                ) { Text("Raw TOML") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onImportToml, shape = RoundedCornerShape(10.dp)) { Text("Import") }
                OutlinedButton(onClick = onExportToml, shape = RoundedCornerShape(10.dp)) { Text("Export") }
            }
        }

        if (rawMode) {
            OutlinedTextField(
                value = rawTomlText,
                onValueChange = { rawTomlText = it; parseError = null },
                modifier = Modifier.weight(1f).fillMaxWidth(),
                shape = MhrvCardShape,
                textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace, fontSize = 12.sp),
                label = { Text("config.toml") }
            )
            parseError?.let { Text(it, color = StatusCrimson, fontSize = 12.sp, fontFamily = FontFamily.Monospace) }
            Button(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = AccentEmerald),
                onClick = {
                    TomlSerializer.fromToml(rawTomlText)
                        .onSuccess { onConfigUpdated(it); parseError = null }
                        .onFailure { parseError = it.message }
                }
            ) {
                Text("Validate & Apply TOML", fontWeight = FontWeight.SemiBold)
            }
        } else {
            Column(
                modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // Relay Section Card
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MhrvCardShape)
                        .border(1.dp, ObsidianBorder, MhrvCardShape)
                        .background(ObsidianCard)
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text("Relay & Operating Mode", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OperatingMode.entries.forEach { m ->
                            FilterChip(
                                selected = config.mode == m,
                                onClick = { onConfigUpdated(config.copy(mode = m)) },
                                label = { Text(m.tomlValue, fontSize = 11.sp, maxLines = 1) }
                            )
                        }
                    }
                    OutlinedTextField(
                        value = config.deploymentIds.joinToString("\n"),
                        onValueChange = { text ->
                            onConfigUpdated(
                                config.copy(deploymentIds = text.lines().map { it.trim() }.filter { it.isNotEmpty() })
                            )
                        },
                        label = { Text("Apps Script Deployment IDs (1 per line)") },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 2
                    )
                    OutlinedTextField(
                        value = config.authKey,
                        onValueChange = { onConfigUpdated(config.copy(authKey = it)) },
                        label = { Text("Auth Key") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = config.exitNodeUrl,
                        onValueChange = { onConfigUpdated(config.copy(exitNodeUrl = it)) },
                        label = { Text("Exit Node URL") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = config.fullTunnelEndpoint,
                        onValueChange = { onConfigUpdated(config.copy(fullTunnelEndpoint = it)) },
                        label = { Text("Full Tunnel VPS Endpoint") },
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                // Network & DNS Privacy Card
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MhrvCardShape)
                        .border(1.dp, ObsidianBorder, MhrvCardShape)
                        .background(ObsidianCard)
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text("Local Proxy, Routing & DNS Privacy", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = config.listenPort.toString(),
                            onValueChange = { v -> v.toIntOrNull()?.let { onConfigUpdated(config.copy(listenPort = it)) } },
                            label = { Text("HTTP Port") },
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = config.socks5Port.toString(),
                            onValueChange = { v -> v.toIntOrNull()?.let { onConfigUpdated(config.copy(socks5Port = it)) } },
                            label = { Text("SOCKS5 Port") },
                            modifier = Modifier.weight(1f)
                        )
                    }
                    OutlinedTextField(
                        value = config.passthroughHosts.joinToString(", "),
                        onValueChange = { raw ->
                            onConfigUpdated(
                                config.copy(passthroughHosts = raw.split(",").map { it.trim() }.filter { it.isNotEmpty() })
                            )
                        },
                        label = { Text("passthrough_hosts (comma-separated)") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = config.dohUrl,
                        onValueChange = { onConfigUpdated(config.copy(dohUrl = it)) },
                        label = { Text("DNS-over-HTTPS Resolver URL") },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
    }
}
