package com.mirage.vpn.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.mirage.vpn.R
import com.mirage.vpn.data.*

internal fun List<VpnProfile>.matchingProfiles(
    names: Map<String, String>,
    query: String,
    protocol: ProfileProtocol?,
    favorites: Boolean,
    reachable: Boolean,
): Map<String, List<VpnProfile>> {
    val term = query.trim()
    return filter {
        (protocol == null || it.protocol == protocol) &&
            (!favorites || it.isFavorite) &&
            (!reachable || it.pingStatus == PingStatus.REACHABLE) &&
            (it.name.contains(term, true) || it.address.contains(term, true) ||
                names[it.subscriptionId].orEmpty().contains(term, true))
    }.groupBy { it.subscriptionId }
}

internal fun VpnStatusSnapshot.profileCaption(id: String, now: Long): String? =
    if (state == VpnConnectionState.RUNNING && profileId == id) labelAt(now).activeProfileCaption else null

@Composable
internal fun ProfileChoice(
    current: VpnProfile?,
    fallbackName: String,
    caption: String,
    otherSelection: VpnProfile?,
    groupNames: Map<String, String>,
    testing: Set<String>,
    onPick: () -> Unit,
    onPing: (VpnProfile) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(onClick = onPick, shape = MaterialTheme.shapes.medium, color = colors.surface,
        modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
        Column(Modifier.padding(horizontal = 16.dp).padding(top = 16.dp, bottom = 4.dp)) {
            @Composable
            fun Identity(role: String, profile: VpnProfile?) {
                Text(role, color = colors.primary, style = MaterialTheme.typography.labelLarge)
                Text(profile?.name ?: fallbackName, style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold)
                if (profile != null) {
                    Text(listOfNotNull(groupNames[profile.subscriptionId], profile.protocol.displayName).joinToString(" · "),
                        style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                }
            }
            val stackPing = LocalDensity.current.fontScale >= 1.3f || current?.pingStatus?.failureLabel() != null
            FlowRow(Modifier.fillMaxWidth(), itemVerticalAlignment = Alignment.CenterVertically) {
                Column(if (stackPing) Modifier.fillMaxWidth() else Modifier.weight(1f)) {
                    Identity(caption, current)
                }
                if (current != null) {
                    val latency = when {
                        current.id in testing -> "Тест…"
                        current.pingStatus == PingStatus.REACHABLE && current.latencyMs != null &&
                            current.latencyMs >= 0 -> "${current.latencyMs} мс"
                        else -> current.pingStatus.failureLabel() ?: "Пинг"
                    }
                    TextButton({ onPing(current) }, Modifier.semantics {
                        contentDescription = "Проверить пинг, ${current.name}"
                    }) { Text(latency) }
                }
            }
            if (otherSelection != null) {
                HorizontalDivider(Modifier.padding(vertical = 12.dp), color = colors.outlineVariant)
                Identity("Выбран", otherSelection)
            }
            Row(Modifier.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(R.drawable.ic_swap), null, Modifier.size(18.dp), tint = colors.primary)
                Text("Выбрать профиль", Modifier.padding(start = 8.dp), color = colors.primary,
                    style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
internal fun PickerRow(
    profile: VpnProfile,
    isSelected: Boolean,
    activeCaption: String?,
    onSelect: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onSelect,
        modifier = Modifier.fillMaxWidth().semantics { selected = isSelected },
        color = if (isSelected) colors.secondaryContainer else colors.surface,
        shape = MaterialTheme.shapes.medium,
    ) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            RadioButton(isSelected, onClick = null)
            Column(Modifier.weight(1f)) {
                val roles = listOfNotNull(activeCaption, "Выбран".takeIf { isSelected })
                if (roles.isNotEmpty()) Text(roles.joinToString(" · "), color = colors.primary,
                    style = MaterialTheme.typography.labelLarge)
                Text(profile.name, style = MaterialTheme.typography.titleMedium)
                val latency = if (profile.pingStatus == PingStatus.REACHABLE && profile.latencyMs != null)
                    "${profile.latencyMs} мс" else profile.pingStatus.failureLabel()
                Text(listOfNotNull(profile.protocol.displayName, latency).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
            if (profile.isFavorite) Icon(painterResource(R.drawable.ic_star_filled), "Избранное",
                Modifier.size(20.dp), tint = colors.tertiary)
        }
    }
}
