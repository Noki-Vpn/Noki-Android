package com.noki.vpn.ui

import androidx.compose.foundation.clickable
import androidx.compose.ui.graphics.Shape
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import com.styropyr0.prismal.sources.PrismalGlassLayer

@Composable
internal fun AuthSecondaryButton(
    text: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    containerColor: Color = NokiBgLighter,
    contentColor: Color = NokiTextPrimary,
    textFontSize: TextUnit = authSp(14f),
    shape: Shape = NokiUiKitPolicy.actionShape,
    backdrop: PrismalGlassLayer? = null,
    liveGlassEnabled: Boolean = false,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val clickAnimator = rememberAuthButtonClickAnimator()
    Box(
        modifier = modifier
            .nokiGlassSurface(
                shape = shape,
                backdrop = backdrop,
                liveGlassEnabled = liveGlassEnabled,
                surfaceColor = authButtonSurfaceColor(containerColor),
                layerBlock = {
                    scaleX = clickAnimator.scale.value
                    scaleY = clickAnimator.scale.value
                },
            )
            .nokiFocus(shape).clickable(
                enabled = enabled,
                interactionSource = interactionSource,
                indication = null,
                onClick = { clickAnimator.runClickAnimation(then = onClick) },
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            color = if (enabled) contentColor else NokiTextMuted,
            style = TextStyle(
                fontSize = textFontSize,
                lineHeight = textFontSize,
                fontFamily = ManropeFontFamily,
                fontWeight = FontWeight.Normal,
                letterSpacing = authSp(0.14f),
                textAlign = TextAlign.Center,
                platformStyle = PlatformTextStyle(includeFontPadding = false),
            ),
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
internal fun AuthPrimaryButton(
    text: String,
    loading: Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    textFontSize: TextUnit? = authSp(16f),
    textFontWeight: FontWeight = FontWeight.Medium,
    useCommonButtonTextStyle: Boolean = true,
    shape: Shape = NokiUiKitPolicy.actionShape,
    backdrop: PrismalGlassLayer? = null,
    liveGlassEnabled: Boolean = false,
    onClick: () -> Unit,
) {
    val metrics = nokiAdaptiveMetrics(LocalConfiguration.current.screenWidthDp.dp)
    val buttonTextSize = textFontSize ?: authSp(20f)
    val buttonLineHeight = textFontSize ?: authSp(20f)
    val backgroundColor = nokiActionFill(primary = true, enabled = enabled || loading)
    val textColor = nokiActionText(primary = true, enabled = enabled || loading)
    val interactionSource = remember { MutableInteractionSource() }
    val clickAnimator = rememberAuthButtonClickAnimator()

    Box(
        modifier = modifier
            .nokiGlassSurface(
                shape = shape,
                backdrop = backdrop,
                liveGlassEnabled = liveGlassEnabled,
                surfaceColor = authButtonSurfaceColor(backgroundColor),
                layerBlock = {
                    scaleX = clickAnimator.scale.value
                    scaleY = clickAnimator.scale.value
                },
            )
            .nokiFocus(shape).clickable(
                enabled = enabled && !loading,
                interactionSource = interactionSource,
                indication = null,
                onClick = {
                    clickAnimator.runClickAnimation(
                        enabled = enabled && !loading,
                        then = onClick,
                    )
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (loading) {
            CircularProgressIndicator(
                modifier = Modifier.size(metrics.dp(22f)),
                strokeWidth = metrics.dp(2f),
                color = textColor,
            )
        } else {
            if (useCommonButtonTextStyle) {
                Text(
                    text = text,
                    color = textColor,
                    style = MaterialTheme.typography.labelLarge,
                    fontSize = textFontSize ?: TextUnit.Unspecified,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                )
            } else {
                Text(
                    text = text,
                    style = TextStyle(
                        color = textColor,
                        fontSize = buttonTextSize,
                        lineHeight = buttonLineHeight,
                        fontFamily = ManropeFontFamily,
                        fontWeight = textFontWeight,
                        letterSpacing = authSp(0.2f),
                        textAlign = TextAlign.Center,
                        platformStyle = PlatformTextStyle(includeFontPadding = false),
                    ),
                )
            }
        }
    }
}

@Composable
internal fun AuthInlineInfo(
    message: String?,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = message != null,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier,
    ) {
        Text(
            text = message.orEmpty(),
            modifier = Modifier.fillMaxWidth(),
            color = NokiTextSecondary,
            fontSize = authSp(11f),
            lineHeight = authSp(13f),
            fontFamily = ManropeFontFamily,
            fontWeight = FontWeight.Normal,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun AuthInlineError(
    error: String?,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = error != null,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier,
    ) {
        Text(
            text = error.orEmpty(),
            modifier = Modifier.fillMaxWidth(),
            color = NokiError,
            fontSize = authSp(11f),
            lineHeight = authSp(13f),
            fontFamily = ManropeFontFamily,
            fontWeight = FontWeight.Normal,
            textAlign = TextAlign.Start,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

internal const val AuthBgLighterButtonSurfaceAlpha = 0.6f

internal fun authButtonSurfaceColor(color: Color): Color {
    val alpha = if (color == NokiBgLighter) AuthBgLighterButtonSurfaceAlpha else 1f
    return color.copy(alpha = alpha)
}

@Composable
internal fun authSp(value: Float): TextUnit {
    val metrics = nokiAdaptiveMetrics(LocalConfiguration.current.screenWidthDp.dp)
    return with(LocalDensity.current) { metrics.dp(value).toSp() }
}
