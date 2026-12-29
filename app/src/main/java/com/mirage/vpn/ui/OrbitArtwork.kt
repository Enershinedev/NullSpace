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
)

/**
 * Cached geometry and static brushes recomputed only when canvas size, tint, or base changes
 * (eliminates ~8 Brush allocations and 72 trig/rotate calls per animation frame).
 */
internal class OrbitStaticCache(
    val size: Size,
    val tint: Color,
    val base: Color,
) {
    val u: Float = size.height / 276f
    val radius: Float = 89f * u
    val x: Float = minOf(size.width * .505f, 186f * u)
    val y: Float = 68f * u
    val center: Offset = Offset(size.width * .5f, size.height * .5f)
    val shadowCenter: Offset = center + Offset(0f, 6f * u)
    val shadowRadius: Float = radius + 16f * u
    val ovalTopLeft: Offset = center - Offset(x, y)
    val ovalSize: Size = Size(2f * x, 2f * y)
    val scaleRingRadius: Float = 111f * u
    val scaleArcTopLeft: Offset = center - Offset(scaleRingRadius, scaleRingRadius)
    val scaleArcSize: Size = Size(scaleRingRadius * 2f, scaleRingRadius * 2f)

    // Precomputed start/end points for all 72 static tick marks (major every 6th tick).
    val tickStarts: Array<Offset> = Array(72) { tick ->
        val rad = (tick * 5.0 * PI / 180.0)
        val dx = sin(rad).toFloat()
        val dy = -cos(rad).toFloat()
        center + Offset(dx * 123f * u, dy * 123f * u)
    }
    val tickEnds: Array<Offset> = Array(72) { tick ->
        val rad = (tick * 5.0 * PI / 180.0)
        val dx = sin(rad).toFloat()
        val dy = -cos(rad).toFloat()
        val inner = if (tick % 6 == 0) 115f * u else 120f * u
        center + Offset(dx * inner, dy * inner)
    }
    val majorTickColor: Color = tint.copy(.6f)
    val minorTickColor: Color = tint.copy(.24f)
    val scaleRingColor: Color = tint.copy(.2f)
    val ovalColor: Color = tint.copy(.32f)

    val shadowBrush: Brush = Brush.radialGradient(
        .72f to Color.Black.copy(.56f),
        1f to Color.Transparent,
        center = shadowCenter,
        radius = shadowRadius,
    )
    val rimInnerBrush: Brush = Brush.linearGradient(
        listOf(tint.copy(.19f), Color.Transparent, Color.Black.copy(.4f)),
        center - Offset(0f, radius),
        center + Offset(0f, radius),
    )
    val rimSweepBrush: Brush = Brush.sweepGradient(
        listOf(tint.copy(.64f), tint.copy(.92f), tint.copy(.55f), tint, tint.copy(.64f)),
        center = center,
    )
    val keyLightCenter: Offset = center - Offset(.46f * radius, .8f * radius)
    val keyLightRadius: Float = 1.75f * radius
    val keyLightUnpressedBrush: Brush = Brush.radialGradient(
        listOf(tint.copy(.24f), tint.copy(.085f), tint.copy(.026f)),
        keyLightCenter,
        keyLightRadius,
    )
    val strokeU: Stroke = Stroke(u)
    val stroke2U: Stroke = Stroke(2f * u)
    val stroke5U: Stroke = Stroke(5f * u)
    val stroke9U: Stroke = Stroke(9f * u)
    val strokeTail: Stroke = Stroke(1.55f * u)
    val strokeArc: Stroke = Stroke(2f * u, cap = StrokeCap.Round)
}

internal fun DrawScope.drawOrbit(f: OrbitFrame, tint: Color, base: Color) {
    drawOrbitCached(f, OrbitStaticCache(size, tint, base))
}

internal fun DrawScope.drawOrbitCached(f: OrbitFrame, c: OrbitStaticCache) {
    val u = c.u
    val x = c.x
    val y = c.y
    val tint = c.tint
    val radians = f.angle * (PI / 180).toFloat()
    val satellite = Offset(x * cos(radians), y * sin(radians))
    val tilt = -23f
    val direction = (tilt * PI / 180).toFloat()
    val light = c.center + Offset(
        satellite.x * cos(direction) - satellite.y * sin(direction),
        satellite.x * sin(direction) + satellite.y * cos(direction),
    )

    drawScaleCached(c, f)
    rotate(tilt) {
        drawOval(c.ovalColor, c.ovalTopLeft, c.ovalSize, style = c.strokeU)
        if (satellite.y < 0) drawSatelliteCached(f, c, satellite)
    }
    drawFaceCached(f, c, light)
    if (satellite.y >= 0) rotate(tilt) { drawSatelliteCached(f, c, satellite) }
}

private fun DrawScope.drawScaleCached(c: OrbitStaticCache, f: OrbitFrame) {
    val tint = c.tint
    val u = c.u
    val glow = .10f + .06f * f.breath + .08f * f.confirmation
    drawCircle(
        Brush.radialGradient(listOf(tint.copy(glow), tint.copy(glow * .55f), Color.Transparent), radius = 138f * u),
        138f * u,
    )
    drawCircle(c.scaleRingColor, c.scaleRingRadius, style = c.strokeU)
    for (tick in 0 until 72) {
        drawLine(
            color = if (tick % 6 == 0) c.majorTickColor else c.minorTickColor,
            start = c.tickStarts[tick],
            end = c.tickEnds[tick],
            strokeWidth = u,
        )
    }
    if (f.waiting > 0f) {
        drawArc(
            tint.copy(.88f * f.waiting),
            f.sweep,
            36f + 50f * f.waiting,
            false,
            c.scaleArcTopLeft,
            c.scaleArcSize,
            style = c.strokeArc,
        )
    }
}

private fun DrawScope.drawFaceCached(f: OrbitFrame, c: OrbitStaticCache, light: Offset) {
    val tint = c.tint
    val u = c.u
    val radius = c.radius
    drawCircle(c.shadowBrush, c.shadowRadius, c.shadowCenter)
    drawCircle(
        tint.copy(.085f + .055f * f.breath + .11f * f.confirmation),
        radius + 5f * u,
        style = c.stroke9U,
    )
    drawCircle(c.base, radius)
    // Broad key light, recessed lower edge and a small moving reflection along the rim.
    val keyBrush = if (f.press == 0f) {
        c.keyLightUnpressedBrush
    } else {
        Brush.radialGradient(
            listOf(tint.copy(.24f - .09f * f.press), tint.copy(.085f), tint.copy(.026f)),
            c.keyLightCenter,
            c.keyLightRadius,
        )
    }
    drawCircle(keyBrush, radius)
    drawCircle(Brush.radialGradient(listOf(tint.copy(.17f), Color.Transparent), light, 96f * u), radius)
    drawCircle(c.rimInnerBrush, radius - 4f * u, style = c.stroke5U)
    drawCircle(c.rimSweepBrush, radius, style = c.stroke2U)
    drawCircle(
        Brush.radialGradient(listOf(Color.White.copy(.72f), Color.Transparent), light, 69f * u),
        radius,
        style = c.stroke2U,
    )
}

private fun DrawScope.drawSatelliteCached(f: OrbitFrame, c: OrbitStaticCache, point: Offset) {
    val tint = c.tint
    val u = c.u
    val depth = point.y / c.y
    val r = (4.6f + 1.2f * depth + .45f * f.transition) * u
    val tail = 18 + 18 * f.transition + 16 * f.waiting
    val begin = (f.angle - tail) * (PI / 180).toFloat()
    val from = c.center + Offset(c.x * cos(begin), c.y * sin(begin))
    val to = c.center + point
    drawArc(
        Brush.linearGradient(listOf(tint.copy(0f), tint), from, to),
        f.angle - tail,
        tail,
        false,
        c.ovalTopLeft,
        c.ovalSize,
        style = c.strokeTail,
    )
    drawCircle(Brush.radialGradient(listOf(tint.copy(.52f), Color.Transparent), to, r * 3.6f), r * 3.6f, to)
    drawCircle(tint, r, to)
    drawCircle(Color.White.copy(.32f), r * .46f, to - Offset(r * .16f, r * .24f))
}
