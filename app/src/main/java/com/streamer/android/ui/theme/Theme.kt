package com.streamer.android.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val StreamerDarkColorScheme = darkColorScheme(
    primary = CrimsonAccent,
    onPrimary = OnCrimson,
    primaryContainer = CrimsonContainer,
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
    outlineVariant = CinemaOutline.copy(alpha = 0.5f),
    error = CrimsonAccent,
    onError = OnCrimson
)

val StreamerShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(20.dp),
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
