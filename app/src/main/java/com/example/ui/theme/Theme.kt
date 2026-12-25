package com.example.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import com.example.domain.model.AppThemeMode

@Immutable
data class NovaSemanticColors(
    val warning: Color,
    val warningContainer: Color,
    val success: Color,
    val successContainer: Color,
    val surfaceElevated: Color,
    val outlineSubtle: Color
)

private val DarkSemanticColors = NovaSemanticColors(
    warning = NovaWarning,
    warningContainer = NovaWarningContainer,
    success = NovaSuccess,
    successContainer = NovaSuccessContainer,
    surfaceElevated = NovaSurfaceElevated,
    outlineSubtle = NovaOutlineSubtle
)

private val LightSemanticColors = NovaSemanticColors(
    warning = Color(0xFF9A650C),
    warningContainer = Color(0xFFFFF0D4),
    success = Color(0xFF0E7A55),
    successContainer = Color(0xFFD6F5E8),
    surfaceElevated = Color(0xFFF0F4F8),
    outlineSubtle = Color(0xFFDCE5EE)
)

val LocalNovaColors = staticCompositionLocalOf { DarkSemanticColors }

private val NovaObsidianColorScheme = darkColorScheme(
    primary = NovaAccentPrimary,
    onPrimary = NovaOnAccentPrimary,
    primaryContainer = NovaAccentPrimaryContainer,
    onPrimaryContainer = NovaAccentPrimary,
    secondary = NovaAccentSecondary,
    onSecondary = NovaOnAccentSecondary,
    secondaryContainer = NovaAccentSecondaryContainer,
    onSecondaryContainer = NovaTextPrimary,
    tertiary = NovaWarning,
    onTertiary = Color(0xFF261800),
    tertiaryContainer = NovaWarningContainer,
    onTertiaryContainer = NovaWarning,
    background = NovaBackground,
    onBackground = NovaTextPrimary,
    surface = NovaSurface,
    onSurface = NovaTextPrimary,
    surfaceVariant = NovaSurfaceSecondary,
    onSurfaceVariant = NovaTextSecondary,
    surfaceContainerLowest = NovaBackground,
    surfaceContainerLow = NovaSurface,
    surfaceContainer = NovaSurfaceSecondary,
    surfaceContainerHigh = NovaSurfaceElevated,
    surfaceContainerHighest = Color(0xFF223340),
    outline = NovaOutline,
    outlineVariant = NovaOutlineSubtle,
    error = NovaError,
    onError = Color(0xFF2C080E),
    errorContainer = NovaErrorContainer,
    onErrorContainer = NovaError
)

private val NovaMidnightSlateColorScheme = NovaObsidianColorScheme.copy(
    background = SlateBackground,
    surface = SlateSurface,
    surfaceVariant = SlateSurfaceSecondary,
    surfaceContainerLowest = SlateBackground,
    surfaceContainerLow = SlateSurface,
    surfaceContainer = SlateSurfaceSecondary
)

private val NovaLightColorScheme = lightColorScheme(
    primary = LightAccentPrimary,
    onPrimary = Color.White,
    primaryContainer = LightAccentContainer,
    onPrimaryContainer = Color(0xFF06423C),
    secondary = Color(0xFF47647A),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFDAE6F0),
    onSecondaryContainer = Color(0xFF162C3C),
    background = LightBackground,
    onBackground = LightTextPrimary,
    surface = LightSurface,
    onSurface = LightTextPrimary,
    surfaceVariant = LightSurfaceSecondary,
    onSurfaceVariant = LightTextSecondary,
    surfaceContainerLowest = LightBackground,
    surfaceContainerLow = LightSurface,
    surfaceContainer = LightSurfaceSecondary,
    surfaceContainerHigh = Color(0xFFDDE7F0),
    outline = LightOutline,
    outlineVariant = Color(0xFFDCE5EE),
    error = Color(0xFFC43A43),
    onError = Color.White,
    errorContainer = Color(0xFFFFDFE2),
    onErrorContainer = Color(0xFF6B131A)
)

val NovaShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(26.dp)
)

@Composable
fun NovaTheme(
    themeMode: AppThemeMode = AppThemeMode.OBSIDIAN_DARK,
    content: @Composable () -> Unit
) {
    val isDark = when (themeMode) {
        AppThemeMode.OBSIDIAN_DARK -> true
        AppThemeMode.MIDNIGHT_SLATE -> true
        AppThemeMode.LIGHT -> false
        AppThemeMode.SYSTEM -> isSystemInDarkTheme()
    }

    val colorScheme = when (themeMode) {
        AppThemeMode.OBSIDIAN_DARK -> NovaObsidianColorScheme
        AppThemeMode.MIDNIGHT_SLATE -> NovaMidnightSlateColorScheme
        AppThemeMode.LIGHT -> NovaLightColorScheme
        AppThemeMode.SYSTEM -> if (isDark) NovaObsidianColorScheme else NovaLightColorScheme
    }

    val semanticColors = if (isDark) DarkSemanticColors else LightSemanticColors

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window
            if (window != null) {
                val controller = WindowCompat.getInsetsController(window, view)
                controller.isAppearanceLightStatusBars = !isDark
                controller.isAppearanceLightNavigationBars = !isDark
            }
        }
    }

    CompositionLocalProvider(LocalNovaColors provides semanticColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = NovaTypography,
            shapes = NovaShapes,
            content = content
        )
    }
}

object NovaThemeExtras {
    val colors: NovaSemanticColors
        @Composable get() = LocalNovaColors.current
}
