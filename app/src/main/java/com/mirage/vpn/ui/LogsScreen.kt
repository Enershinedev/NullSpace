package com.mirage.vpn.ui

import android.content.ClipboardManager
import android.content.ClipData
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.mirage.vpn.data.LogSanitizer
import com.mirage.vpn.R

private enum class LogFilter(val label: String) {
    ALL("Все"),
    WARN_PLUS("WARN +"),
    ERROR_ONLY("Ошибки"),
}

private val header = Regex("""^\[([^]]+)] \[(DEBUG|INFO|WARN|ERROR) *] """)
private val tagPrefixRegex = Regex("""^\[[^]]+] """)

private val address = Regex("""(?i)\b(?:[a-z][\w+.-]*://\S+|(?:[a-z0-9-]+\.)+[a-z]{2,}|(?:\d{1,3}\.){3}\d{1,3})\b""")
private val ipv6 = Regex("""(?i)(?<!\w)(?:[a-f0-9]{0,4}:){2,}[a-f0-9:]*""")
private val unclosedJsonSecretRegex = Regex(
    """(?i)"(?:password|pass|auth|obfs-password|privateKey|publicKey|pbk|sid|shortId|token|secret|authorization|salamander|seed|ech|echConfigList|pinSHA256|pcs|sni|serverName|username|user|profileName|fingerprint|networkKey|profileKey|policyKey)"\s*:\s*"[^"]*$""",
)
private val residualAuthRegex = Regex("""(?i)\b(?:proxy-)?authorization\s*[=:]\s*(?!\*\*\*(?:\s|$|[,;}\]&|]))""")
private val residualShareUriRegex = Regex("""(?i)\b(?:vless|vmess|trojan|ss|hy2|hysteria2)://(?!<redacted>)""")

private const val REDACTED_FALLBACK_LINE = "[строка скрыта: чувствительные данные]"

internal fun logExportText(lines: List<String>): String = lines
    .flatMap { it.lines() }
    .joinToString("\n") { line ->
        val stamp = header.find(line)?.value.orEmpty()
        val body = line.drop(stamp.length).substringBefore(" | ")
        val tagPrefix = tagPrefixRegex.find(body)?.value.orEmpty()
        val cleaned = LogSanitizer.redact(body)
            .replace(address, "<адрес>")
            .replace(ipv6, "<адрес>")
        val safeBody = if (
            unclosedJsonSecretRegex.containsMatchIn(cleaned) ||
            residualAuthRegex.containsMatchIn(cleaned) ||
            residualShareUriRegex.containsMatchIn(cleaned)
        ) {
            "$tagPrefix$REDACTED_FALLBACK_LINE"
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
    var confirmClear by remember { mutableStateOf(false) }
    var export by remember { mutableStateOf(false) }
    val context = LocalContext.current
    var filter by rememberSaveable { mutableStateOf(LogFilter.ALL) }
    val filtered = remember(logs, filter) {
        when (filter) {
            LogFilter.ALL -> logs
            LogFilter.WARN_PLUS -> logs.filter { it.contains("[WARN") || it.contains("[ERROR]") }
            LogFilter.ERROR_ONLY -> logs.filter { it.contains("[ERROR]") }
        }
    }
    if (confirmClear) AlertDialog(
        onDismissRequest = { confirmClear = false },
        title = { Text("Очистить весь журнал?") },
        text = { Text("Будут удалены и записи, скрытые фильтром.") },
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
        title = { Text("Сохранить логи в TXT") },
        text = {
            Column {
                Text("До 400 последних строк. Параметры скрыты. Проверьте текст перед отправкой другим людям.")
                TextButton({
                    export = false
                    onExport(filtered)
                }, enabled = filtered.isNotEmpty()) { Text("По фильтру · ${filtered.size}") }
                TextButton({
                    export = false
                    onExport(logs)
                }) { Text("Все записи · ${logs.size}") }
            }
        },
        confirmButton = { TextButton({ export = false }) { Text("Отмена") } },
    )
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Логи", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold)
            Text("${filtered.size}", color = NullSpacePalette.TextSecondary)
            IconButton(onBack) { Icon(painterResource(R.drawable.ic_close), "Закрыть журнал") }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            FilledTonalButton({ export = true }, Modifier.weight(1f), enabled = logs.isNotEmpty()) {
                Icon(painterResource(R.drawable.ic_download), null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Скачать TXT")
            }
            IconButton(
                onClick = {
                    val cm = context.getSystemService(ClipboardManager::class.java)
                    cm?.setPrimaryClip(ClipData.newPlainText("NullSpace Logs", logExportText(filtered)))
                    onCopied()
                },
                enabled = filtered.isNotEmpty(),
            ) { Icon(painterResource(R.drawable.ic_copy), "Копировать видимые записи") }
            IconButton({ confirmClear = true }, enabled = logs.isNotEmpty()) {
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
                .background(NullSpacePalette.CardSurface), contentPadding = PaddingValues(horizontal = 16.dp)) {
                items(filtered.asReversed()) { line ->
                    val match = remember(line) { header.find(line) }
                    Column(Modifier.padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (match != null) {
                            val (time, level) = match.destructured
                            val tint = when (level) {
                                "ERROR" -> NullSpacePalette.Error
                                "WARN" -> NullSpacePalette.Connecting
                                "INFO" -> MaterialTheme.colorScheme.primary
                                else -> NullSpacePalette.TextSecondary
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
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
