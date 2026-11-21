package com.streamer.android.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val StreamerDarkColorScheme = darkColorScheme(
    primary = CinemaIndigo,
    onPrimary = OnCinemaIndigo,
    primaryContainer = CinemaIndigoContainer,
    onPrimaryContainer = PearlText,
    secondary = CyanAccent,
    onSecondary = OnCyan,
    secondaryContainer = CyanContainer,
    onSecondaryContainer = PearlText,
    tertiary = GoldRating,
    onTertiary = ObsidianBg,
    background = ObsidianBg,
    onBackground = PearlText,
    surface = CinemaSurface,
    onSurface = PearlText,
    surfaceVariant = CinemaSurfaceVariant,
    onSurfaceVariant = SlateText,
    surfaceContainerLow = CinemaSurface,
    surfaceContainer = CinemaSurfaceVariant,
    surfaceContainerHigh = CinemaElevated,
    outline = CinemaOutline,
    outlineVariant = GlassBorder,
    error = CrimsonError,
    onError = OnCinemaIndigo
)

val StreamerShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun StreamerTheme(
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = StreamerDarkColorScheme,
        typography = StreamerTypography,
        shapes = StreamerShapes,
        content = content
    )
}
