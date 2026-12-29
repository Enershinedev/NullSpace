package com.mirage.vpn.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import com.mirage.vpn.R

@Composable
internal fun ProfileHeader(onBack: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 68.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onBack) {
            Icon(painterResource(R.drawable.ic_chevron_right), "Назад", Modifier.size(26.dp).rotate(180f),
                tint = ProfileStyle.text)
        }
        ProfileText(NullSpaceTab.PICKER.title, 22, bold = true, modifier = Modifier.semantics { heading() })
    }
}

@Composable
internal fun SelectionHint(running: Boolean) {
    Row(Modifier.padding(start = 5.dp, end = 5.dp, top = 17.dp, bottom = 5.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(painterResource(R.drawable.ic_swap), null, Modifier.size(17.dp), tint = ProfileStyle.dim)
        Spacer(Modifier.width(9.dp))
        ProfileText(if (running) "При выборе профиля VPN переподключится" else "Выберите профиль для подключения",
            13, ProfileStyle.dim)
    }
}

@Composable
internal fun ProfileGroupTitle(
    name: String,
    count: Int,
    collapsed: Boolean,
    toggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val angle by animateFloatAsState(if (collapsed) 0f else 90f, tween(ProfileStyle.motion), label = "group")
    Row(modifier.fillMaxWidth().clickable(role = Role.Button, onClick = toggle).heightIn(min = 48.dp)
        .semantics {
            heading()
            stateDescription = if (collapsed) "Свёрнуто" else "Развёрнуто"
        }.padding(horizontal = 5.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
            ProfileText(name, 16, bold = true, modifier = Modifier.weight(1f, fill = false))
            Spacer(Modifier.width(9.dp))
            ProfileText(count.toString(), 14, ProfileStyle.subtle)
        }
        Icon(painterResource(R.drawable.ic_chevron_right), null, Modifier.size(19.dp).rotate(angle),
            tint = ProfileStyle.dim)
    }
}
