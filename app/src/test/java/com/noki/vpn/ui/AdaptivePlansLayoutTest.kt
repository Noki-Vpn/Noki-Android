package com.noki.vpn.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import com.noki.vpn.AppDestination
import com.noki.vpn.applyAndPersist
import com.noki.vpn.applyBackendSyncResult
import com.noki.vpn.data.AppLanguage
import com.noki.vpn.data.InstallOnboardingStep
import com.noki.vpn.withFreeTrafficLimitNotice
import com.styropyr0.prismal.sources.rememberPrismalGlassLayer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class AdaptivePlansLayoutTest : AdaptiveScreenLayoutFixture() {
    @Test
    @Config(qualifiers = "w412dp-h915dp-420dpi")
    fun plusCardShowsFeaturesWithoutTheServerHeadline() {
        val viewModel = layoutViewModel()
        val footer = "Для одного человека и нескольких личных устройств"
        val features = listOf("без ограничений трафика", "скорость до 150 Мбит/с", "3 устройства", "приватный DNS",
            "блокировка рекламы", "Группа с неограниченным количеством устройств")
        val plan = com.noki.vpn.data.PlanSummary("plus_yearly", "plus", "Plus", 3, null, "Без ограничений", 3000, 250,
            headline = footer, features = features)
        render {
            PlansScreen(russianState().copy(plans = listOf(plan)), viewModel, liveGlassEnabled = false,
                showBackground = false, onCheckoutVisibilityChanged = {})
        }.use {
            val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
            val title = compose.onNodeWithText("PLUS").fetchSemanticsNode().boundsInRoot
            val header = compose.onNodeWithText("Тарифы").fetchSemanticsNode().boundsInRoot
            assertTrue("The plan must follow its header and period selector", title.top > header.bottom && title.top < root.height * 0.23f)
            features.forEach { compose.onNodeWithText(it).assertIsDisplayed() }
            compose.onNodeWithText(footer).assertDoesNotExist()
            compose.onNodeWithText("Подключить").assertIsDisplayed()
            saveImage("plus-card-full")
        }
    }

    @Test
    fun freeSettingsOpenTheSameStatsWithoutAnUpgradePrompt() {
        val viewModel = layoutViewModel()
        val free = russianState().let { it.copy(userProfile = it.userProfile.copy(
            selectedPlanTier = "free", selectedPlanCodeRaw = "free")) }
        var opened = false
        render {
            SettingsScreen(free, viewModel, rememberPrismalGlassLayer(), liveGlassEnabled = false,
                showBackground = false, showBottomNavigation = false, onStatsClicked = { opened = true })
        }.use {
            compose.onNodeWithText("Перейти на Plus").assertDoesNotExist()
            compose.onNodeWithText("За 30 дней").assertIsDisplayed().performClick()
            assertTrue(opened)
        }
    }

    @Test
    fun freeTrialHidesYoutubeToggleWhilePaidPlanKeepsIt() {
        val viewModel = layoutViewModel()
        val free = russianState().let { it.copy(userProfile = it.userProfile.copy(selectedPlanCodeRaw = "free-plus",
            trialTrafficRemainingGb = 3.0), advancedSettings = it.advancedSettings.copy(youtubeNoAdsEnabled = true)) }
        render { AdvancedSettingsScreen(free, viewModel, rememberPrismalGlassLayer(), liveGlassEnabled = false, showBackground = false) }.use {
            compose.onNodeWithText("YouTube без рекламы").assertDoesNotExist()
        }
        render { AdvancedSettingsScreen(free.copy(userProfile = free.userProfile.copy(selectedPlanTier = "plus")), viewModel,
            rememberPrismalGlassLayer(), liveGlassEnabled = false, showBackground = false) }.use {
            compose.onNodeWithText("YouTube без рекламы").assertExists()
        }
    }

    @Test
    fun freePlanDowngradeDisablesCachedYoutubeAndRestartsOnlyOnceFromStats() {
        val application = RuntimeEnvironment.getApplication()
        val viewModel = layoutViewModel()
        val runtime = org.robolectric.util.ReflectionHelpers.getField<com.noki.vpn.AppUiRuntime>(viewModel, "runtime")
        runtime.uiState = russianState().let { it.copy(isAuthenticated = true,
            connectionState = com.noki.vpn.data.VpnConnectionState.CONNECTED,
            advancedSettings = it.advancedSettings.copy(youtubeNoAdsEnabled = true),
            userProfile = it.userProfile.copy(backendUserId = "downgraded", selectedPlanTier = "plus")) }
        val paid = runtime.uiState
        val free = paid.userProfile.copy(selectedPlanTier = "free", trialTrafficRemainingGb = 3.0)
        val result = com.noki.vpn.BackendSyncResult(
            com.noki.vpn.BackendSyncPatch(free, emptyList(), emptyList(), emptyList(), paid.profile, "owner", paid.androidUpdate),
            emptyList(), emptyList(), emptyList())
        val services = org.robolectric.Shadows.shadowOf(application)
        while (services.nextStartedService != null) Unit
        runtime.applyBackendSyncResult(result, com.noki.vpn.BackendRefreshTrigger.Stats, false, 0L, false)
        assertEquals(com.noki.vpn.vpn.VpnServiceCommands.restartIntent(application).action, services.nextStartedService?.action)
        assertFalse(runtime.repository.load().advancedSettings.youtubeNoAdsEnabled)
        assertEquals("free", runtime.repository.load().userProfile.selectedPlanTier)
        runtime.applyBackendSyncResult(result, com.noki.vpn.BackendRefreshTrigger.Stats, false, 0L, false)
        assertFalse(runtime.uiState.advancedSettings.youtubeNoAdsEnabled)
        assertEquals(null, services.nextStartedService)
    }

    @Test
    fun trialExhaustionFromStatsNotifiesOncePerAccountAndKeepsFreeVpn() {
        val application = RuntimeEnvironment.getApplication()
        org.robolectric.Shadows.shadowOf(application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val notifications = application.getSystemService(android.app.NotificationManager::class.java)
        val viewModel = layoutViewModel()
        val runtime = org.robolectric.util.ReflectionHelpers.getField<com.noki.vpn.AppUiRuntime>(viewModel, "runtime")
        val connected = russianState().copy(
            isAuthenticated = true, isReady = true, installOnboardingStep = InstallOnboardingStep.COMPLETE,
            screenStack = listOf(AppDestination.HOME),
            connectionState = com.noki.vpn.data.VpnConnectionState.CONNECTED, connectedAtMillis = 123L,
        )
        val exhausted = connected.userProfile.copy(backendUserId = "trial-account", selectedPlanCodeRaw = "free-plus",
            trialTrafficRemainingGb = 0.0, freeLocationsOnly = true)
        runtime.uiState = connected.copy(userProfile = exhausted.copy(trialTrafficRemainingGb = 1.0))
        val services = org.robolectric.Shadows.shadowOf(application)
        while (services.nextStartedService != null) Unit
        val result = com.noki.vpn.BackendSyncResult(
            com.noki.vpn.BackendSyncPatch(exhausted, emptyList(), emptyList(), emptyList(), connected.profile,
                "owner", connected.androidUpdate), emptyList(), emptyList(), emptyList(),
        )
        runtime.applyBackendSyncResult(result, com.noki.vpn.BackendRefreshTrigger.Stats, false, 0L, false)
        assertEquals(com.noki.vpn.AppDialog.FreeTrafficLimitReached, runtime.uiState.dialog)
        assertEquals(com.noki.vpn.data.VpnConnectionState.CONNECTED, runtime.uiState.connectionState)
        assertEquals(123L, runtime.uiState.connectedAtMillis)
        assertEquals(null, services.nextStartedService)
        val notice = org.robolectric.Shadows.shadowOf(notifications).allNotifications.single()
        assertEquals("Пробный трафик закончился", notice.extras.getString(android.app.Notification.EXTRA_TITLE))
        assertEquals("Вы использовали пробный трафик. Можно остаться на Free или выбрать подписку с полным доступом.",
            notice.extras.getString(android.app.Notification.EXTRA_TEXT))
        render { AppDialogHost(viewModel.uiState, viewModel, {}) }.use {
            compose.onNodeWithText("Остаться на Free").performClick()
            assertEquals(null, runtime.uiState.dialog)
        }
        notifications.cancelAll()
        val recreated = layoutViewModel()
        val restored = org.robolectric.util.ReflectionHelpers.getField<com.noki.vpn.AppUiRuntime>(recreated, "runtime")
        restored.applyAndPersist(connected.copy(userProfile = exhausted))
        assertEquals(null, restored.uiState.dialog)
        assertTrue(org.robolectric.Shadows.shadowOf(notifications).allNotifications.isEmpty())
        restored.applyAndPersist(connected.copy(userProfile = exhausted.copy(backendUserId = "another-trial-account")))
        assertEquals(com.noki.vpn.AppDialog.FreeTrafficLimitReached, restored.uiState.dialog)
        recreated.confirmDialog()
        assertEquals(AppDestination.PLANS, restored.uiState.currentDestination)
    }

    @Test
    fun trialNoticeIgnoresPaidSharedQuotaAndMissingTrialDataAndRespectsNotificationPermission() {
        val application = RuntimeEnvironment.getApplication()
        org.robolectric.Shadows.shadowOf(application).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val viewModel = layoutViewModel()
        val runtime = org.robolectric.util.ReflectionHelpers.getField<com.noki.vpn.AppUiRuntime>(viewModel, "runtime")
        val base = russianState().copy(isAuthenticated = true)
        for (profile in listOf(
            base.userProfile.copy(backendUserId = "paid", selectedPlanCodeRaw = "plus-monthly", selectedPlanTier = "plus",
                trialTrafficRemainingGb = 0.0, sharedFreeOnly = true, freeLocationsOnly = true),
            base.userProfile.copy(backendUserId = "unknown", trialTrafficRemainingGb = null, freeLocationsOnly = true),
            base.userProfile.copy(backendUserId = "remaining", trialTrafficRemainingGb = 1.0),
            base.userProfile.copy(backendUserId = "rounded", trialTrafficRemainingGb = 0.0, freeLocationsOnly = false),
        )) assertEquals(null, runtime.withFreeTrafficLimitNotice(base.copy(userProfile = profile)).dialog)
        val exhausted = base.copy(userProfile = base.userProfile.copy(backendUserId = "no-permission",
            trialTrafficRemainingGb = 0.0, freeLocationsOnly = true))
        assertEquals(com.noki.vpn.AppDialog.FreeTrafficLimitReached, runtime.withFreeTrafficLimitNotice(exhausted).dialog)
        val notifications = application.getSystemService(android.app.NotificationManager::class.java)
        assertTrue(org.robolectric.Shadows.shadowOf(notifications).allNotifications.isEmpty())
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun yearlyPriceAndDiscountFitNarrowCard() = render {
        Box(Modifier.width(320.dp).padding(20.dp)) {
            PlanPriceLine(
                com.noki.vpn.data.PlanSummary("pro_yearly", "pro", "Pro", 6, 4000.0, "4 ТБ", 5100, 425, features = emptyList()),
                com.noki.vpn.data.BillingCycle.YEARLY, AppLanguage.RU, 1f,
            )
        }
    }.use {
        val price = compose.onNodeWithText("5100 ₽ / год").assertIsDisplayed()
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        price.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertEquals("Annual price must fit on one line", 1, layouts.single().lineCount)
        val discount = compose.onNodeWithText("-15%").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(discount.left >= price.fetchSemanticsNode().boundsInRoot.right)
        saveImage("annual-price-narrow")
    }

    @Test
    @Config(qualifiers = "w390dp-h844dp-mdpi")
    fun pendingPaymentOffersResumeAndStatusWithoutCreatingAnotherOrder() {
        val plan = com.noki.vpn.data.PlanSummary("plus_monthly", "plus", "Plus", 5, null, "Безлимит", 250, null,
            features = emptyList())
        val pending = com.noki.vpn.data.BackendPayment("example", plan.code, "pending", 225, "https://example.com/pay")
        var resumed = false
        var checked = false
        render {
            PlanCheckoutScreen(
                plan, "Plus", true, com.noki.vpn.data.BillingCycle.MONTHLY, AppLanguage.RU, {}, null, false,
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                com.noki.vpn.PaymentCheckoutState(payment = pending),
                onApplyPromo = {}, onClearPromo = {}, onMethodChanged = {}, onPay = { error("Duplicate payment") },
                onRetryConfig = {}, onCheckStatus = { checked = true }, onReopen = { resumed = true }, onBack = {},
            )
        }.use {
            compose.onNodeWithText("Ожидает оплаты").assertIsDisplayed()
            compose.onNodeWithText("Оплатить", substring = true).assertDoesNotExist()
            compose.onNode(hasSetTextAction()).assertDoesNotExist()
            compose.onNodeWithText("Продолжить платёж на 225 ₽").performScrollTo().performClick()
            compose.onNodeWithText("Проверить статус").performScrollTo().performClick()
            assertTrue(resumed && checked)
        }
    }

    @Test fun checkoutPaymentMethodsAreExclusive() {
        var appliedPromo = ""
        val plan = com.noki.vpn.data.PlanSummary("pro_yearly", "pro", "Pro", 6, 4000.0, "4 ТБ", 5100, 425,
            features = listOf("4 ТБ", "6 устройств", "Скорость до 200 Мбит/с", "Приватный DNS", "Блокировка рекламы"))
        render {
            var payment by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(com.noki.vpn.PaymentCheckoutState(
                config = com.noki.vpn.data.BackendPaymentConfig(true, true, listOf(
                    com.noki.vpn.data.BackendPaymentMethod(null, "card", "Карта", true),
                    com.noki.vpn.data.BackendPaymentMethod(2, "sbp", "СБП", true),
                    com.noki.vpn.data.BackendPaymentMethod(13, "crypto", "Криптовалюта", true))), methodCode = "card")) }
            PlanCheckoutScreen(plan, "Free", false, com.noki.vpn.data.BillingCycle.YEARLY, AppLanguage.RU, {}, null, false,
                Modifier.padding(horizontal = 21.dp).width(470.dp).verticalScroll(rememberScrollState()).padding(top = 8.dp, bottom = 24.dp),
                payment, {
                    appliedPromo = it
                    payment = payment.copy(promoPlanCode = plan.code,
                        promo = com.noki.vpn.data.BackendPromo("discount", 20, it, 4080))
                }, {}, { payment = payment.copy(methodCode = it) }, {}, {}, {}, {}, {})
        }.use {
            val heading = compose.onNodeWithText("Новый тариф").fetchSemanticsNode().boundsInRoot
            assertTrue("Plan transition must be at the top", heading.top < 320f)
            saveImage("checkout-top-wide")
            compose.onNodeWithText("5100 ₽").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("-15%").assertIsDisplayed()
            compose.onNode(hasSetTextAction()).performScrollTo().performTextInput("NOKI20")
            val input = compose.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot
            val apply = compose.onNodeWithText("Применить").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertEquals("Promo action stays aligned with its field", input.center.y, apply.center.y, 4f)
            compose.onNodeWithText("Применить").performClick()
            compose.waitUntil(2000) { appliedPromo == "NOKI20" }
            compose.onNodeWithText("Применён").assertIsDisplayed()
            compose.onNodeWithText("−1020 ₽").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Оплатить 4080 ₽").performScrollTo().assertIsDisplayed()
            saveImage("checkout-promo-wide")
            compose.onNodeWithText("Банковская карта").performScrollTo().assertIsSelected()
            compose.onNodeWithText("СБП").performScrollTo().performClick().assertIsSelected()
            compose.onNodeWithText("Банковская карта").assertIsNotSelected()
            compose.onNodeWithText("Криптовалюта").performScrollTo().performClick().assertIsSelected()
            compose.onNodeWithText("СБП").assertIsNotSelected()
            compose.onNodeWithText("Оплатить", substring = true).performScrollTo().assertIsDisplayed()
            saveImage("checkout-methods-wide")
        }
    }
}
