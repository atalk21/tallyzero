package com.tallyzero.app.core.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val LightColors = lightColorScheme(
    primary = LightSpruce,
    onPrimary = Color.White,
    primaryContainer = LightSpruceContainer,
    onPrimaryContainer = LightOnSpruceContainer,
    secondary = LightTerracotta,
    onSecondary = Color.White,
    secondaryContainer = LightTerracottaContainer,
    onSecondaryContainer = LightTerracotta,
    background = LightPaper,
    onBackground = LightInk,
    surface = LightSurface,
    onSurface = LightInk,
    surfaceVariant = LightSurfaceVariant,
    onSurfaceVariant = LightStoneMuted,
    outline = LightBorderWarm,
    outlineVariant = LightBorderWarm,
    error = LightCrimson,
    onError = Color.White,
    errorContainer = LightCrimsonContainer,
    onErrorContainer = LightCrimson,
)

private val DarkColors = darkColorScheme(
    primary = DarkTeal,
    onPrimary = DarkOnTeal,
    primaryContainer = DarkTealContainer,
    onPrimaryContainer = DarkOnTealContainer,
    secondary = DarkAmber,
    onSecondary = DarkPaper,
    secondaryContainer = DarkAmberContainer,
    onSecondaryContainer = DarkAmber,
    background = DarkPaper,
    onBackground = DarkInk,
    surface = DarkSurface,
    onSurface = DarkInk,
    surfaceVariant = DarkSurfaceVariant,
    onSurfaceVariant = DarkMuted,
    outline = DarkBorderSlate,
    outlineVariant = DarkBorderSlate,
    error = DarkCoral,
    onError = DarkPaper,
    errorContainer = DarkCoralContainer,
    onErrorContainer = DarkCoral,
)

@Composable
fun TallyZeroTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    content: @Composable () -> Unit,
) {
    val darkTheme = when (themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }

    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        typography = TallyZeroTypography,
        content = content,
    )
}
