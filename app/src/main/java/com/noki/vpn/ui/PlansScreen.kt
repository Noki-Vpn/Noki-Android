package com.noki.vpn.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.noki.vpn.AppUiState
import com.noki.vpn.MainViewModel
import com.noki.vpn.data.PlanCatalogPolicy
import com.noki.vpn.data.PlanCode
import com.styropyr0.prismal.sources.PrismalGlassLayer
import com.styropyr0.prismal.sources.prismalGlassLayer
import com.styropyr0.prismal.sources.rememberPrismalGlassLayer
import kotlinx.coroutines.launch

private val PlansNoFontPaddingTextStyle = TextStyle(
    platformStyle = PlatformTextStyle(includeFontPadding = false),
)

@Composable
fun PlansScreen(
    state: AppUiState,
    viewModel: MainViewModel,
    sharedBackdrop: PrismalGlassLayer? = null,
    liveGlassEnabled: Boolean = true,
    showBackground: Boolean = true,
    onCheckoutVisibilityChanged: (Boolean) -> Unit,
) {
    val language = state.personalizationSettings.language
    val uriHandler = LocalUriHandler.current
    LaunchedEffect(Unit) { viewModel.preparePaymentCheckout() }
    LifecycleResumeEffect(Unit) {
        viewModel.refreshPaymentStatus()
        onPauseOrDispose { viewModel.stopPaymentStatusChecks() }
    }
    LaunchedEffect(state.paymentCheckout.launchUrl) {
        val url = state.paymentCheckout.launchUrl ?: return@LaunchedEffect
        viewModel.consumePaymentUrl()
        try { uriHandler.openUri(url) } catch (_: Exception) { viewModel.paymentBrowserFailed() }
    }
    val cycle = state.billingCycle
    val plans = remember(state.plans, cycle) {
        PlanCatalogPolicy.visiblePlans(state.plans, cycle)
    }
    val initialPlanIndex = plans.indexOfFirst {
        knownPlanCodeFromBackend(it.code) == PlanCode.PLUS || knownPlanCodeFromBackend(it.tier) == PlanCode.PLUS
    }.coerceAtLeast(0)
    val pagerState = rememberPagerState(initialPage = initialPlanIndex, pageCount = { plans.size })
    var initialPlanSelected by remember { mutableStateOf(false) }
    var checkoutPlanCode by rememberSaveable { mutableStateOf<String?>(null) }
    var checkoutVisible by rememberSaveable { mutableStateOf(false) }
    val checkoutPlan = remember(state.plans, checkoutPlanCode, cycle) {
        checkoutPlanCode?.let { checkoutPlanForCycle(state.plans, it, cycle) }
    }
    val currentPlan = remember(state.plans, state.userProfile.selectedPlanCodeRaw) {
        val rawCode = state.userProfile.selectedPlanCodeRaw
        state.plans.firstOrNull { it.code.equals(rawCode, ignoreCase = true) }
            ?: state.plans.firstOrNull { isCurrentPlan(it, state) }
    }
    val currentPlanTitle = currentPlan?.title
        ?: state.userProfile.selectedPlanCodeRaw.ifBlank { state.userProfile.selectedPlanCode.code }

    val showCheckout = checkoutVisible && checkoutPlan != null
    BackHandler(enabled = showCheckout) {
        if (!state.paymentCheckout.isSubmitting) checkoutVisible = false
    }
    LaunchedEffect(showCheckout) {
        onCheckoutVisibilityChanged(showCheckout)
    }

    LaunchedEffect(plans) {
        if (plans.isNotEmpty() && !initialPlanSelected) {
            pagerState.scrollToPage(initialPlanIndex)
            initialPlanSelected = true
        } else if (plans.isNotEmpty() && pagerState.currentPage > plans.lastIndex) {
            pagerState.scrollToPage(plans.lastIndex)
        }
    }

    CompositionLocalProvider(LocalTextStyle provides PlansNoFontPaddingTextStyle) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .then(if (showBackground) Modifier.background(SettingsBgBase) else Modifier)
                .statusBarsPadding(),
        ) {
            val metrics = primaryMetrics(maxWidth)
            val availableHeight = maxHeight
            val tv = isTelevision
            val scale = if (tv) 1f else metrics.contentScale
            val cardWidth = metrics.contentWidth
            val contentWidth = if (tv) maxWidth else cardWidth
            val scope = rememberCoroutineScope()
            val cardHeight = settingsDp(366f, scale.coerceIn(.94f, 1.10f))
            val indicatorGap = 2.dp
            val containerGap = 12.dp
            val density = LocalDensity.current
            val navigationBottomInset = with(density) { WindowInsets.navigationBars.getBottom(this).toDp() }
            val bottomNavigationReserved = navigationBottomInset + metrics.bottomNavigationSpace
            val emptyCardPadding = if (plans.isEmpty()) PlansLayoutPolicy.centeredCardTopPaddingDp(
                maxHeight.value, 260f, bottomNavigationReserved.value, 8f,
            ).dp else 8.dp
            val pagePadding = 0.dp
            val localBackdrop = if (showBackground) {
                rememberPrismalGlassLayer {
                    drawRect(SettingsBgBase)
                    drawContent()
                }
            } else {
                null
            }
            val cardBackdrop = sharedBackdrop ?: localBackdrop

            Box(
                modifier = Modifier.fillMaxSize(),
            ) {
                if (showBackground) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .then(if (localBackdrop != null) Modifier.prismalGlassLayer(localBackdrop) else Modifier),
                    ) {
                        HomeBackground(liveGlassEnabled = liveGlassEnabled)
                    }
                }

                if (showCheckout) {
                    BoxWithConstraints(Modifier.align(Alignment.TopCenter).width(contentWidth).fillMaxHeight()
                        .navigationBarsPadding().imePadding()) {
                        PlanCheckoutScreen(
                            plan = checkoutPlan,
                            currentPlanTitle = currentPlanTitle,
                            renewsCurrentPlan = canRenewPlan(checkoutPlan, state),
                            cycle = cycle,
                            language = language,
                            onCycleChanged = viewModel::setBillingCycle,
                            backdrop = cardBackdrop,
                            liveGlassEnabled = liveGlassEnabled,
                            checkout = state.paymentCheckout,
                            onMethodChanged = viewModel::selectPaymentMethod,
                            onApplyPromo = { viewModel.applyPromoCode(it, checkoutPlan.code) },
                            onClearPromo = viewModel::clearPromoCode,
                            onPay = { viewModel.createPayment(checkoutPlan.code) },
                            onRetryConfig = viewModel::preparePaymentCheckout,
                            onCheckStatus = viewModel::refreshPaymentStatus,
                            onReopen = viewModel::reopenPayment,
                            onBack = { checkoutVisible = false },
                            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                                .heightIn(min = maxHeight).padding(top = 8.dp, bottom = 24.dp),
                        )
                        state.paymentCheckout.result?.let { result ->
                            PaymentResultDialog(
                                result = result,
                                language = language,
                                payment = state.paymentCheckout.payment,
                                plan = state.plans.firstOrNull { it.code == state.paymentCheckout.payment?.planCode },
                                onDismiss = {
                                    viewModel.dismissPaymentResult()
                                    checkoutVisible = false
                                },
                            )
                        }
                    }
                } else {
                    Column(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .width(contentWidth)
                            .verticalScroll(rememberScrollState())
                            .padding(bottom = bottomNavigationReserved + 12.dp)
                            .heightIn(min = (availableHeight - bottomNavigationReserved - 12.dp).coerceAtLeast(0.dp))
                            .padding(top = 8.dp, bottom = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(containerGap),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        NokiHeader(tr(language, "Тарифы", "Plans"), viewModel::goBack)
                        if (plans.isEmpty()) {
                            Spacer(Modifier.height((emptyCardPadding - 78.dp).coerceAtLeast(0.dp)))
                            PlansEmptyCard(
                                language = language,
                                scale = scale,
                                modifier = Modifier.width(cardWidth),
                            )
                        } else {
                            val selectedPlan = plans[pagerState.currentPage.coerceIn(plans.indices)]
                            @Composable fun Billing() {
                                PlanBillingCycleSelector(cycle, language, liveGlassEnabled, onCycleChanged = viewModel::setBillingCycle)
                            }
                            @Composable fun Offers() {
                                HorizontalPager(
                                    state = pagerState,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = if (tv) 344.dp else cardHeight),
                                    contentPadding = PaddingValues(horizontal = pagePadding),
                                    pageSpacing = settingsDp(16f, scale),
                                ) { page ->
                                    PlanTariffCard(
                                        plan = plans[page],
                                        cycle = cycle,
                                        language = language,
                                        scale = scale,
                                        backdrop = cardBackdrop,
                                        liveGlassEnabled = liveGlassEnabled,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = if (tv) 344.dp else cardHeight),
                                        current = isCurrentPlan(plans[page], state),
                                    )
                                }
                            }
                            @Composable fun ColumnScope.Purchase() {
                                Spacer(Modifier.weight(1f))
                                if (canRenewPlan(selectedPlan, state)) {
                                    val date = AccountPresentationPolicy.expirationDateLabel(
                                        state.userProfile.subscriptionExpiresAt, false, language)
                                    if (date != "--") Text(tr(language, "Подписка действует до $date", "Subscription valid until $date"),
                                        color = NokiTextSecondary, fontSize = 13.sp)
                                }

                                if (!state.currentDeviceAccessRole.equals("invited", true)) {
                                    NokiActionButton(
                                        text = if (canRenewPlan(selectedPlan, state)) {
                                            tr(language, "Продлить", "Renew")
                                        } else {
                                            tr(language, "Подключить", "Subscribe")
                                        },
                                        backdrop = cardBackdrop.takeIf { liveGlassEnabled },
                                        onClick = {
                                            checkoutPlanCode = selectedPlan.code
                                            checkoutVisible = true
                                        },
                                    )
                                }
                            }
                            if (tv) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                                    Column(Modifier.width(334.dp).heightIn(min = 344.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                        Billing()
                                        plans.forEachIndexed { index, plan ->
                                            val active = index == pagerState.currentPage
                                            NokiPanel(tint = if (active) NokiControlSelected else NokiGlassTint) {
                                                NokiRow(settingsCleanPlanTitle(plan.title).uppercase(),
                                                    onClick = { scope.launch { pagerState.scrollToPage(index) } },
                                                    modifier = Modifier.semantics { selected = active },
                                                    value = PlanCatalogPolicy.priceLabel(plan, cycle, language).primary,
                                                    valueColor = planForeground(planTint(plan)))
                                            }
                                        }
                                        Purchase()
                                    }
                                    Column(Modifier.weight(1f)) { Offers() }
                                }
                            } else {
                                Billing()
                                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(indicatorGap),
                                    horizontalAlignment = Alignment.CenterHorizontally) {
                                    Offers()
                                    if (plans.size > 1) {
                                        PlanIndicatorDots(plans, pagerState.currentPage.coerceIn(plans.indices)) { page ->
                                            scope.launch { pagerState.animateScrollToPage(page) }
                                        }
                                    }
                                }
                                Purchase()
                            }
                        }
                    }
                }
            }
        }
    }
}
