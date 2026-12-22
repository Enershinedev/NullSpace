package com.mirage.vpn.ui

import android.os.SystemClock
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mirage.vpn.data.*
import com.mirage.vpn.R
import kotlinx.coroutines.delay

@Composable
internal fun Disclosure(
    title: String,
    expanded: Boolean,
    toggle: () -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val angle by animateFloatAsState(if (expanded) 90f else 0f, tween(160), label = "disclosure")
    Row(
        modifier.fillMaxWidth().heightIn(min = 48.dp)
            .clickable(role = Role.Button, onClick = toggle)
            .semantics { stateDescription = if (expanded) "Развёрнуто" else "Свёрнуто" },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
            maxLines = if (compact) 1 else Int.MAX_VALUE, overflow = TextOverflow.Ellipsis)
        Icon(painterResource(R.drawable.ic_chevron_right), null, Modifier.size(20.dp).rotate(angle),
            tint = NullSpacePalette.TextSecondary)
    }
}

@Composable
internal fun ConnectionPanel(
    vpnState: VpnStatusSnapshot,
    sessionNowMs: Long,
    selected: VpnProfile?,
    active: VpnProfile?,
    traffic: TrafficStatsSnapshot,
    dns: String,
    needsReconnect: Boolean,
    needsBaseReturn: Boolean = false,
    latency: String?,
    toggle: () -> Unit,
    reconnect: () -> Unit,
    test: () -> Unit,
    add: () -> Unit,
    servers: () -> Unit,
    ping: (VpnProfile) -> Unit,
    testing: Set<String>,
) {
    val isConnected = vpnState.state == VpnConnectionState.RUNNING
    val stopped = vpnState.state == VpnConnectionState.STOPPED
    var details by rememberSaveable { mutableStateOf(false) }
    var nowElapsedMs by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(vpnState.nextRetryAtElapsedMs, isConnected) {
        nowElapsedMs = SystemClock.elapsedRealtime()
        while (isConnected && vpnState.nextRetryAtElapsedMs > nowElapsedMs) {
            delay(1_000L)
            nowElapsedMs = SystemClock.elapsedRealtime()
        }
    }
    val adaptiveSubtitle = vpnState.adaptiveStatusSubtitle(nowElapsedMs)
    val sessionDurationText = if (isConnected && vpnState.connectedSinceMs > 0L) {
        TrafficStatsFormatter.formatDuration(sessionNowMs - vpnState.connectedSinceMs)
    } else {
        null
    }

    val actionLabel = when (vpnState.state) {
        VpnConnectionState.RUNNING -> "Отключить"
        VpnConnectionState.STARTING -> "Отменить"
        VpnConnectionState.STOPPING -> "Отключение…"
        VpnConnectionState.STOPPED -> "Подключить"
    }
    val label = vpnState.labelAt(sessionNowMs)
    val (accent, icon) = when (label.tone) {
        Tone.IDLE -> MaterialTheme.colorScheme.primary to R.drawable.ic_tab_vpn
        Tone.WAIT -> NullSpacePalette.Connecting to R.drawable.ic_refresh
        Tone.FAILURE -> NullSpacePalette.Error to R.drawable.ic_warning
        Tone.CONNECTED -> NullSpacePalette.Connected to R.drawable.ic_secure
    }
    val empty = stopped && selected == null
    Column(Modifier.fillMaxWidth().animateContentSize(tween(160)),
        horizontalAlignment = Alignment.CenterHorizontally) {
        OrbitPower(accent, if (empty) "Добавить сервер" else actionLabel,
            vpnState.state != VpnConnectionState.STOPPING, if (empty) add else toggle)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!stopped || label.tone == Tone.FAILURE) Icon(painterResource(icon), null, tint = accent)
            Text(label.title, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = if (label.tone == Tone.IDLE) NullSpacePalette.TextPrimary else accent,
                style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        }
        if (stopped) Text(if (empty) "Добавьте подписку или ключ" else "Нажмите, чтобы подключиться",
            color = NullSpacePalette.TextSecondary, style = MaterialTheme.typography.bodyMedium)
        val current = if (stopped) selected else active
        if (!empty) {
            Row(Modifier.fillMaxWidth().padding(vertical = 12.dp).clip(MaterialTheme.shapes.medium)
                .background(NullSpacePalette.CardSurface).clickable(onClickLabel = "Сменить сервер", onClick = servers)
                .padding(start = 16.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(vertical = 12.dp)) {
                    Text(current?.name ?: vpnState.profileName.ifBlank { "Сервер не указан" },
                        maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                    Text(listOfNotNull(current?.protocol?.displayName,
                        when {
                            isConnected -> label.activeProfileCaption
                            stopped -> "Выбран"
                            else -> label.title
                        })
                        .joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = NullSpacePalette.TextSecondary)
                }
                val pingNote = current?.pingStatus?.failureLabel()
                if (current != null) TextButton({ ping(current) }) {
                    Text(when {
                        current.id in testing -> "Тест…"
                        pingNote != null -> pingNote
                        current.pingStatus == PingStatus.REACHABLE && current.latencyMs != null && current.latencyMs >= 0 -> "${current.latencyMs} мс"
                        else -> "Пинг"
                    })
                }
                Icon(painterResource(R.drawable.ic_swap), null, tint = MaterialTheme.colorScheme.primary)
            }
        }
        if (!stopped && selected != null && selected.id != vpnState.profileId) {
            Text("Выбран · ${selected.protocol.displayName} · ${selected.name}", maxLines = 1,
                overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
        }
        if (isConnected) {
            val rx = TrafficStatsFormatter.formatRate(traffic.rxBytesPerSec)
            val tx = TrafficStatsFormatter.formatRate(traffic.txBytesPerSec)
            Text(listOfNotNull(sessionDurationText, "↓ $rx", "↑ $tx").joinToString("     "),
                Modifier.padding(bottom = 8.dp).semantics {
                    contentDescription = "Сессия ${sessionDurationText.orEmpty()}, приём $rx, передача $tx"
                }, style = MaterialTheme.typography.bodySmall, color = NullSpacePalette.TextSecondary)
        }
        if (vpnState.state != VpnConnectionState.STOPPING && !vpnState.errorMessage.isNullOrBlank() &&
            vpnState.errorMessage != label.title
        ) {
            Text(vpnState.errorMessage, color = NullSpacePalette.Error, style = MaterialTheme.typography.bodyMedium)
        }
        if (vpnState.lockdown) Text("Android блокирует соединения без VPN", color = NullSpacePalette.Connecting)
        if (label == ConnectionPresentation.UNVERIFIED) {
            Text("Проверьте доступ через URL-тест в деталях подключения",
                style = MaterialTheme.typography.bodyMedium)
        }
        if (isConnected && adaptiveSubtitle != null) {
            Text(adaptiveSubtitle, style = MaterialTheme.typography.bodyMedium, color = NullSpacePalette.TextSecondary)
        }
        if (isConnected && label.tone == Tone.FAILURE) {
            Text(when (label) {
                ConnectionPresentation.BLOCKED, ConnectionPresentation.ADAPTIVE_HELD -> "Переподключите или отключите VPN"
                ConnectionPresentation.ADAPTIVE_PORTAL -> "Откройте страницу входа в сеть Wi-Fi"
                ConnectionPresentation.ADAPTIVE_BACKOFF -> "Поиск резерва продолжится автоматически"
                ConnectionPresentation.OFFLINE -> "Проверьте Wi-Fi или мобильную сеть"
                ConnectionPresentation.LOCAL_ERROR -> "Повторите подключение к VPN"
                ConnectionPresentation.PROBE_ERROR -> "Дождитесь проверки или запустите URL-тест в деталях подключения"
                else -> "Выберите другой сервер или повторите подключение"
            },
                style = MaterialTheme.typography.bodyMedium)
        }
        if (needsBaseReturn) {
            Text("Обычные параметры вступят в силу после переподключения",
                Modifier.padding(top = 8.dp), color = NullSpacePalette.Connecting)
        } else if (needsReconnect) {
            Text("Для новых настроек переподключите VPN",
                Modifier.padding(top = 8.dp), color = NullSpacePalette.Connecting)
        }
        if (isConnected && (needsBaseReturn || needsReconnect || label.tone == Tone.FAILURE)) {
            TextButton(reconnect) {
                Text(if (needsBaseReturn) "Подключиться без изменений" else "Переподключить")
            }
        }
        if (isConnected) {
            Disclosure("Детали подключения", details, { details = !details })
            if (details) {
                val summary = buildList {
                    add("${vpnState.engineName} · MTU ${vpnState.mtu}")
                    if (vpnState.socksPort > 0) add("SOCKS5 127.0.0.1:${vpnState.socksPort}")
                    add("DNS в настройках · $dns")
                    if (vpnState.networkNotice.isNotBlank()) add(vpnState.networkNotice)
                    add("Постоянное VPN-подключение · " + if (vpnState.alwaysOn) "вкл." else "выкл.")
                    add("Блокировка без VPN · " + if (vpnState.lockdown) "вкл." else "выкл.")
                    add("Принято ${TrafficStatsFormatter.formatBytes(traffic.rxBytes)} · " +
                        "отправлено ${TrafficStatsFormatter.formatBytes(traffic.txBytes)}")
                }
                Text(summary.joinToString("\n"), Modifier.padding(bottom = 8.dp),
                    style = MaterialTheme.typography.bodyMedium, color = NullSpacePalette.TextSecondary)
                if (vpnState.socksPort > 0) TextButton(test) {
                    Text("URL-тест туннеля" + (latency?.let { " · $it" } ?: ""))
                }
            }
        }
    }
}
