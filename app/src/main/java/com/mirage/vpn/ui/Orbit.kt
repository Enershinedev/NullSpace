package com.mirage.vpn.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mirage.vpn.R

@Composable
internal fun OrbitNavigation(tab: NullSpaceTab, needsReconnect: Boolean, select: (NullSpaceTab) -> Unit) {
    Row(
        Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .clip(RoundedCornerShape(24.dp)).background(NullSpacePalette.ServerSurface).padding(4.dp),
    ) {
        listOf(NullSpaceTab.HOME, NullSpaceTab.SERVERS, NullSpaceTab.SETTINGS).forEach { page ->
            val selected = tab == page
            val primary = MaterialTheme.colorScheme.primary
            val color = if (selected) primary else NullSpacePalette.TextSecondary
            Column(
                Modifier.weight(1f).clip(MaterialTheme.shapes.medium)
                    .background(if (selected) primary.copy(alpha = 0.14f) else Color.Transparent)
                    .selectable(selected, role = Role.Tab) { select(page) }.padding(vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                BadgedBox(badge = {
                    if (page == NullSpaceTab.SETTINGS && needsReconnect) Badge(containerColor = NullSpacePalette.Connecting)
                }) { Icon(painterResource(page.iconRes), null, tint = color, modifier = Modifier.size(20.dp)) }
                Text(page.title, color = color, style = MaterialTheme.typography.labelMedium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
internal fun OrbitPower(color: Color, action: String, enabled: Boolean, onClick: () -> Unit) {
    val tint by animateColorAsState(color, tween(180), label = "orbit")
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
            Box(Modifier.size(136.dp).clip(CircleShape).background(MaterialTheme.colorScheme.background)
                .background(Brush.linearGradient(listOf(tint.copy(alpha = 0.22f), tint.copy(alpha = 0.03f))))
                .border(2.dp, tint, CircleShape)
                .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
                contentAlignment = Alignment.Center) {
                Icon(painterResource(R.drawable.ic_power), action, Modifier.size(64.dp), tint)
            }
        }
    }
}
