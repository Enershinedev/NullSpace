package com.mirage.vpn.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.mirage.vpn.R
import com.mirage.vpn.data.ConnectionPresentation
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.VpnProfile
import kotlin.math.cos
import kotlin.math.sin

// Six static compositions for visual comparison. No service, storage or navigation callbacks.
internal enum class HomeStudy { Quiet, Orbit, Pulse }

private val sample = VpnProfile("sto", "Стокгольм", ProfileProtocol.VLESS, "sto.invalid",
    443, "", "{}", latencyMs = 42, subscriptionId = "north")
private const val duration = "01:24:36"
private const val received = "12,4 МБ/с"
private const val sent = "840 КБ/с"

@Composable
internal fun HomeStudyPreview(study: HomeStudy, connected: Boolean) {
    StudyLayout(if (connected) 1f else 0f) {
        when (study) {
            HomeStudy.Quiet -> Quiet(connected)
            HomeStudy.Orbit -> Orbit(connected)
            HomeStudy.Pulse -> Pulse(connected)
        }
    }
}

@Composable
internal fun StudyLayout(live: Float, hero: @Composable ColumnScope.() -> Unit) {
    NullSpaceTheme {
        Column(Modifier.fillMaxSize().background(ProfileStyle.background).padding(horizontal = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth().height(68.dp), verticalAlignment = Alignment.CenterVertically) {
                Image(painterResource(R.drawable.ic_brand), null, Modifier.size(32.dp))
                Spacer(Modifier.width(9.dp))
                ProfileText("NullSpace", 22, bold = true)
                Spacer(Modifier.weight(1f))
                Symbol(R.drawable.ic_tab_logs, 23, ProfileStyle.dim, Modifier.padding(end = 5.dp))
            }
            Column(Modifier.weight(1f).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center) {
                hero()
            }
            ProfileAndActions(live)
            Spacer(Modifier.height(40.dp))
            Navigation()
        }
    }
}

@Composable
private fun Symbol(id: Int, size: Int, color: Color, modifier: Modifier = Modifier) =
    Icon(painterResource(id), null, modifier.size(size.dp), tint = color)

@Composable
private fun Status(connected: Boolean, size: Int = 23) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (connected) Symbol(R.drawable.ic_secure, size, ProfileStyle.mint)
        ProfileText(if (connected) "VPN подключён" else "VPN отключён", size,
            if (connected) ProfileStyle.mint else ProfileStyle.text, true)
    }
}

@Composable
private fun Quiet(connected: Boolean) {
    QuietPower(if (connected) ProfileStyle.mint else ProfileStyle.accent)
    Spacer(Modifier.height(22.dp))
    Status(connected)
    Spacer(Modifier.height(12.dp))
    if (connected) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            ProfileText(duration, 14, ProfileStyle.dim)
            DividerTick()
            Rate(true, received)
            Rate(false, sent)
        }
    } else ProfileText("Нажмите, чтобы подключиться", 14, ProfileStyle.dim)
}

@Composable
private fun Orbit(connected: Boolean) {
    Status(connected, 24)
    Spacer(Modifier.height(10.dp))
    Dial(connected, compact = false)
    Spacer(Modifier.height(10.dp))
    Row(Modifier.height(24.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(22.dp)) {
        if (connected) {
            Rate(true, received, 16)
            DividerTick()
            Rate(false, sent, 16)
        } else ProfileText("Нажмите на круг, чтобы подключиться", 14, ProfileStyle.dim)
    }
}

@Composable
private fun Dial(connected: Boolean, compact: Boolean) {
    val tint = if (connected) ProfileStyle.mint else ProfileStyle.accent
    val base = ProfileStyle.background
    Box(Modifier.fillMaxWidth().height(if (compact) 150.dp else 276.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val u = size.height / 276f
            val r = 89 * u
            val stroke = Stroke(1.dp.toPx())
            drawCircle(Brush.radialGradient(listOf(tint.copy(.14f), tint.copy(.05f), Color.Transparent),
                radius = 137 * u), 137 * u)
            drawCircle(tint.copy(.19f), 111 * u, style = stroke)
            repeat(72) { tick ->
                rotate(tick * 5f) {
                    val major = tick % 6 == 0
                    drawLine(tint.copy(if (major) .6f else .24f), center - Offset(0f, 123 * u),
                        center - Offset(0f, (if (major) 115 else 120)*u), stroke.width)
                }
            }
            rotate(-23f) {
                val x = size.width * .505f
                val y = 58 * u
                val origin = center - Offset(x, y)
                val bounds = Size(2 * x, 2 * y)
                drawOval(tint.copy(.3f), origin, bounds, style = stroke)
                val point = center + Offset(x * cos(-.31).toFloat(), y * sin(-.31).toFloat())
                drawArc(Brush.linearGradient(listOf(tint.copy(.02f), tint), center, point),
                    296f, 46f, false, origin, bounds, style = Stroke(1.5.dp.toPx()))
                drawCircle(Brush.radialGradient(listOf(tint.copy(.48f), Color.Transparent),
                    point, 17 * u), 17 * u, point)
                drawCircle(tint, 5 * u, point)
            }
            drawCircle(base, r)
            drawCircle(Brush.linearGradient(listOf(tint.copy(.22f), tint.copy(.045f), tint.copy(.11f)),
                center - Offset(.6f*r, r), center + Offset(.5f*r, r)), r)
            drawCircle(tint.copy(.08f), r + 5 * u, style = Stroke(9 * u))
            drawCircle(Brush.sweepGradient(listOf(tint.copy(.58f), tint, tint.copy(.6f), tint, tint.copy(.58f))),
                r, style = Stroke(2.3f*u))
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Symbol(R.drawable.ic_power, if (compact) 46 else 72, tint)
            if (connected && !compact) {
                Spacer(Modifier.height(6.dp))
                ProfileText(duration, 17, tint)
            }
        }
    }
}

@Composable
private fun Pulse(connected: Boolean) {
    Row(Modifier.fillMaxWidth().padding(start = 5.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1.25f)) {
            Status(connected, 20)
            Spacer(Modifier.height(8.dp))
            ProfileText(if (connected) duration else "Нажмите для подключения", 14, ProfileStyle.dim)
        }
        Box(Modifier.weight(1f)) { Dial(connected, compact = true) }
    }
    Spacer(Modifier.height(18.dp))
    Row(Modifier.fillMaxWidth().padding(horizontal = 5.dp), verticalAlignment = Alignment.CenterVertically) {
        ProfileText("Трафик", 16, bold = true)
        Spacer(Modifier.weight(1f))
        if (connected) ProfileText("Последняя минута", 13, ProfileStyle.dim)
    }
    Box(Modifier.fillMaxWidth().height(98.dp).padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
        TrafficPlot(connected)
        if (!connected) ProfileText("График появится после подключения", 13, ProfileStyle.dim)
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        for (down in listOf(true, false)) {
            if (!down) Spacer(Modifier.height(38.dp).width(1.dp).background(ProfileStyle.line))
            Column(Modifier.weight(1f).padding(start = if (down) 5.dp else 24.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Arrow(down, if (!connected) ProfileStyle.subtle else if (down) ProfileStyle.mint else ProfileStyle.accent)
                    ProfileText(if (down) "Приём" else "Передача", 13, ProfileStyle.dim)
                }
                Spacer(Modifier.height(4.dp))
                ProfileText(if (!connected) "—" else if (down) received else sent, 20, bold = true)
            }
        }
    }
}

@Composable
private fun TrafficPlot(connected: Boolean) {
    val accent = ProfileStyle.accent
    Canvas(Modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        drawLine(ProfileStyle.line, Offset(0f, h), Offset(w, h), 1.dp.toPx())
        if (!connected) return@Canvas
        fun series(samples: List<Int>, color: Color) {
            val step = (w - 6.dp.toPx()) / samples.lastIndex
            fun point(i: Int) = Offset(3.dp.toPx() + step * i, h * (1 - samples[i] / 100f))
            val line = Path().apply {
                moveTo(point(0).x, point(0).y)
                for (i in 1..samples.lastIndex) {
                    val a = point(i - 1)
                    val b = point(i)
                    val mid = (a.x + b.x) / 2
                    cubicTo(mid, a.y, mid, b.y, b.x, b.y)
                }
            }
            drawPath(line, color, style = Stroke(1.7.dp.toPx(), cap = StrokeCap.Round))
            val end = point(samples.lastIndex)
            line.lineTo(end.x, h)
            line.lineTo(point(0).x, h)
            line.close()
            drawPath(line, Brush.verticalGradient(listOf(color.copy(.19f), Color.Transparent)))
            drawCircle(color, 3.dp.toPx(), end)
        }
        // Both sample series share a 20 MB/s scale.
        series(listOf(24, 32, 30, 57, 54, 76, 46, 37, 40, 28, 34, 66, 62, 84, 72, 47, 50, 31, 41,
            43, 70, 77, 58, 65, 62), ProfileStyle.mint)
        series(listOf(6, 8, 7, 12, 9, 5, 20, 15, 11, 7, 5, 7, 17, 22, 16, 10, 6, 4, 5, 13, 7,
            6, 11, 8, 4), accent)
    }
}

@Composable
private fun ProfileAndActions(live: Float) {
    Row(Modifier.fillMaxWidth().height(44.dp).padding(horizontal = 5.dp),
        verticalAlignment = Alignment.CenterVertically) {
        ProfileText("Профиль", 16, bold = true)
        Spacer(Modifier.weight(1f))
        Symbol(R.drawable.ic_swap, 17, ProfileStyle.accent)
        Spacer(Modifier.width(6.dp))
        ProfileText("Сменить", 14, ProfileStyle.accent)
    }
    ProfileSlice(first = true, last = true, separate = false) {
        Box {
            if (live < 1f) ProfileEntry(sample, ProfileRole(true), testing = false, group = "Север")
            if (live > 0f) Box(Modifier.alpha(live).background(ProfileStyle.surface, ProfileStyle.rowShape)) {
                ProfileEntry(sample, ProfileRole(true, ConnectionPresentation.CONNECTED),
                    testing = false, group = "Север")
            }
        }
    }
    Spacer(Modifier.height(18.dp))
    Column(Modifier.fillMaxWidth().background(ProfileStyle.surface, RoundedCornerShape(ProfileStyle.radius))
        .padding(horizontal = 18.dp)) {
        ActionRow(R.drawable.ic_layers, "Библиотека", "24 профиля · 3 группы")
        HorizontalDivider(Modifier.padding(start = 36.dp), color = ProfileStyle.line)
        ActionRow(R.drawable.ic_pulse, "Детали подключения")
    }
}

@Composable
private fun ActionRow(icon: Int, title: String, subtitle: String? = null) {
    Row(Modifier.fillMaxWidth().height(if (subtitle == null) 58.dp else 72.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Symbol(icon, 22, ProfileStyle.accent)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            ProfileText(title, 16, bold = true)
            if (subtitle != null) {
                Spacer(Modifier.height(3.dp))
                ProfileText(subtitle, 13, ProfileStyle.dim)
            }
        }
        Symbol(R.drawable.ic_chevron_right, 20, ProfileStyle.dim)
    }
}

@Composable
private fun Navigation() {
    HorizontalDivider(color = ProfileStyle.line)
    Row(Modifier.height(76.dp)) {
        bottomTabs.forEach { tab ->
            val active = tab == NullSpaceTab.HOME
            val color = if (active) ProfileStyle.accent else ProfileStyle.dim
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Spacer(Modifier.width(40.dp).height(2.dp).background(if (active) color else Color.Transparent, CircleShape))
                Spacer(Modifier.height(13.dp))
                Symbol(tab.iconRes, 22, color)
                Spacer(Modifier.height(4.dp))
                ProfileText(tab.title, 13, color, active)
            }
        }
    }
}

@Preview(name = "A · Quiet", group = "VPN подключён", widthDp = 400, heightDp = 840)
@Composable private fun QuietConnected() = HomeStudyPreview(HomeStudy.Quiet, true)

@Preview(name = "A · Quiet", group = "VPN отключён", widthDp = 400, heightDp = 840)
@Composable private fun QuietDisconnected() = HomeStudyPreview(HomeStudy.Quiet, false)

@Preview(name = "B · Orbit", group = "VPN подключён", widthDp = 400, heightDp = 840)
@Composable private fun OrbitConnected() = HomeStudyPreview(HomeStudy.Orbit, true)

@Preview(name = "B · Orbit", group = "VPN отключён", widthDp = 400, heightDp = 840)
@Composable private fun OrbitDisconnected() = HomeStudyPreview(HomeStudy.Orbit, false)

@Preview(name = "C · Pulse", group = "VPN подключён", widthDp = 400, heightDp = 840)
@Composable private fun PulseConnected() = HomeStudyPreview(HomeStudy.Pulse, true)

@Preview(name = "C · Pulse", group = "VPN отключён", widthDp = 400, heightDp = 840)
@Composable private fun PulseDisconnected() = HomeStudyPreview(HomeStudy.Pulse, false)


@Composable
private fun QuietPower(tint: Color) {
    Box(Modifier.fillMaxWidth().height(216.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val unit = size.height / 216f
            val radius = 92 * unit
            drawCircle(tint.copy(alpha = 0.22f), radius, style = Stroke(unit))
            repeat(60) { index ->
                rotate(index * 6f) {
                    val major = index % 5 == 0
                    drawLine(tint.copy(alpha = if (major) 0.65f else 0.24f),
                        center - Offset(0f, 104 * unit), center - Offset(0f, (if (major) 97 else 101) * unit), unit)
                }
            }
            rotate(-23f) {
                val x = size.width * 0.49f
                val y = 52 * unit
                drawOval(tint.copy(alpha = 0.42f), center - Offset(x, y), Size(2*x, 2*y), style = Stroke(unit))
                val satellite = center + Offset(x * 0.96f, -y * 0.28f)
                drawCircle(tint.copy(alpha = 0.14f), 9 * unit, satellite)
                drawCircle(tint, 4 * unit, satellite)
            }
            for ((x, y) in listOf(0.13f to 0.26f, 0.87f to 0.72f)) {
                val cx = x * size.width
                val cy = y * size.height
                val r = 6 * unit
                drawPath(Path().apply {
                    moveTo(cx, cy - r)
                    quadraticTo(cx, cy, cx + r, cy)
                    quadraticTo(cx, cy, cx, cy + r)
                    quadraticTo(cx, cy, cx - r, cy)
                    quadraticTo(cx, cy, cx, cy - r)
                }, tint)
            }
        }
        Box(Modifier.size(148.dp).background(tint.copy(alpha = 0.08f), CircleShape),
            contentAlignment = Alignment.Center) {
            Box(Modifier.size(136.dp).clip(CircleShape).background(ProfileStyle.background)
                .background(Brush.linearGradient(listOf(tint.copy(alpha = 0.22f), tint.copy(alpha = 0.03f))))
                .border(2.dp, tint, CircleShape),
                contentAlignment = Alignment.Center) {
                Icon(painterResource(R.drawable.ic_power), null, Modifier.size(64.dp), tint)
            }
        }
    }
}
