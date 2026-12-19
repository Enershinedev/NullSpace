package com.mirage.vpn.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

object MiragePalette {
    val Background = Color(0xFF090B0E)

    val CardSurface = Color(0xFF171B21)
    val SubscriptionCollapsed = Color(0xFF101721)
    val SurfaceElevated = Color(0xFF222831)
    val CardBorder = Color(0xFF28384D)
    val BorderSubtle = Color(0xFF1A2433)

    val ServerSurface = Color(0xFF13171D)
    val ServerSelectedSurface = Color(0xFF142C3D)
    val ServerBorder = Color(0xFF1B2738)

    val TextPrimary = Color(0xFFF3F6FA)
    val TextSecondary = Color(0xFFADB9C9)
    val TextMuted = Color(0xFF95A4B7)

    val Primary = Color(0xFF68CCFF)
    val AccentViolet = Color(0xFF818CF8)
    val Connected = Color(0xFF58DCA8)
    val Connecting = Color(0xFFFFC467)
    val WarningOrange = Color(0xFFF97316)
    val FavoriteGold = Color(0xFFFBBF24)
    val Disconnected = Color(0xFF95A4B7)
    val Error = Color(0xFFFF8186)
    val ErrorContainer = Color(0xFF3B1219)
    val OnErrorContainer = Color(0xFFFECACA)
}

private val MirageDarkColors = darkColorScheme(
    primary = MiragePalette.Primary,
    onPrimary = Color(0xFF062133),
    primaryContainer = Color(0xFF0E2F44),
    onPrimaryContainer = Color(0xFFBAE6FD),
    secondaryContainer = MiragePalette.ServerSelectedSurface,
    onSecondaryContainer = MiragePalette.Primary,
    secondary = MiragePalette.Primary,
    surfaceContainer = MiragePalette.CardSurface,
    surfaceContainerHigh = MiragePalette.SurfaceElevated,
    onSecondary = Color(0xFF032B1E),
    tertiary = MiragePalette.Connecting,
    background = MiragePalette.Background,
    onBackground = MiragePalette.TextPrimary,
    surface = MiragePalette.CardSurface,
    onSurface = MiragePalette.TextPrimary,
    surfaceVariant = MiragePalette.SurfaceElevated,
    onSurfaceVariant = MiragePalette.TextSecondary,
    outline = MiragePalette.CardBorder,
    outlineVariant = MiragePalette.BorderSubtle,
    error = MiragePalette.Error,
    errorContainer = MiragePalette.ErrorContainer,
    onErrorContainer = MiragePalette.OnErrorContainer,
)

private val MirageShapes = Shapes(
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(20.dp),
)

@Composable
fun MirageTheme(
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = MirageDarkColors,
        shapes = MirageShapes,
        content = content,
    )
}
