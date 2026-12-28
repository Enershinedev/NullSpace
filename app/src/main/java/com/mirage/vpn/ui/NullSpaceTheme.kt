package com.mirage.vpn.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

object NullSpacePalette {
    val Background = Color(0xFF060A11)

    val CardSurface = Color(0xFF121B28)
    val SurfaceElevated = Color(0xFF192331)
    val CardBorder = Color(0xFF28384D)
    val BorderSubtle = Color(0xFF1A2433)

    val ServerSurface = Color(0xFF101722)
    val ServerSelectedSurface = Color(0xFF142C3D)
    val ServerBorder = Color(0xFF1B2738)

    val TextPrimary = Color(0xFFF3F6FA)
    val TextSecondary = Color(0xFFADB9C9)
    val TextMuted = Color(0xFF95A4B7)

    val Primary = Color(0xFF76CEFF)
    val Connected = Color(0xFF58DCA8)
    val Connecting = Color(0xFFFFC467)
    val FavoriteGold = Color(0xFFFBBF24)
    val Error = Color(0xFFFF8186)
    val ErrorContainer = Color(0xFF3B1219)
    val OnErrorContainer = Color(0xFFFECACA)
}

private val NullSpaceDarkColors = darkColorScheme(
    primary = NullSpacePalette.Primary,
    onPrimary = Color(0xFF062133),
    primaryContainer = Color(0xFF0E2F44),
    onPrimaryContainer = Color(0xFFBAE6FD),
    secondaryContainer = NullSpacePalette.ServerSelectedSurface,
    onSecondaryContainer = NullSpacePalette.Primary,
    secondary = NullSpacePalette.Primary,
    surfaceContainer = NullSpacePalette.CardSurface,
    surfaceContainerHigh = NullSpacePalette.SurfaceElevated,
    onSecondary = Color(0xFF032B1E),
    tertiary = NullSpacePalette.Connecting,
    background = NullSpacePalette.Background,
    onBackground = NullSpacePalette.TextPrimary,
    surface = NullSpacePalette.CardSurface,
    onSurface = NullSpacePalette.TextPrimary,
    surfaceVariant = NullSpacePalette.SurfaceElevated,
    onSurfaceVariant = NullSpacePalette.TextSecondary,
    outline = NullSpacePalette.CardBorder,
    outlineVariant = NullSpacePalette.BorderSubtle,
    error = NullSpacePalette.Error,
    errorContainer = NullSpacePalette.ErrorContainer,
    onErrorContainer = NullSpacePalette.OnErrorContainer,
)

private val NullSpaceShapes = Shapes(
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(20.dp),
    large = RoundedCornerShape(20.dp),
)

internal val accents = listOf(NullSpacePalette.Primary, Color(0xFFBDE650), Color(0xFFBCA4FF), Color(0xFF65E6BC))

internal val LocalReduceMotion = compositionLocalOf { false }

@Composable
internal fun motionDuration(milliseconds: Int): Int = if (LocalReduceMotion.current) 0 else milliseconds

@Composable
fun NullSpaceTheme(
    accent: Int = 0,
    amoled: Boolean = false,
    reduceMotion: Boolean = false,
    content: @Composable () -> Unit,
) {
    val chosen = accents[accent.coerceIn(0, accents.lastIndex)]
    val motion = rememberCoroutineScope().coroutineContext[MotionDurationScale]
    val reduced = reduceMotion || (motion?.scaleFactor ?: 1f) <= 0f
    MaterialTheme(
        colorScheme = NullSpaceDarkColors.copy(
            primary = chosen,
            secondary = chosen,
            background = if (amoled) Color.Black else NullSpacePalette.Background,
            secondaryContainer = chosen.copy(alpha = 0.14f),
            onSecondaryContainer = chosen,
        ),
        shapes = NullSpaceShapes,
        content = { CompositionLocalProvider(LocalReduceMotion provides reduced, content = content) },
    )
}
