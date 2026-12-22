package com.noki.vpn.ui

import androidx.compose.foundation.Image
import androidx.compose.ui.res.painterResource
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onSizeChanged
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.LinearGradientShader
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.Shader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noki.vpn.AppDialog
import com.noki.vpn.AppUiState
import com.noki.vpn.R
import com.noki.vpn.data.AppLanguage
import com.noki.vpn.data.BackendAppNotification
import com.noki.vpn.data.campaignId
import com.styropyr0.prismal.sources.PrismalGlassLayer

private val AccountTextPrimary = NokiTextPrimary
private val AccountTextSecondary = NokiTextSecondary
private val AccountStroke = NokiStroke
private val AccountError = NokiError
internal fun accountPlanTitleShimmerColors(
    baseColor: Color,
    style: AccountPlanTitleStyle,
): List<Color> {
    if (style == AccountPlanTitleStyle.PremiumMetallic) {
        return listOf(
            Color(0xFF9DA9B4),
            Color(0xFFAEB9C3),
            Color(0xFFF7F9FA),
            Color(0xFFC5CDD4),
            Color(0xFF9DA9B4),
        )
    }
    fun highlight(amount: Float) = Color(
        red = baseColor.red + (1f - baseColor.red) * amount,
        green = baseColor.green + (1f - baseColor.green) * amount,
        blue = baseColor.blue + (1f - baseColor.blue) * amount,
        alpha = baseColor.alpha,
    )
    return listOf(
        baseColor,
        highlight(0.20f),
        highlight(0.93f),
        highlight(0.42f),
        baseColor,
    )
}

private class AccountPlanTitleShimmerBrush(
    private val position: Float,
    private val baseColor: Color,
    private val style: AccountPlanTitleStyle,
) : ShaderBrush() {
    override fun createShader(size: Size): Shader {
        val center = Offset(
            x = position * size.width,
            y = position * size.height,
        )
        val halfAxis = Offset(
            x = size.width * 0.55f,
            y = size.height * 0.55f,
        )
        return LinearGradientShader(
            from = center - halfAxis,
            to = center + halfAxis,
            colors = accountPlanTitleShimmerColors(baseColor, style),
            colorStops = listOf(0.00f, 0.32f, 0.50f, 0.68f, 1.00f),
            tileMode = TileMode.Clamp,
        )
    }
}

internal data class AccountRowSpec(
    val title: String,
    val iconRes: Int,
    val iconWidth: Int,
    val iconHeight: Int,
    val enabled: Boolean = true,
    val onClick: () -> Unit,
) {
    fun performClick(onAccessDenied: () -> Unit) {
        if (enabled) onClick() else onAccessDenied()
    }
}

@Composable
private fun AccountPaymentHistory(
    state: AppUiState,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
) {
    val language = state.personalizationSettings.language
    val history = state.paymentCheckout
    val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
    var browserError by remember { mutableStateOf(false) }
    val empty = !history.historyLoading && history.historyError == null && history.history.isEmpty()
    NokiSheet(tr(language, "История платежей", "Payment history"), language, onDismiss) {
        if (empty) {
            EmptyAccountHistory(tr(language, "Платежей пока нет", "No payments yet"))
            SettingsDialogButton(tr(language, "Обновить", "Refresh"), 1f, false, Modifier.fillMaxWidth(), onClick = onRefresh)
        } else {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(tr(language, "Последние платежи", "Recent payments"), Modifier.weight(1f),
                    color = NokiTextSecondary, fontSize = 14.sp)
                androidx.compose.material3.TextButton(onClick = onRefresh, enabled = !history.historyLoading) {
                    Text(tr(language, "Обновить", "Refresh"), color = NokiAccentPrimary)
                }
            }
        }
        if (history.historyLoading) Text(tr(language, "Загрузка…", "Loading…"), color = NokiTextSecondary)
        history.historyError?.let { Text(it, color = AccountError) }
        if (browserError) Text(tr(language, "Не удалось открыть оплату", "Could not open payment"), color = AccountError)
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp.dp * .58f),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            items(history.history, key = { it.publicId }) { payment ->
                val pending = payment.status == "pending"
                NokiPanel(tint = if (pending) NokiAccentPrimary.copy(alpha = .11f) else NokiGlassTint) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(payment.description ?: payment.planCode, Modifier.weight(1f), color = NokiTextPrimary, fontSize = 15.sp)
                            Text("${payment.amountRub} ₽", color = NokiTextPrimary, fontSize = 15.sp)
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(AccountPresentationPolicy.historyDate(payment.createdAt, language),
                                Modifier.weight(1f), color = NokiTextSecondary, fontSize = 12.sp)
                            Text(when (payment.status) {
                                "paid" -> tr(language, "Оплачен", "Paid")
                                "pending" -> tr(language, "Ожидает оплаты", "Awaiting payment")
                                "canceled" -> tr(language, "Отменён", "Canceled")
                                "refunded" -> tr(language, "Возврат", "Refunded")
                                "failed" -> tr(language, "Ошибка оплаты", "Payment failed")
                                else -> tr(language, "Создаётся", "Creating")
                            }, color = if (payment.status == "paid") NokiAccentPrimary else NokiTextPrimary, fontSize = 12.sp)
                        }
                        val url = payment.paymentUrl
                        if (pending && url != null && com.noki.vpn.isSafePaymentUrl(url)) {
                            NokiActionButton(tr(language, "Продолжить оплату", "Continue payment"), onClick = {
                                browserError = runCatching { uriHandler.openUri(url) }.isFailure
                            })
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyAccountHistory(title: String, subtitle: String? = null, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth().padding(vertical = 52.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically)) {
        Box(Modifier.size(52.dp).background(NokiAccentPrimary.copy(alpha = .12f), RoundedCornerShape(18.dp)),
            contentAlignment = Alignment.Center) {
            FigmaSvgAsset(R.raw.account_history, 18, 22, Modifier.size(20.dp, 24.dp))
        }
        Text(title, color = NokiTextPrimary, fontSize = 18.sp)
        if (subtitle != null) Text(subtitle, color = NokiTextSecondary, fontSize = 14.sp)
    }
}

private const val ACCOUNT_DELETE_HOLD_MILLIS = 4_000

@Composable
fun AccountScreen(
    state: AppUiState,
    sharedBackdrop: PrismalGlassLayer?,
    liveGlassEnabled: Boolean = true,
    onPersonalizationClicked: () -> Unit,
    onPlansClicked: () -> Unit,
    onDevicesClicked: () -> Unit,
    onSupportClicked: () -> Unit,
    onSecurityClicked: () -> Unit,
    onNotificationsClicked: () -> Unit,
    onPaymentHistoryClicked: () -> Unit,
    onApplyPromoCode: (String) -> Unit,
    onClearPromoCode: () -> Unit,
    onNotificationDeleted: (String) -> Unit,
    onRequestLogout: () -> Unit,
    onLogoutConfirmed: () -> Unit,
    onDeleteAccountClicked: () -> Unit,
    onAccessDenied: () -> Unit,
    onDismissDialog: () -> Unit,
    onConfirmDialog: () -> Unit,
    onCampaignClicked: (BackendAppNotification) -> Unit = {},
) {
    val language = state.personalizationSettings.language
    val presentation = remember(state) { AccountPresentationPolicy.prepare(state) }
    var showAccountMenu by rememberSaveable { mutableStateOf(false) }
    var showTrafficExplanation by rememberSaveable { mutableStateOf(false) }
    var showNotificationHistory by rememberSaveable { mutableStateOf(false) }
    var showPaymentHistory by rememberSaveable { mutableStateOf(false) }

    BackHandler(enabled = showTrafficExplanation) { showTrafficExplanation = false }

    BoxWithConstraints(
        modifier = Modifier.fillMaxSize(),
    ) {
        val tv = isTelevision
        val rail = LocalNavigationRail.current
        val wide = useTwoPaneMenu(maxWidth, maxHeight)
        val metrics = primaryMetrics(if (wide) maxWidth * .5f else maxWidth)
        val insets = WindowInsets.systemBars.asPaddingValues()
        val usableHeight = maxHeight - insets.calculateTopPadding() - insets.calculateBottomPadding()
        val navigationSpace = metrics.bottomNavigationSpace
        val contentHeight = usableHeight - navigationSpace
        val compact = if (wide) maxHeight < 600.dp else contentHeight < 800.dp
        val tight = !wide && contentHeight < 710.dp
        val identityGap = when {
            !wide && contentHeight < 650.dp -> 24.dp
            compact -> 28.dp
            else -> 34.dp
        }
        val scale = metrics.contentScale.coerceAtMost(if (compact) .94f else 1.12f)
        val accountActionsEnabled = !presentation.isInvitedDevice
        val active = sharedBackdrop.takeIf { liveGlassEnabled }
        val title = tr(language, "Трафик доп. устройств", "Additional device data")

        if (showNotificationHistory) {
            AccountNotificationHistory(
                notifications = state.appNotificationHistory,
                language = language,
                modifier = Modifier.align(Alignment.TopCenter).width(primaryMetrics(maxWidth).contentWidth)
                    .fillMaxHeight().systemBarsPadding().padding(top = 8.dp),
                bottomSpace = navigationSpace + 12.dp,
                onNotificationDeleted = onNotificationDeleted,
                onCampaignClicked = onCampaignClicked,
                onDismiss = { showNotificationHistory = false },
            )
            return@BoxWithConstraints
        }

        @Composable fun Notifications() {
            IconButton(
                onClick = {
                    onNotificationsClicked()
                    showNotificationHistory = true
                },
                modifier = Modifier.size(48.dp).nokiFocus(CircleShape),
            ) {
                Box(
                    modifier = Modifier.size(30.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Notifications,
                        contentDescription = tr(language, "Уведомления", "Notifications"),
                        tint = AccountTextPrimary,
                        modifier = Modifier.size(24.dp),
                    )
                    if (state.hasUnreadAppNotifications) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .size(7.dp)
                                .background(AccountError, CircleShape),
                        )
                    }
                }
            }
        }

        @Composable fun Header() {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(tr(language, "Профиль", "Profile"), Modifier.weight(1f), fontSize = 24.sp,
                    fontWeight = FontWeight.Medium, color = AccountTextPrimary)
                Notifications()
            }
        }

        @Composable fun Identity() {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                val identityShape = RoundedCornerShape(20.dp)
                Row(Modifier.weight(1f).clip(identityShape).nokiClick(
                    shape = identityShape,
                    onClick = { showAccountMenu = true },
                ), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Avatar(presentation.avatarUri, (88.dp * scale).coerceAtLeast(72.dp))
                    Column(Modifier.weight(1f)) {
                        Text(presentation.username, fontSize = 36.sp, lineHeight = 46.sp, maxLines = 1,
                            overflow = TextOverflow.Ellipsis, color = AccountTextPrimary)
                        Text(presentation.email, fontSize = if (tv) 16.sp else 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            color = AccountTextSecondary)
                    }
                }
                if (tv) Notifications()
            }
            // The title row already includes space around the notification icon.
            Spacer(Modifier.height(if (tv) 30.dp else identityGap + 6.dp))
            AccountPlanCard(presentation, language, title, scale, tight,
                onDetails = { if (accountActionsEnabled) showTrafficExplanation = true else onAccessDenied() },
                onPlans = if (accountActionsEnabled) onPlansClicked else onAccessDenied)
        }

        @Composable fun Actions() {
            NokiPromoField(
                checkout = state.paymentCheckout,
                language = language,
                onApply = onApplyPromoCode,
                onClear = onClearPromoCode,
                onAccessDenied = if (accountActionsEnabled) null else onAccessDenied,
            )
            Spacer(Modifier.height(if (compact) 10.dp else 16.dp))
            val rows = listOf(
                AccountRowSpec(tr(language, "Тарифы", "Plans"), R.raw.account_plans, 26, 20, accountActionsEnabled, onPlansClicked),
                AccountRowSpec(tr(language, "Поддержка", "Support"), R.raw.account_support, 22, 24, true, onSupportClicked),
                AccountRowSpec(tr(language, "История платежей", "Payment history"), R.raw.account_history, 18, 22,
                    accountActionsEnabled) { onPaymentHistoryClicked(); showPaymentHistory = true },
                AccountRowSpec(tr(language, "Пароль и почта", "Password and email"), R.raw.account_security,
                    22, 25, accountActionsEnabled, onSecurityClicked),
            )
            NokiPanel(backdrop = active) {
                rows.forEachIndexed { index, item ->
                    if (index != 0) HorizontalDivider(Modifier.padding(start = 60.dp, end = 16.dp), color = AccountStroke)
                    Row(Modifier.fillMaxWidth().heightIn(min = when {
                        tight -> 48.dp
                        index >= 2 -> if (compact) 48.dp else 52.dp
                        compact -> 52.dp
                        else -> 58.dp
                    })
                        .nokiClick(shape = NokiUiKitPolicy.panelShape) { item.performClick(onAccessDenied) }
                        .padding(horizontal = 15.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        val iconBg = when (index) {
                            0 -> NokiAccentPrimary
                            1 -> NokiAccentPrimary.copy(alpha = .15f)
                            else -> Color.Transparent
                        }
                        Box(Modifier.size(33.dp).background(iconBg, RoundedCornerShape(11.dp)), contentAlignment = Alignment.Center) {
                            FigmaSvgAsset(item.iconRes, item.iconWidth, item.iconHeight,
                                Modifier.size((item.iconWidth * .69f).dp, (item.iconHeight * .69f).dp)
                                    .then(if (index == 0) Modifier.graphicsLayer {
                                        colorFilter = ColorFilter.tint(Color.White)
                                    } else Modifier))
                        }
                        Text(item.title, modifier = Modifier.weight(1f), color = AccountTextPrimary,
                            fontSize = if (index < 2) 16.sp else 14.sp,
                            fontWeight = FontWeight.Normal)
                        NokiChevron()
                    }
                }
            }
            Spacer(Modifier.height(if (compact) 10.dp else 16.dp))
            NokiActionButton(
                text = tr(language, "Выйти из аккаунта", "Sign out"),
                onClick = onRequestLogout,
                primary = false,
                backdrop = active,
                leading = {
                    Image(painterResource(R.drawable.settings_logout_icon), null, Modifier.size(15.dp, 16.dp))
                },
            )
        }

        val bottomInsets = WindowInsets.navigationBars.add(WindowInsets(bottom = navigationSpace)).union(WindowInsets.ime)
        val layout = Modifier.align(Alignment.TopCenter).statusBarsPadding().imePadding()
            .verticalScroll(rememberScrollState()).windowInsetsPadding(bottomInsets)
        if (tv) {
            Row(layout.fillMaxWidth().heightIn(min = usableHeight.coerceAtLeast(0.dp)).padding(horizontal = 24.dp),
                horizontalArrangement = Arrangement.spacedBy(48.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) { Identity() }
                Column(Modifier.weight(1f)) { Actions() }
            }
        } else if (wide) {
            val gap = rail?.columnGap ?: 26.dp
            val frame = if (rail == null) Modifier.widthIn(max = 1024.dp).fillMaxWidth(.90f)
                else Modifier.widthIn(max = 1040.dp).fillMaxWidth()
                    .heightIn(min = usableHeight.coerceAtLeast(0.dp))
            Column(layout.then(frame).padding(vertical = if (compact) 12.dp else 24.dp),
                verticalArrangement = Arrangement.Center) {
                Header()
                Spacer(Modifier.height(identityGap))
                Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                    Column(Modifier.weight(1f)) { Identity() }
                    Column(Modifier.weight(1f)) { Actions() }
                }
            }
        } else {
            Column(layout.width(metrics.contentWidth).padding(top = 8.dp, bottom = 12.dp)) {
                Header()
                Spacer(Modifier.height(identityGap))
                Identity()
                Spacer(Modifier.height(if (compact) 10.dp else 14.dp))
                Actions()
            }
        }
        if (showAccountMenu) {
            NokiSheet(presentation.username, language, { showAccountMenu = false }) {
                NokiPanel {
                    NokiRow(tr(language, "Персонализация", "Personalization"), {
                        showAccountMenu = false
                        if (accountActionsEnabled) onPersonalizationClicked() else onAccessDenied()
                    }, subtitle = presentation.email)
                    if (accountActionsEnabled) {
                        NokiRule()
                        NokiRow(tr(language, "Удалить аккаунт", "Delete account"), {
                            showAccountMenu = false
                            onDeleteAccountClicked()
                        }, leading = { FigmaSvgAsset(R.raw.account_delete_icon, 22, 23, Modifier.size(18.dp)) })
                    }
                }
            }
        }
        if (state.dialog == AppDialog.Logout) {
            SettingsLogoutConfirmDialog(
                language = language,
                onDismiss = onDismissDialog, onConfirm = onLogoutConfirmed,
            )
        }
        if (showTrafficExplanation) {
            NokiSheet(title, language, { showTrafficExplanation = false }) {
                SharedDeviceTraffic(presentation.shared, language)
                Text(tr(language, "Этот пакет общий для всех дополнительных устройств. На основных устройствах трафик безлимитный.",
                    "Additional devices share this allowance. Primary devices have unlimited traffic."), color = NokiTextSecondary)
                NokiPanel(tint = NokiAccentPrimary.copy(alpha = .14f)) {
                    NokiRow(tr(language, "Доп. устройства", "Additional devices"), {
                        showTrafficExplanation = false
                        onDevicesClicked()
                    })
                }
            }
        }
        if (showPaymentHistory) {
            AccountPaymentHistory(state, onPaymentHistoryClicked) { showPaymentHistory = false }
        }

        (state.dialog as? AppDialog.DeleteAccount)?.let { dialog ->
            val defaultMessage = tr(
                language,
                "Аккаунт, устройства, подписки и история будут удалены без возможности восстановления.",
                "Your account, devices, subscriptions and history will be permanently deleted.",
            )
            SettingsConfirmDialog(
                title = tr(language, "Удалить аккаунт?", "Delete account?"),
                message = dialog.error ?: if (dialog.isDeleting) {
                    tr(language, "Удаляем аккаунт…", "Deleting account…")
                } else {
                    defaultMessage
                },
                dismissText = tr(language, "Отмена", "Cancel"),
                confirmText = if (dialog.isDeleting) {
                    tr(language, "Удаление…", "Deleting…")
                } else {
                    tr(language, "Удалить", "Delete")
                },
                confirmIsDanger = true,
                confirmHoldDurationMillis = ACCOUNT_DELETE_HOLD_MILLIS,
                onDismiss = if (dialog.isDeleting) ({}) else onDismissDialog,
                onConfirm = if (dialog.isDeleting) ({}) else onConfirmDialog,
            )
        }
    }
}

@Composable
private fun AccountPlanCard(
    presentation: AccountPresentation, language: AppLanguage, trafficTitle: String, scale: Float, tight: Boolean,
    onDetails: () -> Unit, onPlans: () -> Unit,
) {
    val usage = presentation.shared
    val hasDate = presentation.expirationDateLabel != "--"
    val shape = RoundedCornerShape(22.dp)
    val glass = LocalNokiBackdrop.current != null
    var separatorY by remember { mutableIntStateOf(0) }
    Column(Modifier.fillMaxWidth().clip(shape)
        .drawWithCache {
            // Clip the whole glass stack (including its border) at the measured divider.
            val centre = separatorY.toFloat()
            val radius = 8.dp.toPx()
            val cuts = Path().apply {
                addOval(Rect(Offset(0f, centre), radius))
                addOval(Rect(Offset(size.width, centre), radius))
            }
            val stroke = Stroke(width = 1.dp.toPx())
            onDrawWithContent {
                clipPath(cuts, ClipOp.Difference) { this@onDrawWithContent.drawContent() }
                drawPath(cuts, NokiGlassStroke, style = stroke)
            }
        }
        .nokiPanelSurface(shape)
        .then(if (glass) Modifier.drawWithCache {
            val tint = Brush.radialGradient(listOf(NokiAccentPrimary.copy(alpha = .14f), Color.Transparent),
                center = Offset(size.width, 0f), radius = size.width * .64f)
            onDrawBehind { drawRect(tint) }
        } else Modifier)) {
        Row(Modifier.fillMaxWidth().onSizeChanged { separatorY = it.height }
            .heightIn(min = (if (tight) 104.dp else 116.dp) * scale).nokiClick(shape = shape, onClick = onPlans)
            .padding(horizontal = 18.dp, vertical = if (tight) 12.dp else 14.dp), verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(tr(language, "Текущий тариф", "Current plan"), color = AccountTextSecondary, fontSize = 13.sp)
                AccountPlanTitle(presentation, scale)
            }
            if (hasDate) Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(24.dp)) {
                Text(tr(language, "действует до", "valid until"), color = AccountTextSecondary, fontSize = 13.sp)
                Text(presentation.expirationDateLabel, color = AccountTextPrimary, fontSize = 14.sp)
            }
        }
        Canvas(Modifier.fillMaxWidth().height(1.dp)) {
            drawLine(Color(0xFF43504A), Offset(18.dp.toPx(), 0f), Offset(size.width - 18.dp.toPx(), 0f),
                1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(8.dp.toPx(), 5.dp.toPx())))
        }
        Column(Modifier.fillMaxWidth().heightIn(min = (if (tight) 64.dp else 76.dp) * scale).nokiClick(shape = shape, onClick = onDetails)
            .padding(horizontal = 18.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(trafficTitle, color = AccountTextSecondary, fontSize = 13.sp, modifier = Modifier.weight(1f))
                Text(usage.summary, color = AccountTextPrimary, fontSize = 13.sp)
                NokiChevron()
            }
            SharedTrafficBar(usage)
        }
    }
}

@Composable
private fun AccountPlanTitle(
    presentation: AccountPresentation,
    scale: Float,
) {
    val density = LocalDensity.current
    val planColor = Color(presentation.planColorArgb)
    val titleStyle = if (presentation.planTitleStyle != AccountPlanTitleStyle.BackendColor &&
        LocalSharedDestinationVisibility.current == SharedDestinationVisibility.FullyVisible &&
        android.animation.ValueAnimator.areAnimatorsEnabled()) {
        val transition = rememberInfiniteTransition(label = "accountPremiumTitleShimmer")
        val shimmerPosition by transition.animateFloat(
            initialValue = -0.45f,
            targetValue = 1.45f,
            animationSpec = infiniteRepeatable(
                animation = keyframes {
                    durationMillis = 2800
                    -0.45f at 0
                    -0.45f at 350 using LinearEasing
                    1.45f at 2050
                    1.45f at 2800
                },
                repeatMode = RepeatMode.Restart,
            ),
            label = "accountPremiumTitleShimmerPosition",
        )
        TextStyle(
            brush = remember(shimmerPosition, presentation.planColorArgb, presentation.planTitleStyle) {
                AccountPlanTitleShimmerBrush(
                    position = shimmerPosition,
                    baseColor = planColor,
                    style = presentation.planTitleStyle,
                )
            },
            shadow = Shadow(
                color = Color.Black.copy(alpha = 0.18f),
                offset = Offset(0f, with(density) { accountDp(0.6f, scale).toPx() }),
                blurRadius = with(density) { accountDp(1.2f, scale).toPx() },
            ),
        )
    } else {
        TextStyle(color = planColor)
    }
    Text(
        text = presentation.planTitle.uppercase(),
        style = titleStyle,
        fontFamily = ManropeFontFamily,
        fontWeight = FontWeight.Bold,
        fontSize = accountSp(if (presentation.planTitle.length <= 5) 41f else 25f, scale),
        lineHeight = accountSp(50f, scale),
        maxLines = 1,
        softWrap = false,
        overflow = TextOverflow.Ellipsis,
    )
}

internal data class AccountNotificationHistoryState(
    val selectedNotificationId: String? = null,
) {
    fun open(notificationId: String): AccountNotificationHistoryState =
        copy(selectedNotificationId = notificationId)

    fun closeDetail(): AccountNotificationHistoryState =
        copy(selectedNotificationId = null)

    fun selectedNotification(
        notifications: List<BackendAppNotification>,
    ): BackendAppNotification? = selectedNotificationId?.let { selectedId ->
        notifications.firstOrNull { notification -> notification.id == selectedId }
    }
}

@Composable
private fun AccountNotificationHistory(
    notifications: List<BackendAppNotification>,
    language: AppLanguage,
    modifier: Modifier,
    bottomSpace: Dp,
    onNotificationDeleted: (String) -> Unit,
    onCampaignClicked: (BackendAppNotification) -> Unit,
    onDismiss: () -> Unit,
) {
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    val history = AccountNotificationHistoryState(selectedId)
    val selected = history.selectedNotification(notifications)
    val back: () -> Unit = {
        if (selected == null) onDismiss() else selectedId = history.closeDetail().selectedNotificationId
    }
    BackHandler(onBack = back)
    val groups = remember(notifications, language) {
        notifications.groupBy { AccountPresentationPolicy.historyDate(it.createdAt, language, "LLLL yyyy") }
    }
    val layout = if (selected != null || notifications.isEmpty()) modifier.padding(bottom = bottomSpace) else modifier
    Column(layout, verticalArrangement = Arrangement.spacedBy(16.dp)) {
        NokiHeader(if (selected == null) tr(language, "Уведомления", "Notifications")
            else tr(language, "Уведомление", "Notification"), onBack = back)
        when {
            selected != null -> {
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                    NokiPanel {
                        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            NotificationSymbol(large = true)
                            Text(selected.title, color = NokiTextPrimary, fontSize = 22.sp, lineHeight = 28.sp)
                            Text(AccountPresentationPolicy.historyDate(selected.createdAt, language, "d MMMM yyyy · HH:mm"),
                                color = NokiTextSecondary, fontSize = 13.sp)
                            HorizontalDivider(color = NokiGlassStroke)
                            Text(selected.message, color = NokiTextPrimary, fontSize = 16.sp, lineHeight = 23.sp)
                        }
                    }
                }
                Row(
                    Modifier.fillMaxWidth().nokiPanelSurface(RoundedCornerShape(18.dp), tint = NokiError.copy(alpha = .12f))
                        .heightIn(min = 54.dp).nokiClick { onNotificationDeleted(selected.id) },
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                ) {
                    FigmaSvgAsset(R.raw.account_delete_icon, 22, 23, Modifier.size(18.dp))
                    Text(tr(language, "Удалить уведомление", "Delete notification"), color = NokiError, fontSize = 16.sp)
                }
            }
            notifications.isEmpty() -> EmptyAccountHistory(
                tr(language, "Пока нет уведомлений", "No notifications yet"),
                tr(language, "Здесь появятся сообщения Noki.", "Messages from Noki will appear here."),
                Modifier.weight(1f),
            )
            else -> LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = bottomSpace),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
                groups.forEach { (month, entries) ->
                    if (month.isNotBlank()) item {
                        Text(month.replaceFirstChar { it.titlecase() }, Modifier.padding(start = 4.dp),
                            color = NokiTextSecondary, fontSize = 14.sp)
                    }
                    items(entries, key = BackendAppNotification::id) { notification ->
                        NokiPanel {
                            NokiRow(notification.title, {
                                if (notification.campaignId != null) onCampaignClicked(notification)
                                else selectedId = history.open(notification.id).selectedNotificationId
                            },
                                subtitle = AccountPresentationPolicy.historyDate(notification.createdAt, language, "d MMMM · HH:mm"),
                                modifier = Modifier.heightIn(min = 84.dp), leading = { NotificationSymbol(large = false) })
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NotificationSymbol(large: Boolean) {
    Box(Modifier.size(if (large) 48.dp else 38.dp).background(NokiAccentPrimary.copy(alpha = .14f), RoundedCornerShape(14.dp)),
        contentAlignment = Alignment.Center) {
        Icon(Icons.Outlined.Notifications, null, tint = NokiAccentPrimary, modifier = Modifier.size(if (large) 24.dp else 20.dp))
    }
}

private fun accountDp(value: Float, scale: Float): Dp = (value * scale).dp

private fun accountSp(value: Float, scale: Float): TextUnit = (value * scale).sp
