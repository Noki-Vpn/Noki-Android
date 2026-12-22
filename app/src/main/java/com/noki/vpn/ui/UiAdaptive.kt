package com.noki.vpn.ui

import android.content.res.Configuration
import androidx.compose.foundation.clickable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusEventModifierNode
import androidx.compose.ui.focus.FocusState
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSimple
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal data class NokiAdaptiveMetrics(
    val contentStart: Dp,
    val contentWidth: Dp,
    val contentScale: Float,
)

internal fun nokiAdaptiveMetrics(
    screenWidth: Dp,
    sidePadding: Dp = 21.dp,
    maxContentWidth: Dp = 480.dp,
    designContentWidth: Dp = 370.dp,
): NokiAdaptiveMetrics {
    val available = (screenWidth - sidePadding * 2f).coerceAtLeast(0.dp)
    val contentWidth = available.coerceAtMost(maxContentWidth)
    return NokiAdaptiveMetrics(
        contentStart = (screenWidth - contentWidth) / 2f,
        contentWidth = contentWidth,
        contentScale = if (designContentWidth.value > 0f) {
            contentWidth.value / designContentWidth.value
        } else {
            1f
        },
    )
}

internal fun NokiAdaptiveMetrics.dp(value: Float): Dp = (value * contentScale).dp

internal fun NokiAdaptiveMetrics.sp(value: Float): TextUnit = (value * contentScale).sp

internal fun NokiAdaptiveMetrics.screenX(
    designX: Float,
    designSidePadding: Float = 21f,
): Dp = contentStart + ((designX - designSidePadding) * contentScale).dp

internal fun useWideHome(width: Dp, height: Dp): Boolean =
    width >= 720.dp && width > height

internal val Configuration.isNokiTv: Boolean
    get() = uiMode and Configuration.UI_MODE_TYPE_MASK == Configuration.UI_MODE_TYPE_TELEVISION &&
        screenWidthDp > screenHeightDp

// Use the same safe 16:9 canvas on 720p, 1080p and 4K TVs regardless of panel density.
internal val Configuration.tvLayoutScale: Float
    get() = if (isNokiTv) minOf(screenWidthDp / 960f, screenHeightDp / 540f).coerceAtLeast(.5f) else 1f

internal val isTelevision: Boolean
    @Composable get() = LocalConfiguration.current.isNokiTv

// Measured once before the destination is inset. The scene and sheets stay full-window.
internal data class NokiNavigationRail(private val availableWidth: Dp, private val availableHeight: Dp) {
    val iconScale = .8f
    private val compact = availableWidth < 720.dp
    private val expanded = availableWidth >= 960.dp
    val margin = when {
        compact -> 20.dp
        expanded -> 40.dp
        else -> 24.dp
    }
    val start = if (expanded) 8.dp else 0.dp
    val width = when {
        compact -> 88.dp
        expanded -> 104.dp
        else -> 96.dp
    }
    val columnGap = if (expanded) 28.dp else 16.dp
    val contentStart = start + width + margin
    val homeWidth = (availableWidth * .5f - contentStart)
        .coerceIn(if (compact) 264.dp else 280.dp, 420.dp)
    val homeMetrics = primaryMetrics(homeWidth + 40.dp)

    // Keep the rail aligned with the entire control stack, even on the other tabs.
    // Reserve 10 dp at each end and four spacing units (one, one, two).
    private val controls = (NokiUiKitPolicy.homeLocationHeightDp + NokiUiKitPolicy.homePowerHeightDp +
        NokiUiKitPolicy.homeQuickPillHeightDp + NokiUiKitPolicy.homeMetricsHeightDp).dp
    private val room = availableHeight - 20.dp
    val homeScale = homeMetrics.contentScale.coerceIn(if (compact) .88f else .92f, 1.18f)
        .coerceAtMost(((room - 32.dp) / controls).coerceAtLeast(.8f))
    private val quick = NokiUiKitPolicy.homeQuickPillHeightDp.dp * homeScale
    val quickHeight = quick.coerceAtLeast(48.dp)
    private val stack = controls * homeScale + (quickHeight - quick)
    val homeGap = ((room - stack) / 4f).coerceIn(8.dp, 16.dp * homeScale)
    val height = (stack + homeGap * 4f).coerceAtMost(availableHeight.coerceAtLeast(0.dp))

    // The globe starts just to the right of the viewport midpoint. Keep that
    // midpoint clear of the timer even when the controls hit their minimum width.
    fun panoramaInset(windowWidth: Dp, startInset: Dp): Dp =
        ((startInset + contentStart + homeWidth) * 2 - windowWidth).coerceAtLeast(0.dp)
}

internal val LocalNavigationRail = staticCompositionLocalOf<NokiNavigationRail?> { null }
internal val LocalBottomNavigationMetrics = staticCompositionLocalOf<NokiAdaptiveMetrics?> { null }

@Composable
internal fun navigationRail(width: Dp, height: Dp, safeHeight: Dp = height): NokiNavigationRail? {
    if (isTelevision || width <= height || width < 540.dp) return null
    return NokiNavigationRail(width, safeHeight)
}

// Menu columns share the width left after AppScreen has inset the rail.
@Composable
internal fun useTwoPaneMenu(width: Dp, height: Dp): Boolean =
    if (LocalNavigationRail.current != null) width >= 600.dp else useWideHome(width, height)

internal fun primaryMetrics(width: Dp) = nokiAdaptiveMetrics(
    screenWidth = width, sidePadding = 20.dp, designContentWidth = 350.dp,
)

// The navigation artwork uses the original 370 dp grid, independent of the screen content scale.
internal val NokiAdaptiveMetrics.navigationScale: Float get() = contentWidth / 370.dp
internal val NokiAdaptiveMetrics.navigationHeight: Dp get() = (60.dp * navigationScale).coerceAtLeast(48.dp)
internal val NokiAdaptiveMetrics.navigationGap: Dp get() = dp(14f).coerceIn(8.dp, 20.dp)
internal val NokiAdaptiveMetrics.bottomNavigationSpace: Dp
    @Composable get() {
        if (isTelevision || LocalNavigationRail.current != null) return 0.dp
        val bar = LocalBottomNavigationMetrics.current ?: this
        return bar.navigationHeight + bar.navigationGap
    }

// Keep a D-pad focus ring and click semantics without a rectangular touch ripple.
internal fun Modifier.nokiClick(
    enabled: Boolean = true,
    role: Role? = null,
    shape: Shape = NokiUiKitPolicy.fieldShape,
    onClick: () -> Unit,
): Modifier = nokiFocus(shape).clickable(
    interactionSource = null, indication = null, enabled = enabled, role = role, onClick = onClick,
)

internal fun Modifier.nokiFocus(shape: Shape = NokiUiKitPolicy.fieldShape): Modifier =
    then(if (shape === NokiUiKitPolicy.fieldShape) standardFocus else NokiFocusElement(shape))

private val standardFocus = NokiFocusElement(NokiUiKitPolicy.fieldShape)

private data class NokiFocusElement(val shape: Shape) : ModifierNodeElement<NokiFocusNode>() {
    override fun create() = NokiFocusNode(shape)
    override fun update(node: NokiFocusNode) { node.shape = shape }
    override fun InspectorInfo.inspectableProperties() { name = "nokiFocus" }
}

private class NokiFocusNode(var shape: Shape) : Modifier.Node(), FocusEventModifierNode, DrawModifierNode {
    private var focused = false
    override fun onFocusEvent(focusState: FocusState) {
        if (focused == focusState.isFocused) return
        focused = focusState.isFocused
        invalidateDraw()
    }

    override fun ContentDrawScope.draw() {
        drawContent()
        if (!focused || size.minDimension <= 0f) return
        val stroke = 2.dp.toPx().coerceAtMost(size.minDimension / 4f)
        // Resolve once at the fill bounds. The inner stroke shares the fill's corner centres.
        val outline = shape.createOutline(size, layoutDirection, this)
        if (outline is Outline.Rounded && outline.roundRect.isSimple) {
            val half = stroke / 2f
            val radius = (outline.roundRect.topLeftCornerRadius.x - half).coerceAtLeast(0f)
            drawRoundRect(
                NokiTextPrimary, Offset(half, half), Size(size.width - stroke, size.height - stroke),
                CornerRadius(radius), style = Stroke(stroke),
            )
        } else {
            val edge = Path().apply { addOutline(outline) }
            clipPath(edge) { drawPath(edge, NokiTextPrimary, style = Stroke(2 * stroke)) }
        }
    }
}
