package com.mirage.vpn.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

internal class OrbitFrame(
    val angle: Float,
    val sweep: Float,
    val transition: Float,
    val waiting: Float,
    val press: Float,
    val breath: Float,
    val confirmation: Float,
) {
    val scale get() = 1f - .055f * press + .009f * confirmation
}

internal fun DrawScope.drawOrbit(f: OrbitFrame, tint: Color, base: Color) {
    val u = size.height / 276
    val radius = 89 * u * f.scale
    val x = minOf(size.width * .505f, 186 * u)
    val y = 68 * u
    val radians = f.angle * (PI / 180).toFloat()
    val satellite = Offset(x * cos(radians), y * sin(radians))
    val tilt = -23f
    val direction = (tilt * PI / 180).toFloat()
    val light = center + Offset(satellite.x * cos(direction) - satellite.y * sin(direction),
        satellite.x * sin(direction) + satellite.y * cos(direction))

    drawScale(u, f, tint)
    rotate(tilt) {
        drawOval(tint.copy(.32f), center - Offset(x, y), Size(2 * x, 2 * y), style = Stroke(u))
        if (satellite.y < 0) drawSatellite(f, tint, satellite, x, y, u)
    }
    drawFace(f, tint, light, radius, u, base)
    if (satellite.y >= 0) rotate(tilt) { drawSatellite(f, tint, satellite, x, y, u) }
}

private fun DrawScope.drawScale(u: Float, f: OrbitFrame, tint: Color) {
    val glow = .10f + .06f * f.breath + .08f * f.confirmation
    drawCircle(Brush.radialGradient(listOf(tint.copy(glow), tint.copy(glow * .55f), Color.Transparent),
        radius = 138 * u), 138 * u)
    drawCircle(tint.copy(.2f), 111 * u, style = Stroke(u))
    repeat(72) { tick ->
        rotate(tick * 5f) {
            val major = tick % 6 == 0
            drawLine(tint.copy(if (major) .6f else .24f), center - Offset(0f, 123 * u),
                center - Offset(0f, (if (major) 115 else 120) * u), u)
        }
    }
    if (f.waiting > 0) {
        val r = 111 * u
        drawArc(tint.copy(.88f * f.waiting), f.sweep, 36f + 50f * f.waiting,
            false, center - Offset(r, r), Size(r * 2, r * 2), style = Stroke(2 * u, cap = StrokeCap.Round))
    }
}

private fun DrawScope.drawFace(f: OrbitFrame, tint: Color, light: Offset, radius: Float, u: Float, base: Color) {
    val shadow = center + Offset(0f, (6 - 4 * f.press) * u)
    drawCircle(Brush.radialGradient(.72f to Color.Black.copy(.56f), 1f to Color.Transparent,
        center = shadow, radius = radius + 16 * u), radius + 16 * u, shadow)
    drawCircle(tint.copy(.085f + .055f * f.breath + .11f * f.confirmation),
        radius + 5 * u, style = Stroke(9 * u))
    drawCircle(base, radius)
    // Broad key light, recessed lower edge and a small moving reflection along the rim.
    drawCircle(Brush.radialGradient(listOf(tint.copy(.24f - .09f * f.press), tint.copy(.085f),
        tint.copy(.026f)), center - Offset(.46f * radius, .8f * radius), 1.75f * radius), radius)
    drawCircle(Brush.radialGradient(listOf(tint.copy(.17f), Color.Transparent), light, 96 * u), radius)
    drawCircle(Brush.linearGradient(listOf(tint.copy(.19f), Color.Transparent, Color.Black.copy(.4f)),
        center - Offset(0f, radius), center + Offset(0f, radius)), radius - 4 * u, style = Stroke(5 * u))
    drawCircle(Brush.sweepGradient(listOf(tint.copy(.64f), tint.copy(.92f), tint.copy(.55f),
        tint, tint.copy(.64f))), radius, style = Stroke(2 * u))
    drawCircle(Brush.radialGradient(listOf(Color.White.copy(.72f), Color.Transparent), light, 69 * u),
        radius, style = Stroke(2 * u))
}

private fun DrawScope.drawSatellite(f: OrbitFrame, tint: Color, point: Offset, x: Float, y: Float, u: Float) {
    val depth = point.y / y
    val r = (4.6f + 1.2f * depth + .45f * f.transition) * u
    val tail = 18 + 18 * f.transition + 16 * f.waiting
    val begin = (f.angle - tail) * (PI / 180).toFloat()
    val from = center + Offset(x * cos(begin), y * sin(begin))
    val to = center + point
    drawArc(Brush.linearGradient(listOf(tint.copy(0f), tint), from, to), f.angle - tail,
        tail, false, center - Offset(x, y), Size(2 * x, 2 * y), style = Stroke(1.55f * u))
    drawCircle(Brush.radialGradient(listOf(tint.copy(.52f), Color.Transparent), to, r * 3.6f),
        r * 3.6f, to)
    drawCircle(tint, r, to)
    drawCircle(Color.White.copy(.32f), r * .46f, to - Offset(r * .16f, r * .24f))
}
