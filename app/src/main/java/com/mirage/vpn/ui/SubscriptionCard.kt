package com.mirage.vpn.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import com.mirage.vpn.R
import com.mirage.vpn.data.*
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val fullDate = DateTimeFormatter.ofPattern("dd.MM.yyyy · HH:mm")

@Composable
internal fun SubscriptionCard(
    modifier: Modifier,
    count: Int,
    collapsed: Boolean,
    group: SubscriptionGroup,
    allProfiles: List<VpnProfile>,
    isBusy: Boolean,
    isPinging: Boolean,
    onToggleCollapse: () -> Unit,
    onRefresh: () -> Unit,
    onPingGroup: () -> Unit,
    onCancelPing: () -> Unit,
    onChangeSort: (ServerSortMode) -> Unit,
    menu: @Composable () -> Unit,
) {
    val bottom = if (collapsed || count == 0) ProfileStyle.radius else 0.dp
    val shape = RoundedCornerShape(ProfileStyle.radius, ProfileStyle.radius, bottom, bottom)
    val (tested, passed) = remember(allProfiles) {
        var checked = 0
        var reachable = 0
        for (profile in allProfiles) {
            if (profile.pingStatus != PingStatus.UNTESTED) checked++
            if (profile.pingStatus == PingStatus.REACHABLE) reachable++
        }
        checked to reachable
    }
    Column(modifier.fillMaxWidth().clip(shape).background(ProfileStyle.surface)
        .padding(horizontal = 10.dp).padding(top = 4.dp, bottom = 10.dp)) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val stackedTitle = maxWidth < 180.dp * LocalDensity.current.fontScale
            if (stackedTitle) {
                Column(Modifier.fillMaxWidth()) {
                    ProfileGroupTitle(group.name, count, collapsed, onToggleCollapse, Modifier.fillMaxWidth())
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                        menu()
                    }
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ProfileGroupTitle(group.name, count, collapsed, onToggleCollapse, Modifier.weight(1f))
                    menu()
                }
            }
        }
        if (!group.isManual) {
            ProviderMessage(group.provider.announcement)
            SubscriptionInfoPanel(group)
            ProviderLinks(group.provider)
        }
        if (tested > 0) {
            ProfileText("Доступно $passed из $tested проверенных", 13, ProfileStyle.dim,
                modifier = Modifier.padding(start = 6.dp, bottom = 8.dp))
        }
        BoxWithConstraints(Modifier.fillMaxWidth().clip(ProfileStyle.rowShape)
            .background(ProfileStyle.accent.copy(.075f))) {
            val stacked = maxWidth < (if (group.isManual) 170.dp else 254.dp) * LocalDensity.current.fontScale
            var sort by rememberSaveable { mutableStateOf(false) }
            @Composable fun Tools(cell: Modifier) {
                PanelAction(cell, if (isPinging) R.drawable.ic_close else R.drawable.ic_pulse,
                    if (isPinging) "Стоп" else "Пинг", isPinging || allProfiles.isNotEmpty(),
                    if (isPinging) onCancelPing else onPingGroup)
                if (!stacked) DividerTick()
                PanelAction(cell.semantics { stateDescription = group.sortMode.displayName },
                    R.drawable.ic_sort, "Сортировка", true, { sort = true },
                    active = group.sortMode != ServerSortMode.DEFAULT)
                if (!group.isManual) {
                    if (!stacked) DividerTick()
                    PanelAction(cell, R.drawable.ic_refresh, "Обновить", !isBusy, onRefresh)
                }
            }
            if (stacked) Column { Tools(Modifier.fillMaxWidth()) }
            else Row(verticalAlignment = Alignment.CenterVertically) { Tools(Modifier.weight(1f)) }
            if (sort) AlertDialog(
                onDismissRequest = { sort = false },
                title = { Text("Сортировка") },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState()).selectableGroup()) {
                        ServerSortMode.entries.forEach { mode ->
                            val selected = mode == group.sortMode
                            Row(Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton) {
                                sort = false
                                onChangeSort(mode)
                            }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                                RadioButton(selected, onClick = null)
                                Spacer(Modifier.width(12.dp))
                                ProfileText(mode.displayName, 15, if (selected) ProfileStyle.accent else ProfileStyle.text)
                            }
                        }
                    }
                },
                confirmButton = { TextButton({ sort = false }) { Text("Закрыть") } },
            )
        }
    }
}

@Composable
private fun PanelAction(modifier: Modifier, icon: Int, title: String, enabled: Boolean,
    run: () -> Unit, active: Boolean = false) {
    Column(modifier.clickable(enabled, role = Role.Button, onClick = run)
        .heightIn(min = 48.dp).padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Icon(painterResource(icon), null, Modifier.size(19.dp),
            tint = if (enabled) ProfileStyle.accent else ProfileStyle.subtle)
        ProfileText(title, 12, when {
            !enabled -> ProfileStyle.subtle
            active -> ProfileStyle.accent
            else -> ProfileStyle.text
        }, bold = active)
    }
}

@Composable
private fun SubscriptionInfoPanel(group: SubscriptionGroup) {
    val usage = remember(group) { SubscriptionUsage(group) }
    val now = usage.expires?.let { subscriptionTime(it) }
    val zone = now?.zone ?: ZoneId.systemDefault()
    val details = usage.complete || usage.expires != null || group.updateIntervalHours > 0
    if (!details && usage.updated == null && usage.limit == null && usage.sent == null && usage.received == null) return
    var expanded by rememberSaveable(group.id) { mutableStateOf(false) }
    val accent = ProfileStyle.accent
    val toggle = if (details) Modifier.clickable(role = Role.Button) { expanded = !expanded }
        .semantics { stateDescription = if (expanded) "Развёрнуто" else "Свёрнуто" }
        .heightIn(min = 48.dp) else Modifier
    Column(Modifier.fillMaxWidth().clip(ProfileStyle.rowShape).then(toggle)
        .padding(horizontal = 6.dp, vertical = 7.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val fraction = usage.fraction
        if (fraction != null && usage.limit != null) {
            val color = when {
                usage.remaining == 0L -> NullSpacePalette.Error
                fraction >= .9f -> NullSpacePalette.Connecting
                else -> accent
            }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                ProfileText("${usage.usedLabel} из ${bytes(usage.limit)}", 15, bold = true,
                    modifier = Modifier.padding(end = 8.dp))
                ProfileText(if (usage.remaining == 0L) "Лимит исчерпан" else "${(fraction * 100).toInt().coerceAtMost(99)}%",
                    13, color, true)
            }
            Box(Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(ProfileStyle.line)) {
                Spacer(Modifier.fillMaxHeight().fillMaxWidth(fraction).clip(CircleShape)
                    .background(Brush.horizontalGradient(listOf(color.copy(.62f), color))))
            }
        } else {
            if (usage.complete) ProfileText("Использовано ${usage.usedLabel}", 15, bold = true)
            else {
                usage.received?.let { InfoLine("Получено", bytes(it)) }
                usage.sent?.let { InfoLine("Отправлено", bytes(it)) }
            }
            usage.limit?.let { InfoLine("Лимит", bytes(it)) }
        }
        if (details) {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                if (now != null) {
                    val expired = !usage.expires.isAfter(now.toInstant())
                    ProfileText(expiryLabel(usage.expires, now), 13,
                        if (expired) NullSpacePalette.Error else ProfileStyle.dim, modifier = Modifier.padding(end = 8.dp))
                }
                ProfileText(if (expanded) "Скрыть" else "Подробнее", 13, accent)
            }
        }
        if (!details || expanded) {
            usage.updated?.let { InfoLine("Обновлено", fullDate.format(it.atZone(zone))) }
        }
        if (expanded && details) {
            HorizontalDivider(color = ProfileStyle.line)
            usage.remaining?.let { InfoLine("Остаток", bytes(it)) }
            if (usage.complete) {
                usage.received?.let { InfoLine("Получено", bytes(it)) }
                usage.sent?.let { InfoLine("Отправлено", bytes(it)) }
            }
            usage.expires?.let { InfoLine("Окончание", fullDate.format(it.atZone(zone))) }
            if (group.updateIntervalHours > 0) InfoLine("Интервал провайдера", "${group.updateIntervalHours} ч")
        }
    }
}

@Composable
private fun InfoLine(label: String, value: String) {
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        ProfileText(label, 13, ProfileStyle.dim, modifier = Modifier.padding(end = 8.dp))
        ProfileText(value, 13)
    }
}
