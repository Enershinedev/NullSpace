package com.mirage.vpn.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mirage.vpn.R
import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily

private enum class LogFilter(val label: String) {
    ALL("Все"),
    WARN_PLUS("Предупреждения и ошибки"),
    ERROR_ONLY("Ошибки"),
}

private val header = Regex("""^\[([^]]+)] \[(DEBUG|INFO|WARN|ERROR) *] """)

@Composable
fun LogsScreen(logs: List<String>, onClear: () -> Unit, onCopied: () -> Unit = {}) {
    val context = LocalContext.current
    var filter by rememberSaveable { mutableStateOf(LogFilter.ALL) }
    val filtered = remember(logs, filter) {
        when (filter) {
            LogFilter.ALL -> logs
            LogFilter.WARN_PLUS -> logs.filter { it.contains("[WARN") || it.contains("[ERROR]") }
            LogFilter.ERROR_ONLY -> logs.filter { it.contains("[ERROR]") }
        }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Логи", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold)
            Text("${filtered.size}", color = MiragePalette.TextSecondary)
            IconButton(
                onClick = {
                    val cm = context.getSystemService(ClipboardManager::class.java)
                    cm?.setPrimaryClip(ClipData.newPlainText("NullSpace Logs", filtered.joinToString("\n")))
                    onCopied()
                },
                enabled = filtered.isNotEmpty(),
            ) { Icon(painterResource(R.drawable.ic_copy), "Копировать видимые записи") }
            IconButton(onClear, enabled = logs.isNotEmpty()) {
                Icon(painterResource(R.drawable.ic_delete), "Очистить весь журнал")
            }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
            LogFilter.entries.forEach { item ->
                FilterChip(filter == item, { filter = item }, { Text(item.label) })
            }
        }
        if (filtered.isEmpty()) {
            Text(if (logs.isEmpty()) "Журнал пуст. Подключитесь к VPN, чтобы увидеть события."
                else "Нет записей по этому фильтру", Modifier.padding(vertical = 16.dp))
            if (logs.isNotEmpty()) TextButton({ filter = LogFilter.ALL }) { Text("Показать все") }
        } else {
            LazyColumn(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium)
                .background(MiragePalette.CardSurface), contentPadding = PaddingValues(horizontal = 16.dp)) {
                items(filtered.asReversed()) { line ->
                    val match = remember(line) { header.find(line) }
                    Column(Modifier.padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (match != null) {
                            val (time, level) = match.destructured
                            val tint = when (level) {
                                "ERROR" -> MiragePalette.Error
                                "WARN" -> MiragePalette.Connecting
                                "INFO" -> MiragePalette.Primary
                                else -> MiragePalette.TextSecondary
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Text(level, color = tint, style = MaterialTheme.typography.labelMedium)
                                Text(time, color = MiragePalette.TextSecondary, fontFamily = FontFamily.Monospace,
                                    style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        Text(line.drop(match?.value?.length ?: 0), style = MaterialTheme.typography.bodyMedium)
                    }
                    HorizontalDivider()
                }
            }
        }
    }
}
