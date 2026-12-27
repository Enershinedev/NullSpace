package com.mirage.vpn.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import com.mirage.vpn.R
import com.mirage.vpn.data.TrafficStatsFormatter
import com.mirage.vpn.data.TrafficStatsSnapshot

internal fun subscriptionSummary(profiles: Int, subscriptions: Int): String {
    fun count(n: Int, one: String, few: String, many: String) = when {
        n % 100 in 11..14 -> "$n $many"
        n % 10 == 1 -> "$n $one"
        n % 10 in 2..4 -> "$n $few"
        else -> "$n $many"
    }
    return count(profiles, "профиль", "профиля", "профилей") + " · " +
        count(subscriptions, "подписка", "подписки", "подписок")
}

@Composable
internal fun HomeAction(icon: Int, title: String, onClick: () -> Unit,
    subtitle: String? = null, expanded: Boolean? = null) {
    val angle by animateFloatAsState(if (expanded == true) 90f else 0f, tween(ProfileStyle.motion), label = "details")
    Row(Modifier.fillMaxWidth().heightIn(min = if (subtitle == null) 58.dp else 72.dp)
        .clickable(role = Role.Button, onClick = onClick)
        .semantics { if (expanded != null) stateDescription = if (expanded) "Развёрнуто" else "Свёрнуто" }
        .padding(horizontal = 18.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(painterResource(icon), null, Modifier.size(22.dp), tint = ProfileStyle.accent)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            ProfileText(title, 16, bold = true)
            if (subtitle != null) {
                Spacer(Modifier.height(3.dp))
                ProfileText(subtitle, 13, ProfileStyle.dim)
            }
        }
        Icon(painterResource(R.drawable.ic_chevron_right), null, Modifier.size(20.dp).rotate(angle),
            tint = ProfileStyle.dim)
    }
}

@Composable
internal fun TrafficRates(traffic: TrafficStatsSnapshot, live: Boolean) {
    val rx = TrafficStatsFormatter.formatRate(traffic.rxBytesPerSec).replace('.', ',')
    val tx = TrafficStatsFormatter.formatRate(traffic.txBytesPerSec).replace('.', ',')
    BoxWithConstraints(Modifier.fillMaxWidth().clearAndSetSemantics {
        contentDescription = "Приём $rx, передача $tx"
    }, contentAlignment = Alignment.Center) {
        if (maxWidth < 240.dp * LocalDensity.current.fontScale) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Rate(true, rx, 16, live)
                Rate(false, tx, 16, live)
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(22.dp)) {
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) { Rate(true, rx, 16, live) }
                DividerTick()
                Box(Modifier.weight(1f)) { Rate(false, tx, 16, live) }
            }
        }
    }
}

@Composable
internal fun DividerTick() = Spacer(Modifier.width(1.dp).height(15.dp).background(ProfileStyle.line))

@Composable
internal fun Rate(down: Boolean, value: String, size: Int = 14, live: Boolean = true) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Arrow(down, if (!live) ProfileStyle.dim else if (down) ProfileStyle.mint else ProfileStyle.accent)
        ProfileText(value, size, if (size == 14) ProfileStyle.dim else ProfileStyle.text)
    }
}

@Composable
internal fun Arrow(down: Boolean, color: Color) {
    Canvas(Modifier.size(14.dp).rotate(if (down) 0f else 180f)) {
        val u = size.width / 14
        drawPath(Path().apply {
            moveTo(7 * u, u)
            lineTo(7 * u, 13 * u)
            moveTo(2.5f * u, 8.5f * u)
            lineTo(7 * u, 13 * u)
            lineTo(11.5f * u, 8.5f * u)
        }, color, style = Stroke(1.5f * u, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}
