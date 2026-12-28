package com.mirage.vpn.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.mirage.vpn.R
import com.mirage.vpn.data.ConnectionPresentation
import com.mirage.vpn.data.Tone
import kotlinx.coroutines.flow.collectLatest
import kotlin.math.PI
import kotlin.math.cos

@Composable
internal fun OrbitNavigation(tab: NullSpaceTab, needsReconnect: Boolean, select: (NullSpaceTab) -> Unit) {
    val compact = LocalConfiguration.current.screenHeightDp < 500
    val base = if (MaterialTheme.colorScheme.background == Color.Black) Color.Black else ProfileStyle.background
    Column(Modifier.background(base)
        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
        .padding(horizontal = 16.dp)) {
        HorizontalDivider(color = ProfileStyle.line)
        val iconsOnly = LocalConfiguration.current.screenWidthDp - 32 < 160 * LocalDensity.current.fontScale
        Row(Modifier.selectableGroup()) {
            bottomTabs.forEach { page ->
                val selected = tab == page
                val color by animateColorAsState(if (selected) ProfileStyle.accent else ProfileStyle.dim,
                    tween(ProfileStyle.motion), label = "tab")
                Column(Modifier.weight(1f).selectable(selected, role = Role.Tab) { select(page) }
                    .heightIn(min = if (compact || iconsOnly) 58.dp else 76.dp).padding(bottom = 9.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Spacer(Modifier.width(40.dp).height(2.dp)
                        .background(if (selected) color else Color.Transparent, CircleShape))
                    Spacer(Modifier.height(if (compact) 4.dp else 13.dp))
                    BadgedBox(badge = {
                        if (page == NullSpaceTab.SETTINGS && needsReconnect) Badge(containerColor = NullSpacePalette.Connecting)
                    }) { Icon(painterResource(page.iconRes), if (iconsOnly) page.title else null, Modifier.size(22.dp), tint = color) }
                    if (!iconsOnly) {
                        Spacer(Modifier.height(4.dp))
                        ProfileText(page.title, 13, color, selected)
                    }
                }
            }
        }
    }
}

// The whole settings row owns the switch semantics and the touch target.
@Composable
internal fun OrbitSwitch(checked: Boolean) {
    val progress by animateFloatAsState(if (checked) 1f else 0f, tween(ProfileStyle.motion), label = "orbit switch")
    val accent = ProfileStyle.accent
    Canvas(Modifier.size(48.dp, 28.dp)) {
        val position = if (layoutDirection == LayoutDirection.Ltr) progress else 1f - progress
        val radius = size.height / 2
        val thumb = Offset(radius + (size.width - 2 * radius) * position, radius)
        val color = lerp(ProfileStyle.dim, accent, progress)
        drawRoundRect(lerp(ProfileStyle.line, accent.copy(.22f), progress), cornerRadius = CornerRadius(radius))
        drawRoundRect(color.copy(.46f + .42f * progress), cornerRadius = CornerRadius(radius),
            style = Stroke(1.dp.toPx()))
        drawCircle(color, 9.dp.toPx(), thumb)
        drawCircle(ProfileStyle.surface, 5.dp.toPx() * (1 - progress), thumb)
        val satellite = Offset(size.width - thumb.x, radius)
        drawCircle(accent.copy(progress), 2.dp.toPx(), satellite)
    }
}

internal val ConnectionPresentation.orbitSpeed: Float
    get() = when {
        this == ConnectionPresentation.STOPPING -> 26f
        tone == Tone.WAIT -> 112f
        tone == Tone.CONNECTED -> 46f
        else -> 12f
    }

// Integrate velocity rather than restarting an orbit when a status update arrives.
internal class OrbitClock {
    var angle by mutableFloatStateOf(-18f)
    var sweep by mutableFloatStateOf(235f)
    var breathing by mutableFloatStateOf(0f)

    // Only the artwork is paced. Input, status changes and press feedback stay immediate.
    // Allow a little vsync jitter so a 60/90/120 Hz display does not miss the intended frame.
    fun advance(elapsedNanos: Long, speed: Float, scale: Float): Boolean {
        val interval = if (speed > 46f) 16_000_000L else 32_000_000L
        if (elapsedNanos < interval || scale <= 0f) return false
        val seconds = (elapsedNanos / 1_000_000_000f).coerceAtMost(.1f) / scale
        angle = (angle + seconds * speed) % 360f
        sweep = (sweep + seconds * 196f) % 360f
        breathing = (breathing + seconds / 3.5f) % 1f
        return true
    }
}

@Composable
private fun rememberOrbitClock(visible: Boolean, speed: State<Float>): OrbitClock {
    val clock = remember { OrbitClock() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, visible) {
        if (!visible) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val motion = coroutineContext[MotionDurationScale]
            snapshotFlow { motion?.scaleFactor ?: 1f }.collectLatest { scale ->
                if (scale <= 0f) return@collectLatest
                var last = withInfiniteAnimationFrameNanos { it }
                while (true) {
                    val now = withInfiniteAnimationFrameNanos { it }
                    if (clock.advance(now - last, speed.value, scale)) last = now
                }
            }
        }
    }
    return clock
}

@Composable
internal fun OrbitPower(
    label: ConnectionPresentation,
    color: Color,
    duration: String?,
    height: Dp,
    action: String,
    enabled: Boolean,
    includeOuterRing: Boolean,
    onClick: () -> Unit,
) {
    val interactions = remember { MutableInteractionSource() }
    val press = remember { Animatable(0f) }
    // Visual feedback only. The clickable below dispatches immediately, even during an animation.
    LaunchedEffect(interactions) {
        interactions.interactions.collect { event ->
            when (event) {
                is PressInteraction.Press -> press.animateTo(1f, tween(110))
                is PressInteraction.Release, is PressInteraction.Cancel -> press.animateTo(0f, tween(290))
            }
        }
    }
    val live = label.tone == Tone.CONNECTED
    val waiting = label.tone == Tone.WAIT && label != ConnectionPresentation.STOPPING
    val confirmation = remember { Animatable(0f) }
    var wasLive by remember { mutableStateOf(live) }
    LaunchedEffect(live) {
        val entering = live && !wasLive
        wasLive = live
        if (entering) {
            confirmation.animateTo(1f, tween(180))
            confirmation.animateTo(0f, tween(700))
        } else confirmation.snapTo(0f)
    }
    val speed = animateFloatAsState(label.orbitSpeed, tween(500, easing = LinearEasing), label = "orbital speed")
    val activity by animateFloatAsState(if (live || waiting || !enabled) 1f else 0f, tween(400), label = "trail")
    val sweep by animateFloatAsState(if (waiting) 1f else 0f, tween(300), label = "checking")
    val glow by animateFloatAsState(if (live) 1f else 0f, tween(400), label = "light")
    val timer by animateFloatAsState(if (duration != null) 1f else 0f, tween(360), label = "timer")
    val tint by animateColorAsState(color, tween(if (label.tone == Tone.FAILURE) 0 else 350), label = "orbit")
    val base = if (MaterialTheme.colorScheme.background == Color.Black) Color.Black else ProfileStyle.background
    var visible by remember { mutableStateOf(false) }
    val clock = rememberOrbitClock(visible, speed)
    val ratio = height / 276.dp
    Box(Modifier.fillMaxWidth().height(height).onGloballyPositioned {
        visible = !it.boundsInWindow().isEmpty
    }, contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize().graphicsLayer()) {
            val breath = .5f - .5f * cos(clock.breathing * (2 * PI).toFloat())
            drawOrbit(OrbitFrame(clock.angle, clock.sweep, activity, sweep, press.value, glow * breath,
                confirmation.value), tint, base)
        }
        val touchDiameter = if (includeOuterRing) 246.dp else 178.dp
        Box(Modifier.size(touchDiameter * ratio).clip(CircleShape)
            .clickable(interactionSource = interactions, indication = null, enabled = enabled,
                role = Role.Button, onClick = onClick), contentAlignment = Alignment.Center) {
            Icon(painterResource(R.drawable.ic_power), action, Modifier.size(72.dp * ratio).graphicsLayer {
                val scale = 1f - .055f * press.value + .009f * confirmation.value
                scaleX = scale
                scaleY = scale
                translationY = (2 * press.value - 14 * timer) * 1.dp.toPx()
            }, tint)
            if (duration != null) ProfileText(duration, 17, tint, modifier = Modifier.graphicsLayer {
                alpha = timer
                translationY = (46 - 7 * timer) * 1.dp.toPx()
            })
        }
    }
}
