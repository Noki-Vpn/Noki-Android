package com.noki.vpn.ui

import androidx.compose.ui.unit.dp
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import com.noki.vpn.R
import com.noki.vpn.data.AccentPalette

internal val NokiTextPrimary = Color(0xFFF4FBFF)
internal val NokiTextSecondary = Color(0xFFC6CDCA)
internal val NokiTextMuted = Color(0xFFB4BCB9)
internal val NokiBgBase = Color(0xFF141414)
internal val NokiBgLighter = Color(0xFF252625)
internal val NokiSimplePanel = Color(0xFF262626)
internal val NokiBgSoft = Color(0xFF2D2E2D)
internal val NokiAccentPrimary = Color(AccentPalette.GREEN.argb)
internal val NokiSegmentTrack = Color(0xFF1B1D1C)
internal val NokiOnAccent = Color.White
// Hairlines separate content. Interactive outlines must remain visible on frosted glass.
internal val NokiStroke = Color(0xFF414644)
internal val NokiControlOutline = Color(0xFF939F9C)
internal val NokiControlSelected = NokiAccentPrimary.copy(alpha = .14f)
internal val NokiError = Color(0xFFFFA1A1)
internal val NokiPanoramaBlur = 16.dp
internal val NokiPanoramaShade = NokiBgBase.copy(alpha = .63f)
internal val NokiGlassTint = Color(0x26878787)
internal val NokiGlassStroke = Color(0x10FFFFFF)

internal fun nokiActionFill(primary: Boolean, enabled: Boolean, danger: Boolean = false): Color = when {
    !enabled -> NokiBgSoft
    danger -> NokiError.copy(alpha = .14f)
    primary -> NokiAccentPrimary
    else -> NokiBgSoft
}

internal fun nokiActionText(primary: Boolean, enabled: Boolean, danger: Boolean = false): Color = when {
    !enabled -> NokiTextMuted
    danger -> NokiError
    primary -> NokiOnAccent
    else -> NokiTextPrimary
}

internal val ManropeFontFamily = FontFamily(
    Font(R.font.manrope_regular, FontWeight.Normal),
    Font(R.font.manrope_medium, FontWeight.Medium),
    Font(R.font.manrope_semibold, FontWeight.SemiBold),
    Font(R.font.manrope_bold, FontWeight.Bold),
)

private val NokiTypography = Typography().run {
    copy(
        displayLarge = displayLarge.copy(fontFamily = ManropeFontFamily),
        displayMedium = displayMedium.copy(fontFamily = ManropeFontFamily),
        displaySmall = displaySmall.copy(fontFamily = ManropeFontFamily),
        headlineLarge = headlineLarge.copy(fontFamily = ManropeFontFamily),
        headlineMedium = headlineMedium.copy(fontFamily = ManropeFontFamily),
        headlineSmall = headlineSmall.copy(fontFamily = ManropeFontFamily),
        titleLarge = titleLarge.copy(fontFamily = ManropeFontFamily),
        titleMedium = titleMedium.copy(fontFamily = ManropeFontFamily),
        titleSmall = titleSmall.copy(fontFamily = ManropeFontFamily),
        bodyLarge = bodyLarge.copy(fontFamily = ManropeFontFamily),
        bodyMedium = bodyMedium.copy(fontFamily = ManropeFontFamily),
        bodySmall = bodySmall.copy(fontFamily = ManropeFontFamily),
        labelLarge = labelLarge.copy(fontFamily = ManropeFontFamily),
        labelMedium = labelMedium.copy(fontFamily = ManropeFontFamily),
        labelSmall = labelSmall.copy(fontFamily = ManropeFontFamily),
    )
}

@Composable
fun NokiTheme(
    accentPalette: AccentPalette = AccentPalette.GREEN,
    content: @Composable () -> Unit,
) {
    val scheme = darkScheme(Color(accentPalette.argb))
    val currentDensity = LocalDensity.current
    val configuration = LocalConfiguration.current
    val typographyScale = if (configuration.isNokiTv) 1f else minOf(
        configuration.screenWidthDp / 412f,
        configuration.screenHeightDp / 917f,
    ).coerceIn(0.84f, 1f)
    val typography = NokiTypography.scaled(typographyScale)
    CompositionLocalProvider(
        LocalDensity provides if (configuration.tvLayoutScale == 1f) currentDensity else Density(
            density = currentDensity.density * configuration.tvLayoutScale,
            fontScale = currentDensity.fontScale,
        ),
    ) {
        MaterialTheme(
            colorScheme = scheme,
            typography = typography,
        ) {
            ProvideTextStyle(value = typography.bodyMedium) {
                NokiModalHost(content)
            }
        }
    }
}

private fun Typography.scaled(scale: Float): Typography {
    return copy(
        displayLarge = displayLarge.scaled(scale),
        displayMedium = displayMedium.scaled(scale),
        displaySmall = displaySmall.scaled(scale),
        headlineLarge = headlineLarge.scaled(scale),
        headlineMedium = headlineMedium.scaled(scale),
        headlineSmall = headlineSmall.scaled(scale),
        titleLarge = titleLarge.scaled(scale),
        titleMedium = titleMedium.scaled(scale),
        titleSmall = titleSmall.scaled(scale),
        bodyLarge = bodyLarge.scaled(scale),
        bodyMedium = bodyMedium.scaled(scale),
        bodySmall = bodySmall.scaled(scale),
        labelLarge = labelLarge.scaled(scale),
        labelMedium = labelMedium.scaled(scale),
        labelSmall = labelSmall.scaled(scale),
    )
}

private fun TextStyle.scaled(scale: Float): TextStyle {
    return copy(
        fontSize = fontSize.scaled(scale),
        lineHeight = lineHeight.scaled(scale),
        letterSpacing = letterSpacing.scaled(scale),
    )
}

private fun TextUnit.scaled(scale: Float): TextUnit {
    return if (this == TextUnit.Unspecified) this else (value * scale).sp
}

private fun darkScheme(accent: Color): ColorScheme {
    return darkColorScheme(
        primary = accent,
        onPrimary = NokiOnAccent,
        secondary = NokiAccentPrimary,
        onSecondary = NokiOnAccent,
        tertiary = NokiAccentPrimary,
        onTertiary = NokiOnAccent,
        background = NokiBgBase,
        onBackground = NokiTextPrimary,
        surface = NokiBgLighter,
        onSurface = NokiTextPrimary,
        surfaceVariant = NokiBgSoft,
        onSurfaceVariant = NokiTextSecondary,
        outline = NokiControlOutline,
        outlineVariant = NokiStroke,
        error = NokiError,
        onError = NokiBgBase,
    )
}
