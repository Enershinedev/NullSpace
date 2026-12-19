package com.mirage.vpn.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

object MiragePalette {
    // Layer 0: Deep obsidian screen background
    val Background = Color(0xFF070A0F)

    // Layer 1: Subscription headers & elevated settings cards
    val CardSurface = Color(0xFF131B26)
    val SubscriptionCollapsed = Color(0xFF101721)
    val SurfaceElevated = Color(0xFF1A2535)
    val CardBorder = Color(0xFF28384D)
    val BorderSubtle = Color(0xFF1A2433)

    // Layer 2: Nested server cards inside subscriptions
    val ServerSurface = Color(0xFF0C121B)
    val ServerSelectedSurface = Color(0xFF112234)
    val ServerBorder = Color(0xFF1B2738)

    // Typography hierarchy
    val TextPrimary = Color(0xFFF3F6FA)
    val TextSecondary = Color(0xFF94A3B8)
    val TextMuted = Color(0xFF64748B)

    // Semantic accents
    val Primary = Color(0xFF38BDF8)
    val AccentViolet = Color(0xFF818CF8)
    val Connected = Color(0xFF10B981)
    val Connecting = Color(0xFFF59E0B)
    val WarningOrange = Color(0xFFF97316)
    val FavoriteGold = Color(0xFFFBBF24)
    val Disconnected = Color(0xFF64748B)
    val Error = Color(0xFFEF4444)
    val ErrorContainer = Color(0xFF3B1219)
    val OnErrorContainer = Color(0xFFFECACA)
}

private val MirageDarkColors = darkColorScheme(
    primary = MiragePalette.Primary,
    onPrimary = Color(0xFF062133),
    primaryContainer = Color(0xFF0E2F44),
    onPrimaryContainer = Color(0xFFBAE6FD),
    secondary = MiragePalette.Connected,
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
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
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
