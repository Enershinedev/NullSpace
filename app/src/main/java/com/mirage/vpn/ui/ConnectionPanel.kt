package com.mirage.vpn.ui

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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.mirage.vpn.data.*
import com.mirage.vpn.R
import com.mirage.vpn.vpn.VpnStateSync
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
            tint = MiragePalette.TextSecondary)
    }
}

internal enum class Tone { IDLE, WAIT, FAILURE, CONNECTED }
internal data class ConnectionLabel(val title: String, val tone: Tone)

internal fun VpnStatusSnapshot.labelAt(now: Long): ConnectionLabel = when {
    state == VpnConnectionState.STOPPING -> ConnectionLabel("Отключение…", Tone.WAIT)
    state == VpnConnectionState.STOPPED -> if (errorMessage.isNullOrBlank()) {
        ConnectionLabel("VPN отключён", Tone.IDLE)
    } else ConnectionLabel("Ошибка подключения", Tone.FAILURE)
    health.failed -> ConnectionLabel(health.title, Tone.FAILURE)
    state == VpnConnectionState.RUNNING && socksPort == 0 -> ConnectionLabel("Трафик заблокирован", Tone.FAILURE)
    health in listOf(ConnectionHealth.RECONNECTING, ConnectionHealth.SWITCHING, ConnectionHealth.CHECKING) ->
        ConnectionLabel(health.title, Tone.WAIT)
    state == VpnConnectionState.STARTING -> ConnectionLabel("Подключение…", Tone.WAIT)
    !errorMessage.isNullOrBlank() -> ConnectionLabel("Сбой соединения", Tone.FAILURE)
    now - updatedAtMs > VpnStateSync.LIVE_STATE_FRESH_MS -> ConnectionLabel("Проверка соединения", Tone.WAIT)
    health == ConnectionHealth.RESTORED -> ConnectionLabel(health.title, Tone.CONNECTED)
    else -> ConnectionLabel("VPN подключён", Tone.CONNECTED)
}

@Composable
internal fun ConnectionPanel(
    vpnState: VpnStatusSnapshot,
    selected: VpnProfile?,
    active: VpnProfile?,
    traffic: TrafficStatsSnapshot,
    dns: String,
    needsReconnect: Boolean,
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
    var sessionNowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, isConnected, vpnState.connectedSinceMs) {
        if (!isConnected) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                sessionNowMs = System.currentTimeMillis()
                delay(1_000L)
            }
        }
    }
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
        Tone.WAIT -> MiragePalette.Connecting to R.drawable.ic_refresh
        Tone.FAILURE -> MiragePalette.Error to R.drawable.ic_warning
        Tone.CONNECTED -> MiragePalette.Connected to R.drawable.ic_secure
    }
    val empty = stopped && selected == null
    Column(Modifier.fillMaxWidth().animateContentSize(tween(160)),
        horizontalAlignment = Alignment.CenterHorizontally) {
        OrbitPower(accent, if (empty) "Добавить сервер" else actionLabel,
            vpnState.state != VpnConnectionState.STOPPING, if (empty) add else toggle)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!stopped || label.tone == Tone.FAILURE) Icon(painterResource(icon), null, tint = accent)
            Text(label.title, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = if (label.tone == Tone.IDLE) MiragePalette.TextPrimary else accent,
                style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        }
        if (stopped) Text(if (empty) "Добавьте подписку или ключ" else "Нажмите, чтобы подключиться",
            color = MiragePalette.TextSecondary, style = MaterialTheme.typography.bodyMedium)
        val current = if (stopped) selected else active
        if (!empty) {
            Row(Modifier.fillMaxWidth().padding(vertical = 12.dp).clip(MaterialTheme.shapes.medium)
                .background(MiragePalette.CardSurface).clickable(onClickLabel = "Сменить сервер", onClick = servers)
                .padding(start = 16.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(vertical = 12.dp)) {
                    Text(current?.name ?: vpnState.profileName.ifBlank { "Сервер не указан" },
                        maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                    Text(listOfNotNull(current?.protocol?.displayName, if (isConnected) "В туннеле" else "Выбран")
                        .joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MiragePalette.TextSecondary)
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
                }, style = MaterialTheme.typography.bodySmall, color = MiragePalette.TextSecondary)
        }
        if (!vpnState.errorMessage.isNullOrBlank()) {
            Text(vpnState.errorMessage, color = MiragePalette.Error, style = MaterialTheme.typography.bodyMedium)
        } else if (isConnected && vpnState.socksPort == 0 && vpnState.health.failed) {
            Text("Трафик заблокирован", color = MiragePalette.Error)
        }
        if (vpnState.lockdown) Text("Android блокирует соединения без VPN", color = MiragePalette.Connecting)
        if (isConnected && vpnState.health.failed) {
            Text(when (vpnState.health) {
                ConnectionHealth.OFFLINE -> "Проверьте Wi-Fi или мобильную сеть"
                ConnectionHealth.LOCAL_ERROR -> "Повторите подключение к VPN"
                ConnectionHealth.PROBE_ERROR -> "Дождитесь следующей проверки"
                else -> "Выберите другой сервер или повторите подключение"
            },
                style = MaterialTheme.typography.bodyMedium)
        }
        if (needsReconnect) Text("Изменения вступят в силу после переподключения",
            Modifier.padding(top = 8.dp), color = MiragePalette.Connecting)
        if (isConnected && (needsReconnect || label.tone == Tone.FAILURE)) {
            TextButton(reconnect) { Text("Переподключить") }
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
                    style = MaterialTheme.typography.bodyMedium, color = MiragePalette.TextSecondary)
                if (vpnState.socksPort > 0) TextButton(test) {
                    Text("URL-тест туннеля" + (latency?.let { " · $it" } ?: ""))
                }
            }
        }
    }
}
