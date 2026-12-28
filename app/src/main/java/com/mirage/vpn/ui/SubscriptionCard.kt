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
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal class SubscriptionUsage(group: SubscriptionGroup) {
    val sent = (group.uploadBytes ?: 0L).coerceAtLeast(0)
    val received = (group.downloadBytes ?: 0L).coerceAtLeast(0)
    val used = sent + received.coerceAtMost(Long.MAX_VALUE - sent)
    val limit = group.totalBytes.takeIf { it > 0 }
    val remaining = limit?.let { (it - used).coerceAtLeast(0) }
    val fraction = limit?.let { (used.toDouble() / it).coerceAtMost(1.0).toFloat() }
    val expires = group.expireEpochSec.takeIf { it in 1..253402300799L }?.let(Instant::ofEpochSecond)
    val updated = group.lastUpdatedMs.takeIf { it in 1..253402300799999L }?.let(Instant::ofEpochMilli)
}

private fun bytes(value: Long) = TrafficStatsFormatter.formatBytes(value)
    .replace(".00 ", " ").replace(".0 ", " ").replace('.', ',')

private val shortDate = DateTimeFormatter.ofPattern("dd.MM.yyyy")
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
    val tested = remember(allProfiles) { allProfiles.count { it.pingStatus != PingStatus.UNTESTED } }
    val passed = remember(allProfiles) { allProfiles.count { it.pingStatus == PingStatus.REACHABLE } }
    Column(modifier.fillMaxWidth().clip(shape).background(ProfileStyle.surface)
        .padding(horizontal = 10.dp).padding(top = 4.dp, bottom = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ProfileGroupTitle(group.name, count, collapsed, onToggleCollapse, Modifier.weight(1f))
            menu()
        }
        if (!group.isManual) SubscriptionInfoPanel(group)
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
    var expanded by rememberSaveable { mutableStateOf(false) }
    val usage = remember(group) { SubscriptionUsage(group) }
    val zone = ZoneId.systemDefault()
    val expiry = usage.expires?.atZone(zone)
    val expired = usage.expires?.isBefore(Instant.now()) == true
    val accent = ProfileStyle.accent
    Column(Modifier.fillMaxWidth().clip(ProfileStyle.rowShape)
        .clickable(role = Role.Button) { expanded = !expanded }
        .semantics { stateDescription = if (expanded) "Развёрнуто" else "Свёрнуто" }
        .heightIn(min = 48.dp)
        .padding(horizontal = 6.dp).padding(top = 3.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp)) {
        val fraction = usage.fraction
        if (fraction != null && usage.limit != null) {
            val color = when {
                usage.remaining == 0L -> NullSpacePalette.Error
                fraction >= .9f -> NullSpacePalette.Connecting
                else -> accent
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                ProfileText("${bytes(usage.used)} из ${bytes(usage.limit)}", 15, bold = true, modifier = Modifier.weight(1f))
                ProfileText(if (usage.remaining == 0L) "Исчерпан" else "${(fraction * 100).toInt().coerceAtMost(99)}%",
                    13, color, true)
            }
            Box(Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(ProfileStyle.line)) {
                Spacer(Modifier.fillMaxHeight().fillMaxWidth(fraction).clip(CircleShape)
                    .background(Brush.horizontalGradient(listOf(color.copy(.62f), color))))
            }
        } else if (usage.used > 0) {
            ProfileText("Использовано ${bytes(usage.used)}", 15, bold = true)
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ProfileText(when {
                expiry == null -> "Срок не указан"
                expired -> "Истекла ${shortDate.format(expiry)}"
                else -> "До ${shortDate.format(expiry)}"
            }, 13, if (expired) NullSpacePalette.Error else ProfileStyle.dim, modifier = Modifier.weight(1f))
            ProfileText(if (expanded) "Скрыть" else "Подробнее", 13, accent)
        }
        if (expanded) {
            HorizontalDivider(color = ProfileStyle.line)
            if (usage.limit != null || usage.used > 0) {
                InfoLine("Получено", bytes(usage.received))
                InfoLine("Отправлено", bytes(usage.sent))
            }
            InfoLine("Остаток", usage.remaining?.let(::bytes) ?: "Лимит не указан")
            if (expiry != null) InfoLine("Окончание", fullDate.format(expiry))
            InfoLine("Обновлено", usage.updated?.atZone(zone)?.let(fullDate::format) ?: "Нет данных")
            if (group.updateIntervalHours > 0) {
                InfoLine("Интервал провайдера", "${group.updateIntervalHours} ч")
            }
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
