package com.mirage.vpn.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.ui.semantics.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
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

internal data class ProfileRole(val chosen: Boolean, private val connection: ConnectionPresentation? = null) {
    val caption get() = connection?.activeProfileCaption
    val inTunnel get() = connection?.tone == Tone.CONNECTED
    val highlighted get() = chosen || inTunnel
}

internal fun VpnStatusSnapshot.profileRole(id: String, selectedId: String?, now: Long): ProfileRole =
    ProfileRole(id == selectedId, if (state == VpnConnectionState.RUNNING && profileId == id) labelAt(now) else null)

@Composable
internal fun ProfileChoice(
    current: VpnProfile?,
    fallbackName: String,
    role: ProfileRole,
    otherSelection: VpnProfile?,
    groupNames: Map<String, String>,
    testing: Set<String>,
    onPick: () -> Unit,
    onPing: (VpnProfile) -> Unit,
    displayNameOverride: String? = null,
) {
    val displayedProfile = if (current != null && displayNameOverride != null) {
        current.copy(name = displayNameOverride)
    } else {
        current
    }
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button,
        onClickLabel = "Выбрать профиль", onClick = onPick).heightIn(min = 48.dp).padding(horizontal = 5.dp),
        verticalAlignment = Alignment.CenterVertically) {
        ProfileText("Профиль", 16, bold = true)
        Spacer(Modifier.weight(1f))
        Icon(painterResource(R.drawable.ic_swap), null, Modifier.size(17.dp), tint = ProfileStyle.accent)
        Spacer(Modifier.width(6.dp))
        ProfileText("Сменить", 14, ProfileStyle.accent)
    }
    Surface(onClick = onPick, shape = RoundedCornerShape(ProfileStyle.radius),
        color = ProfileStyle.surface, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(ProfileStyle.inset)) {
            ProfileEntry(
                profile = displayedProfile,
                role = role,
                testing = current?.id in testing,
                group = groupNames[current?.subscriptionId],
                fallbackName = fallbackName,
                onPing = current?.let { { onPing(it) } },
            )
            if (otherSelection != null) {
                Spacer(Modifier.height(4.dp))
                ProfileEntry(otherSelection, ProfileRole(chosen = true),
                    otherSelection.id in testing, groupNames[otherSelection.subscriptionId])
            }
        }
    }
}
