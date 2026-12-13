package com.example.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

private val VeloDarkColorScheme = darkColorScheme(
    primary = VeloCoral,
    onPrimary = Color.White,
    primaryContainer = VeloCoralContainerDark,
    onPrimaryContainer = Color(0xFFFFDAD6),
    secondary = VeloMint,
    onSecondary = Color(0xFF00201C),
    secondaryContainer = VeloMintContainerDark,
    onSecondaryContainer = Color(0xFFA5F3E9),
    background = ObsidianBg,
    onBackground = ObsidianTextPrimary,
    surface = ObsidianSurface,
    onSurface = ObsidianTextPrimary,
    surfaceVariant = ObsidianSurfaceHigh,
    onSurfaceVariant = ObsidianTextSecondary,
    surfaceContainerLow = ObsidianSurface,
    surfaceContainer = ObsidianSurfaceHigh,
    surfaceContainerHigh = Color(0xFF222732),
    outline = ObsidianOutline,
    outlineVariant = Color(0xFF222732),
    error = Color(0xFFFF6B6B),
    onError = Color(0xFF3A0000),
)

private val VeloLightColorScheme = lightColorScheme(
    primary = VeloCoralDark,
    onPrimary = Color.White,
    primaryContainer = VeloCoralContainerLight,
    onPrimaryContainer = Color(0xFF410002),
    secondary = VeloMintDark,
    onSecondary = Color.White,
    secondaryContainer = VeloMintContainerLight,
    onSecondaryContainer = Color(0xFF00201C),
    background = AlabasterBg,
    onBackground = AlabasterTextPrimary,
    surface = AlabasterSurface,
    onSurface = AlabasterTextPrimary,
    surfaceVariant = AlabasterSurfaceHigh,
    onSurfaceVariant = AlabasterTextSecondary,
    surfaceContainerLow = AlabasterSurface,
    surfaceContainer = AlabasterSurfaceHigh,
    surfaceContainerHigh = Color(0xFFE3E7EE),
    outline = AlabasterOutline,
    outlineVariant = Color(0xFFE4E8EF),
    error = Color(0xFFBA1A1A),
    onError = Color.White,
)

val VeloShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

@Composable
fun VeloTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val colorScheme = if (darkTheme) VeloDarkColorScheme else VeloLightColorScheme

    MaterialTheme(
        colorScheme = colorScheme,
        typography = VeloTypography,
        shapes = VeloShapes,
        content = content,
    )
}
