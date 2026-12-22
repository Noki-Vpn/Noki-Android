package com.noki.vpn.ui

import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.runtime.CompositionLocalProvider
import com.noki.vpn.data.BackendPayment
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CurrencyBitcoin
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noki.vpn.AppUiState
import com.noki.vpn.PaymentCheckoutResult
import com.noki.vpn.PaymentCheckoutState
import com.noki.vpn.R
import com.noki.vpn.data.AppLanguage
import com.noki.vpn.data.BillingCycle
import com.noki.vpn.data.PlanCatalogPolicy
import com.noki.vpn.data.PlanCode
import com.noki.vpn.data.PlanSummary
import com.styropyr0.prismal.sources.PrismalGlassLayer

@Composable
internal fun PlanBillingCycleSelector(
    cycle: BillingCycle,
    language: AppLanguage,
    liveGlassEnabled: Boolean,
    compact: Boolean = false,
    enabled: Boolean = true,
    onCycleChanged: (BillingCycle) -> Unit,
) {
    val cycles = listOf(BillingCycle.MONTHLY, BillingCycle.YEARLY)
    GlassSegmentedControl(
        labels = listOf(tr(language, "Месяц", "Month"), tr(language, "Год", "Year")),
        selectedIndex = cycles.indexOf(cycle).coerceAtLeast(0),
        onSelectedIndexChanged = { onCycleChanged(cycles[it]) },
        modifier = Modifier.fillMaxWidth(),
        enabled = enabled,
        liveGlassEnabled = liveGlassEnabled,
        depthEffectEnabled = false,
        containerHeight = if (compact) 46.dp else 52.dp,
        cornerRadius = if (compact) 16.dp else 18.dp,
        capsulePadding = 4.dp,
        accented = true,
        labelFontSize = 14.sp,
        labelLineHeight = 20.sp,
    )
}

internal fun planTint(plan: PlanSummary): Color =
    settingsPlanColor(plan)?.copy(alpha = 1f) ?: NokiAccentPrimary

// At 0.5 luminance, small labels retain 4.5:1 on the lightest tested frosted panel.
internal fun planForeground(tint: Color): Color {
    var color = tint
    for (step in 1..20) {
        if (color.luminance() >= .5f) break
        color = Color.White.copy(alpha = step / 20f).compositeOver(tint)
    }
    return color
}

internal fun planBadgeTint(tint: Color): Color =
    tint.copy(alpha = .18f).compositeOver(NokiBgBase.copy(alpha = .52f))

@Composable
private fun PlanBadge(label: String, tint: Color) {
    Text(label, color = NokiOnAccent, fontSize = 12.sp, lineHeight = 16.sp,
        modifier = Modifier.background(planBadgeTint(tint), RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 5.dp))
}

@Composable
internal fun PlanTariffCard(
    plan: PlanSummary,
    cycle: BillingCycle,
    language: AppLanguage,
    scale: Float,
    backdrop: PrismalGlassLayer?,
    liveGlassEnabled: Boolean,
    modifier: Modifier,
    current: Boolean,
) {
    val tint = planTint(plan)
    val accent = remember(tint) { planForeground(tint) }
    val gradient = remember(tint) {
        Brush.verticalGradient(
            0f to tint.copy(alpha = .20f),
            .18f to tint.copy(alpha = .09f),
            .34f to tint.copy(alpha = .04f),
            .50f to tint.copy(alpha = .015f),
            .60f to tint.copy(alpha = 0f),
        )
    }
    NokiPanel(modifier, backdrop.takeIf { liveGlassEnabled }) {
        Column(Modifier.fillMaxWidth().background(gradient).padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (current) PlanBadge(tr(language, "Текущий тариф", "Current plan"), tint)
            Text(settingsCleanPlanTitle(plan.title).uppercase(), color = accent,
                fontSize = 36.sp, lineHeight = 42.sp, fontWeight = FontWeight.Medium)
            PlanPriceLine(plan, cycle, language, scale, tint)
            HorizontalDivider(color = NokiStroke)
            Text(tr(language, "Что входит", "What's included"), color = SettingsTextPrimary, fontSize = 15.sp)
            plan.features.ifEmpty { listOf(plan.trafficLabel) }.forEach { PlanFeatureRow(it, accent) }
        }
    }
}

@Composable
internal fun PlanPriceLine(
    plan: PlanSummary,
    cycle: BillingCycle,
    language: AppLanguage,
    scale: Float,
    tint: Color = planTint(plan),
) {
    val label = PlanCatalogPolicy.priceLabel(plan, cycle, language)
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(settingsDp(10f, scale)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val price = buildAnnotatedString {
            append(label.primary)
            val unitStart = label.primary.indexOf(' ')
            if (unitStart >= 0) addStyle(
                SpanStyle(color = NokiTextSecondary, fontSize = 15.sp),
                start = unitStart, end = length,
            )
        }
        Text(price, Modifier.weight(1f), fontSize = 32.sp, lineHeight = 38.sp, color = NokiTextPrimary)
        label.discount?.let { discount ->
            PlanDiscountBadge(discount, scale, tint)
        }
    }
}

@Composable
private fun PlanDiscountBadge(text: String, scale: Float, tint: Color) {
    SettingsText(
        text = text,
        fontSize = 12f,
        lineHeight = 16f,
        letterSpacing = 0f,
        fontWeight = FontWeight.SemiBold,
        color = NokiOnAccent,
        scale = scale,
        modifier = Modifier
            .background(planBadgeTint(tint), RoundedCornerShape(settingsDp(6f, scale)))
            .padding(horizontal = settingsDp(8f, scale), vertical = settingsDp(4f, scale)),
    )
}

@Composable
private fun PlanFeatureRow(text: String, accent: Color) {
    Row(Modifier.fillMaxWidth().heightIn(min = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Rounded.Check, null, tint = NokiBgBase,
            modifier = Modifier.size(17.dp).background(accent, RoundedCornerShape(4.dp)).padding(1.dp))
        Text(text, color = NokiTextPrimary, fontSize = 15.sp, lineHeight = 21.sp)
    }
}
@Composable
internal fun PlanIndicatorDots(
    plans: List<PlanSummary>, selectedIndex: Int, onSelect: (Int) -> Unit,
) {
    Row(horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        plans.forEachIndexed { index, plan ->
            val active = index == selectedIndex
            val color = if (active) remember(plan.badgeColor) { planForeground(planTint(plan)) } else SettingsStroke
            Box(Modifier.size(44.dp).nokiFocus().selectable(selected = active, interactionSource = null,
                indication = null, onClick = { onSelect(index) })
                .semantics { contentDescription = settingsCleanPlanTitle(plan.title) },
                contentAlignment = Alignment.Center) {
                Box(Modifier.size(if (active) 20.dp else 7.dp, 7.dp).background(color, CircleShape))
            }
        }
    }
}

@Composable
internal fun PaymentResultDialog(
    result: PaymentCheckoutResult,
    payment: BackendPayment?,
    plan: PlanSummary?,
    language: AppLanguage,
    onDismiss: () -> Unit,
) {
    val success = result == PaymentCheckoutResult.SUCCESS
    val title = if (success) tr(language, "Оплата прошла успешно", "Payment successful")
        else tr(language, "Оплата не завершена", "Payment not completed")
    NokiDialog(title, onDismiss) {
            Text(if (success) tr(language, "Статус подписки обновится автоматически.", "Your subscription will update automatically.")
                else tr(language, "Повторите оплату, когда будете готовы.", "Try the payment again when you are ready."),
                color = NokiTextSecondary, fontSize = 14.sp, lineHeight = 19.sp)
            if (payment != null) {
                Row(Modifier.fillMaxWidth().nokiPanelSurface(RoundedCornerShape(20.dp),
                    tint = if (success) NokiControlSelected else NokiGlassTint)
                    .padding(16.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(settingsCleanPlanTitle(plan?.title ?: payment.planCode).uppercase(),
                            fontSize = 15.sp, color = NokiTextPrimary)
                        if (plan != null) Text(if (plan.yearlyMonthlyPriceRub != null) tr(language, "1 год", "1 year")
                            else tr(language, "1 месяц", "1 month"), fontSize = 13.sp, color = NokiTextSecondary)
                    }
                    Text("${payment.amountRub} ₽", fontSize = 16.sp, color = NokiTextPrimary)
                }
            }
            NokiActionButton(tr(language, "Вернуться к тарифам", "Back to plans"), onDismiss, primary = success)
    }
}

@Composable
private fun CheckoutLine(label: String, value: String, total: Boolean = false, discount: Boolean = false) {
    val size = if (total) 18.sp else 14.sp
    Row(Modifier.fillMaxWidth().heightIn(min = if (total) 26.dp else 22.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), color = NokiTextSecondary, fontSize = size)
        Text(value, color = if (discount) NokiAccentPrimary else NokiTextPrimary, fontSize = size)
    }
}

@Composable
private fun CheckoutMethods(checkout: PaymentCheckoutState, language: AppLanguage, onMethodChanged: (String) -> Unit) {
    val methods = checkout.config?.methods.orEmpty()
    if (methods.isEmpty()) return
    Text(tr(language, "Способ оплаты", "Payment method"), color = NokiTextSecondary, fontSize = 14.sp)
    NokiPanel(Modifier.selectableGroup()) {
        methods.forEachIndexed { index, method ->
            if (index != 0) NokiRule()
            val selected = method.code == checkout.methodCode
            val enabled = method.enabled && !checkout.isSubmitting
            val name = if (method.code == "card") tr(language, "Банковская карта", "Bank card") else method.label
            NokiChoiceRow(name, selected, { onMethodChanged(method.code) },
                modifier = Modifier.heightIn(min = 60.dp), enabled = enabled, leading = {
                    Box(Modifier.width(40.dp), contentAlignment = Alignment.Center) {
                        when (method.code) {
                            "card" -> Image(painterResource(R.drawable.payment_mir), null, Modifier.width(36.dp))
                            "sbp" -> Image(painterResource(R.drawable.payment_sbp), null, Modifier.size(24.dp))
                            "crypto" -> Icon(Icons.Rounded.CurrencyBitcoin, null, Modifier.size(24.dp), tint = NokiTextPrimary)
                        }
                    }
                })
        }
    }
}

@Composable
internal fun PlanCheckoutScreen(
    plan: PlanSummary,
    currentPlanTitle: String,
    renewsCurrentPlan: Boolean,
    cycle: BillingCycle,
    language: AppLanguage,
    onCycleChanged: (BillingCycle) -> Unit,
    backdrop: PrismalGlassLayer?,
    liveGlassEnabled: Boolean,
    modifier: Modifier,
    checkout: PaymentCheckoutState,
    onApplyPromo: (String) -> Unit,
    onClearPromo: () -> Unit,
    onMethodChanged: (String) -> Unit,
    onPay: () -> Unit,
    onRetryConfig: () -> Unit,
    onCheckStatus: () -> Unit,
    onReopen: () -> Unit,
    onBack: () -> Unit,
) {
    val source = backdrop.takeIf { liveGlassEnabled }
    val tint = planTint(plan)
    val accent = remember(tint) { planForeground(tint) }
    val payment = checkout.payment
    val showReceipt = payment != null && payment.planCode == plan.code &&
        (payment.status == "pending" || checkout.result != null)
    val promoAmount = checkout.promo?.takeIf { checkout.promoPlanCode == plan.code && it.kind == "discount" }?.amountRub
    val total = promoAmount?.let { "$it ₽" } ?: PlanCatalogPolicy.checkoutTotalLabel(plan, cycle, language)
    val canEdit = !checkout.isSubmitting && !checkout.promoBusy
    androidx.compose.runtime.LaunchedEffect(plan.code) {
        if (checkout.promoPlanCode != plan.code) onClearPromo()
    }
    CompositionLocalProvider(LocalNokiBackdrop provides source) {
        Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            NokiHeader(tr(language, "Оформление подписки", "Subscription checkout"),
                onBack = { if (!checkout.isSubmitting) onBack() }, titleSize = 19.sp)
            NokiSections(12.dp, first = {
                NokiPanel {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(15.dp)) {
                        Row(Modifier.fillMaxWidth().heightIn(min = 40.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(settingsCleanPlanTitle(plan.title).uppercase(), Modifier.weight(1f),
                                color = accent, fontSize = 28.sp,
                                lineHeight = 34.sp, fontWeight = FontWeight.Medium)
                            PlanBadge(if (renewsCurrentPlan) tr(language, "Текущий тариф", "Current plan")
                                else tr(language, "Новый тариф", "New plan"), tint)
                        }
                        PlanBillingCycleSelector(cycle, language, liveGlassEnabled,
                            compact = true, enabled = canEdit && !showReceipt, onCycleChanged = onCycleChanged)
                        CheckoutLine(tr(language, "Трафик", "Traffic"),
                            if (plan.trafficLimitGb == null) tr(language, "Безлимитный", "Unlimited") else plan.trafficLabel)
                        CheckoutLine(tr(language, "Основные устройства", "Primary devices"),
                            tr(language, "До ${plan.devices}", "Up to ${plan.devices}"))
                    }
                }
            }, second = paymentDetails@{
                if (showReceipt && payment != null) {
                    NokiPanel {
                        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            Text(tr(language, "Ожидает оплаты", "Awaiting payment"), color = NokiTextPrimary, fontSize = 20.sp)
                            Text(tr(language, "Завершите оплату в браузере и вернитесь в Noki.",
                                "Complete the payment in your browser and return to Noki."), color = NokiTextSecondary, fontSize = 15.sp)
                            HorizontalDivider(color = NokiStroke)
                            CheckoutLine(tr(language, "К оплате", "Total"), "${payment.amountRub} ₽", total = true)
                        }
                    }
                    checkout.error?.let { Text(it, color = NokiError, fontSize = 14.sp) }
                    Spacer(Modifier.weight(1f))
                    NokiActionButton(tr(language, "Продолжить платёж на ${payment.amountRub} ₽",
                        "Continue payment of ${payment.amountRub} ₽"), onReopen, enabled = canEdit && checkout.result == null)
                    NokiActionButton(if (checkout.isChecking) tr(language, "Проверяем…", "Checking…")
                        else tr(language, "Проверить статус", "Check status"), onCheckStatus,
                        enabled = !checkout.isChecking && !checkout.isSubmitting && checkout.result == null, primary = false)
                    return@paymentDetails
                }

                NokiPromoField(checkout, language, onApplyPromo, onClearPromo, planCode = plan.code)
                CheckoutMethods(checkout, language, onMethodChanged)
                if (promoAmount != null) {
                    val price = PlanCatalogPolicy.yearTotalRub(plan, cycle) ?: PlanCatalogPolicy.monthlyPriceRub(plan, cycle)
                    if (price > promoAmount) CheckoutLine(tr(language, "Скидка по промокоду", "Promo discount"),
                        "−${price - promoAmount} ₽", discount = true)
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(if (cycle == BillingCycle.YEARLY) tr(language, "За 1 год", "For 1 year")
                        else tr(language, "За 1 месяц", "For 1 month"), Modifier.weight(1f), color = NokiTextSecondary, fontSize = 18.sp)
                    PlanCatalogPolicy.priceLabel(plan, cycle, language).discount?.let { PlanDiscountBadge(it, 1f, tint) }
                    Text(total, fontSize = 18.sp, color = NokiTextPrimary)
                }
                val oldPlan = settingsCleanPlanTitle(currentPlanTitle)
                Text(if (renewsCurrentPlan) tr(language, "Оставшийся срок подписки сохранится.", "Your remaining time will carry over.")
                    else tr(language, "Тариф $oldPlan будет заменён сразу. Оставшийся срок не сохранится.",
                        "Your $oldPlan plan will be replaced immediately. Remaining time will not carry over."),
                    Modifier.padding(horizontal = 4.dp), color = NokiTextSecondary, fontSize = 13.sp, lineHeight = 18.sp)
                val notice = when {
                    checkout.isLoading -> tr(language, "Загружаем способы оплаты…", "Loading payment methods…")
                    checkout.error != null -> checkout.error
                    checkout.config?.configured == false || checkout.config?.checkoutEnabled == false ->
                        tr(language, "Оплата временно недоступна", "Payments are temporarily unavailable")
                    payment?.planCode != plan.code -> null
                    payment.status == "paid" -> tr(language, "Оплата подтверждена. Обновляем подписку.", "Payment confirmed. Updating subscription.")
                    payment.status == "canceled" -> tr(language, "Платёж отменён", "Payment canceled")
                    payment.status == "failed" -> tr(language, "Платёж не прошёл", "Payment failed")
                    payment.status == "refunded" -> tr(language, "Средства возвращены", "Payment refunded")
                    else -> null
                }
                notice?.let { Text(it, color = if (checkout.error != null) NokiError else NokiTextSecondary, fontSize = 14.sp) }
                Spacer(Modifier.weight(1f))
                if (checkout.config == null && !checkout.isLoading) {
                    NokiActionButton(tr(language, "Повторить загрузку", "Retry"), onRetryConfig)
                } else {
                    NokiActionButton(
                        if (checkout.isSubmitting) tr(language, "Создаём платёж…", "Creating payment…")
                        else tr(language, "Оплатить $total", "Pay $total"), onPay,
                        enabled = canEdit && !checkout.isLoading && checkout.config?.configured == true &&
                            checkout.config.checkoutEnabled && checkout.config.methods.any { it.code == checkout.methodCode && it.enabled },
                    )
                }
                Text(tr(language, "Оплачивая, вы принимаете оферту и политику конфиденциальности.",
                    "By paying, you accept the offer and privacy policy."),
                    Modifier.fillMaxWidth().padding(horizontal = 18.dp), color = NokiTextSecondary,
                    fontSize = 12.sp, lineHeight = 17.sp, textAlign = TextAlign.Center)
            })
        }
    }
}

internal fun checkoutPlanForCycle(
    plans: List<PlanSummary>,
    selectedCode: String,
    cycle: BillingCycle,
): PlanSummary? {
    val selected = plans.firstOrNull { it.code.equals(selectedCode, ignoreCase = true) }
        ?.takeIf(PlanCatalogPolicy::isPurchasable) ?: return null
    val selectedKnownCode = knownPlanCodeFromBackend(selected.code)
        ?: knownPlanCodeFromBackend(selected.tier)
    return PlanCatalogPolicy.visiblePlans(plans, cycle).firstOrNull { candidate ->
        if (selectedKnownCode != null) {
            knownPlanCodeFromBackend(candidate.code) == selectedKnownCode ||
                knownPlanCodeFromBackend(candidate.tier) == selectedKnownCode
        } else {
            candidate.tier.equals(selected.tier, ignoreCase = true)
        }
    } ?: selected
}

internal fun canRenewPlan(plan: PlanSummary, state: AppUiState): Boolean {
    if (!PlanCatalogPolicy.isPurchasable(plan) ||
        !state.userProfile.subscriptionStatus.equals("active", true) || !isCurrentPlan(plan, state)) return false
    val expiresAt = runCatching {
        java.time.OffsetDateTime.parse(state.userProfile.subscriptionExpiresAt).toInstant()
    }.getOrNull() ?: return false
    return expiresAt.isAfter(java.time.Instant.now())
}

internal fun isCurrentPlan(
    plan: PlanSummary,
    state: AppUiState,
): Boolean {
    val rawCode = state.userProfile.selectedPlanCodeRaw.trim()
    if (rawCode.isNotBlank()) {
        val currentKnownCode = knownPlanCodeFromBackend(rawCode)
        val planKnownCode = knownPlanCodeFromBackend(plan.code)
            ?: knownPlanCodeFromBackend(plan.tier)
        if (currentKnownCode != null && planKnownCode != null) {
            return currentKnownCode == planKnownCode
        }
        val currentTier = rawCode.substringBefore('-').substringBefore('_')
        return plan.code.substringBefore('-').substringBefore('_').equals(currentTier, ignoreCase = true) ||
            plan.tier.substringBefore('-').substringBefore('_').equals(currentTier, ignoreCase = true)
    }
    return knownPlanCodeFromBackend(plan.code) == state.userProfile.selectedPlanCode ||
        knownPlanCodeFromBackend(plan.tier) == state.userProfile.selectedPlanCode
}

internal fun knownPlanCodeFromBackend(code: String?): PlanCode? {
    val normalized = code?.lowercase() ?: return null
    return when {
        normalized.startsWith("premium") -> PlanCode.PREMIUM
        normalized.startsWith("pro") -> PlanCode.PRO
        normalized.startsWith("plus") -> PlanCode.PLUS
        normalized.startsWith("standard") -> PlanCode.PLUS
        normalized.startsWith("free") -> PlanCode.FREE
        else -> null
    }
}

@Composable
internal fun PlansEmptyCard(
    language: AppLanguage,
    scale: Float,
    modifier: Modifier,
) {
    Column(
        modifier = modifier
            .heightIn(min = settingsDp(260f, scale))
            .nokiPanelSurface(RoundedCornerShape(settingsDp(22f, scale)))
            .padding(settingsDp(24f, scale)),
        verticalArrangement = Arrangement.spacedBy(settingsDp(8f, scale)),
    ) {
        SettingsText(
            text = tr(language, "Тарифы недоступны", "Plans unavailable"),
            fontSize = 18f,
            lineHeight = 22f,
            letterSpacing = 0f,
            color = SettingsTextPrimary,
            scale = scale,
            textAlign = TextAlign.Start,
            modifier = Modifier.fillMaxWidth(),
        )
        SettingsText(
            text = tr(language, "Обновите данные позже.", "Refresh data later."),
            fontSize = 12f,
            lineHeight = 16f,
            letterSpacing = 0f,
            color = SettingsTextSecondary,
            scale = scale,
            textAlign = TextAlign.Start,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
