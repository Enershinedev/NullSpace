package com.mirage.vpn.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import com.mirage.vpn.R
import com.mirage.vpn.data.*

internal object ProfileStyle {
    val background = Color(0xff080d15)
    val surface = Color(0xff111a27)
    val text = Color(0xfff2f7fe)
    val dim = Color(0xff97abc2)
    val subtle = Color(0xff8294a9)
    val line = Color(0xff1c2b3d)
    val mint = Color(0xff67edbf)
    val radius = 21.dp
    val inset = 5.dp
    val rowShape = RoundedCornerShape(radius - inset)
    val motion: Int
        @Composable get() = motionDuration(160)

    val accent: Color
        @Composable get() = MaterialTheme.colorScheme.primary.let {
            if (it == NullSpacePalette.Primary) Color(0xff7fd6ff) else it
        }
}

@Composable
internal fun ProfileText(
    text: String,
    size: Int,
    color: Color = ProfileStyle.text,
    bold: Boolean = false,
    modifier: Modifier = Modifier,
) {
    Text(text, modifier, fontSize = size.sp, color = color,
        fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
        letterSpacing = 0.sp, lineHeight = (size * 1.28).sp)
}

// Each row paints its own slice of the group so offscreen profiles remain lazy.
@Composable
internal fun ProfileSlice(
    first: Boolean,
    last: Boolean,
    separate: Boolean,
    modifier: Modifier = Modifier,
    joined: Boolean = false,
    content: @Composable () -> Unit,
) {
    val top = if (first && !joined) ProfileStyle.radius else 0.dp
    val bottom = if (last) ProfileStyle.radius else 0.dp
    Column(modifier.fillMaxWidth()
        .background(ProfileStyle.surface, RoundedCornerShape(top, top, bottom, bottom))
        .padding(horizontal = ProfileStyle.inset)
        .padding(bottom = if (last) ProfileStyle.inset else 0.dp)) {
        when {
            first -> Spacer(Modifier.height(ProfileStyle.inset))
            separate -> Spacer(Modifier.height(4.dp))
            else -> HorizontalDivider(Modifier.padding(horizontal = 14.dp), color = ProfileStyle.line)
        }
        content()
    }
}

@Composable
private fun ProfileMark(active: Boolean, color: Color) {
    Canvas(Modifier.size(16.dp)) {
        val u = size.width / 16
        if (active) {
            listOf(4, 10, 14, 7, 3).forEachIndexed { i, h ->
                val x = (2 + i * 3) * u
                drawLine(color, Offset(x, (8 - h / 2f) * u), Offset(x, (8 + h / 2f) * u),
                    1.7f * u, StrokeCap.Round)
            }
        } else {
            val tick = Path().apply {
                moveTo(2 * u, 8 * u)
                lineTo(6 * u, 12 * u)
                lineTo(14 * u, 4 * u)
            }
            drawPath(tick, color, style = Stroke(2 * u, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

@Composable
private fun ProfileDetails(profile: VpnProfile?, name: String, role: ProfileRole, group: String?, failure: String?) {
    ProfileText(name, 17, bold = true)
    Spacer(Modifier.height(4.dp))
    val accent = ProfileStyle.accent
    FlowRow(horizontalArrangement = Arrangement.spacedBy(7.dp), itemVerticalAlignment = Alignment.CenterVertically) {
        role.caption?.let { caption ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (role.inTunnel) {
                    ProfileMark(true, ProfileStyle.mint)
                    Spacer(Modifier.width(5.dp))
                }
                ProfileText(caption, 13, if (role.inTunnel) ProfileStyle.mint else ProfileStyle.dim, true)
            }
        }
        if (role.chosen) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ProfileMark(false, accent)
                Spacer(Modifier.width(5.dp))
                ProfileText("Выбран", 13, accent, true)
            }
        }
        if (profile != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (role.chosen || role.caption != null) {
                    ProfileText("·", 14, ProfileStyle.subtle)
                    Spacer(Modifier.width(7.dp))
                }
                ProfileText(profile.protocol.displayName, 13, ProfileStyle.dim)
            }
        }
    }
    if (group != null) ProfileText(group, 13, ProfileStyle.dim)
    if (failure != null) ProfileText(failure, 13,
        if (profile?.pingStatus == PingStatus.CONFIG_ERROR) NullSpacePalette.Error else ProfileStyle.dim)
}

@Composable
private fun Latency(profile: VpnProfile, role: ProfileRole, testing: Boolean, onPing: (() -> Unit)?) {
    val ping = profile.latencyMs?.takeIf { !testing && it >= 0 && profile.pingStatus == PingStatus.REACHABLE }
    if (ping == null && onPing == null && !testing) return
    val tint = when {
        testing -> NullSpacePalette.Connecting
        role.inTunnel -> ProfileStyle.mint
        role.chosen -> ProfileStyle.accent
        else -> ProfileStyle.dim
    }
    val action = if (onPing == null) Modifier else Modifier
        .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
        .clickable(enabled = !testing, role = Role.Button, onClickLabel = "URL-тест профиля", onClick = onPing)
        .semantics { contentDescription = "Проверить пинг, ${profile.name}" }
    Box(action, contentAlignment = Alignment.Center) {
        val panel = if (onPing == null) Modifier else Modifier
            .background(tint.copy(alpha = .10f), RoundedCornerShape(11.dp))
            .padding(horizontal = 10.dp, vertical = 7.dp)
        Row(panel, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
            ProfileText(when {
                testing -> "Тест…"
                ping != null -> "$ping мс"
                else -> "Пинг"
            }, 14, tint)
            if (ping != null) {
                Spacer(Modifier.width(6.dp))
                Canvas(Modifier.size(15.dp)) {
                    val u = size.width / 15
                    val level = when {
                        ping < 50 -> 4
                        ping < 80 -> 3
                        else -> 2
                    }
                    val color = if (role.highlighted) tint else ProfileStyle.subtle
                    repeat(4) { i ->
                        drawRoundRect(if (i < level) color else color.copy(.21f),
                            Offset(i * 4 * u, (10 - i * 3) * u), Size(2.5f * u, (4 + i * 3) * u), CornerRadius(u))
                    }
                }
            }
        }
    }
}

@Composable
internal fun ProfileEntry(
    profile: VpnProfile?,
    role: ProfileRole,
    testing: Boolean,
    group: String? = null,
    fallbackName: String = "",
    onSelect: (() -> Unit)? = null,
    onPing: (() -> Unit)? = null,
    actions: (@Composable () -> Unit)? = null,
) {
    val border by animateFloatAsState(if (role.chosen) 1f else 0f, tween(ProfileStyle.motion), label = "selection")
    val accent = ProfileStyle.accent
    val mint = ProfileStyle.mint
    val shape = ProfileStyle.rowShape
    var row = Modifier.fillMaxWidth().heightIn(min = 70.dp).clip(shape)
    if (border > 0f) row = row.background(accent.copy(.055f * border))
        .border(1.dp, accent.copy(.72f * border), shape)
    if (role.inTunnel) row = row.background(Brush.horizontalGradient(listOf(mint.copy(.12f), mint.copy(.018f))))
        .drawBehind {
            val origin = Offset(0f, center.y)
            val radius = 54.dp.toPx()
            drawCircle(Brush.radialGradient(listOf(mint.copy(.19f), Color.Transparent), origin, radius), radius, origin)
            drawRoundRect(mint, Offset(0f, center.y - 14.dp.toPx()), Size(3.dp.toPx(), 28.dp.toPx()),
                CornerRadius(3.dp.toPx()))
        }
    if (onSelect != null) row = row.clickable(role = Role.Button, onClickLabel = "Выбрать профиль", onClick = onSelect)
        .semantics { selected = role.chosen }
    BoxWithConstraints(row.padding(start = 14.dp, end = if (actions == null) 14.dp else 2.dp)
        .padding(vertical = 11.dp), contentAlignment = Alignment.CenterStart) {
        val scale = LocalDensity.current.fontScale
        val stacked = maxWidth < (214 * scale).dp + (if (actions != null) 96.dp else 0.dp)
        val failure = if (testing) null else profile?.pingStatus?.failureLabel()
        @Composable fun Info() = ProfileDetails(profile, profile?.name ?: fallbackName, role, group, failure)
        @Composable fun Trailing() {
            if (actions == null && onSelect != null && profile?.isFavorite == true) {
                Icon(painterResource(R.drawable.ic_star_filled), "Избранное", Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.tertiary)
                Spacer(Modifier.width(8.dp))
            }
            if (profile != null) Latency(profile, role, testing, onPing)
            actions?.invoke()
        }
        if (stacked) {
            Column(Modifier.fillMaxWidth()) {
                Info()
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End,
                    itemVerticalAlignment = Alignment.CenterVertically) { Trailing() }
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) { Info() }
                Spacer(Modifier.width(6.dp))
                Trailing()
            }
        }
    }
}
