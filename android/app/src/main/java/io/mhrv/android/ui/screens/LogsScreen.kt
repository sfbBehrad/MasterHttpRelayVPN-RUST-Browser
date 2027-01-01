package io.mhrv.android.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.mhrv.android.nativebridge.NativeLogRecord
import io.mhrv.android.ui.theme.*

@Composable
fun LogsScreen(
    logs: List<NativeLogRecord>,
    onClearLogs: () -> Unit
) {
    val context = LocalContext.current
    var selectedLevel by remember { mutableStateOf("ALL") }
    var search by remember { mutableStateOf("") }

    val filtered = remember(logs, selectedLevel, search) {
        logs.filter { rec ->
            (selectedLevel == "ALL" || rec.level.equals(selectedLevel, ignoreCase = true)) &&
                (search.isBlank() || rec.message.contains(search, ignoreCase = true) || rec.source.contains(search, ignoreCase = true))
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianBg)
            .statusBarsPadding()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            listOf("ALL", "INFO", "TLS", "WARN", "ERROR").forEach { lvl ->
                FilterChip(
                    selected = selectedLevel == lvl,
                    onClick = { selectedLevel = lvl },
                    label = { Text(lvl, fontSize = 11.sp) }
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = search,
                onValueChange = { search = it },
                placeholder = { Text("Filter Rust core & TLS logs...") },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.weight(1f)
            )
            OutlinedButton(
                shape = RoundedCornerShape(10.dp),
                onClick = {
                    val dump = filtered.joinToString("\n") {
                        "[${it.timestamp}] [${it.source}:${it.level}] ${it.message}"
                    }
                    val cm = context.getSystemService(ClipboardManager::class.java)
                    cm?.setPrimaryClip(ClipData.newPlainText("mhrv-logs", dump))
                }
            ) { Text("Copy") }
            OutlinedButton(shape = RoundedCornerShape(10.dp), onClick = onClearLogs) { Text("Clear") }
        }

        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .clip(MhrvCardShape)
                .border(1.dp, ObsidianBorder, MhrvCardShape)
                .background(ObsidianCard)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            items(filtered) { rec ->
                val color = when (rec.level) {
                    "ERROR" -> StatusCrimson
                    "WARN" -> StatusAmber
                    "TLS" -> AccentEmerald
                    else -> TextPrimary
                }
                Text(
                    text = "${rec.timestamp} [${rec.source}/${rec.level}] ${rec.message}",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = color,
                    lineHeight = 16.sp
                )
            }
        }
    }
}
