package io.vocaguard.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance

private val DarkColorScheme = darkColorScheme(
    primary              = TealPrimary,
    onPrimary            = NavyDark,
    primaryContainer     = NavyMedium,
    onPrimaryContainer   = TealLight,
    secondary            = TealLight,
    onSecondary          = NavyDark,
    secondaryContainer   = NavyLight,
    onSecondaryContainer = TealLight,
    tertiary             = SuccessGreen,
    onTertiary           = NavyDark,
    tertiaryContainer    = Color(0xFF0D2E1C),
    onTertiaryContainer  = SuccessGreen,
    background           = NavyDark,
    onBackground         = Color.White,
    surface              = NavyMedium,
    onSurface            = Color.White,
    surfaceVariant       = NavyLight,
    onSurfaceVariant     = TealLight,
    error                = AlertRed,
    onError              = Color.White,
    errorContainer       = Color(0xFF3D1212),
    onErrorContainer     = Color(0xFFFF8A80),
)

private val LightColorScheme = lightColorScheme(
    primary              = TealDark,
    onPrimary            = Color.White,
    primaryContainer     = TealLight,
    onPrimaryContainer   = NavyDark,
    secondary            = NavyMedium,
    onSecondary          = Color.White,
    secondaryContainer   = Color(0xFFCAF0F8),
    onSecondaryContainer = NavyDark,
    tertiary             = Color(0xFF1B7A4E),
    onTertiary           = Color.White,
    tertiaryContainer    = Color(0xFFB8F0D4),
    onTertiaryContainer  = Color(0xFF0A2E1C),
    background           = SurfaceGray,
    onBackground         = NavyDark,
    surface              = Color.White,
    onSurface            = NavyDark,
    surfaceVariant       = Color(0xFFE8F4F8),
    onSurfaceVariant     = NavyLight,
    error                = AlertRed,
    onError              = Color.White,
    errorContainer       = Color(0xFFFFDAD6),
    onErrorContainer     = Color(0xFF410002),
)

/**
 * Light mode for older eyes (2026-12-15 feedback: pale-blue boxes on a near-white page
 * were hard to read). White cards on a clearly grey page, near-black text, no pale
 * cyan fills; the highlighted box is solid navy with white text. Used for setup
 * always and for the whole app in Senior Mode. Dark mode already has strong contrast.
 */
private val HighContrastLightScheme = LightColorScheme.copy(
    primary              = Color(0xFF005B8F),   // darker than TealDark: ~7:1 on white
    primaryContainer     = NavyMedium,
    onPrimaryContainer   = Color.White,
    secondaryContainer   = Color.White,
    onSecondaryContainer = NavyDark,
    background           = Color(0xFFE9EDF2),
    onBackground         = NavyDark,
    surface              = Color.White,
    onSurface            = NavyDark,
    surfaceVariant       = Color.White,
    onSurfaceVariant     = NavyDark,
    outline              = NavyLight,
    outlineVariant       = Color(0xFF7D8B9C),
)

/** Senior Mode, whole app: same, but the highlight colour stays light (neutral grey,
 *  not cyan) because other screens draw it see-through behind dark text. */
private val SeniorLightScheme = HighContrastLightScheme.copy(
    primaryContainer   = Color(0xFFDCE3EA),
    onPrimaryContainer = NavyDark,
)

/** Setup screens: high-contrast colours, and body text one size up unless Senior Mode
 *  (already large). Leaves dark mode as it is. */
@Composable
fun HighContrastLight(seniorMode: Boolean, content: @Composable () -> Unit) {
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val t = MaterialTheme.typography
    MaterialTheme(
        colorScheme = if (dark) MaterialTheme.colorScheme else HighContrastLightScheme,
        typography = if (seniorMode) t else t.copy(bodySmall = t.bodyMedium, bodyMedium = t.bodyLarge),
        content = content
    )
}

@Composable
fun VocaGuardTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    seniorMode: Boolean = false,
    content: @Composable () -> Unit
) {
    val colorScheme = when {
        darkTheme  -> DarkColorScheme
        seniorMode -> SeniorLightScheme
        else       -> LightColorScheme
    }
    val typography = if (seniorMode) SeniorTypography else Typography

    MaterialTheme(
        colorScheme = colorScheme,
        typography = typography,
        content = content
    )
}
