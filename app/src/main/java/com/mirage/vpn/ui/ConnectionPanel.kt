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
    hasProfiles: Boolean = selected != null,
    selectionMode: ServerSelectionMode = ServerSelectionMode.MANUAL,
    autoSelectGroupId: String? = null,
    isAutoSelecting: Boolean = false,
    lastAutoSelectionDetails: AutoSelectionDetails? = null,
    historyEnabled: Boolean = false,
    onCancelAutoSelection: () -> Unit = {},
    isTestingActiveTunnel: Boolean = false,
) {
    val diagnostic = ConnectionDiagnosticState.entries.firstOrNull { it.name == vpnState.diagnosticStateName }
    val diagnosticSummary = diagnostic?.titleRu
    val isConnected = vpnState.state == VpnConnectionState.RUNNING
    val stopped = vpnState.state == VpnConnectionState.STOPPED
    var details by rememberSaveable { mutableStateOf(false) }
    val statusReferenceElapsedMs = remember(vpnState.updatedAtMs, vpnState.nextRetryAtElapsedMs) {
        SystemClock.elapsedRealtime()
    }
    val adaptiveSubtitle = vpnState.adaptiveStatusSubtitle(statusReferenceElapsedMs)
    val stageNotice = vpnState.connectionStageNotice(sessionNowMs)
    val deferralNotice = vpnState.diagnosticDeferralNotice(statusReferenceElapsedMs)
    val offerDirectInternetCheck = vpnState.canOfferDirectInternetCheck(sessionNowMs)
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
    val autoMode = selectionMode == ServerSelectionMode.AUTO
    val emptyLibrary = stopped && !hasProfiles
    val autoSearching = stopped && isAutoSelecting
    val needsSelection = stopped && hasProfiles && !autoMode && selected == null && !autoSearching
    val orbitLabel = if (autoSearching) ConnectionPresentation.STARTING else label
    val statusTitle = if (autoSearching) "Подбор сервера…" else label.title
    val statusTone = if (autoSearching) Tone.WAIT else label.tone
    val accent = when (statusTone) {
        Tone.IDLE -> ProfileStyle.accent
        Tone.WAIT -> NullSpacePalette.Connecting
        Tone.FAILURE -> NullSpacePalette.Error
        Tone.CONNECTED -> ProfileStyle.mint
    }
    val orbitActionLabel = when {
        autoSearching -> "Отменить"
        emptyLibrary -> "Добавить сервер"
        needsSelection -> "Выбрать сервер"
        else -> actionLabel
    }
    val orbitOnClick = when {
        autoSearching -> onCancelAutoSelection
        emptyLibrary -> add
        else -> toggle
    }
    Column(Modifier.fillMaxWidth().animateContentSize(tween(motionDuration(160))),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.height(9.dp))
        // Keep the button above the wrapping status text so large fonts cannot move it.
        val height = orbitHeight(LocalWindowInfo.current.containerDpSize.height.value.toInt())
        OrbitPower(
            orbitLabel, if (vpnState.state == VpnConnectionState.STOPPING) ProfileStyle.accent else accent,
            height, orbitActionLabel,
            vpnState.state != VpnConnectionState.STOPPING, includeOuterRing = emptyLibrary,
            onClick = orbitOnClick,
        )
        Spacer(Modifier.height(10.dp))
        val reduced = LocalReduceMotion.current
        val titleIn = remember(statusTitle, statusTone) { Animatable(if (reduced || statusTone == Tone.FAILURE) 1f else .35f) }
        LaunchedEffect(statusTitle, statusTone, reduced) {
            if (reduced) titleIn.snapTo(1f) else titleIn.animateTo(1f, tween(190))
        }
        Row(Modifier.heightIn(min = 31.dp).graphicsLayer {
            alpha = titleIn.value
            translationY = 5.dp.toPx() * (1 - titleIn.value)
        }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (statusTone == Tone.CONNECTED || statusTone == Tone.FAILURE) {
                val icon = if (statusTone == Tone.CONNECTED) R.drawable.ic_secure else R.drawable.ic_warning
                Icon(painterResource(icon), null, Modifier.size(24.dp), tint = accent)
            }
            ProvideTextStyle(LocalTextStyle.current.copy(textAlign = TextAlign.Center)) {
                ProfileText(statusTitle, 24, if (statusTone == Tone.IDLE) ProfileStyle.text else accent,
                    bold = true, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
        }
        if (stageNotice != null && stageNotice != statusTitle) {
            Text(
                stageNotice,
                Modifier.padding(top = 2.dp),
                style = MaterialTheme.typography.bodySmall,
                color = when (statusTone) {
                    Tone.CONNECTED -> ProfileStyle.mint
                    Tone.FAILURE -> NullSpacePalette.Error
                    Tone.WAIT -> NullSpacePalette.Connecting
                    Tone.IDLE -> NullSpacePalette.TextSecondary
                },
                textAlign = TextAlign.Center,
            )
        }
        Spacer(Modifier.height(10.dp))
        Column(Modifier.heightIn(min = 24.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center) {
            when {
                autoSearching -> TextButton(onClick = onCancelAutoSelection) {
                    ProfileText("Отменить поиск", 14, ProfileStyle.accent)
                }
                emptyLibrary -> TextButton(onClick = add) {
                    ProfileText("Добавить подписку или ключ", 14, ProfileStyle.accent)
                }
                needsSelection -> Text("Выберите сервер или «Авто»", color = ProfileStyle.dim,
                    textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium)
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
        when {
            stopped && autoMode && hasProfiles -> {
                val autoSubtitle = autoSelectGroupId?.let { groupNames[it] } ?: "Умный выбор при подключении"
                HomeAction(R.drawable.ic_swap, "Авто", pickProfile, subtitle = {
                    ProfileText(autoSubtitle, 13, ProfileStyle.dim)
                })
            }
            stopped && needsSelection -> {
                HomeAction(R.drawable.ic_swap, "Выбрать сервер", pickProfile, subtitle = {
                    ProfileText("Ручной выбор или режим «Авто»", 13, ProfileStyle.dim)
                })
            }
            stopped && selected != null -> {
                HomeAction(R.drawable.ic_swap, selected.name, pickProfile, subtitle = { ProtocolLabel(selected) })
            }
            !emptyLibrary && !stopped -> {
                val alsoSelected = !autoMode && selected != null && selected.id == vpnState.profileId
                val serverName = (current?.name ?: vpnState.profileName).ifBlank { "Сервер не указан" }
                val autoConfirmedName = if (autoMode && isConnected && label.tone == Tone.CONNECTED) {
                    "Авто · $serverName"
                } else {
                    null
                }
                ProfileChoice(
                    current = current,
                    fallbackName = autoConfirmedName ?: vpnState.profileName.ifBlank { "Сервер не указан" },
                    role = ProfileRole(alsoSelected, label),
                    otherSelection = selected.takeUnless { alsoSelected || autoMode },
                    groupNames = groupNames,
                    testing = testing,
                    onPick = pickProfile,
                    onPing = ping,
                    displayNameOverride = autoConfirmedName,
                )
            }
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
                "Доступ через туннель ещё не подтверждён",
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
        val waitingForLink = isConnected &&
            label.tone != Tone.FAILURE &&
            vpnState.adaptiveActive &&
            vpnState.adaptivePhase == AdaptivePhase.WAIT_LINK &&
            vpnState.adaptiveReason == AdaptiveReason.NO_LINK
        if (waitingForLink) {
            Text(
                "Проверьте Wi-Fi или мобильную связь",
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
            )
        }
        if (isConnected && label.tone == Tone.FAILURE) {
            Text(
                when (label) {
                    ConnectionPresentation.BLOCKED, ConnectionPresentation.ADAPTIVE_HELD -> "Переподключите или отключите VPN"
                    ConnectionPresentation.ADAPTIVE_PORTAL -> "Откройте страницу входа в сеть Wi-Fi"
                    ConnectionPresentation.ADAPTIVE_BACKOFF -> "Поиск резерва продолжится автоматически"
                    ConnectionPresentation.OFFLINE -> "Проверьте Wi-Fi или мобильную связь"
                    ConnectionPresentation.LOCAL_ERROR -> "Повторите подключение к VPN"
                    ConnectionPresentation.PROBE_ERROR -> "Не удалось подтвердить доступ через туннель"
                    else -> "Выберите другой сервер или повторите подключение"
                },
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
            )
        }
        val showReconnectButton = isConnected && (needsBaseReturn || needsReconnect || label.tone == Tone.FAILURE)
        if (isConnected && invalidSplitTunnelMessage != null) {
            Text(
                invalidSplitTunnelMessage,
                Modifier.padding(top = 8.dp),
                color = NullSpacePalette.Connecting,
                textAlign = TextAlign.Center,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (offerDirectInternetCheck) {
                    TextButton(onClick = test, enabled = !isTestingActiveTunnel) {
                        Text(if (isTestingActiveTunnel) "Проверяем интернет…" else "Проверить интернет")
                    }
                }
                TextButton(onFixSplitTunnel) {
                    Text("Исправить список")
                }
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
            if (offerDirectInternetCheck || showReconnectButton) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (offerDirectInternetCheck) {
                        TextButton(onClick = test, enabled = !isTestingActiveTunnel) {
                            Text(if (isTestingActiveTunnel) "Проверяем интернет…" else "Проверить интернет")
                        }
                    }
                    if (showReconnectButton) {
                        TextButton(reconnect) {
                            Text(if (needsBaseReturn) "Подключиться без изменений" else "Переподключить")
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(ProfileStyle.radius)).background(ProfileStyle.surface)) {
            HomeAction(R.drawable.ic_pulse, "Детали подключения", { details = !details }, expanded = details)
            val reasonText = lastAutoSelectionDetails
                ?.takeIf { !isConnected || it.profileId == vpnState.profileId }
                ?.visibleReason(historyEnabled)
                ?.shortTitleRu()
            if (details) Column(Modifier.padding(horizontal = 18.dp).padding(bottom = 8.dp)) {
                if (isConnected) {
                    val summary = buildList {
                        add("${vpnState.engineName} · MTU ${vpnState.mtu}")
                        if (vpnState.socksPort > 0) add("SOCKS5 127.0.0.1:${vpnState.socksPort}")
                        add("DNS в настройках · $dns")
                        if (reasonText != null) add("Причина выбора · $reasonText")
                        if (!diagnosticSummary.isNullOrBlank()) add("Диагностика · $diagnosticSummary")
                        if (deferralNotice != null) add(deferralNotice)
                        if (vpnState.networkNotice.isNotBlank()) add(vpnState.networkNotice)
                        add("Постоянное VPN-подключение · " + if (vpnState.alwaysOn) "вкл." else "выкл.")
                        add("Блокировка без VPN · " + if (vpnState.lockdown) "вкл." else "выкл.")
                        add("Принято ${TrafficStatsFormatter.formatBytes(traffic.rxBytes)} · " +
                            "отправлено ${TrafficStatsFormatter.formatBytes(traffic.txBytes)}")
                    }
                    Text(summary.joinToString("\n"), Modifier.padding(bottom = 8.dp),
                        style = MaterialTheme.typography.bodyMedium, color = NullSpacePalette.TextSecondary)
                    if (vpnState.socksPort > 0) TextButton(onClick = test, enabled = !isTestingActiveTunnel) {
                        Text(
                            if (isTestingActiveTunnel) {
                                "Проверяем интернет…"
                            } else {
                                "URL-тест туннеля" + (latency?.let { " · $it" } ?: "")
                            },
                        )
                    }
                } else {
                    ProfileText(label.title, 14, ProfileStyle.dim)
                    if (dns.isNotBlank()) ProfileText("DNS в настройках · $dns", 14, ProfileStyle.dim)
                    if (reasonText != null) ProfileText("Причина выбора · $reasonText", 14, ProfileStyle.dim)
                }
            }
        }
    }
}
