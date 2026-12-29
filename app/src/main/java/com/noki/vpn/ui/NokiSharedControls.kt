package com.noki.vpn.ui

import androidx.compose.runtime.mutableStateListOf
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.rounded.Check
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.graphics.lerp as lerpColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.LayoutDirection
import kotlinx.coroutines.flow.collectLatest
import com.styropyr0.prismal.drawPlainPrismalGlass
import com.styropyr0.prismal.effects.prismalBlur
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.semantics.Role
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.dropWhile
import androidx.compose.ui.semantics.paneTitle
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.focusGroup
import androidx.compose.material3.BottomSheetScaffold
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetScaffoldState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.clearAndSetSemantics
import kotlinx.coroutines.flow.first
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.noki.vpn.R
import com.noki.vpn.PaymentCheckoutState
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.text.style.TextAlign
import android.os.Build
import com.styropyr0.prismal.sources.prismalGlassLayer
import com.styropyr0.prismal.sources.rememberPrismalGlassLayer
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noki.vpn.data.AppLanguage
import com.styropyr0.prismal.depth.PrismalDepthInset
import com.styropyr0.prismal.depth.PrismalDepthShadow
import com.styropyr0.prismal.drawPrismalGlass
import com.styropyr0.prismal.effects.prismalLens
import com.styropyr0.prismal.sources.PrismalGlassLayer
import com.styropyr0.prismal.sources.rememberPrismalMergedSource
import com.styropyr0.prismal.sources.rememberPrismalWrappedSource
import com.styropyr0.prismal.specular.PrismalSpecular

@Composable
internal fun NokiLiquidToggle(
    selected: Boolean,
    onSelectedChange: (Boolean) -> Unit,
    backdrop: PrismalGlassLayer?,
    liveGlassEnabled: Boolean,
    modifier: Modifier = Modifier,
    sizeFactor: Float = 1f,
) {
    val density = LocalDensity.current
    val isLtr = LocalLayoutDirection.current == LayoutDirection.Ltr
    val animationScope = rememberCoroutineScope()
    val trackWidth = NokiUiKitPolicy.toggleWidthDp
    val trackHeight = NokiUiKitPolicy.toggleHeightDp
    val thumbPadding = NokiUiKitPolicy.toggleInsetDp
    val thumbHeight = trackHeight - thumbPadding * 2f
    val thumbWidth = thumbHeight
    val idleDragWidth = with(density) { ((trackWidth - thumbWidth - thumbPadding * 2f) * sizeFactor).dp.toPx() }
    val freeDragWidth = with(density) { ((trackWidth - thumbWidth) * sizeFactor).dp.toPx() }
    var didDrag by remember { mutableStateOf(false) }
    var fraction by remember { mutableFloatStateOf(if (selected) 1f else 0f) }
    val currentSelection by rememberUpdatedState(selected)
    val currentOnChange by rememberUpdatedState(onSelectedChange)
    val dampedDragAnimation = remember(animationScope, idleDragWidth, isLtr) {
        DampedDragAnimation(
            animationScope = animationScope,
            initialValue = fraction,
            valueRange = 0f..1f,
            visibilityThreshold = 0.001f,
            initialScale = 1f,
            pressedScale = 1.82f,
            onDragStarted = {},
            onDragStopped = {
                if (didDrag) {
                    fraction = if (targetValue >= 0.5f) 1f else 0f
                    currentOnChange(fraction == 1f)
                    didDrag = false
                } else {
                    fraction = if (currentSelection) 0f else 1f
                    currentOnChange(fraction == 1f)
                }
            },
            onDrag = { _, dragAmount ->
                if (!didDrag) {
                    didDrag = dragAmount.x != 0f
                }
                val delta = dragAmount.x / idleDragWidth
                fraction = if (isLtr) {
                    (fraction + delta).coerceIn(0f, 1f)
                } else {
                    (fraction - delta).coerceIn(0f, 1f)
                }
            },
        )
    }

    LaunchedEffect(dampedDragAnimation) {
        snapshotFlow { fraction }.collectLatest { dampedDragAnimation.updateValue(it) }
    }
    LaunchedEffect(selected) {
        val target = if (selected) 1f else 0f
        if (target != fraction) {
            fraction = target
            dampedDragAnimation.animateToValue(target)
        }
    }

    val trackBackdrop = if (liveGlassEnabled && backdrop != null) rememberPrismalGlassLayer() else null
    val trackShape = RoundedCornerShape(percent = 50)
    val activeTrackColor = NokiAccentPrimary
    val inactiveTrackColor = NokiControlOutline
    val interactionSource = remember { MutableInteractionSource() }

    Box(
        modifier = modifier
            .width((trackWidth * sizeFactor).dp)
            .height((trackHeight * sizeFactor).dp)
            .nokiFocus(trackShape).clickable(
                interactionSource = interactionSource,
                indication = null,
            ) {
                val next = !selected
                fraction = if (next) 1f else 0f
                onSelectedChange(next)
                dampedDragAnimation.animateToValue(fraction)
            }
            .semantics {
                role = Role.Switch
                toggleableState = ToggleableState(selected)
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            modifier = Modifier
                .then(if (trackBackdrop != null) Modifier.prismalGlassLayer(trackBackdrop) else Modifier)
                .clip(trackShape)
                .drawBehind {
                    drawRect(
                        lerpColor(inactiveTrackColor, activeTrackColor, dampedDragAnimation.value),
                    )
                }
                .size((trackWidth * sizeFactor).dp, (trackHeight * sizeFactor).dp),
        )
        val thumbModifier = Modifier
            .graphicsLayer {
                val padding = (lerpFloat(thumbPadding, 0f, dampedDragAnimation.pressProgress) * sizeFactor).dp.toPx()
                val travel = lerpFloat(idleDragWidth, freeDragWidth, dampedDragAnimation.pressProgress)
                val value = dampedDragAnimation.value
                translationX = if (isLtr) {
                    lerpFloat(padding, padding + travel, value)
                } else {
                    lerpFloat(-padding, -(padding + travel), value)
                }
            }
            .then(dampedDragAnimation.modifier)
            .size((thumbWidth * sizeFactor).dp, (thumbHeight * sizeFactor).dp)
        NokiLiquidThumb(
            modifier = thumbModifier,
            animation = dampedDragAnimation,
            backdrop = backdrop,
            trackBackdrop = trackBackdrop,
            liveGlassEnabled = liveGlassEnabled,
            sizeFactor = sizeFactor,
        )
    }
}

private fun lerpFloat(start: Float, stop: Float, fraction: Float): Float {
    return start + (stop - start) * fraction.coerceIn(0f, 1f)
}

@Composable
private fun NokiLiquidThumb(
    modifier: Modifier,
    animation: DampedDragAnimation,
    backdrop: PrismalGlassLayer?,
    trackBackdrop: PrismalGlassLayer?,
    liveGlassEnabled: Boolean,
    sizeFactor: Float = 1f,
) {
    val shape = RoundedCornerShape(percent = 50)
    if (liveGlassEnabled && backdrop != null && trackBackdrop != null) {
        Box(
            modifier = modifier.drawPrismalGlass(
                backdrop = rememberPrismalMergedSource(
                    backdrop,
                    rememberPrismalWrappedSource(trackBackdrop) { drawPrismalGlass ->
                        val progress = animation.pressProgress
                        val scaleX = lerpFloat(2f / 3f, 0.92f, progress)
                        val scaleY = lerpFloat(0f, 0.75f, progress)
                        scale(scaleX, scaleY) {
                            drawPrismalGlass()
                        }
                    },
                ),
                shape = { shape },
                effects = {
                    val progress = animation.pressProgress
                    prismalLens(
                        (5f * sizeFactor).dp.toPx() * progress,
                        (10f * sizeFactor).dp.toPx() * progress,
                        chromaticAberration = 1f,
                    )
                },
                specular = {
                    PrismalSpecular.Ambient.copy(
                        width = PrismalSpecular.Ambient.width / 1.5f,
                        blurRadius = PrismalSpecular.Ambient.blurRadius / 1.5f,
                        alpha = animation.pressProgress,
                    )
                },
                depthShadow = {
                    PrismalDepthShadow(
                        radius = (4f * sizeFactor).dp,
                        color = Color.Black.copy(alpha = 0.05f),
                    )
                },
                depthInset = {
                    PrismalDepthInset(
                        radius = (4f * sizeFactor).dp * animation.pressProgress,
                        alpha = animation.pressProgress,
                    )
                },
                layerBlock = {
                    scaleX = animation.scaleX
                    scaleY = animation.scaleY
                    val velocity = animation.velocity / 50f
                    scaleX /= 1f - (velocity * 0.75f).coerceIn(-0.2f, 0.2f)
                    scaleY *= 1f - (velocity * 0.25f).coerceIn(-0.2f, 0.2f)
                },
                onDrawSurface = {
                    drawRect(Color.White.copy(alpha = 1f - .22f * animation.pressProgress))
                },
            ),
        )
    } else {
        Box(
            modifier = modifier
                .graphicsLayer {
                    scaleX = animation.scaleX
                    scaleY = animation.scaleY
                }
                .background(Color.White, shape),
        )
    }
}

@Composable
internal fun NokiChevron() {
    Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null,
        modifier = Modifier.size(20.dp), tint = NokiTextSecondary)
}

// Sections keep their reading order on touch screens and share a single scroll on TV.
@Composable
internal fun ColumnScope.NokiSections(
    spacing: Dp,
    first: @Composable ColumnScope.() -> Unit,
    second: @Composable ColumnScope.() -> Unit,
) {
    if (isTelevision) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(spacing), content = first)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(spacing), content = second)
        }
    } else {
        first()
        second()
    }
}

@Composable
internal fun NokiHeader(
    text: String,
    onBack: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    titleModifier: Modifier = Modifier,
    titleSize: TextUnit = 23.sp,
) {
    val dispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
    Row(modifier.fillMaxWidth().heightIn(min = 48.dp).nokiClick {
        if (onBack != null) onBack() else dispatcher?.onBackPressed()
    }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowLeft, null, tint = NokiTextSecondary, modifier = Modifier.size(22.dp))
        Text(text, modifier = titleModifier.weight(1f), fontSize = titleSize, lineHeight = 29.sp, color = NokiTextPrimary,
            fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun Modifier.nokiPanelSurface(
    shape: Shape,
    backdrop: PrismalGlassLayer? = LocalNokiBackdrop.current,
    tint: Color = NokiGlassTint,
    overPanorama: Boolean = false,
): Modifier {
    // Menu cards share one frosted scene. Over a local photo, frost just the control.
    val surface = when {
        backdrop != null && backdrop === LocalFrostedBackdrop.current ->
            background(tint, shape)
        overPanorama && backdrop != null && Build.VERSION.SDK_INT >= 31 ->
            drawPlainPrismalGlass(
                backdrop = backdrop, shape = { shape },
                effects = { prismalBlur(NokiPanoramaBlur.toPx()) },
                onDrawSurface = {
                    drawRect(NokiPanoramaShade)
                    drawRect(tint)
                },
            )
        else -> nokiGlassSurface(
            shape, backdrop, liveGlassEnabled = backdrop != null,
            surfaceColor = if (overPanorama) tint.compositeOver(NokiPanoramaShade) else tint,
            simpleSurfaceColor = if (tint == NokiGlassTint) NokiSimplePanel else tint.compositeOver(NokiSimplePanel),
            backdropShadowsEnabled = false, elevationDp = 2f, highlightAlpha = .08f,
        )
    }
    return surface.clip(shape).border(.6.dp, NokiGlassStroke, shape)
}

@Composable
internal fun NokiPanel(
    modifier: Modifier = Modifier, backdrop: PrismalGlassLayer? = LocalNokiBackdrop.current,
    tint: Color = NokiGlassTint, content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier.fillMaxWidth().nokiPanelSurface(NokiUiKitPolicy.panelShape, backdrop, tint), content = content)
}

@Composable
internal fun NokiRow(
    title: String, onClick: () -> Unit, subtitle: String? = null, value: String? = null,
    enabled: Boolean = true, modifier: Modifier = Modifier,
    inset: Dp = NokiUiKitPolicy.rowInset, valueColor: Color = NokiTextSecondary,
    leading: (@Composable () -> Unit)? = null,
    trailing: @Composable () -> Unit = { NokiChevron() },
) {
    NokiRowBody(title, enabled, subtitle, inset,
        modifier.nokiClick(enabled = enabled, shape = NokiUiKitPolicy.panelShape, onClick = onClick), leading,
    ) {
        if (!value.isNullOrEmpty()) {
            Text(value, fontSize = 14.sp, color = if (enabled) valueColor else NokiTextMuted,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 132.dp))
        }
        trailing()
    }
}

@Composable
private fun NokiRowBody(
    title: String, enabled: Boolean, subtitle: String?, inset: Dp, modifier: Modifier,
    leading: (@Composable () -> Unit)?, titleLines: Int = 2, trailing: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier.fillMaxWidth().heightIn(min = if (subtitle == null) NokiUiKitPolicy.rowHeight else 68.dp)
            .padding(horizontal = inset, vertical = 9.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        leading?.invoke()
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, color = if (enabled) NokiTextPrimary else NokiTextMuted,
                fontSize = 16.sp, lineHeight = 21.sp, maxLines = titleLines, overflow = TextOverflow.Ellipsis)
            if (!subtitle.isNullOrBlank()) Text(subtitle, color = NokiTextSecondary, fontSize = 13.sp, lineHeight = 18.sp)
        }
        trailing()
    }
}

// One focus target per option. The mark is decorative, the row announces its role and state.
@Composable
internal fun NokiChoiceRow(
    title: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier,
    multiple: Boolean = false, enabled: Boolean = true, subtitle: String? = null,
    inset: Dp = NokiUiKitPolicy.rowInset, leading: (@Composable () -> Unit)? = null,
) {
    val target = modifier.clip(NokiUiKitPolicy.fieldShape).nokiFocus()
    val action = if (multiple) {
        target.toggleable(selected, interactionSource = null, indication = null,
            enabled = enabled, role = Role.Checkbox, onValueChange = { onClick() })
    } else {
        target.selectable(selected, interactionSource = null, indication = null,
            enabled = enabled, role = Role.RadioButton, onClick = onClick)
    }
    NokiRowBody(title, enabled, subtitle, inset, action, leading, titleLines = Int.MAX_VALUE) {
        val shape = if (multiple) RoundedCornerShape(6.dp) else CircleShape
        val ink = when {
            !enabled -> NokiControlOutline.copy(alpha = .62f)
            selected -> NokiAccentPrimary
            else -> NokiControlOutline
        }
        Box(
            Modifier.size(NokiUiKitPolicy.choiceSize)
                .then(if (multiple && selected) Modifier.background(ink, shape)
                    else Modifier.border(NokiUiKitPolicy.choiceStroke, ink, shape)),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                if (multiple) Icon(Icons.Rounded.Check, null, Modifier.size(17.dp), tint = NokiBgBase)
                else Box(Modifier.size(11.dp).background(ink, CircleShape))
            }
        }
    }
}

@Composable
internal fun NokiActionButton(
    text: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    primary: Boolean = true,
    backdrop: PrismalGlassLayer? = LocalNokiBackdrop.current,
    leading: (@Composable () -> Unit)? = null,
) {
    val shape = NokiUiKitPolicy.actionShape
    val color = nokiActionFill(primary, enabled)
    val style = if (primary) {
        Modifier.nokiActionBackground(color, shape)
    } else Modifier.nokiPanelSurface(shape, backdrop)
    Row(
        Modifier.fillMaxWidth().heightIn(min = NokiUiKitPolicy.rowHeight).then(style).clip(shape)
            .nokiClick(enabled = enabled, role = Role.Button, shape = shape, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        leading?.invoke()
        Text(text, color = nokiActionText(primary, enabled),
            fontWeight = FontWeight.Medium, fontSize = 16.sp, lineHeight = 21.sp, textAlign = TextAlign.Center)
    }
}

@Composable
internal fun NokiPromoField(
    checkout: PaymentCheckoutState,
    language: AppLanguage,
    onApply: (String) -> Unit,
    onClear: () -> Unit,
    planCode: String? = null,
    onAccessDenied: (() -> Unit)? = null,
) {
    val ownResult = onAccessDenied == null && checkout.promoPlanCode == planCode
    val applied = checkout.promo?.takeIf { ownResult }
    var draft by rememberSaveable(planCode, onAccessDenied == null) { mutableStateOf("") }
    val value = applied?.code?.takeIf { it.isNotBlank() } ?: draft
    val editable = onAccessDenied == null && !checkout.promoBusy && !checkout.isSubmitting
    val enabled = editable && value.isNotBlank() && applied == null
    val focusManager = LocalFocusManager.current
    val shape = NokiUiKitPolicy.fieldShape
    val label = tr(language, "Промокод", "Promo code")
    val error = checkout.promoError?.takeIf { ownResult }
    val message = checkout.promoMessage?.takeIf { ownResult }?.takeUnless {
        planCode != null && applied?.kind == "discount" && applied.amountRub != null
    }

    fun applyCode() {
        if (!enabled) return
        focusManager.clearFocus()
        onApply(value.trim())
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            val field = Modifier.weight(1f).nokiPanelSurface(shape).heightIn(min = NokiUiKitPolicy.fieldHeight)
            @Composable fun FieldContent(input: @Composable () -> Unit) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                    FigmaSvgAsset(R.raw.account_promo, 26, 17, Modifier.size(17.dp, 12.dp))
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        if (value.isEmpty()) Text(label, color = NokiTextSecondary, fontSize = 14.sp, maxLines = 1)
                        input()
                    }
                }
            }
            if (onAccessDenied != null) {
                Box(field.nokiClick(onClick = onAccessDenied), contentAlignment = Alignment.CenterStart) {
                    FieldContent {}
                }
            } else {
                BasicTextField(
                    value = value,
                    onValueChange = { next ->
                        draft = next.filterNot { it == '\n' || it == '\r' }.take(32)
                        if (checkout.promo != null || checkout.promoError != null || checkout.promoMessage != null) onClear()
                    },
                    modifier = field
                        .semantics { contentDescription = label },
                    textStyle = TextStyle(color = NokiTextPrimary, fontFamily = ManropeFontFamily, fontSize = 14.sp),
                    cursorBrush = SolidColor(NokiAccentPrimary), enabled = editable, singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { applyCode() }),
                    decorationBox = { input -> FieldContent(input) },
                )
            }
            val accented = applied != null || enabled
            val applySurface = if (accented) Modifier.nokiActionBackground(NokiAccentPrimary, shape)
                else Modifier.nokiPanelSurface(shape)
            Box(Modifier.widthIn(min = 112.dp).then(applySurface)
                .heightIn(min = NokiUiKitPolicy.fieldHeight)
                .nokiClick(enabled = enabled || onAccessDenied != null, onClick = onAccessDenied ?: ::applyCode)
                .padding(horizontal = 12.dp, vertical = 10.dp), contentAlignment = Alignment.Center) {
                Text(when {
                    checkout.promoBusy && ownResult -> tr(language, "Проверка…", "Checking…")
                    applied != null -> tr(language, "Применён", "Applied")
                    else -> tr(language, "Применить", "Apply")
                }, fontSize = 14.sp, color = if (accented) NokiOnAccent else NokiTextSecondary)
            }
        }
        (error ?: message)?.let {
            Text(it, Modifier.padding(horizontal = 4.dp), color = if (error != null) NokiError else NokiAccentPrimary,
                fontSize = 13.sp, lineHeight = 18.sp)
        }
    }
}

@Composable
internal fun NokiRule(inset: Dp = NokiUiKitPolicy.rowInset) {
    HorizontalDivider(Modifier.padding(horizontal = inset), color = NokiStroke)
}

// Draw modals above the same Compose root so Prismal can sample the live scene,
// including the bottom navigation. Only record an extra layer while glass is visible.
private class NokiOverlay(
    val glass: Boolean,
    val content: State<@Composable () -> Unit>,
)

private val LocalNokiOverlay = staticCompositionLocalOf<MutableList<NokiOverlay>> {
    error("NokiModal requires NokiTheme")
}

// The overlay remains mounted until its focus group leaves the host.
internal val nokiModalVisible: Boolean
    @Composable get() = LocalNokiOverlay.current.isNotEmpty()

@Composable
internal fun NokiModalHost(content: @Composable () -> Unit) {
    // A notice can temporarily cover a sheet. Draw only the frontmost surface,
    // and restore the previous one when the notice leaves composition.
    val slot = remember { mutableStateListOf<NokiOverlay>() }
    val modal = slot.lastOrNull()
    val backdrop = if (modal?.glass == true) rememberPrismalGlassLayer() else null
    CompositionLocalProvider(LocalNokiOverlay provides slot) {
        Box(Modifier.fillMaxSize()) {
            Box(Modifier.matchParentSize()
                .then(if (backdrop != null) Modifier.prismalGlassLayer(backdrop) else Modifier)
                .then(if (modal != null) Modifier.clearAndSetSemantics {} else Modifier)) {
                content()
            }
            if (modal != null) key(modal.content) {
                CompositionLocalProvider(LocalNokiBackdrop provides backdrop) {
                    modal.content.value()
                }
            }
        }
    }
}

@Composable
internal fun NokiModal(
    onDismiss: () -> Unit,
    visibleFraction: () -> Float = { 1f },
    content: @Composable BoxScope.() -> Unit,
) {
    val slot = LocalNokiOverlay.current
    val glass = LocalNokiBackdrop.current != null && Build.VERSION.SDK_INT >= 31
    val body = rememberUpdatedState<@Composable () -> Unit> {
        BackHandler(onBack = onDismiss)
        Box(Modifier.fillMaxSize()) {
            Box(Modifier.matchParentSize().drawBehind {
                drawRect(Color.Black, alpha = .62f * visibleFraction())
            }
                .focusProperties { canFocus = false }
                .clickable(interactionSource = null, indication = null, onClick = onDismiss)
                .clearAndSetSemantics {})
            val focus = remember { FocusRequester() }
            Box(Modifier.fillMaxSize().statusBarsPadding().imePadding()
                .focusRequester(focus).focusProperties { onExit = { cancelFocusChange() } }.focusGroup(),
                contentAlignment = Alignment.Center, content = content)
            val mode = LocalInputModeManager.current
            val tv = isTelevision
            LaunchedEffect(focus) {
                if (tv || mode.inputMode == InputMode.Keyboard) focus.requestFocus()
            }
        }
    }
    DisposableEffect(slot, glass) {
        val entry = NokiOverlay(glass, body)
        slot.add(entry)
        onDispose { slot.remove(entry) }
    }
}

internal fun Modifier.nokiModalSurface(shape: Shape, backdrop: PrismalGlassLayer?): Modifier =
    nokiGlassSurface(
        shape = shape, backdrop = backdrop, liveGlassEnabled = backdrop != null,
        elevationDp = 0f, backdropShadowsEnabled = false, blurRadiusDp = 28f,
        surfaceColor = Color(0xB01C1D1D), simpleSurfaceColor = Color(0xFF1C1D1D),
    ).clip(shape)

@Composable
internal fun NokiDialog(
    title: String,
    onDismiss: () -> Unit,
    maxWidth: Dp = 480.dp,
    titleContent: @Composable (TextUnit, TextUnit) -> Unit = { size, height ->
        Text(title, color = NokiTextPrimary, fontSize = size, lineHeight = height)
    },
    content: @Composable ColumnScope.() -> Unit,
) {
    NokiModal(onDismiss) {
        val backdrop = LocalNokiBackdrop.current
        Column(
            Modifier.navigationBarsPadding()
                .padding(horizontal = if (isTelevision) 48.dp else 20.dp, vertical = if (isTelevision) 28.dp else 12.dp)
                .widthIn(max = maxWidth).fillMaxWidth()
                .nokiModalSurface(NokiUiKitPolicy.dialogShape, backdrop)
                .semantics { paneTitle = title }
                .pointerInput(Unit) { detectTapGestures {} }
                .verticalScroll(rememberScrollState()).padding(if (isTelevision) 26.dp else 20.dp),
            verticalArrangement = Arrangement.spacedBy(if (isTelevision) 20.dp else 14.dp),
        ) {
            if (title.isNotBlank()) titleContent(if (isTelevision) 24.sp else 21.sp, if (isTelevision) 30.sp else 27.sp)
            CompositionLocalProvider(LocalFrostedBackdrop provides backdrop) { content() }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NokiSheet(
    title: String, language: AppLanguage, onDismiss: () -> Unit,
    closeDescription: String = tr(language, "Закрыть", "Close"),
    minHeight: Dp = 0.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (isTelevision) {
        NokiDialog(title, onDismiss, maxWidth = 540.dp, content = content)
        return
    }
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var viewportHeight by remember { mutableIntStateOf(0) }
    var sheetHeight by remember { mutableIntStateOf(0) }
    NokiModal(onDismiss, visibleFraction = {
        // Read the same offset that places the sheet, including a cancelled drag.
        if (sheetHeight == 0 || viewportHeight == 0) 0f
        else ((viewportHeight - sheet.requireOffset()) / sheetHeight).coerceIn(0f, 1f)
    }) {
        val backdrop = LocalNokiBackdrop.current
        val shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
        val dismiss by rememberUpdatedState(onDismiss)
        LaunchedEffect(sheet) {
            // A swipe may interrupt expansion, but must not cancel the dismissal observer.
            launch { sheet.expand() }
            snapshotFlow { sheet.currentValue == SheetValue.Hidden && sheet.targetValue == SheetValue.Hidden }
                .dropWhile { it }.first { it }
            dismiss()
        }
        BottomSheetScaffold(
            modifier = Modifier.fillMaxSize().onSizeChanged { viewportHeight = it.height },
            scaffoldState = rememberBottomSheetScaffoldState(bottomSheetState = sheet),
            sheetPeekHeight = 0.dp,
            sheetMaxWidth = 540.dp,
            sheetShape = shape,
            sheetContainerColor = Color.Transparent,
            sheetContentColor = NokiTextPrimary,
            sheetTonalElevation = 0.dp,
            sheetShadowElevation = 0.dp,
            sheetDragHandle = null,
            containerColor = Color.Transparent,
            sheetContent = {
                val surface = if (backdrop != null) rememberPrismalGlassLayer() else null
                Box(Modifier.fillMaxWidth().onSizeChanged { sheetHeight = it.height }.semantics { paneTitle = title }) {
                    Box(Modifier.matchParentSize()
                        .then(if (surface != null) Modifier.prismalGlassLayer(surface) else Modifier)
                        .nokiModalSurface(shape, backdrop))
                    // The sheet already samples and blurs the scene. Children only add their own tint.
                    CompositionLocalProvider(LocalNokiBackdrop provides surface, LocalFrostedBackdrop provides surface) {
                        Column(Modifier.fillMaxWidth().navigationBarsPadding()
                            .heightIn(min = minHeight).verticalScroll(rememberScrollState())
                            .padding(20.dp, 0.dp, 20.dp, 24.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Box(Modifier.align(Alignment.CenterHorizontally).size(84.dp, 32.dp)
                                .semantics { contentDescription = closeDescription }
                                .nokiFocus().clickable(interactionSource = null, indication = null,
                                    role = Role.Button, onClick = onDismiss),
                                contentAlignment = Alignment.Center) {
                                Box(Modifier.size(42.dp, 4.dp)
                                    .background(NokiControlOutline, RoundedCornerShape(50)))
                            }
                            Text(title, Modifier.fillMaxWidth(), fontSize = 20.sp, lineHeight = 26.sp,
                                color = NokiTextPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            content()
                        }
                    }
                }
            },
        ) {}
    }
}
