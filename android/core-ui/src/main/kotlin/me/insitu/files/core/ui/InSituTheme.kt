package me.insitu.files.core.ui

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext

val LocalInSituSemanticColors = staticCompositionLocalOf<InSituSemanticColors> { LightSemanticColors }

private val LightColorScheme = lightColorScheme(
    primary = InSituBrandColors.LightPrimary,
    onPrimary = InSituBrandColors.LightOnPrimary,
    primaryContainer = InSituBrandColors.LightPrimaryContainer,
    onPrimaryContainer = InSituBrandColors.LightOnPrimaryContainer,
    secondaryContainer = InSituBrandColors.LightSecondaryContainer,
    surface = InSituBrandColors.LightSurface,
    surfaceContainerLow = InSituBrandColors.LightSurfaceContainerLow,
    surfaceContainer = InSituBrandColors.LightSurfaceContainer,
    onSurface = InSituBrandColors.LightOnSurface,
    onSurfaceVariant = InSituBrandColors.LightOnSurfaceVariant,
    outline = InSituBrandColors.LightOutline,
    outlineVariant = InSituBrandColors.LightOutlineVariant,
    scrim = InSituBrandColors.LightScrim,
    error = LightSemanticColors.irreversible.foreground,
    onError = InSituBrandColors.LightOnPrimary,
    errorContainer = LightSemanticColors.irreversible.container,
    onErrorContainer = LightSemanticColors.irreversible.onContainer
)

private val DarkColorScheme = darkColorScheme(
    primary = InSituBrandColors.DarkPrimary,
    onPrimary = InSituBrandColors.DarkOnPrimary,
    primaryContainer = InSituBrandColors.DarkPrimaryContainer,
    onPrimaryContainer = InSituBrandColors.DarkOnPrimaryContainer,
    secondaryContainer = InSituBrandColors.DarkSecondaryContainer,
    surface = InSituBrandColors.DarkSurface,
    surfaceContainerLow = InSituBrandColors.DarkSurfaceContainerLow,
    surfaceContainer = InSituBrandColors.DarkSurfaceContainer,
    onSurface = InSituBrandColors.DarkOnSurface,
    onSurfaceVariant = InSituBrandColors.DarkOnSurfaceVariant,
    outline = InSituBrandColors.DarkOutline,
    outlineVariant = InSituBrandColors.DarkOutlineVariant,
    scrim = InSituBrandColors.DarkScrim,
    error = DarkSemanticColors.irreversible.foreground,
    onError = DarkSemanticColors.irreversible.onContainer,
    errorContainer = DarkSemanticColors.irreversible.container,
    onErrorContainer = DarkSemanticColors.irreversible.onContainer
)

/**
 * Dynamic color overlay restricted to primary family + secondaryContainer only.
 * outlineVariant, error/danger and all semantic colors stay static.
 */
private fun ColorScheme.overlayDynamicPrimaryOnly(dynamic: ColorScheme): ColorScheme = copy(
    primary = dynamic.primary,
    onPrimary = dynamic.onPrimary,
    primaryContainer = dynamic.primaryContainer,
    onPrimaryContainer = dynamic.onPrimaryContainer,
    secondaryContainer = dynamic.secondaryContainer
)

@Immutable
object InSituTheme {
    val semanticColors: InSituSemanticColors
        @Composable
        @ReadOnlyComposable
        get() = LocalInSituSemanticColors.current
}

@Composable
fun InSituTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = false,
    highContrastText: Boolean = false,
    content: @Composable () -> Unit
) {
    val baseScheme = if (darkTheme) DarkColorScheme else LightColorScheme
    val useDynamic = dynamicColor && !highContrastText && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val colorScheme = if (useDynamic) {
        val context = LocalContext.current
        val dynamicScheme = if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        baseScheme.overlayDynamicPrimaryOnly(dynamicScheme)
    } else {
        baseScheme
    }
    val semanticColors = if (darkTheme) DarkSemanticColors else LightSemanticColors
    CompositionLocalProvider(LocalInSituSemanticColors provides semanticColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            content = content
        )
    }
}
