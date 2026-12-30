package com.mirage.vpn.ui

import android.os.SystemClock
import com.mirage.vpn.vpn.ConnectionDiagnosticState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.draw.clip
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mirage.vpn.data.*
import com.mirage.vpn.R
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay

@Composable
internal fun Disclosure(
    title: String,
    expanded: Boolean,
    toggle: () -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val angle by animateFloatAsState(if (expanded) 90f else 0f, tween(motionDuration(160)), label = "disclosure")
    Row(
        modifier.fillMaxWidth().clickable(role = Role.Button, onClick = toggle)
            .heightIn(min = 48.dp)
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

internal fun orbitDuration(elapsedMs: Long): String {
    val time = TrafficStatsFormatter.formatDuration(elapsedMs)
    return if (time.length == 5) "00:$time" else time.padStart(8, '0')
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
    tunReplacement: com.mirage.vpn.vpn.TunReplacementKind = com.mirage.vpn.vpn.TunReplacementKind.NONE,
    latency: String?,
    toggle: () -> Unit,
    reconnect: () -> Unit,
    test: () -> Unit,
    add: () -> Unit,
    pickProfile: () -> Unit,
    groupNames: Map<String, String>,
    ping: (VpnProfile) -> Unit,
    testing: Set<String>,
    invalidSplitTunnelMessage: String? = null,
    onFixSplitTunnel: () -> Unit = {},
) {
    val diagnostic = ConnectionDiagnosticState.entries.firstOrNull { it.name == vpnState.diagnosticStateName }
    val diagnosticSummary = diagnostic?.titleRu
    val isConnected = vpnState.state == VpnConnectionState.RUNNING
    val stopped = vpnState.state == VpnConnectionState.STOPPED
    var details by rememberSaveable { mutableStateOf(false) }
    var nowElapsedMs by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, vpnState.nextRetryAtElapsedMs, isConnected) {
        if (!isConnected || vpnState.nextRetryAtElapsedMs <= 0L) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            nowElapsedMs = SystemClock.elapsedRealtime()
            while (vpnState.nextRetryAtElapsedMs > nowElapsedMs) {
                delay(1_000L)
                nowElapsedMs = SystemClock.elapsedRealtime()
            }
        }
    }
    val adaptiveSubtitle = vpnState.adaptiveStatusSubtitle(nowElapsedMs)
    val sessionDurationText = if (isConnected && vpnState.connectedSinceMs > 0L) {
        orbitDuration(sessionNowMs - vpnState.connectedSinceMs)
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
    val accent = when (label.tone) {
        Tone.IDLE -> ProfileStyle.accent
        Tone.WAIT -> NullSpacePalette.Connecting
        Tone.FAILURE -> NullSpacePalette.Error
        Tone.CONNECTED -> ProfileStyle.mint
    }
    val empty = stopped && selected == null
    Column(Modifier.fillMaxWidth().animateContentSize(tween(motionDuration(160))),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.height(9.dp))
        // Keep the button above the wrapping status text so large fonts cannot move it.
        val height = orbitHeight(LocalWindowInfo.current.containerDpSize.height.value.toInt())
        OrbitPower(
            label, if (vpnState.state == VpnConnectionState.STOPPING) ProfileStyle.accent else accent,
            height, if (empty) "Добавить сервер" else actionLabel,
            vpnState.state != VpnConnectionState.STOPPING, includeOuterRing = empty,
            onClick = if (empty) add else toggle,
        )
        Spacer(Modifier.height(10.dp))
        val reduced = LocalReduceMotion.current
        val titleIn = remember(label) { Animatable(if (reduced || label.tone == Tone.FAILURE) 1f else .35f) }
        LaunchedEffect(label, reduced) {
            if (reduced) titleIn.snapTo(1f) else titleIn.animateTo(1f, tween(190))
        }
        Row(Modifier.heightIn(min = 31.dp).graphicsLayer {
            alpha = titleIn.value
            translationY = 5.dp.toPx() * (1 - titleIn.value)
        }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (label.tone == Tone.CONNECTED || label.tone == Tone.FAILURE) {
                val icon = if (label.tone == Tone.CONNECTED) R.drawable.ic_secure else R.drawable.ic_warning
                Icon(painterResource(icon), null, Modifier.size(24.dp), tint = accent)
            }
            ProvideTextStyle(LocalTextStyle.current.copy(textAlign = TextAlign.Center)) {
                ProfileText(label.title, 24, if (label.tone == Tone.IDLE) ProfileStyle.text else accent,
                    bold = true, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
        }
        Spacer(Modifier.height(10.dp))
        Column(Modifier.heightIn(min = 24.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center) {
            when {
                empty -> TextButton(onClick = add) {
                    ProfileText("Добавить подписку или ключ", 14, ProfileStyle.accent)
                }
                stopped -> Text("Нажмите на круг, чтобы подключиться", color = ProfileStyle.dim,
                    textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium)
                vpnState.state == VpnConnectionState.STARTING -> ProfileText("Нажмите, чтобы отменить", 14, ProfileStyle.dim)
                isConnected -> {
                    if (diagnostic == ConnectionDiagnosticState.PARTIAL || diagnostic == ConnectionDiagnosticState.DEGRADED) {
                        ProfileText(diagnostic.titleRu, 14, NullSpacePalette.Connecting)
                    }
                    if (sessionDurationText != null) ProfileText(sessionDurationText, 17, ProfileStyle.dim)
                    TrafficRates(traffic, label.tone == Tone.CONNECTED)
                }
            }
        }
        Spacer(Modifier.height(9.dp))
        val current = if (stopped) selected else active
        if (stopped && selected != null) {
            HomeAction(R.drawable.ic_swap, selected.name, pickProfile, subtitle = { ProtocolLabel(selected) })
        } else if (!empty) {
            val alsoSelected = !stopped && selected != null && selected.id == vpnState.profileId
            ProfileChoice(
                current = current,
                fallbackName = vpnState.profileName.ifBlank { "Сервер не указан" },
                role = ProfileRole(stopped || alsoSelected, label.takeUnless { stopped }),
                otherSelection = selected.takeUnless { stopped || alsoSelected },
                groupNames = groupNames,
                testing = testing,
                onPick = pickProfile,
                onPing = ping,
            )
        }
        Spacer(Modifier.height(10.dp))
        if (vpnState.state != VpnConnectionState.STOPPING && !vpnState.errorMessage.isNullOrBlank() &&
            vpnState.errorMessage != label.title
        ) {
            Text(
                vpnState.errorMessage,
                color = NullSpacePalette.Error,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
            )
        }
        if (vpnState.lockdown) {
            Text(
                "Android блокирует соединения без VPN",
                color = NullSpacePalette.Connecting,
                textAlign = TextAlign.Center,
            )
        }
        if (label == ConnectionPresentation.UNVERIFIED) {
            Text(
                "Проверьте доступ через URL-тест в деталях подключения",
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
            )
        }
        val displayAdaptiveSubtitle = adaptiveSubtitle
            ?.removePrefix("${label.title}. ")
            ?.takeUnless { it == label.title }
        if (isConnected && displayAdaptiveSubtitle != null) {
            Text(
                displayAdaptiveSubtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = NullSpacePalette.TextSecondary,
                textAlign = TextAlign.Center,
            )
        }
        if (isConnected && label.tone == Tone.FAILURE) {
            Text(
                when (label) {
                    ConnectionPresentation.BLOCKED, ConnectionPresentation.ADAPTIVE_HELD -> "Переподключите или отключите VPN"
                    ConnectionPresentation.ADAPTIVE_PORTAL -> "Откройте страницу входа в сеть Wi-Fi"
                    ConnectionPresentation.ADAPTIVE_BACKOFF -> "Поиск резерва продолжится автоматически"
                    ConnectionPresentation.OFFLINE -> "Проверьте Wi-Fi или мобильную сеть"
                    ConnectionPresentation.LOCAL_ERROR -> "Повторите подключение к VPN"
                    ConnectionPresentation.PROBE_ERROR -> "Дождитесь проверки или запустите URL-тест в деталях подключения"
                    else -> "Выберите другой сервер или повторите подключение"
                },
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
            )
        }
        if (isConnected && invalidSplitTunnelMessage != null) {
            Text(
                invalidSplitTunnelMessage,
                Modifier.padding(top = 8.dp),
                color = NullSpacePalette.Connecting,
                textAlign = TextAlign.Center,
            )
            TextButton(onFixSplitTunnel) {
                Text("Исправить список")
            }
        } else {
            if (needsBaseReturn) {
                Text(
                    "Обычные параметры вступят в силу после переподключения",
                    Modifier.padding(top = 8.dp),
                    color = NullSpacePalette.Connecting,
                    textAlign = TextAlign.Center,
                )
            } else if (needsReconnect) {
                Text(
                    "Для новых настроек переподключите VPN",
                    Modifier.padding(top = 8.dp),
                    color = NullSpacePalette.Connecting,
                    textAlign = TextAlign.Center,
                )
                if (!vpnState.lockdown && tunReplacement != com.mirage.vpn.vpn.TunReplacementKind.NONE) {
                    Text(
                        when (tunReplacement) {
                            com.mirage.vpn.vpn.TunReplacementKind.APP_RULES ->
                                "Смена списка приложений пересоздаёт TUN: без системной блокировки Android возможен краткий прямой выход трафика."
                            com.mirage.vpn.vpn.TunReplacementKind.LINK_PROPERTIES ->
                                "Смена параметров сети заменяет TUN: без системной блокировки Android возможен краткий прямой выход трафика."
                            com.mirage.vpn.vpn.TunReplacementKind.NONE -> ""
                        },
                        Modifier.padding(top = 4.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = NullSpacePalette.TextSecondary,
                        textAlign = TextAlign.Center,
                    )
                }
            }
            if (isConnected && (needsBaseReturn || needsReconnect || label.tone == Tone.FAILURE)) {
                TextButton(reconnect) {
                    Text(if (needsBaseReturn) "Подключиться без изменений" else "Переподключить")
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(ProfileStyle.radius)).background(ProfileStyle.surface)) {
            HomeAction(R.drawable.ic_pulse, "Детали подключения", { details = !details }, expanded = details)
            if (details) Column(Modifier.padding(horizontal = 18.dp).padding(bottom = 8.dp)) {
                if (isConnected) {
                    val summary = buildList {
                        add("${vpnState.engineName} · MTU ${vpnState.mtu}")
                        if (vpnState.socksPort > 0) add("SOCKS5 127.0.0.1:${vpnState.socksPort}")
                        add("DNS в настройках · $dns")
                        if (!diagnosticSummary.isNullOrBlank()) add("Диагностика · $diagnosticSummary")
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
                } else {
                    ProfileText(label.title, 14, ProfileStyle.dim)
                    if (dns.isNotBlank()) ProfileText("DNS в настройках · $dns", 14, ProfileStyle.dim)
                }
            }
        }
    }
}
