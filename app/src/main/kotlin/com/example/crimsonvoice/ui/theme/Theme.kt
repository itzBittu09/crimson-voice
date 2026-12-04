package com.example.crimsonvoice.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable

private val DarkColorScheme = darkColorScheme(
    primary = CrimsonPrimary,
    onPrimary = CrimsonOnPrimary,
    primaryContainer = CrimsonPrimaryContainer,
    onPrimaryContainer = StudioOnSurface,
    secondary = CrimsonSecondary,
    tertiary = CrimsonTertiary,
    background = StudioBackground,
    surface = StudioSurface,
    surfaceVariant = StudioSurfaceVariant,
    onBackground = StudioOnSurface,
    onSurface = StudioOnSurface,
    onSurfaceVariant = StudioOnSurfaceMuted,
    outline = StudioOutline,
)

private val LightColorScheme = lightColorScheme(
    primary = CrimsonLightPrimary,
    onPrimary = CrimsonOnPrimary,
    primaryContainer = CrimsonLightContainer,
    secondary = CrimsonPrimary,
    tertiary = CrimsonTertiary,
    background = LightBackground,
    surface = LightSurface,
)

@Composable
fun CrimsonVoiceTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme
    MaterialTheme(
        colorScheme = colorScheme,
        typography = Typography,
        content = content,
    )
}
