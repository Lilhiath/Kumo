package com.example.tuio.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/** Kumo always uses the dark theme: more discreet and consistent with a privacy-oriented app. */
private val TuIoColors = darkColorScheme(
    primary = Accent,
    onPrimary = Color(0xFF0B141A),
    primaryContainer = AccentDark,
    onPrimaryContainer = TextPrimary,
    secondary = Accent,
    onSecondary = Color(0xFF0B141A),
    secondaryContainer = Color(0xFF1D3A33),
    onSecondaryContainer = TextPrimary,
    tertiary = Tick,
    tertiaryContainer = Color(0xFF203A47),
    onTertiaryContainer = TextPrimary,
    background = SurfaceColor,
    onBackground = TextPrimary,
    surface = SurfaceColor,
    onSurface = TextPrimary,
    surfaceVariant = Bar,
    onSurfaceVariant = TextSecondary,
    surfaceContainerLowest = ChatBackground,
    surfaceContainerLow = SurfaceColor,
    surfaceContainer = Bar,
    surfaceContainerHigh = Bar,
    surfaceContainerHighest = Color(0xFF2A3942),
    outline = Color(0xFF3B4A54),
    outlineVariant = Divider,
    error = Danger,
    errorContainer = Color(0xFF3D1F24),
    onErrorContainer = Color(0xFFFFB4BC),
)

@Composable
fun TuIoTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = TuIoColors, typography = Typography, content = content)
}
