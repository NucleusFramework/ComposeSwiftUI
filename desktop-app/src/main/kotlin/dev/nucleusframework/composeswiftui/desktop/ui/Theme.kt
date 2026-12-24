package dev.nucleusframework.composeswiftui.desktop.ui

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color

object StudioTheme {
    val Accent = Color(0xFF4F9CF9)
    val AccentMuted = Color(0xFF2563EB)
    val Success = Color(0xFF34D399)
    val Warning = Color(0xFFFBBF24)
    val Danger = Color(0xFFF87171)

    // High-contrast dark palette with clear layer separation (canvas < panel < card < chip/input).
    private val DarkColors = darkColorScheme(
        primary = Color(0xFF7CB8FF),
        onPrimary = Color(0xFF071A33),
        primaryContainer = Color(0xFF1F3B61),
        onPrimaryContainer = Color(0xFFE6F1FF),
        secondary = Color(0xFFBAC4D4),
        onSecondary = Color(0xFF10151E),
        secondaryContainer = Color(0xFF2A3240),
        onSecondaryContainer = Color(0xFFE8EDF5),
        tertiary = Color(0xFF5EEAD4),
        onTertiary = Color(0xFF042F2E),
        background = Color(0xFF11141A),
        onBackground = Color(0xFFF3F5F8),
        surface = Color(0xFF1A1F28),
        onSurface = Color(0xFFF3F5F8),
        surfaceVariant = Color(0xFF272E3B),
        onSurfaceVariant = Color(0xFFBFC8D6),
        surfaceContainerLowest = Color(0xFF0E1117),
        surfaceContainerLow = Color(0xFF161B23),
        surfaceContainer = Color(0xFF1D232E),
        surfaceContainerHigh = Color(0xFF252C38),
        surfaceContainerHighest = Color(0xFF2E3645),
        outline = Color(0xFF475266),
        outlineVariant = Color(0xFF323B4B),
        error = Color(0xFFFF7A7A),
        onError = Color(0xFF2D0606),
        errorContainer = Color(0xFF4A1B1E),
        onErrorContainer = Color(0xFFFFD6D6),
    )

    private val LightColors = lightColorScheme(
        primary = Color(0xFF2563EB),
        onPrimary = Color.White,
        primaryContainer = Color(0xFFDBEAFE),
        onPrimaryContainer = Color(0xFF1E3A8A),
        secondary = Color(0xFF475569),
        onSecondary = Color.White,
        secondaryContainer = Color(0xFFE2E8F0),
        onSecondaryContainer = Color(0xFF0F172A),
        background = Color(0xFFF4F6F9),
        onBackground = Color(0xFF111827),
        surface = Color.White,
        onSurface = Color(0xFF111827),
        surfaceVariant = Color(0xFFE8ECF2),
        onSurfaceVariant = Color(0xFF3F4A59),
        surfaceContainerLowest = Color.White,
        surfaceContainerLow = Color(0xFFF8FAFC),
        surfaceContainer = Color(0xFFF1F4F8),
        surfaceContainerHigh = Color(0xFFEAEFF5),
        surfaceContainerHighest = Color(0xFFE2E8F0),
        outline = Color(0xFFB8C2D1),
        outlineVariant = Color(0xFFD9E0EA),
        error = Color(0xFFDC2626),
        onError = Color.White,
        errorContainer = Color(0xFFFEE2E2),
        onErrorContainer = Color(0xFF7F1D1D),
    )

    fun colorScheme(dark: Boolean): ColorScheme = if (dark) DarkColors else LightColors
}
