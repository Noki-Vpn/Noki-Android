package com.noki.vpn.ui

import androidx.compose.runtime.compositionLocalOf
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import com.styropyr0.prismal.sources.PrismalGlassLayer
import com.styropyr0.prismal.drawPrismalGlass
import com.styropyr0.prismal.effects.prismalBlur
import com.styropyr0.prismal.effects.colorControls
import com.styropyr0.prismal.effects.prismalLens
import com.styropyr0.prismal.specular.PrismalSpecular
import com.styropyr0.prismal.depth.PrismalDepthInset
import com.styropyr0.prismal.depth.PrismalDepthShadow

// Window-local source for controls that don't need a separate capture layer.
internal val LocalNokiBackdrop = staticCompositionLocalOf<PrismalGlassLayer?> { null }
internal val LocalFrostedBackdrop = compositionLocalOf<PrismalGlassLayer?> { null }

internal object NokiSettingsActionGlassStyle {
    const val elevationDp: Float = 3f
    const val liveShadowAlpha: Float = 0.10f
    const val disabledShadowAlpha: Float = NokiUiKitPolicy.simpleSurfaceShadowAlpha
    const val highlightAlpha: Float = 0.10f
    const val saturation: Float = 1.02f
    const val contrast: Float = 1.01f
    const val brightness: Float = 0.01f

    val surfaceColor: Color
        get() = NokiGlassTint
}

internal fun glassSurfaceColor(
    color: Color,
    liveGlassEnabled: Boolean,
    simpleColor: Color = color,
): Color = when {
    liveGlassEnabled -> color
    simpleColor == NokiGlassTint || simpleColor.copy(alpha = 1f) == NokiBgLighter -> NokiSimplePanel
    else -> simpleColor.copy(alpha = 1f)
}

// Neutral controls that draw a flat fill instead of capturing their own backdrop.
@Composable
internal fun nokiPanelColor(glassColor: Color): Color =
    glassSurfaceColor(glassColor, liveGlassEnabled = LocalNokiBackdrop.current != null, simpleColor = NokiSimplePanel)

internal fun Modifier.nokiActionBackground(
    color: Color,
    shape: Shape = RectangleShape,
    alpha: Float = 1f,
): Modifier = background(color.copy(alpha = color.alpha * alpha), shape)

internal fun Modifier.nokiGlassSurface(
    shape: Shape,
    backdrop: PrismalGlassLayer?,
    nestedGlassSource: PrismalGlassLayer? = null,
    liveGlassEnabled: Boolean,
    scale: Float = 1f,
    elevationDp: Float = 10f,
    shadowAlpha: Float = if (liveGlassEnabled) 0.22f else NokiUiKitPolicy.simpleSurfaceShadowAlpha,
    highlightAlpha: Float = 0.10f,
    highlightWidthDp: Float = 0.5f,
    highlightBlurDp: Float = highlightWidthDp / 2f,
    plainHighlight: Boolean = false,
    saturation: Float = 1.02f,
    contrast: Float = 1.01f,
    brightness: Float = 0.01f,
    blurRadiusDp: Float = 12f,
    lensRadiusDp: Float = 3f,
    lensRefractionDp: Float = 2f,
    chromaticAberration: Boolean = false,
    innerShadowAlpha: Float = 0.24f,
    surfaceColor: Color = NokiGlassTint,
    simpleSurfaceColor: Color = surfaceColor,
    blurAndLensEnabled: Boolean = true,
    backdropShadowsEnabled: Boolean = true,
    dropShadowRadiusDp: Float? = null,
    layerBlock: (GraphicsLayerScope.() -> Unit)? = null,
): Modifier {
    // A solid action hides the backdrop. Keep its press animation without capturing the scene.
    if (surfaceColor == NokiAccentPrimary) {
        val layer = if (layerBlock != null) graphicsLayer(layerBlock) else this
        return layer.nokiActionBackground(surfaceColor, shape)
    }
    // Older Android versions cannot blur a RenderNode. Let the actual scene show through
    // a shaded surface instead of re-sampling it into a bright, opaque fallback layer.
    val useBackdrop = liveGlassEnabled && backdrop != null && Build.VERSION.SDK_INT >= 31
    return this
        .then(
            if (!useBackdrop && layerBlock != null) {
                Modifier.graphicsLayer(layerBlock)
            } else {
                Modifier
            },
        )
        .then(
            if (dropShadowRadiusDp != null) {
                Modifier.dropShadow(shape) {
                    radius = settingsDp(dropShadowRadiusDp, scale).toPx()
                    spread = 0f
                    offset = Offset(0f, settingsDp(1f, scale).toPx())
                    color = Color.Black.copy(alpha = shadowAlpha)
                }
            } else {
                Modifier.shadow(
                    elevation = settingsDp(elevationDp, scale),
                    shape = shape,
                    clip = false,
                    ambientColor = Color.Black.copy(alpha = shadowAlpha),
                    spotColor = Color.Black.copy(alpha = shadowAlpha),
                )
            },
        )
        .then(
            if (useBackdrop && backdrop != null) {
                Modifier.drawPrismalGlass(
                    backdrop = backdrop,
                    nestedGlassSource = nestedGlassSource,
                    shape = { shape },
                    effects = {
                        colorControls(
                            saturation = saturation,
                            contrast = contrast,
                            brightness = brightness,
                        )
                        if (blurAndLensEnabled) {
                            if (blurRadiusDp > 0f) {
                                prismalBlur(settingsDp(blurRadiusDp, scale).toPx())
                            }
                            if (Build.VERSION.SDK_INT >= 33 && (lensRadiusDp > 0f || lensRefractionDp > 0f)) {
                                prismalLens(
                                    settingsDp(lensRadiusDp, scale).toPx(),
                                    settingsDp(lensRefractionDp, scale).toPx(),
                                    chromaticAberration = if (chromaticAberration) 1f else 0f,
                                )
                            }
                        }
                    },
                    specular = {
                        val specular = if (plainHighlight) PrismalSpecular.Plain else PrismalSpecular.Default
                        specular.copy(
                            width = settingsDp(highlightWidthDp, scale),
                            blurRadius = settingsDp(highlightBlurDp, scale),
                            alpha = highlightAlpha,
                        )
                    },
                    depthShadow = if (backdropShadowsEnabled) {
                        { PrismalDepthShadow(alpha = 0.16f) }
                    } else {
                        null
                    },
                    depthInset = if (backdropShadowsEnabled) {
                        {
                            PrismalDepthInset(
                                radius = settingsDp(6f, scale),
                                alpha = innerShadowAlpha,
                            )
                        }
                    } else {
                        null
                    },
                    layerBlock = layerBlock,
                    onDrawSurface = {
                        drawRect(surfaceColor)
                    },
                )
            } else if (liveGlassEnabled && backdrop != null) {
                Modifier.clip(shape)
                    .background(NokiBgBase.copy(alpha = .30f))
                    .background(surfaceColor)
                    .background(Brush.linearGradient(listOf(Color.White.copy(alpha = .035f), Color.Transparent)))
                    .border(highlightWidthDp.dp, Color.White.copy(alpha = highlightAlpha), shape)
            } else {
                Modifier
                    .clip(shape)
                    .background(
                        glassSurfaceColor(surfaceColor, liveGlassEnabled, simpleSurfaceColor),
                        shape,
                    )
            },
        )
}

// Country, connection settings and timer share one light surface above the clear panorama.
internal fun Modifier.nokiPanoramaCard(
    backdrop: PrismalGlassLayer?, liveGlassEnabled: Boolean,
    layerBlock: (GraphicsLayerScope.() -> Unit)?,
): Modifier = nokiGlassSurface(
    shape = NokiUiKitPolicy.panoramaShape, backdrop = backdrop, liveGlassEnabled = liveGlassEnabled,
    shadowAlpha = if (liveGlassEnabled) .05f else NokiUiKitPolicy.simpleSurfaceShadowAlpha,
    surfaceColor = NokiGlassTint,
    blurRadiusDp = 14f, backdropShadowsEnabled = false, dropShadowRadiusDp = 4f, layerBlock = layerBlock,
)

internal fun Modifier.nokiSettingsPanelGlassSurface(
    shape: Shape,
    backdrop: PrismalGlassLayer?,
    nestedGlassSource: PrismalGlassLayer? = null,
    liveGlassEnabled: Boolean,
    scale: Float = 1f,
    elevationDp: Float = 3f,
    shadowAlpha: Float = 0.08f,
    highlightAlpha: Float = 0.10f,
    brightness: Float = -0.01f,
    blurRadiusDp: Float = 12f,
    lensRadiusDp: Float = 3f,
    lensRefractionDp: Float = 2f,
    chromaticAberration: Boolean = false,
    innerShadowAlpha: Float = 0.24f,
    surfaceColor: Color = NokiGlassTint,
    blurAndLensEnabled: Boolean = true,
    layerBlock: (GraphicsLayerScope.() -> Unit)? = null,
): Modifier {
    return nokiGlassSurface(
        shape = shape,
        backdrop = backdrop,
        nestedGlassSource = nestedGlassSource,
        liveGlassEnabled = liveGlassEnabled,
        scale = scale,
        elevationDp = elevationDp,
        shadowAlpha = shadowAlpha,
        highlightAlpha = highlightAlpha,
        saturation = 1.02f,
        contrast = 1.01f,
        brightness = brightness,
        blurRadiusDp = blurRadiusDp,
        lensRadiusDp = lensRadiusDp,
        lensRefractionDp = lensRefractionDp,
        chromaticAberration = chromaticAberration,
        innerShadowAlpha = innerShadowAlpha,
        surfaceColor = surfaceColor,
        blurAndLensEnabled = blurAndLensEnabled,
        layerBlock = layerBlock,
    )
}
internal fun Modifier.nokiSettingsActionGlassSurface(
    shape: Shape,
    backdrop: PrismalGlassLayer?,
    liveGlassEnabled: Boolean,
    scale: Float = 1f,
    elevationDp: Float = NokiSettingsActionGlassStyle.elevationDp,
    shadowAlpha: Float = if (liveGlassEnabled) {
        NokiSettingsActionGlassStyle.liveShadowAlpha
    } else {
        NokiSettingsActionGlassStyle.disabledShadowAlpha
    },
    highlightAlpha: Float = NokiSettingsActionGlassStyle.highlightAlpha,
    surfaceColor: Color = NokiSettingsActionGlassStyle.surfaceColor,
    simpleSurfaceColor: Color = surfaceColor,
    blurAndLensEnabled: Boolean = true,
    layerBlock: (GraphicsLayerScope.() -> Unit)? = null,
): Modifier {
    return nokiGlassSurface(
        shape = shape,
        backdrop = backdrop,
        liveGlassEnabled = liveGlassEnabled,
        scale = scale,
        elevationDp = elevationDp,
        shadowAlpha = shadowAlpha,
        highlightAlpha = highlightAlpha,
        saturation = NokiSettingsActionGlassStyle.saturation,
        contrast = NokiSettingsActionGlassStyle.contrast,
        brightness = NokiSettingsActionGlassStyle.brightness,
        surfaceColor = surfaceColor,
        simpleSurfaceColor = simpleSurfaceColor,
        blurAndLensEnabled = blurAndLensEnabled,
        layerBlock = layerBlock,
    )
}
