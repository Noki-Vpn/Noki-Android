package com.noki.vpn.ui

import androidx.compose.ui.graphics.Color
import com.styropyr0.prismal.drawPlainPrismalGlass
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import android.util.TypedValue
import android.widget.TextClock
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.res.ResourcesCompat
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noki.vpn.R
import com.noki.vpn.data.AppLanguage
import com.styropyr0.prismal.PrismalBackdrop
import com.styropyr0.prismal.effects.prismalBlur
import kotlin.math.roundToInt

private val NavStroke = NokiGlassStroke

@Composable
internal fun HomeBottomNavigation(
    modifier: Modifier,
    scale: Float,
    backdrop: PrismalBackdrop?,
    liveGlassEnabled: Boolean = true,
    selectedTabIndex: Int,
    language: AppLanguage,
    hasUnreadAppNotifications: Boolean = false,
    isAndroidUpdateAvailable: Boolean = false,
    rail: NokiNavigationRail? = null,
    selectedTabFocus: FocusRequester? = null,
    contentFocus: FocusRequester? = null,
    onTabSelected: (Int) -> Unit,
) {
    val useBackdrop = liveGlassEnabled && android.os.Build.VERSION.SDK_INT >= 31
    val containerColor = NokiGlassTint
    val activeSurfaceColor = NokiAccentPrimary
    val capsuleShape = RoundedCornerShape(percent = 50)
    val capsulePadding = navDp(5f, scale)
    val activeCapsuleWidth = navDp(128f, scale)
    val activeCapsuleHeight = navDp(50f, scale)
    val clampedSelectedTabIndex = selectedTabIndex.coerceIn(0, 2)
    val attentionIndicatorTabs = PrimaryNavigationPolicy.attentionIndicatorTabs(
        hasUnreadAppNotifications = hasUnreadAppNotifications,
        isAndroidUpdateAvailable = isAndroidUpdateAvailable,
    )
    if (isTelevision) {
        TvHeader(modifier, language, clampedSelectedTabIndex, attentionIndicatorTabs, selectedTabFocus, contentFocus, onTabSelected)
        return
    }
    val currentOnTabSelected by rememberUpdatedState(onTabSelected)
    val interactionSource = remember { MutableInteractionSource() }
    val animationScope = rememberCoroutineScope()
    BoxWithConstraints(
        modifier = modifier.selectableGroup(),
        contentAlignment = Alignment.CenterStart,
    ) {
        val density = LocalDensity.current
        val tabsCount = 3
        val containerWidthPx = constraints.maxWidth.toFloat()
        val containerHeightPx = constraints.maxHeight.toFloat()
        val activeCapsuleWidthPx = with(density) { activeCapsuleWidth.toPx() }
        val activeCapsuleHeightPx = with(density) { activeCapsuleHeight.toPx() }
        val capsulePaddingPx = with(density) { capsulePadding.toPx() }
        val buttonStepPx = if (rail == null) {
            (containerWidthPx - capsulePaddingPx * 2 - activeCapsuleWidthPx) / (tabsCount - 1)
        } else {
            containerHeightPx / tabsCount
        }

        val dampedDragAnimation = remember(animationScope, buttonStepPx, tabsCount) {
            DampedDragAnimation(
                animationScope = animationScope,
                initialValue = clampedSelectedTabIndex.toFloat(),
                valueRange = 0f..(tabsCount - 1).toFloat(),
                visibilityThreshold = 0.001f,
                initialScale = 1f,
                pressedScale = 78f / 56f,
                onDragStarted = {},
                onDragStopped = {
                    val targetIndex =
                        targetValue.roundToInt().coerceIn(0, tabsCount - 1)
                    animateToValue(targetIndex.toFloat())
                    currentOnTabSelected(targetIndex)
                },
                onDrag = { _, dragAmount ->
                    updateValue(
                        (targetValue + dragAmount.x / buttonStepPx)
                            .coerceIn(0f, (tabsCount - 1).toFloat()),
                    )
                },
            )
        }

        LaunchedEffect(clampedSelectedTabIndex, dampedDragAnimation) {
            if (dampedDragAnimation.targetValue.roundToInt() != clampedSelectedTabIndex) {
                dampedDragAnimation.animateToValue(clampedSelectedTabIndex.toFloat())
            }
        }

        fun animateTabSelection(targetIndex: Int) {
            val clampedIndex = targetIndex.coerceIn(0, tabsCount - 1)
            dampedDragAnimation.animateToValue(clampedIndex.toFloat())
        }

        fun selectTab(targetIndex: Int) {
            val clampedIndex = targetIndex.coerceIn(0, tabsCount - 1)
            animateTabSelection(clampedIndex)
            currentOnTabSelected(clampedIndex)
        }

        @Composable
        fun IconLayer() {
            @Composable
            fun Tab(index: Int, label: String, icon: Int, width: Float, height: Float) {
                val slot = with(density) { buttonStepPx.toDp() }
                val offset = buttonStepPx * index
                val current = clampedSelectedTabIndex == index
                val tint = if (current) activeSurfaceColor else NokiTextSecondary
                val placement = if (rail == null) {
                    val left = capsulePaddingPx + (activeCapsuleWidthPx - buttonStepPx) / 2f + offset
                    Modifier.offset { IntOffset(left.roundToInt(), 0) }.size(slot, maxHeight)
                } else {
                    Modifier.offset { IntOffset(0, offset.roundToInt()) }.size(maxWidth, slot)
                }
                Column(
                    Modifier.then(placement)
                        .semantics {
                            contentDescription = label
                            selected = current
                        }
                        .nokiFocus(NokiUiKitPolicy.fieldShape).clickable(
                            interactionSource = interactionSource, indication = null, role = Role.Tab,
                            onClick = { selectTab(index) },
                        ),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
                ) {
                    val iconSize = Modifier.size(navDp(width, scale), navDp(height, scale))
                    val artwork = if (rail == null) Modifier.fillMaxSize()
                        else iconSize.graphicsLayer { colorFilter = ColorFilter.tint(tint) }
                    Box(if (rail == null) iconSize else Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                        if (icon == R.raw.account_nav_profile) {
                            FigmaSvgAsset(resId = icon, viewportWidth = 27, viewportHeight = 30,
                                modifier = artwork)
                        } else {
                            Image(painterResource(icon), null, artwork)
                        }
                        if (index in attentionIndicatorTabs) {
                            Box(Modifier.align(Alignment.TopEnd).offset(y = navDp(-3.5f, scale))
                                .size(navDp(7f, scale)).background(SettingsError, CircleShape))
                        }
                    }
                    if (rail != null && slot >= 56.dp) {
                        BasicText(
                            label, Modifier.padding(horizontal = 6.dp).clearAndSetSemantics {},
                            style = LocalTextStyle.current.copy(
                                color = tint, lineHeight = 16.sp,
                                fontWeight = if (current) FontWeight.SemiBold else FontWeight.Medium,
                            ),
                            maxLines = 1, autoSize = TextAutoSize.StepBased(9.sp, 12.sp, .25.sp),
                        )
                    }
                }
            }
            Box(if (rail == null) Modifier.fillMaxSize().clip(capsuleShape) else Modifier.fillMaxSize()) {
                Tab(0, tr(language, "Главная", "Home"), R.drawable.home_nav_active_icon_vector, 18f, 30f)
                Tab(1, tr(language, "Профиль", "Profile"), R.raw.account_nav_profile, 27f, 30f)
                Tab(2, tr(language, "Настройки", "Settings"), R.drawable.home_nav_settings_icon_vector, 23f, 25f)
            }
        }

        @Composable
        fun ButtonLayer() {
            if (rail != null) {
                Box(Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(3.dp), contentAlignment = Alignment.Center) {
                    Box(Modifier.fillMaxHeight().width(1.dp).background(NokiStroke.copy(alpha = .55f)))
                }
                Box(Modifier.align(Alignment.TopEnd)
                    .size(3.dp, 44.dp)
                    .graphicsLayer {
                        translationY = (buttonStepPx - size.height) / 2f + dampedDragAnimation.value * buttonStepPx
                    }
                    .background(activeSurfaceColor, CircleShape))
                return
            }
            Box(
                Modifier.fillMaxSize().padding(horizontal = capsulePadding),
                contentAlignment = Alignment.CenterStart,
            ) {
                // The solid slider sits below the icons. Keep its motion off the composition path.
                Box(
                    Modifier.width(activeCapsuleWidth).height(activeCapsuleHeight)
                    .graphicsLayer {
                        val activeCapsuleOffsetPx = dampedDragAnimation.value * buttonStepPx
                        val velocity = dampedDragAnimation.velocity / 10f
                        val movingScaleX = 1f + (dampedDragAnimation.scaleX - 1f) * 0.42f
                        val velocityScaleX =
                            1f / (1f - (velocity * 0.28f).coerceIn(-0.08f, 0.08f))
                        val desiredScaleX = (movingScaleX * velocityScaleX)
                            .coerceIn(1f, 1.28f)
                        val scaledWidthPx = activeCapsuleWidthPx * desiredScaleX
                        val scaledLeftPx = capsulePaddingPx +
                            activeCapsuleOffsetPx +
                            (activeCapsuleWidthPx - scaledWidthPx) / 2f
                        val scaledRightPx = scaledLeftPx + scaledWidthPx
                        val activeLayerTranslationX = when {
                            scaledLeftPx < 0f -> -scaledLeftPx
                            scaledRightPx > containerWidthPx -> containerWidthPx - scaledRightPx
                            else -> 0f
                        }
                        val maxScaleY = containerHeightPx / activeCapsuleHeightPx
                        val desiredScaleY = (
                            1f + (dampedDragAnimation.scaleY - 1f) * 0.72f
                            )
                            .coerceAtMost(maxScaleY)
                            .let { it * (1f - (velocity * 0.18f).coerceIn(-0.12f, 0.12f)) }
                            .coerceAtMost(maxScaleY)
                        translationX = activeCapsuleOffsetPx + activeLayerTranslationX
                        scaleX = desiredScaleX
                        scaleY = desiredScaleY
                    }
                    .background(activeSurfaceColor, capsuleShape)
                    .then(if (liveGlassEnabled) Modifier.border(1.dp, NavStroke, capsuleShape) else Modifier),
                )
            }
        }

        @Composable
        fun ButtonDragHandleLayer() {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = capsulePadding),
                contentAlignment = Alignment.CenterStart,
            ) {
                Box(
                    modifier = Modifier
                        .offset {
                            IntOffset(
                                x = (dampedDragAnimation.value * buttonStepPx).roundToInt(),
                                y = 0,
                            )
                        }
                        .then(dampedDragAnimation.modifier)
                        .width(activeCapsuleWidth)
                        .height(activeCapsuleHeight),
                )
            }
        }

        if (rail == null) Box(
            modifier = Modifier
                .fillMaxSize()
                .clip(capsuleShape)
                .then(
                    if (useBackdrop && backdrop != null) {
                        Modifier.drawPlainPrismalGlass(
                            backdrop = backdrop,
                            shape = { capsuleShape },
                            effects = { prismalBlur(8.dp.toPx()) },
                            onDrawSurface = { drawRect(containerColor) },
                        )
                    } else {
                        Modifier.background(if (liveGlassEnabled) NokiBgLighter.copy(alpha = .89f) else NokiSimplePanel, capsuleShape)
                    },
                )
                .then(
                    if (liveGlassEnabled) {
                        Modifier.border(1.dp, Color.White.copy(alpha = .22f), capsuleShape)
                    } else {
                        Modifier
                    },
                ),
        )

        ButtonLayer()
        IconLayer()
        if (rail == null) ButtonDragHandleLayer()
    }
}

private fun navDp(value: Float, scale: Float): Dp = (value * scale).dp

@Composable
private fun TvHeader(
    modifier: Modifier,
    language: AppLanguage,
    selectedIndex: Int,
    attention: Set<Int>,
    selectedFocus: FocusRequester?,
    contentFocus: FocusRequester?,
    onSelect: (Int) -> Unit,
) {
    Box(modifier, contentAlignment = Alignment.Center) {
        Box(Modifier.align(Alignment.CenterStart)) { AuthLogo(62.dp) }
        Row(Modifier.selectableGroup().focusGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(tr(language, "Главная", "Home"), tr(language, "Профиль", "Profile"),
                tr(language, "Настройки", "Settings")).forEachIndexed { index, label ->
                val current = index == selectedIndex
                Box(
                    Modifier.size(124.dp, 48.dp)
                        .then(if (current && selectedFocus != null) Modifier.focusRequester(selectedFocus) else Modifier)
                        .focusProperties {
                            down = contentFocus ?: FocusRequester.Default
                            up = FocusRequester.Cancel
                            if (index == 0) left = FocusRequester.Cancel
                            if (index == 2) right = FocusRequester.Cancel
                        }
                        .semantics { contentDescription = label; selected = current }
                        .nokiClick(role = Role.Tab) { onSelect(index) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(label, Modifier.padding(bottom = 4.dp), maxLines = 1, fontSize = 17.sp,
                        fontWeight = if (current) FontWeight.SemiBold else FontWeight.Medium,
                        color = if (current) NokiTextPrimary else NokiTextSecondary)
                    if (current) Box(Modifier.align(Alignment.BottomCenter).padding(bottom = 5.dp)
                        .size(32.dp, 3.dp).background(NokiAccentPrimary, CircleShape))
                    if (index in attention) Box(Modifier.align(Alignment.TopEnd).padding(7.dp)
                        .size(6.dp).background(SettingsError, CircleShape))
                }
            }
        }
        // TextClock observes the system time and stops ticking when detached.
        val sizePx = with(LocalDensity.current) { 18.sp.toPx() }
        AndroidView(
            modifier = Modifier.align(Alignment.CenterEnd),
            factory = { context -> TextClock(context).apply {
                typeface = ResourcesCompat.getFont(context, R.font.manrope_medium)
                setTextColor(NokiTextPrimary.toArgb())
                isFocusable = false
            } },
            update = { it.setTextSize(TypedValue.COMPLEX_UNIT_PX, sizePx) },
        )
    }
}
