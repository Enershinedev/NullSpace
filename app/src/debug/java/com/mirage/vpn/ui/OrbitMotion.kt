package com.mirage.vpn.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.mirage.vpn.R
import com.mirage.vpn.data.ConnectionPresentation
import kotlin.math.*

private const val start = 1.65f
private const val checkLink = 3.25f
private const val online = 4.65f
private const val stop = 11.65f
private const val idle = 12.65f
internal const val orbitSeconds = 14

@Preview(name = "B · Orbit в движении", group = "Движение", widthDp = 400, heightDp = 840)
@Composable
private fun AnimatedOrbitPreview() {
    val loop = rememberInfiniteTransition(label = "Сессия VPN")
    val seconds by loop.animateFloat(0f, orbitSeconds.toFloat(),
        infiniteRepeatable(tween(orbitSeconds * 1000, easing = LinearEasing)), label = "Время")
    OrbitMotionStudy(seconds)
}

private fun ease(x: Float): Float {
    val t = x.coerceIn(0f, 1f)
    return t * t * (3 - 2 * t)
}

// Integral of a linear speed ramp. A change of speed never resets the satellite's position.
private fun ramp(t: Float): Float = when {
    t <= -.25f -> 0f
    t >= .25f -> t
    else -> (t + .25f) * (t + .25f)
}

private class Frame(val t: Float) {
    val phase = when {
        t < start -> ConnectionPresentation.DISCONNECTED
        t < checkLink -> ConnectionPresentation.STARTING
        t < online -> ConnectionPresentation.CHECKING
        t < stop -> ConnectionPresentation.CONNECTED
        t < idle -> ConnectionPresentation.STOPPING
        else -> ConnectionPresentation.DISCONNECTED
    }
    val live = ease((t - online) / .42f) * ease((stop + .23f - t) / .23f)
    // Keep the two profile captions from overlapping for the entire light transition.
    val profile = ease((t - online - .13f) / .12f) * ease((stop + .12f - t) / .12f)
    val waiting = ease((t - start + .1f) / .45f) * ease((online + .38f - t) / .48f)
    val transition = ease((t - start) / .4f) * ease((idle + .2f - t) / .48f)
    val elapsed = (t - online).toInt().coerceIn(0, 6)
    val press = pressAt(start) + pressAt(stop)
    val breath = live * (.5f - .5f * cos((t - online) * (2 * PI / 3.5).toFloat()))
    val confirmation = ease((t - online) / .18f) * ease((online + .88f - t) / .7f)

    // Two complete turns per loop, including the idle drift on both sides of the seam.
    val angle = -18f + 12f * t + 100f * (ramp(t - start) - ramp(t - online)) +
        34f * (ramp(t - online) - ramp(t - stop)) + 14f * (ramp(t - stop) - ramp(t - idle))

    private fun pressAt(at: Float) =
        ease((t - at + .17f) / .17f) * ease((at + .32f - t) / .32f)

    fun visibility(begin: Float, end: Float) =
        ease((t - begin) / .19f) * ease((end - t) / .17f)
}

// The clock is the only input. Interactive Preview and frame-by-frame captures share this layout.
@Composable
internal fun OrbitMotionStudy(seconds: Float) {
    val f = Frame(seconds)
    StudyLayout(f.profile) {
        val blue = ProfileStyle.accent
        val mint = ProfileStyle.mint
        val amber = NullSpacePalette.Connecting
        val tint = lerp(lerp(blue, amber, f.waiting), mint, f.live)
        val labelAlpha = when (f.phase) {
            ConnectionPresentation.STARTING -> f.visibility(start, checkLink)
            ConnectionPresentation.CHECKING -> f.visibility(checkLink, online)
            ConnectionPresentation.CONNECTED -> f.visibility(online, stop)
            ConnectionPresentation.STOPPING -> f.visibility(stop, idle)
            else -> f.visibility(-1f, start) + f.visibility(idle, orbitSeconds + 1f)
        }
        val color = when (f.phase) {
            ConnectionPresentation.CONNECTED -> mint
            ConnectionPresentation.STARTING, ConnectionPresentation.CHECKING -> amber
            ConnectionPresentation.STOPPING -> ProfileStyle.dim
            else -> ProfileStyle.text
        }
        Row(Modifier.height(31.dp).graphicsLayer {
            alpha = labelAlpha
            translationY = 5.dp.toPx() * (1 - labelAlpha)
        }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (f.phase == ConnectionPresentation.CONNECTED) {
                Icon(painterResource(R.drawable.ic_secure), null, Modifier.size(24.dp), mint)
            }
            ProfileText(f.phase.title, 24, color, bold = true)
        }
        Spacer(Modifier.height(10.dp))
        OrbitButton(f, tint)
        Spacer(Modifier.height(10.dp))
        Box(Modifier.height(24.dp), contentAlignment = Alignment.Center) {
            val showHint = f.visibility(-1f, start) + f.visibility(idle, orbitSeconds + 1f)
            if (showHint > 0) ProfileText("Нажмите на круг, чтобы подключиться", 14, ProfileStyle.dim,
                modifier = Modifier.graphicsLayer { alpha = showHint })
            if (f.phase == ConnectionPresentation.STARTING || f.phase == ConnectionPresentation.CHECKING) {
                ProfileText("Нажмите, чтобы отменить", 14, ProfileStyle.dim,
                    modifier = Modifier.graphicsLayer { alpha = f.visibility(start, online) })
            }
            if (f.live > 0) {
                Row(Modifier.graphicsLayer {
                    alpha = f.live
                    translationY = (1 - f.live) * 6.dp.toPx()
                },
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(22.dp)) {
                    Box(Modifier.width(100.dp), contentAlignment = Alignment.CenterEnd) {
                        Rate(true, "${download[f.elapsed]} МБ/с", 16)
                    }
                    DividerTick()
                    Box(Modifier.width(100.dp)) { Rate(false, "${upload[f.elapsed]} КБ/с", 16) }
                }
            }
        }
    }
}

private val download = listOf("1,2", "4,8", "8,3", "10,6", "12,4", "11,8", "12,1")
private val upload = listOf(128, 242, 518, 693, 840, 771, 804)

@Composable
private fun OrbitButton(f: Frame, tint: Color) {
    val scale = 1f - .055f * f.press + .009f * f.confirmation
    Box(Modifier.fillMaxWidth().height(276.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            drawOrbit(OrbitFrame(f.angle, 235f + 196f * (f.t - start), f.transition, f.waiting,
                f.press, f.breath, f.confirmation), tint, ProfileStyle.background)
        }
        Icon(painterResource(R.drawable.ic_power), null, Modifier.size(72.dp).graphicsLayer {
            scaleX = scale
            scaleY = scale
            translationY = (2 * f.press - 14 * f.live) * 1.dp.toPx()
        }, tint)
        if (f.live > 0) {
            ProfileText("00:00:0${f.elapsed}", 17, tint, modifier = Modifier.graphicsLayer {
                alpha = f.live
                translationY = (46 - 7 * f.live) * 1.dp.toPx()
            })
        }
    }
}
