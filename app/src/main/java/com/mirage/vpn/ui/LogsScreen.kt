package com.mirage.vpn.ui

import android.content.ClipboardManager
import android.content.ClipData
import androidx.compose.foundation.background
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.mirage.vpn.data.LogSanitizer
import com.mirage.vpn.R

internal enum class LogFilter(val label: String) {
    ALL("Все события"),
    WARN_PLUS("Предупреждения и ошибки"),
    ERROR_ONLY("Только ошибки");

    fun matches(line: String): Boolean {
        if (this == ALL) return true
        val level = header.find(line)?.groupValues?.get(2)
        return level == "ERROR" || (this == WARN_PLUS && level == "WARN")
    }
}

private val header = Regex("""^\[([^]]+)] \[(DEBUG|INFO|WARN|ERROR) *] """)
private val tagPrefixRegex = Regex("""^\[[^]]+] """)

private val address = Regex("""(?i)\b(?:[a-z][\w+.-]*://\S+|(?:[a-z0-9-]+\.)+[a-z]{2,}|(?:\d{1,3}\.){3}\d{1,3})\b""")
private val ipv6 = Regex("""(?i)(?<!\w)(?:[a-f0-9]{0,4}:){2,}[a-f0-9:]*""")

internal fun logDisplayLines(lines: List<String>): List<String> =
    LogSanitizer.sanitizeReadLines(lines)

internal fun logExportText(lines: List<String>): String = LogSanitizer.sanitizeReadLines(lines)
    .joinToString("\n") { line ->
        val stamp = header.find(line)?.value.orEmpty()
        val body = line.drop(stamp.length).substringBefore(" | ")
        val tagPrefix = tagPrefixRegex.find(body)?.value.orEmpty()
        val cleaned = LogSanitizer.redact(body)
            .replace(address, "<адрес>")
            .replace(ipv6, "<адрес>")
        val safeBody = if (LogSanitizer.hasSuspiciousResidualSecret(cleaned)) {
            "$tagPrefix${LogSanitizer.REDACTED_FALLBACK_LINE}"
        } else {
            cleaned
        }
        stamp + safeBody
    }

@Composable
fun LogsScreen(
    logs: List<String>,
    onClear: () -> Unit,
    onCopied: () -> Unit,
    onExport: (List<String>) -> Unit,
    onBack: () -> Unit,
) {
    var confirmClear by rememberSaveable { mutableStateOf(false) }
    var export by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    var filter by rememberSaveable { mutableStateOf(LogFilter.ALL) }
    val displayLogs = remember(logs) { logDisplayLines(logs) }
    val filtered = remember(displayLogs, filter) {
        if (filter == LogFilter.ALL) displayLogs else displayLogs.filter(filter::matches)
    }
    if (confirmClear) AlertDialog(
        onDismissRequest = { confirmClear = false },
        title = { Text("Очистить весь журнал?") },
        text = { Text("Удалятся все записи, включая скрытые фильтром.", Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = {
            TextButton({
                confirmClear = false
                onClear()
            }) { Text("Очистить", color = NullSpacePalette.Error) }
        },
        dismissButton = { TextButton({ confirmClear = false }) { Text("Отмена") } },
    )
    if (export) AlertDialog(
        onDismissRequest = { export = false },
        title = { Text("Сохранить журнал в TXT") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("До 400 последних строк без параметров. Проверьте текст перед отправкой.")
                TextButton({
                    export = false
                    onExport(filtered)
                }, enabled = filtered.isNotEmpty()) { Text("По фильтру · ${filtered.size}") }
                TextButton({
                    export = false
                    onExport(displayLogs)
                }, enabled = displayLogs.isNotEmpty()) { Text("Все записи · ${displayLogs.size}") }
            }
        },
        confirmButton = { TextButton({ export = false }) { Text("Отмена") } },
    )
    BoxWithConstraints(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp)) {
        val compact = maxWidth < 96.dp + 200.dp * LocalDensity.current.fontScale
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (compact) "Журнал" else "Журнал событий", Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold)
                Text("${filtered.size}", color = NullSpacePalette.TextSecondary)
                IconButton(onBack) { Icon(painterResource(R.drawable.ic_close), "Закрыть журнал") }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                FilledTonalButton({ export = true }, Modifier.weight(1f).semantics {
                    if (compact) contentDescription = "Сохранить журнал в TXT"
                }, enabled = displayLogs.isNotEmpty()) {
                    Icon(painterResource(R.drawable.ic_download), null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(if (compact) "TXT" else "Сохранить TXT")
                }
                IconButton(
                    onClick = {
                        val cm = context.getSystemService(ClipboardManager::class.java)
                        if (cm == null) return@IconButton
                        cm.setPrimaryClip(ClipData.newPlainText("NullSpace Logs", logExportText(filtered)))
                        onCopied()
                    },
                    enabled = filtered.isNotEmpty(),
                ) { Icon(painterResource(R.drawable.ic_copy), "Копировать записи по фильтру") }
                IconButton({ confirmClear = true }, enabled = displayLogs.isNotEmpty()) {
                    Icon(painterResource(R.drawable.ic_delete), "Очистить весь журнал")
                }
            }
            val listState = key(filter) { rememberLazyListState() }
            LazyColumn(Modifier.fillMaxWidth(), state = listState) {
                item {
                    Box {
                        var expanded by remember { mutableStateOf(false) }
                        OutlinedButton(
                            onClick = { expanded = true },
                            modifier = Modifier.fillMaxWidth().semantics {
                                contentDescription = "Фильтр журнала: ${filter.label}"
                            },
                        ) {
                            Text(filter.label, Modifier.weight(1f))
                            Icon(painterResource(R.drawable.ic_chevron_right), null,
                                Modifier.size(20.dp).rotate(if (expanded) -90f else 90f))
                        }
                        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                            LogFilter.entries.forEach { option ->
                                DropdownMenuItem(
                                    text = { Text(option.label) },
                                    modifier = Modifier.semantics { selected = filter == option },
                                    onClick = {
                                        expanded = false
                                        filter = option
                                    },
                                )
                            }
                        }
                    }
                }
                if (filtered.isEmpty()) {
                    item {
                        Text(if (displayLogs.isEmpty()) "Журнал пуст. Подключитесь к VPN, чтобы увидеть события."
                            else "Нет записей по этому фильтру", Modifier.padding(vertical = 16.dp))
                        if (displayLogs.isNotEmpty()) TextButton({ filter = LogFilter.ALL }) { Text("Показать все") }
                    }
                } else {
                    items(filtered.asReversed()) { line ->
                        val match = remember(line) { header.find(line) }
                        Column(
                            Modifier.fillMaxWidth().background(NullSpacePalette.CardSurface)
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            if (match != null) {
                                val (time, level) = match.destructured
                                val tint = when (level) {
                                    "ERROR" -> NullSpacePalette.Error
                                    "WARN" -> NullSpacePalette.Connecting
                                    "INFO" -> MaterialTheme.colorScheme.primary
                                    else -> NullSpacePalette.TextSecondary
                                }
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Text(level, color = tint, style = MaterialTheme.typography.labelMedium)
                                    Text(time, color = NullSpacePalette.TextSecondary, fontFamily = FontFamily.Monospace,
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
}
