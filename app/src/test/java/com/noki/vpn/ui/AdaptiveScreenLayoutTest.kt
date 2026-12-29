package com.noki.vpn.ui

import com.noki.vpn.data.AppFilterMode
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.longClick

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.styropyr0.prismal.sources.prismalGlassLayer
import com.styropyr0.prismal.sources.rememberPrismalGlassLayer
import com.noki.vpn.AppUiState
import com.noki.vpn.AppDestination
import com.noki.vpn.AuthStep
import com.noki.vpn.DevicePairingReview
import com.noki.vpn.MainViewModel
import com.noki.vpn.applyAndPersist
import com.noki.vpn.applyBackendSyncResult
import com.noki.vpn.withFreeTrafficLimitNotice
import com.noki.vpn.data.AppLanguage
import com.noki.vpn.data.DeviceSession
import com.noki.vpn.data.GlassMode
import com.noki.vpn.data.InstallOnboardingStep
import com.noki.vpn.data.PersonalizationSettings
import com.noki.vpn.data.ServerSelectionMode
import com.noki.vpn.data.SettingsRepository
import com.noki.vpn.data.VpnConnectionState
import com.noki.vpn.vpn.AppVpnServiceCommandTest.InMemoryAndroidKeyStore
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.asImage
import coil3.fetch.Fetcher
import coil3.fetch.FetchResult
import coil3.fetch.ImageFetchResult
import coil3.decode.DataSource
import coil3.request.Options
import java.io.File
import java.security.Provider
import java.security.Security
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w512dp-h1108dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AdaptiveScreenLayoutTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var activity: ComponentActivity

    @Test
    fun profileFooterRequestsLogoutAndDoesNotDeleteAccount() {
        var requests = 0
        renderProfile(logout = { requests++ }).use {
            compose.onNodeWithText("Удалить аккаунт").assertDoesNotExist()
            val logout = compose.onNodeWithText("Выйти из аккаунта").performScrollTo().assertIsDisplayed()
            val button = logout.fetchSemanticsNode()
            val menu = compose.onNodeWithText("Пароль и почта").fetchSemanticsNode().boundsInRoot
            assertEquals(androidx.compose.ui.semantics.Role.Button,
                button.config[androidx.compose.ui.semantics.SemanticsProperties.Role])
            assertTrue(button.boundsInRoot.top > menu.bottom)
            logout.performClick()
            assertEquals(1, requests)
        }
    }

    @Test
    fun currentPhoneCanRenameWithoutRemovalOrRoleActions() {
        val state = russianState().copy(
            devices = listOf(DeviceSession("current", "Pixel 9", "Android", true, true)),
            dialog = com.noki.vpn.AppDialog.RenameDevice("current"),
        )
        val model = layoutViewModel()
        render {
            DevicesScreen(state, model, showBackground = false, liveGlassEnabled = false,
                sharedBackdrop = rememberPrismalGlassLayer())
        }.use {
            compose.onNodeWithText("Дать полный доступ").assertDoesNotExist()
            compose.onNodeWithText("Удалить устройство").assertDoesNotExist()
            compose.onNodeWithText("Переименовать").performClick()
            compose.onNodeWithText("Название устройства").assertIsDisplayed()
            compose.onNodeWithText("Имя").assertIsDisplayed()
            compose.onNodeWithText("В доп. устройства").assertDoesNotExist()
            compose.onNode(hasText("Pixel 9") and hasSetTextAction()).performTextReplacement("   ")
            compose.onNodeWithText("Сохранить").assertIsNotEnabled()
            compose.onNodeWithText("Отмена").assertIsDisplayed()
        }
    }

    @Test
    fun mandatoryUpdateAllowsLoginAfterLogoutAndReturnsAfterAuthentication() {
        val viewModel = layoutViewModel()
        var state by androidx.compose.runtime.mutableStateOf(com.noki.vpn.LogoutStateReducer.reduce(
            russianState().copy(isAuthenticated = true, androidUpdate = com.noki.vpn.AndroidUpdateUiState(isRequired = true)),
        ))
        render {
            androidx.compose.material3.Text("Войти")
            AppDialogHost(state, viewModel, onOpenVpnSettings = {})
        }.use {
            assertTrue(state.androidUpdate.requiresUpdate)
            compose.onNodeWithText("Войти").assertIsDisplayed()
            compose.onNodeWithText("Необходимо обновить приложение").assertDoesNotExist()
            compose.runOnIdle { state = state.copy(isAuthenticated = true) }
            compose.onNodeWithText("Необходимо обновить приложение").assertIsDisplayed()
        }
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp-420dpi")
    fun mandatoryUpdateHasOneActionIgnoresDismissalAndReusesDownloadProgress() {
        var updates = 0
        var updateState by androidx.compose.runtime.mutableStateOf(com.noki.vpn.AndroidUpdateUiState(
            isRequired = true,
            currentVersionName = "2.2.1",
            update = com.noki.vpn.AndroidUpdateInfo(315, "2.2.2", architecture = "arm64-v8a", apkUrl = "https://example.invalid/update.apk"),
        ))
        render { MandatoryAndroidUpdateDialog(updateState, AppLanguage.RU) { updates++ } }.use {
            compose.onNodeWithText("Необходимо обновить приложение").assertIsDisplayed()
            compose.onAllNodes(hasClickAction()).assertCountEquals(1)
            saveImage("mandatory-update", includeDialogs = true)
            compose.runOnIdle {
                val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog()
                dialog.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_BACK))
                dialog.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_BACK))
                val outside = android.view.MotionEvent.obtain(0, 0, android.view.MotionEvent.ACTION_OUTSIDE, -1f, -1f, 0)
                dialog.onTouchEvent(outside)
                outside.recycle()
                assertTrue(dialog.isShowing)
            }
            compose.onNodeWithText("Обновить").performClick()
            compose.waitForIdle()
            assertEquals(1, updates)
            compose.runOnIdle { updateState = updateState.copy(isDownloading = true) }
            compose.onNodeWithContentDescription("Скачивание обновления").assertIsNotEnabled()
            compose.onAllNodes(androidx.compose.ui.test.hasProgressBarRangeInfo(
                androidx.compose.ui.semantics.ProgressBarRangeInfo.Indeterminate,
            )).assertCountEquals(1)
            assertEquals(1, updates)
            saveImage("mandatory-update-downloading", includeDialogs = true)
            compose.runOnIdle { updateState = updateState.copy(isDownloading = false, isReadyToInstall = true) }
            compose.onNodeWithText("Установить обновление").assertIsDisplayed().performClick()
            compose.waitForIdle()
            assertEquals(2, updates)
        }
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-420dpi")
    fun mandatoryUpdateTitleDoesNotTruncateOnANarrowScreen() {
        val title = "Необходимо обновить приложение"
        val state = com.noki.vpn.AndroidUpdateUiState(isRequired = true, currentVersionName = "2.3.16")
        render { MandatoryAndroidUpdateDialog(state, AppLanguage.RU, onUpdate = {}) }.use {
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            compose.onNodeWithText(title, useUnmergedTree = true).assertIsDisplayed().performSemanticsAction(
                androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult,
            ) { it(layouts) }
            val layout = layouts.single()
            assertFalse(layout.hasVisualOverflow)
            assertEquals(title.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = true))
        }
    }

    @Before
    fun provideInMemoryAndroidKeyStore() {
        android.provider.Settings.Secure.putString(
            RuntimeEnvironment.getApplication().contentResolver,
            android.provider.Settings.Secure.ANDROID_ID,
            "noki-layout-test",
        )
        Security.addProvider(object : Provider("NokiAdaptiveScreenTest", 1.0, "Test-only Android keystore") {
            init { put("KeyStore.AndroidKeyStore", InMemoryAndroidKeyStore::class.java.name) }
        })
    }

    @After
    fun removeInMemoryAndroidKeyStore() {
        Security.removeProvider("NokiAdaptiveScreenTest")
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp-420dpi")
    fun activityPreservesCurrentDisplayDensity() {
        val expected = RuntimeEnvironment.getApplication().resources.configuration
        val controller = Robolectric.buildActivity(com.noki.vpn.MainActivity::class.java)
        val actual = controller.get().resources.configuration
        assertEquals(expected.densityDpi, actual.densityDpi)
        assertEquals(expected.screenWidthDp, actual.screenWidthDp)
        assertEquals(expected.screenHeightDp, actual.screenHeightDp)
        assertEquals(expected.smallestScreenWidthDp, actual.smallestScreenWidthDp)
    }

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
    fun quickSettingsRespectMultiHopAvailability() {
        val viewModel = layoutViewModel()
        val normal = russianState().let { it.copy(userProfile = it.userProfile.copy(selectedPlanTier = "plus")) }
        val ru = normal.copy(advancedSettings = normal.advancedSettings.copy(ruRelayEnabled = true))
        val free = normal.copy(userProfile = normal.userProfile.copy(selectedPlanTier = "free"))
        render { ConnectionSettingsSheet(normal, viewModel) {} }.use {
            compose.onNodeWithText("MultiHop").assertIsEnabled()
        }
        render { ConnectionSettingsSheet(ru, viewModel) {} }.use {
            compose.onNodeWithText("MultiHop").assertIsNotEnabled()
        }
        render { ConnectionSettingsSheet(free, viewModel) {} }.use {
            compose.onNodeWithText("MultiHop").assertDoesNotExist()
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
        assertEquals(com.noki.vpn.vpn.AppVpnService.restartIntent(application).action, services.nextStartedService?.action)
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
    fun homeRefreshUpdatesTheServerSheetAndHomeFromTheSameProbeEvenDuringBackendRefresh() = kotlinx.coroutines.runBlocking {
        val application = RuntimeEnvironment.getApplication()
        val viewModel = layoutViewModel()
        val runtime = org.robolectric.util.ReflectionHelpers.getField<com.noki.vpn.AppUiRuntime>(viewModel, "runtime")
        val workers = kotlinx.coroutines.SupervisorJob()
        org.robolectric.util.ReflectionHelpers.setField(runtime, "scope", kotlinx.coroutines.CoroutineScope(coroutineContext + workers))
        runtime.authSessionCoordinator.restore(runtime.repository.load().copy(backendAccessToken = "test-token"))
        val delay = java.util.concurrent.atomic.AtomicInteger(39)
        val probes = java.util.concurrent.atomic.AtomicInteger()
        org.robolectric.util.ReflectionHelpers.setField(runtime, "clientLatencySampler", com.noki.vpn.data.ClientLatencySampler(
            tcpConnect = { _, _, _ -> probes.incrementAndGet(); delay.get() },
        ))
        val shadow = org.robolectric.Shadows.shadowOf(application)
        while (shadow.nextStartedService != null) Unit
        val node = com.noki.vpn.data.VpnServer("active", "Active", "LV", "lv2", "probe.example", 443, true)
        runtime.uiState = russianState().let { it.copy(
            advancedSettings = it.advancedSettings.copy(ruRelayEnabled = false),
            connectionState = com.noki.vpn.data.VpnConnectionState.CONNECTED,
            connectionLatencyMs = 999,
            locations = listOf(com.noki.vpn.data.ServerLocation("lv2", "LV", "Latvia", "Riga", node.host,
                isOnline = true, servers = listOf(node))),
            userProfile = it.userProfile.copy(selectedServerCode = "lv2"),
            isRefreshingData = true,
        ) }
        try {
            for (sample in listOf(39, 75)) {
                delay.set(sample)
                refreshVisibleScreenData(AppDestination.HOME,
                    { latency -> viewModel.refreshAllData(refreshClientLatency = latency) }, {})
                if (sample == 75) {
                    assertEquals(39, serverMenuLocations(runtime.uiState.locations).single().servers.single().latencyMs)
                    assertEquals("39", currentMetrics(runtime.uiState, HomeDeviceTrafficSnapshot()).latency)
                }
                kotlinx.coroutines.withTimeout(5_000) {
                    while (runtime.uiState.locations.single().servers.single().latencyMs != sample) kotlinx.coroutines.yield()
                }
                val row = serverMenuLocations(runtime.uiState.locations).single().servers.single()
                assertEquals(sample, row.latencyMs)
                assertEquals(row.latencyMs.toString(), currentMetrics(runtime.uiState, HomeDeviceTrafficSnapshot()).latency)
                assertEquals(null, shadow.nextStartedService)
            }
            assertEquals(6, probes.get())
        } finally {
            workers.cancel()
        }
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun avatarGalleryLabelFitsItsMenu() = render {
        PersonalizationAvatarMenu(AppLanguage.RU, true, {}, {})
    }.use {
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        compose.onNodeWithText("Выбрать из галереи", useUnmergedTree = true)
            .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(layouts) }
        saveImage("avatar-menu")
        val layout = layouts.single()
        assertTrue("Gallery label must not be ellipsized", !layout.isLineEllipsized(0))
        assertEquals("Every character must remain visible", layout.layoutInput.text.length, layout.getLineEnd(0, visibleEnd = true))
    }

    @Test
    fun statisticsDayShowsTrafficAndGroupIsCentered() = render {
        StatsScreen(russianState(), liveGlassEnabled = false, showBackground = false)
    }.use {
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        val today = compose.onNodeWithText("Сегодня").fetchSemanticsNode().boundsInRoot
        val year = compose.onNodeWithText("Год").fetchSemanticsNode().boundsInRoot
        assertEquals(root.center.x, (today.left + year.right) / 2f, 12f)
        val monday = compose.onNodeWithContentDescription("Пн: 0 МБ")
        monday.performClick().assertIsSelected()
        compose.onNode(hasText("Пн") and hasText("0 МБ")).assertIsDisplayed()
        monday.performClick().assertIsNotSelected()
        for ((tab, title, first) in listOf(
            Triple("Год", "Трафик за год", "Янв"),
            Triple("Месяц", "Трафик за месяц", "1"),
            Triple("Сегодня", "Трафик за сегодня", "Загрузка"),
            Triple("Неделя", "Трафик за неделю", "Пн"),
        )) {
            compose.onNodeWithText(tab).performClick()
            compose.onNodeWithText(title).assertIsDisplayed()
            compose.onNodeWithContentDescription("$first: 0 МБ").assertIsNotSelected()
        }
    }

    @Test
    fun serverSheetListScrollsWithoutClosing() {
        val countries = (1..30).map { index ->
            com.noki.vpn.data.ServerLocation("c$index", "LV", "Страна $index", "Riga", "example.test", isOnline = true)
        }
        var collapsed = false
        render {
            val backdrop = rememberPrismalGlassLayer()
            Box(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize().prismalGlassLayer(backdrop).background(HomeBgBase))
                HomeServerDropdownOverlay(Modifier.fillMaxSize(), true, 1f, AppLanguage.RU,
                    countries, { collapsed = true }, { _, _ -> },
                    com.noki.vpn.data.UserProfile())
            }
        }.use {
            val list = compose.onNode(androidx.compose.ui.test.hasScrollAction(), useUnmergedTree = true)
            val initialScroll = list.fetchSemanticsNode().config[
                androidx.compose.ui.semantics.SemanticsProperties.VerticalScrollAxisRange
            ].value()
            list.performTouchInput { swipeUp(startY = height * 0.8f, endY = height * 0.2f) }
            compose.waitForIdle()
            val finalScroll = list.fetchSemanticsNode().config[
                androidx.compose.ui.semantics.SemanticsProperties.VerticalScrollAxisRange
            ].value()
            assertTrue("Swipe inside the list must scroll its countries", finalScroll > initialScroll)
            assertFalse("Scrolling countries must not close the sheet", collapsed)
        }
    }

    @Test
    fun serverSheetClosesFromHandle() {
        var collapsed = false
        render {
            HomeServerDropdownOverlay(Modifier.fillMaxSize(), true, 1f, AppLanguage.RU,
                emptyList(), { collapsed = true }, { _, _ -> },
                com.noki.vpn.data.UserProfile())
        }.use {
            compose.onNodeWithText("Автовыбор").assertIsDisplayed()
            val handleInset = NokiUiKitPolicy.homeServerDropdownHandleTouchHeightDp *
                activity.resources.displayMetrics.density / 2f
            compose.mainClock.autoAdvance = false
            try {
                compose.onRoot().performTouchInput { swipeUp(startY = height - handleInset, endY = height * 0.6f) }
                compose.runOnIdle {
                    assertTrue("The close request must not wait for a second animation", collapsed)
                }
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
    }

    @Test
    fun countryExpansionKeepsNodeSelectionAndCollapseWorking() {
        val server = com.noki.vpn.data.VpnServer("lv-1", "Latvia 1", "LV", "lv", "example.test", 443, true)
        val country = com.noki.vpn.data.ServerLocation("lv", "LV", "Латвия", "Riga", "example.test", isOnline = true, servers = listOf(server))
        var selected: Pair<String, com.noki.vpn.data.ServerSelectionMode>? = null
        render {
            HomeServerDropdownOverlay(Modifier.fillMaxSize(), true, 1f, AppLanguage.RU,
                listOf(country), {}, { id, mode -> selected = id to mode },
                com.noki.vpn.data.UserProfile())
        }.use {
            compose.onNodeWithText("Latvia 1").assertDoesNotExist()
            compose.onNodeWithContentDescription("Серверы: Латвия").performClick()
            compose.onNodeWithText("Latvia 1").assertIsDisplayed().performClick()
            assertEquals("lv-1" to com.noki.vpn.data.ServerSelectionMode.SERVER, selected)
            compose.onNodeWithContentDescription("Серверы: Латвия").performClick()
            compose.onNodeWithText("Latvia 1").assertDoesNotExist()
            compose.onNodeWithText("Латвия").performClick()
            assertEquals("lv" to com.noki.vpn.data.ServerSelectionMode.COUNTRY, selected)
            saveImage("server-country-collapsed")
        }
    }

    @Test
    fun serverListEnds24DpAboveHandleAtDifferentScales() {
        for (scale in listOf(1f, 1.4f)) {
            val countries = (1..10).map { index ->
                com.noki.vpn.data.ServerLocation("c$index", "LV", "Страна $index", "Riga", "example.test", isOnline = true)
            }
            render {
                HomeServerDropdownOverlay(Modifier.fillMaxSize(), true, scale, AppLanguage.RU,
                    countries, {}, { _, _ -> }, com.noki.vpn.data.UserProfile())
            }.use {
                val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
                val list = compose.onNode(androidx.compose.ui.test.hasScrollAction(), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
                val density = activity.resources.displayMetrics.density
                val handleTop = root.bottom - (NokiUiKitPolicy.homeServerDropdownHandleBottomPaddingDp +
                    NokiUiKitPolicy.homeServerDropdownHandleHeightDp) * scale * density
                assertEquals("Visible list must reach the handle with a 24dp gap", 24f, (handleTop - list.bottom) / density, 1f)
                saveImage("server-list-extent-$scale")
            }
        }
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
    fun securityAboutSheetShowsCurrentVersionAndLinks() = render {
        SecurityAboutSheet(AppLanguage.RU, {})
    }.use {
        compose.onNodeWithText("О приложении").assertIsDisplayed()
        compose.onNodeWithText("Версия ${com.noki.vpn.BuildConfig.VERSION_NAME}").assertIsDisplayed()
        compose.onNodeWithText("Условия использования").assertIsDisplayed()
        compose.onNodeWithText("Политика конфиденциальности").assertIsDisplayed()
        compose.onNodeWithText("Telegram").assertIsDisplayed()
        compose.onNodeWithText("Сайт Noki").assertIsDisplayed()
        compose.onNode(androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(
            androidx.compose.ui.semantics.SemanticsActions.Expand,
        )).assertDoesNotExist()
        saveImage("security-about", includeDialogs = true)
    }

    @Test
    fun homeRuRouteAppearsInTheServerCardAndProtocolStaysAuto() {
        val viewModel = layoutViewModel()
        for (glass in com.noki.vpn.data.GlassMode.entries) {
            val state = russianState().copy(
                advancedSettings = com.noki.vpn.data.AdvancedSettings(ruRelayEnabled = true),
                connectionState = com.noki.vpn.data.VpnConnectionState.CONNECTED,
                personalizationSettings = russianState().personalizationSettings.copy(glassMode = glass),
                userProfile = com.noki.vpn.data.UserProfile(selectedServerCode = "exit", actualCountryCode = "NL"),
                ruForeignNodes = listOf(com.noki.vpn.data.RuForeignNode("exit", "Нидерланды1", "NL")),
            )
            render {
                HomeScreen(state, viewModel, {}, {}, rememberPrismalGlassLayer(),
                    liveGlassEnabled = false, showBackground = false, showBottomNavigation = false)
            }.use {
                compose.onNodeWithText("RU-реле → Нидерланды1").assertIsDisplayed()
                saveImage("home-ru-route-${glass.name.lowercase()}")
                compose.onNodeWithText("Настройки соединения").performClick()
                compose.onNodeWithText("Auto").assertIsDisplayed()
                compose.onNodeWithText("Готово").assertDoesNotExist()
                compose.onNodeWithText("WireGuard · RU-реле").assertDoesNotExist()
                compose.onNodeWithContentDescription("Закрыть").performClick()
                compose.onNodeWithText("Маршрутизация").assertDoesNotExist()
            }
        }
    }

    @Test
    fun tallHomeKeepsControlsAboveNavigation() = renderHome().use {
        val status = compose.onNodeWithText("Не подключено").fetchSemanticsNode().boundsInRoot
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        val power = compose.onNodeWithContentDescription("Подключить VPN").fetchSemanticsNode().boundsInRoot
        assertEquals(power.width, status.width, 2f)
        assertEquals(root.center.x, (power.right + status.left) / 2f, 2f)
        assertTrue("Connection controls must stay near the bottom navigation", status.center.y > root.height * 0.8f)
        assertSimplePanel(status.left, power.center.y)
        saveImage("home-wide")
    }

    @Test
    fun widePersonalizationUsesAvailableWidth() = checkSettingsWidth("Персонализация", "personalization-wide") {
        PersonalizationScreen(
            state = russianState(), onLanguageChanged = {}, onGlassModeChanged = {},
            onVpnStatusNotificationChanged = {},
            onPickAvatarClicked = {}, onDeleteAvatarClicked = {}, onAvatarEditDenied = {},
            sharedBackdrop = rememberPrismalGlassLayer(), liveGlassEnabled = false, showBackground = false,
        )
    }

    @Test
    fun wideSupportUsesAvailableWidth() = checkSettingsWidth("Поддержка", "support-wide") {
        SupportScreen(russianState(), rememberPrismalGlassLayer(), liveGlassEnabled = false, showBackground = false)
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp-420dpi")
    fun supportOffersExactlyThreeChannelsAndOpensNativeChat() {
        var opened = false
        render {
            SupportScreen(russianState().copy(isAuthenticated = true), rememberPrismalGlassLayer(),
                liveGlassEnabled = false, showBackground = false, onOpenChat = { opened = true })
        }.use {
            compose.onNodeWithText("Онлайн-чат").assertIsDisplayed()
            compose.onNodeWithText("@NokiSupport").assertIsDisplayed()
            compose.onNodeWithText("noki_support@ykino.tech").assertIsDisplayed()
            compose.onNodeWithText("Поддержка").assertIsDisplayed()
            compose.onNodeWithText("Давайте поможем").assertDoesNotExist()
            compose.onNodeWithText("Напишите прямо здесь. История — в вашем аккаунте.").assertDoesNotExist()
            assertEquals(4, compose.onAllNodes(hasClickAction()).fetchSemanticsNodes().size)
            val first = compose.onNodeWithText("Онлайн-чат").fetchSemanticsNode().boundsInRoot
            val last = compose.onNodeWithText("noki_support@ykino.tech").fetchSemanticsNode().boundsInRoot
            val screen = compose.onRoot().fetchSemanticsNode().boundsInRoot
            assertTrue((first.top + last.bottom) / 2f in screen.height * 0.4f..screen.height * 0.6f)
            compose.onNodeWithText("Онлайн-чат").performClick()
            assertTrue(opened)
            saveImage("support-phone")
        }
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp-420dpi")
    fun supportChatShowsHistoryComposerAndRetryWithoutOperatorPresenceClaim() {
        var sent = false
        var retried = false
        val messages = listOf(
            com.noki.vpn.data.BackendSupportMessage(1, "Не удаётся подключиться", "incoming", 1790000000),
            com.noki.vpn.data.BackendSupportMessage(2, "Здравствуйте! Уточните, пожалуйста, что происходит при подключении.", "outgoing", 1790000060),
            com.noki.vpn.data.BackendSupportMessage(3, "Да", "outgoing", 1790000120),
        )
        render {
            SupportScreen(russianState().copy(isAuthenticated = true,
                supportChat = com.noki.vpn.SupportChatState(isOpen = true, hasLoaded = true,
                    messages = messages, draft = "Подключение останавливается", error = "Нет соединения с сервером")),
                rememberPrismalGlassLayer(), liveGlassEnabled = false, showBackground = false,
                onRefreshChat = { if (!it) retried = true }, onSendMessage = { sent = true })
        }.use {
            compose.onNodeWithText("Поддержка Noki").assertIsDisplayed()
            compose.onNodeWithText(messages.last().content).assertIsDisplayed()
            compose.onNodeWithText("Подключение останавливается").assertIsDisplayed()
            compose.onNodeWithText("Повторить").performClick()
            assertTrue(retried)
            compose.onNodeWithContentDescription("Отправить сообщение").performClick()
            assertTrue(sent)
            compose.onNodeWithText("Онлайн").assertDoesNotExist()
            compose.onNodeWithText("Команда Noki").assertDoesNotExist()
            compose.onNodeWithText("История сохранена в аккаунте").assertDoesNotExist()
            assertEquals(2, compose.onAllNodesWithText("Noki").fetchSemanticsNodes().size)
            saveImage("support-chat-phone")
        }
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp-420dpi")
    fun supportChatOpensAtLatestMessageAndCopyMenuDismisses() {
        val messages = (1L..40L).map { com.noki.vpn.data.BackendSupportMessage(it, "Message $it", "incoming", 1790000000 + it,
            status = if (it == 40L) "read" else "sent") }
        render {
            SupportScreen(russianState().copy(isAuthenticated = true,
                supportChat = com.noki.vpn.SupportChatState(isOpen = true, hasLoaded = true, messages = messages)),
                rememberPrismalGlassLayer(), liveGlassEnabled = false, showBackground = false)
        }.use {
            compose.onNodeWithText("Message 40").assertIsDisplayed()
            compose.onNodeWithText("Message 1").assertDoesNotExist()
            compose.onNodeWithContentDescription("Прочитано поддержкой").assertIsDisplayed()
            compose.onNodeWithText("Message 40").performTouchInput { longClick() }
            compose.onNodeWithText("Копировать").assertIsDisplayed().performClick()
            compose.onNodeWithText("Копировать").assertDoesNotExist()
            saveImage("support-chat-compact-latest")
        }
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp-420dpi", shadows = [com.noki.vpn.SupportFileProviderFixture::class])
    @OptIn(coil3.annotation.DelicateCoilApi::class)
    fun supportChatDisplaysMediaAndFilesAndAllowsSendingWithoutCaption() {
        val picks = mutableListOf<Boolean>()
        var sent = false
        var removed = false
        var opened: Long? = null
        var saved: Long? = null
        val image = com.noki.vpn.SupportChatFiles.destination(RuntimeEnvironment.getApplication())
        val bitmap = android.graphics.Bitmap.createBitmap(180, 120, android.graphics.Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.rgb(58, 112, 103))
        image.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        // Test-only fetcher bypasses Android/Linux descriptor paths on the Windows Robolectric host.
        SingletonImageLoader.setUnsafe {
            ImageLoader.Builder(RuntimeEnvironment.getApplication()).components {
                add(object : Fetcher.Factory<coil3.Uri> {
                    override fun create(data: coil3.Uri, options: Options, imageLoader: ImageLoader): Fetcher? =
                        if (data.scheme != "content") null else object : Fetcher {
                            override suspend fun fetch(): FetchResult = ImageFetchResult(bitmap.asImage(), false, DataSource.DISK)
                        }
                })
            }.build()
        }
        val photo = com.noki.vpn.data.BackendSupportAttachment(10, 2, "image", "photo.png", image.length(), "image/png")
        val file = com.noki.vpn.data.BackendSupportAttachment(11, 3, "file", "instructions.pdf", 2048, "application/pdf")
        val messages = listOf(com.noki.vpn.data.BackendSupportMessage(2, "Проверьте настройки", "outgoing", 1790000060, listOf(photo)),
            com.noki.vpn.data.BackendSupportMessage(3, "", "incoming", 1790000120, listOf(file)))
        render {
            SupportScreen(russianState().copy(isAuthenticated = true, supportChat = com.noki.vpn.SupportChatState(isOpen = true,
                hasLoaded = true, messages = messages, attachmentFiles = mapOf(10L to image.path),
                pendingAttachments = listOf(com.noki.vpn.data.SupportAttachmentDraft(image.path, "diagnostic.txt", "text/plain", 0)))),
                rememberPrismalGlassLayer(), liveGlassEnabled = false, showBackground = false,
                onPickAttachment = { picks.add(it) }, onRemoveAttachment = { removed = true }, onSendMessage = { sent = true },
                onOpenAttachment = { opened = it.id }, onSaveAttachment = { saved = it.id })
        }.use {
            compose.onNodeWithText("instructions.pdf").assertIsDisplayed()
            saveImage("support-chat-media-phone")
            compose.onNodeWithContentDescription("photo.png").assertIsDisplayed()
            compose.onNodeWithContentDescription("Сохранить instructions.pdf").performClick()
            assertEquals(11L, saved)
            compose.onAllNodesWithText("Открыть")[0].performClick()
            assertEquals(11L, opened)
            val attach = compose.onNodeWithContentDescription("Прикрепить медиа или файл")
            attach.performClick()
            compose.onNodeWithText("Фото и видео").assertIsDisplayed()
            saveImage("support-attachment-chooser")
            compose.onNodeWithContentDescription("Закрыть").performClick()
            assertTrue(picks.isEmpty())
            attach.performClick()
            compose.onNodeWithText("Фото и видео").performClick()
            attach.performClick()
            compose.onNodeWithText("Файлы").performClick()
            assertEquals(listOf(true, false), picks)
            compose.onNodeWithContentDescription("Отправить сообщение").performClick(); assertTrue(sent)
            compose.onNodeWithContentDescription("Убрать вложение").performClick(); assertTrue(removed)
            saveImage("support-chat-media-phone")
        }
    }

    @Test
    fun wideSecurityUsesAvailableWidth() {
        val viewModel = layoutViewModel()
        checkSettingsWidth("Безопасность", "security-wide") {
            SecurityScreen(russianState(), viewModel, {}, rememberPrismalGlassLayer(), liveGlassEnabled = false, showBackground = false)
        }
    }

    @Test
    fun wideAdvancedSettingsUsesAvailableWidth() {
        val viewModel = layoutViewModel()
        checkSettingsWidth("Расширенные настройки", "advanced-wide") {
            AdvancedSettingsScreen(russianState(), viewModel, rememberPrismalGlassLayer(), liveGlassEnabled = false, showBackground = false)
        }
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp-420dpi")
    fun bypassRuleCounterIncludesTheEnabledBuiltInRule() {
        val viewModel = layoutViewModel()
        val defaults = com.noki.vpn.data.DefaultStoredSettingsFactory.create().advancedSettings
        val state = russianState()
        var rules by androidx.compose.runtime.mutableStateOf(defaults)
        render {
            AdvancedSettingsScreen(state.copy(advancedSettings = rules), viewModel, rememberPrismalGlassLayer(),
                liveGlassEnabled = false, showBackground = false)
        }.use {
            compose.onNodeWithText("1 домен").performScrollTo().assertIsDisplayed()
            saveImage("advanced-rule-count-phone")

            compose.runOnIdle { rules = defaults.copy(bypassDomains = defaults.bypassDomains + "domain:example.com") }
            compose.onNodeWithText("2 домена").assertIsDisplayed()

            compose.runOnIdle { rules = defaults.copy(bypassDomains = emptyList()) }
            compose.onAllNodesWithText("0 доменов").assertCountEquals(2)
        }
    }

    @Test
    fun ordinaryFreeHidesPaidConnectionControlsButFreePlusKeepsThem() {
        val viewModel = layoutViewModel()
        for (tier in listOf("free", "free-plus", "plus")) {
            val state = russianState().let { it.copy(userProfile = it.userProfile.copy(
                selectedPlanCodeRaw = tier, selectedPlanTier = tier,
            )) }
            render {
                AdvancedSettingsScreen(state, viewModel, rememberPrismalGlassLayer(),
                    liveGlassEnabled = false, showBackground = false)
            }.use {
                for (title in listOf("YouTube без рекламы", "MultiHop", "RU-реле", "Игровой режим")) {
                    if (tier == "free") compose.onNodeWithText(title).assertDoesNotExist()
                    else compose.onNodeWithText(title).assertExists()
                }
                compose.onNodeWithText("Протокол").assertExists()
                compose.onNodeWithText("Kill-switch").assertExists()
                saveImage("advanced-settings-$tier")
            }
        }
    }

    @Test
    fun ruRelayModeHidesProtocolAndManualRelayControls() {
        val viewModel = layoutViewModel()
        val normal = russianState().let { it.copy(userProfile = it.userProfile.copy(selectedPlanTier = "plus")) }
        render {
            AdvancedSettingsScreen(normal, viewModel, rememberPrismalGlassLayer(),
                liveGlassEnabled = false, showBackground = false)
        }.use {
            compose.onNodeWithText("MultiHop").assertExists()
            compose.onNodeWithText("Протокол").assertExists()
            compose.onNodeWithText("Автопуть").assertDoesNotExist()
        }
        val ru = normal.copy(advancedSettings = normal.advancedSettings.copy(ruRelayEnabled = true))
        render {
            AdvancedSettingsScreen(ru, viewModel, rememberPrismalGlassLayer(),
                liveGlassEnabled = false, showBackground = false)
        }.use {
            compose.onNodeWithText("MultiHop").assertExists()
            compose.onNodeWithText("Протокол").assertDoesNotExist()
            compose.onNodeWithText("Автопуть").assertDoesNotExist()
            compose.onNodeWithText("Выбрать сервер реле").assertDoesNotExist()
            compose.onNodeWithText("RU-реле").assertExists()
            compose.onNodeWithText("WireGuard").assertDoesNotExist()
            compose.onNodeWithText("Подключение через российское реле по WireGuard").assertDoesNotExist()
            compose.onNodeWithText("RU-реле выбирается автоматически с учётом задержки и веса").assertDoesNotExist()
        }
    }

    @Test
    fun multiHopWithoutRuKeepsProtocolControlsVisible() {
        val viewModel = layoutViewModel()
        val normal = russianState().let { it.copy(userProfile = it.userProfile.copy(selectedPlanTier = "plus")) }
        val pair = normal.copy(advancedSettings = normal.advancedSettings.copy(
            multiHop = com.noki.vpn.data.MultiHopSettings(enabled = true),
            ruRelayEnabled = false, protocol = com.noki.vpn.data.VpnProtocol.NOKINV,
            endpointSelectionMode = com.noki.vpn.data.EndpointSelectionMode.MANUAL,
        ))
        render {
            AdvancedSettingsScreen(pair, viewModel, rememberPrismalGlassLayer(),
                liveGlassEnabled = false, showBackground = false)
        }.use {
            compose.onNodeWithText("Автовыбор протокола").assertDoesNotExist()
            val protocol = compose.onNode(hasText("Протокол") and hasClickAction())
            protocol.assertIsDisplayed()
            saveImage("multihop-manual-protocol")
            protocol.performClick()
            compose.onNodeWithText("Выберите протокол").assertIsDisplayed()
            compose.onNodeWithText("Подобрать автоматически").assertIsDisplayed()
        }
    }

    @Test
    fun gamingToggleFollowsRuRelayAndRemainsReachableWhenEnabled() {
        val viewModel = layoutViewModel()
        val normal = russianState().let { it.copy(userProfile = it.userProfile.copy(selectedPlanTier = "plus")) }
        var state by androidx.compose.runtime.mutableStateOf(normal)
        render {
            AdvancedSettingsScreen(state, viewModel, rememberPrismalGlassLayer(),
                liveGlassEnabled = false, showBackground = false)
        }.use {
            compose.onNodeWithText("Протокол").assertIsDisplayed()
            compose.onNodeWithText("Игровой режим").performScrollTo().assertIsDisplayed()
            val gaming = compose.onNodeWithText("Игровой режим").fetchSemanticsNode().boundsInRoot
            val relay = compose.onNodeWithText("RU-реле").fetchSemanticsNode().boundsInRoot
            assertTrue(gaming.top > relay.bottom)
            compose.runOnIdle { state = normal.copy(advancedSettings = normal.advancedSettings.copy(gamingModeEnabled = true)) }
            compose.onNodeWithText("Игровой режим").assertIsDisplayed()
            compose.onNodeWithText("Протокол").assertDoesNotExist()
            compose.runOnIdle { state = normal }
            compose.onNodeWithText("Протокол").performScrollTo().assertIsDisplayed()
        }
        renderHome(normal).use {
            compose.onNodeWithText("Игровой режим").assertDoesNotExist()
        }
    }

    @Test
    fun manualProtocolSelectionRestartsAnActiveVpnAfterPersisting() {
        val application = RuntimeEnvironment.getApplication()
        val viewModel = layoutViewModel()
        val runtime = org.robolectric.util.ReflectionHelpers.getField<com.noki.vpn.AppUiRuntime>(viewModel, "runtime")
        val shadow = org.robolectric.Shadows.shadowOf(application)
        while (shadow.nextStartedService != null) Unit
        val option = com.noki.vpn.data.EndpointGroupPolicy.manualOptions(listOf(
            com.noki.vpn.data.VpnEndpointOption(code = "reality-test", host = "node.example", security = "reality",
                transport = "xhttp", transportMode = "stream-up"))).single()
        for (connection in listOf(com.noki.vpn.data.VpnConnectionState.CONNECTED,
            com.noki.vpn.data.VpnConnectionState.CONNECTING, com.noki.vpn.data.VpnConnectionState.DISCONNECTED)) {
            runtime.uiState = russianState().let { it.copy(connectionState = connection,
                endpointOptions = listOf(option), endpointOptionsCountryCode = it.userProfile.selectedCountryCode,
                advancedSettings = it.advancedSettings.copy(ruRelayEnabled = false, gamingModeEnabled = false)) }
            viewModel.selectManualEndpoint(option)
            assertEquals(option.code, runtime.repository.load().advancedSettings.manualEndpointCode)
            val command = shadow.nextStartedService
            assertEquals(if (connection == com.noki.vpn.data.VpnConnectionState.DISCONNECTED) null
                else com.noki.vpn.vpn.AppVpnService.restartIntent(application).action, command?.action)
            assertEquals(null, shadow.nextStartedService)
            viewModel.changeProtocol(com.noki.vpn.data.VpnProtocol.TLS)
            assertEquals(com.noki.vpn.data.VpnProtocol.TLS, runtime.repository.load().advancedSettings.protocol)
            assertEquals(if (connection == com.noki.vpn.data.VpnConnectionState.DISCONNECTED) null
                else com.noki.vpn.vpn.AppVpnService.restartIntent(application).action, shadow.nextStartedService?.action)
            assertEquals(null, shadow.nextStartedService)
        }
    }

    @Test
    fun notificationPreferenceIsAnActionWithoutToggle() {
        render {
            PersonalizationScreen(russianState(), {}, {}, {}, {}, {}, {},
                rememberPrismalGlassLayer(), liveGlassEnabled = false, showBackground = false)
        }.use {
            val row = compose.onNode(hasText("Статус в уведомлении") and hasClickAction())
            row.performScrollTo().assertIsDisplayed().performClick()
            val intent = org.robolectric.Shadows.shadowOf(activity).nextStartedActivity
            assertEquals(android.provider.Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS, intent.action)
            compose.onNodeWithContentDescription("Системные настройки").assertExists()
            saveImage("personalization-notification-action")
        }
    }

    private fun russianState() = com.noki.vpn.SettingsPreparedStatePolicy.withPreparedSettingsState(
        AppUiState(personalizationSettings = PersonalizationSettings(language = AppLanguage.RU)),
    )

    @Test
    fun multiHopEditorIsUnavailableWhileRuRelayIsEnabled() {
        val normal = russianState()
        val state = normal.copy(advancedSettings = normal.advancedSettings.copy(ruRelayEnabled = true))
        val viewModel = layoutViewModel()
        render {
            MultiHopScreen(state, viewModel, rememberPrismalGlassLayer(),
                liveGlassEnabled = false, showBackground = false)
        }.use {
            compose.onNodeWithText("Выключите RU-реле, чтобы включить MultiHop.").assertIsDisplayed()
            compose.onNodeWithText("Сохранить").assertDoesNotExist()
        }
    }

    @Test
    fun multiHopSharedControlsSaveDistinctNodesWithoutEnablingRu() = saveMultiHopPair(ruRelayEnabled = false)

    private fun saveMultiHopPair(ruRelayEnabled: Boolean) {
        val viewModel = layoutViewModel()
        viewModel.setMultiHop(com.noki.vpn.data.MultiHopSettings())
        viewModel.setRuRelayEnabled(ruRelayEnabled)
        val normal = russianState()
        val entryNodeId = "11111111-1111-4111-8111-111111111111"
        val exitNodeId = "22222222-2222-4222-8222-222222222222"
        val state = normal.copy(
            advancedSettings = normal.advancedSettings.copy(ruRelayEnabled = ruRelayEnabled),
            locations = listOf(com.noki.vpn.data.ServerLocation("lv", "LV", "Латвия", "", "", isOnline = true,
                servers = listOf(entryNodeId to "Нода a", exitNodeId to "Нода b",
                    "33333333-3333-4333-8333-333333333333" to "Нода c").map { (id, name) ->
                    com.noki.vpn.data.VpnServer(id, name, if (name == "Нода c") "AT" else "LV", "lv", "", null, true,
                        latencyMs = if (name == "Нода a") 25 else null,
                        multiHopEntryAvailable = true, multiHopExitAvailable = true)
                })),
            ruForeignNodes = listOf(
                com.noki.vpn.data.RuForeignNode(entryNodeId, "Нода a", "LV", latencyMs = 25),
                com.noki.vpn.data.RuForeignNode(exitNodeId, "Нода b", "LV"),
                com.noki.vpn.data.RuForeignNode("33333333-3333-4333-8333-333333333333", "Нода c", "AT"),
            ),
        )
        render {
            MultiHopScreen(state, viewModel, rememberPrismalGlassLayer(),
                liveGlassEnabled = false, showBackground = false)
        }.use {
            compose.onNodeWithText("Входной сервер").assertDoesNotExist()
            compose.onNode(androidx.compose.ui.test.SemanticsMatcher.expectValue(
                androidx.compose.ui.semantics.SemanticsProperties.Role,
                androidx.compose.ui.semantics.Role.Switch,
            )).performClick()
            compose.onNodeWithText("Нода a").assertDoesNotExist()
            compose.onNodeWithContentDescription("Входной сервер: Выбрать").assertExists()
            compose.onNodeWithContentDescription("Выходной сервер: Выбрать").assertExists()
            compose.onNodeWithText("Сохранить").performScrollTo().performClick()
            compose.onNodeWithText("Выберите вход").assertExists()
            compose.runOnIdle { assertFalse(viewModel.uiState.advancedSettings.multiHop.enabled) }
            compose.onNodeWithContentDescription("Входной сервер: Выбрать").performScrollTo().performClick()
            compose.onNodeWithContentDescription("MultiHop server picker: Входной сервер").assertIsDisplayed()
            compose.onNodeWithText("25 мс").assertIsDisplayed()
            compose.onNodeWithText("Латвия").assertIsDisplayed()
            compose.onNodeWithText("Нода a").assertDoesNotExist()
            compose.onNodeWithText("Нода c").assertDoesNotExist()
            assertTrue("Countries are grouped before node selection", compose.onNodeWithText("Австрия")
                .fetchSemanticsNode().boundsInRoot.top < compose.onNodeWithText("Латвия")
                .fetchSemanticsNode().boundsInRoot.top)
            saveImage("multihop-server-list-${if (ruRelayEnabled) "ru" else "no-ru"}", includeDialogs = true)
            compose.onNodeWithContentDescription("Закрыть выбор сервера").performClick()
            compose.onNodeWithContentDescription("MultiHop server picker: Входной сервер").assertDoesNotExist()
            compose.onNodeWithText("Нода a").assertDoesNotExist()
            compose.onNodeWithContentDescription("Входной сервер: Выбрать").performClick()
            compose.onNodeWithContentDescription("Серверы: Латвия").performClick()
            compose.onNodeWithText("Нода a").performClick()
            compose.onNodeWithContentDescription("MultiHop server picker: Входной сервер").assertDoesNotExist()
            compose.onNodeWithContentDescription("Выходной сервер: Выбрать").performScrollTo().performClick()
            compose.onNodeWithContentDescription("Серверы: Латвия").performClick()
            // The modal hides the entry row beneath it. The entry must also be absent from the exit list.
        compose.onNodeWithContentDescription("Входной сервер: Нода a").assertDoesNotExist()
        compose.onNodeWithText("Нода a").assertDoesNotExist()
            compose.onNodeWithText("Нода b").performClick()
            compose.onNodeWithContentDescription("Входной сервер: Нода a").assertExists()
            compose.onNodeWithContentDescription("Выходной сервер: Нода b").assertExists()
            saveImage("multihop-simple-${if (ruRelayEnabled) "ru" else "no-ru"}")
            compose.onNodeWithText("Сохранить").performScrollTo().performClick()
            compose.onNodeWithText("Выбрать ручной MultiHop?").assertDoesNotExist()
            compose.onNodeWithText("RU-реле будет выключено.").assertDoesNotExist()
            compose.runOnIdle {
                val persisted = SettingsRepository(RuntimeEnvironment.getApplication()).load()
                assertEquals(ruRelayEnabled, persisted.advancedSettings.ruRelayEnabled)
                assertTrue(persisted.advancedSettings.multiHop.enabled)
                assertEquals(entryNodeId, persisted.advancedSettings.multiHop.entry?.nodeId)
                assertEquals(exitNodeId, persisted.advancedSettings.multiHop.exit?.nodeId)
            }
        }
    }

    @Test
    fun emailLoginFieldsScaleWithTheirWidth() {
        val viewModel = layoutViewModel()
        render {
            LoginScreen(russianState().copy(authStep = AuthStep.EMAIL_LOGIN), viewModel, false, {}, {}, {}, {})
        }.use {
            val button = compose.onNode(hasText("Войти") and hasClickAction()).fetchSemanticsNode().boundsInRoot
            assertTrue("Login button must keep its design aspect ratio", button.height / button.width > 0.145f)
            saveImage("login-wide")
        }
    }

    private fun dispatchIme(bottom: Int) = compose.runOnIdle {
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(activity.window, false)
        androidx.core.view.ViewCompat.dispatchApplyWindowInsets(
            activity.window.decorView,
            androidx.core.view.WindowInsetsCompat.Builder()
                .setInsets(androidx.core.view.WindowInsetsCompat.Type.ime(), androidx.core.graphics.Insets.of(0, 0, 0, bottom))
                .setVisible(androidx.core.view.WindowInsetsCompat.Type.ime(), bottom > 0)
                .build(),
        )
    }

    @Test
    @Config(qualifiers = "w390dp-h844dp-mdpi")
    fun recoveryKeepsBackProgressCellsAndActionAboveKeyboard() {
        val model = layoutViewModel()
        val runtime = org.robolectric.util.ReflectionHelpers.getField<com.noki.vpn.AppUiRuntime>(model, "runtime")
        runtime.uiState = russianState().copy(passwordRecoveryForm = com.noki.vpn.PasswordRecoveryFormState(
            email = "test@example.com", codeSent = true, showCodeField = true, codeCooldownSeconds = 28,
        ))
        render { PasswordRecoveryScreen(model.uiState, model, false) }.use {
            checkEmailCodeForm("test@example.com", "Шаг 2 из 3", "Далее")
            assertEquals("034178", model.uiState.passwordRecoveryForm.verificationCode)
        }
    }

    @Test
    @Config(qualifiers = "w390dp-h844dp-mdpi")
    fun registrationUsesTheSameEmailCodeFormAboveKeyboard() {
        val model = layoutViewModel()
        val runtime = org.robolectric.util.ReflectionHelpers.getField<com.noki.vpn.AppUiRuntime>(model, "runtime")
        runtime.uiState = russianState().copy(
            authStep = AuthStep.REGISTRATION_CODE,
            registrationForm = com.noki.vpn.RegistrationFormState(
                email = "register@example.com", codeSent = true, codeCooldownSeconds = 28,
            ),
        )
        render { RegistrationScreen(model.uiState, model, false) }.use {
            checkEmailCodeForm("register@example.com", "Шаг 2 из 4", "Продолжить")
            assertEquals("034178", model.uiState.registrationForm.verificationCode)
        }
    }

    @Test
    @Config(qualifiers = "w390dp-h844dp-mdpi")
    fun accountUsesTheSameCodeFormForCurrentNewAndFirstEmail() {
        val model = layoutViewModel()
        val runtime = org.robolectric.util.ReflectionHelpers.getField<com.noki.vpn.AppUiRuntime>(model, "runtime")
        fun checkEmail(email: String, hasEmail: Boolean, current: Boolean, progress: String, submit: String) {
            val state = russianState()
            val action = com.noki.vpn.AccountSecurityActionState.Email(
                email = email, verifyingCurrentEmail = current, codeSent = true, cooldownSeconds = 28,
            )
            runtime.uiState = state.copy(
                userProfile = state.userProfile.copy(hasRealEmail = hasEmail),
                accountSecurityState = com.noki.vpn.AccountSecurityUiState(action),
            )
            render { AccountCredentialChangeScreen(model.uiState, model, false) }.use {
                checkEmailCodeForm(email, progress, submit)
                val updated = model.uiState.accountSecurityState.action as com.noki.vpn.AccountSecurityActionState.Email
                assertEquals("034178", updated.verificationCode)
            }
        }
        checkEmail("current@example.com", true, true, "Шаг 2 из 4", "Далее")
        checkEmail("new@example.com", true, false, "Шаг 4 из 4", "Сменить e-mail")
        checkEmail("first@example.com", false, false, "Шаг 2 из 2", "Привязать e-mail")
    }

    private fun checkEmailCodeForm(email: String, progress: String, submit: String) {
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        dispatchIme(300)
        val cells = compose.onNode(hasSetTextAction()).assertIsDisplayed()
        val back = compose.onNodeWithContentDescription("Назад").assertIsDisplayed().fetchSemanticsNode()
        val field = cells.fetchSemanticsNode().boundsInRoot
        compose.onNodeWithText(progress).assertIsDisplayed()
        compose.onNodeWithText("Код подтверждения").assertIsDisplayed()
        compose.onNodeWithText("Введите код, который мы отправили на\n$email").assertIsDisplayed()
        val resend = compose.onNodeWithText("Отправить повторно через 28 с").assertIsDisplayed().assertIsNotEnabled()
        val next = compose.onNodeWithText(submit).assertIsDisplayed().assertIsNotEnabled()
        assertTrue(back.boundsInRoot.bottom < field.top)
        assertTrue(field.bottom <= resend.fetchSemanticsNode().boundsInRoot.top)
        assertTrue(next.fetchSemanticsNode().boundsInRoot.bottom <= root.bottom - 300)
        cells.performTextReplacement("5372")
        next.assertIsNotEnabled()
        cells.performTextReplacement("03 41-78")
        next.assertIsEnabled()
    }

    @Test
    @Config(qualifiers = "w412dp-h800dp-xxhdpi")
    fun loginKeepsFieldsAndBothActionsAboveKeyboard() {
        val viewModel = layoutViewModel()
        render {
            LoginScreen(russianState().copy(authStep = AuthStep.EMAIL_LOGIN), viewModel, false, {}, {}, {}, {})
        }.use {
            val email = compose.onNode(hasSetTextAction() and hasText("E-mail", substring = true))
            val action = compose.onNode(hasText("Войти") and hasClickAction())
            val emailBefore = email.fetchSemanticsNode().boundsInRoot
            val actionBefore = action.fetchSemanticsNode().boundsInRoot
            val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
            val imeHeight = 900
            dispatchIme(imeHeight)
            compose.waitForIdle()
            val emailAfter = email.fetchSemanticsNode().boundsInRoot
            val actionAfter = action.fetchSemanticsNode().boundsInRoot
            val back = compose.onNodeWithText("Назад").assertIsDisplayed().fetchSemanticsNode()
            assertTrue(back.boundsInRoot.top >= actionAfter.bottom)
            assertTrue(back.boundsInRoot.bottom <= root.bottom - imeHeight)
            assertTrue(actionAfter.top < actionBefore.top && emailAfter.bottom < actionAfter.top)
            assertTrue("Login action must clear the keyboard", actionAfter.bottom < root.bottom - imeHeight)
            saveImage("login-keyboard")
            dispatchIme(0)
            compose.waitForIdle()
            assertEquals(emailBefore.top, email.fetchSemanticsNode().boundsInRoot.top, 1f)
        }
    }

    @Test
    @Config(qualifiers = "w412dp-h917dp-xxhdpi")
    fun welcomeUsesOriginalButtonBounds() {
        val viewModel = layoutViewModel()
        render {
            LoginScreen(russianState().copy(authStep = AuthStep.WELCOME), viewModel, false, {}, {}, {}, {})
        }.use {
            val density = activity.resources.displayMetrics.density
            fun bounds(text: String) = compose.onNode(hasText(text) and hasClickAction())
                .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val signIn = bounds("Войти")
            val create = bounds("Создать аккаунт")
            val telegram = bounds("Войти с Telegram")
            val google = bounds("Войти с Google")
            assertEquals(370f * density, signIn.width, 1f)
            assertEquals(60f * density, signIn.height, 1f)
            assertEquals(45f * density, create.height, 1f)
            assertEquals(15f * density, create.top - signIn.bottom, 1f)
            assertEquals(30f * density, telegram.top - create.bottom, 1f)
            assertEquals(180f * density, telegram.width, 1f)
            assertEquals(55f * density, telegram.height, 1f)
            assertEquals(telegram.width, google.width, 1f)
            assertEquals(telegram.top, google.top, 1f)
            assertTrue(bounds("Поддержка").bottom < signIn.top)
        }
    }

    @Test
    fun routingExposesOneSelectableTargetPerOption() {
        var mode by androidx.compose.runtime.mutableStateOf(AppFilterMode.ONLY_SELECTED)
        render {
            AdvancedFilterCard(mode, AppLanguage.RU, 3, null, { mode = it }, {})
        }.use {
            val all = compose.onNodeWithText("Все приложения")
            val selected = compose.onNodeWithText("Только отмеченные")
            assertEquals(androidx.compose.ui.semantics.Role.RadioButton,
                all.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Role])
            selected.assertIsSelected()
            all.assertIsNotSelected().performClick()
            all.assertIsSelected()
            selected.assertIsNotSelected()
            compose.onNodeWithText("Выбрано 3").assertIsDisplayed()
        }
    }

    @Test
    fun settingsRowsScaleWithTheirWidth() {
        val viewModel = layoutViewModel()
        render {
            SettingsScreen(russianState(), viewModel, rememberPrismalGlassLayer(), liveGlassEnabled = false,
                showBackground = false, showBottomNavigation = false)
        }.use {
            val row = compose.onNode(hasText("Устройства") and hasClickAction()).fetchSemanticsNode().boundsInRoot
            assertEquals(76f * 1.12f * activity.resources.displayMetrics.density, row.height, 1f)
            assertSimplePanel(row.left, row.center.y)
            saveImage("settings-wide")
        }
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun narrowSettingsRetainOriginalMenuScale() {
        val viewModel = layoutViewModel()
        render {
            SettingsScreen(russianState(), viewModel, rememberPrismalGlassLayer(), liveGlassEnabled = false,
                showBackground = false, showBottomNavigation = false)
        }.use {
            val row = compose.onNode(hasText("Устройства") and hasClickAction()).fetchSemanticsNode().boundsInRoot
            assertEquals(76f * activity.resources.displayMetrics.density, row.height, 1f)
            val textLayouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            compose.onNodeWithText("Устройства", useUnmergedTree = true)
                .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(textLayouts) }
            assertEquals(16f, textLayouts.single().layoutInput.style.fontSize.value, 0.01f)
        }
    }

    @Test fun registrationEmailScales() = checkRegistration(AuthStep.REGISTRATION_EMAIL, "Получить код", "registration-email")
    @Test fun registrationCodeScales() = checkRegistration(AuthStep.REGISTRATION_CODE, "Продолжить", "registration-code")
    @Test fun registrationProfileScales() = checkRegistration(AuthStep.REGISTRATION_PROFILE, "Продолжить", "registration-profile")
    @Test fun registrationPasswordScales() = checkRegistration(AuthStep.REGISTRATION_PASSWORD, "Создать аккаунт", "registration-password")

    private fun checkRegistration(step: AuthStep, button: String, image: String) {
        val viewModel = layoutViewModel()
        render { RegistrationScreen(russianState().copy(authStep = step), viewModel, false) }.use {
            checkActionAspect(button)
            saveImage(image)
        }
    }

    @Test fun inviteCodeScales() {
        val viewModel = layoutViewModel()
        render { InviteDeviceScreen(russianState(), viewModel, false) }.use {
            checkActionAspect("Подключить")
            saveImage("invite-code-wide")
        }
    }

    @Test fun changeEmailScales() = checkCredential(com.noki.vpn.AccountSecurityActionState.Email(codeSent = true), "Сменить e-mail", "change-email-wide")
    @Test fun changePasswordScales() = checkCredential(com.noki.vpn.AccountSecurityActionState.Password(), "Задать пароль", "change-password-wide")

    private fun checkCredential(action: com.noki.vpn.AccountSecurityActionState, button: String, image: String) {
        val viewModel = layoutViewModel()
        val state = russianState().copy(accountSecurityState = com.noki.vpn.AccountSecurityUiState(action))
        render { AccountCredentialChangeScreen(state, viewModel, false) }.use {
            checkActionAspect(button)
            saveImage(image)
        }
    }

    private fun checkActionAspect(text: String) {
        val bounds = compose.onNode(hasText(text) and hasClickAction()).fetchSemanticsNode().boundsInRoot
        assertTrue("Action must scale with its width", bounds.height / bounds.width > 0.145f)
        compose.onNode(hasText(text) and hasClickAction()).assertIsDisplayed()
    }

    @Test fun applicationsScale() {
        val viewModel = layoutViewModel()
        render { AppFilterScreen(russianState(), viewModel, rememberPrismalGlassLayer(), false, false) }.use {
            checkActionAspect("Применить")
            saveImage("apps-wide")
        }
    }

    @Test fun alwaysOnRulesScale() = checkRules(SiteRulesMode.ALWAYS_ON, "rules-always-wide")
    @Test fun bypassRulesScale() = checkRules(SiteRulesMode.BYPASS, "rules-bypass-wide")
    @Test
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun russianResourcesRuleFitsAndExplainsPermanentDirectRouting() {
        val viewModel = layoutViewModel()
        val state = russianState().let { current ->
            current.copy(advancedSettings = current.advancedSettings.copy(
                bypassDomains = listOf(com.noki.vpn.data.DomainRulePolicy.RUSSIAN_RESOURCES_RULE),
            ))
        }
        render { SiteRulesScreen(state, viewModel, SiteRulesMode.BYPASS,
            liveGlassEnabled = false, showBackground = false) }.use {
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            compose.onNodeWithText("Российские ресурсы", useUnmergedTree = true)
                .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(layouts) }
            assertFalse("Russian resources label must fit", layouts.single().isLineEllipsized(0))
            compose.onNodeWithText("Всегда напрямую").assertIsDisplayed()
            compose.onNodeWithText("Изм.").assertDoesNotExist()
            saveImage("rules-bypass-on-narrow")
        }
    }
    private fun checkRules(mode: SiteRulesMode, image: String) {
        val viewModel = layoutViewModel()
        render { SiteRulesScreen(russianState(), viewModel, mode, liveGlassEnabled = false, showBackground = false) }.use {
            val action = compose.onNode(hasText("Добавить домен") and hasClickAction()).fetchSemanticsNode().boundsInRoot
            assertTrue("Rule editor button must scale", action.height > 140f)
            saveImage(image)
        }
    }

    @Test fun statisticsScale() = render { StatsScreen(russianState(), false, false) }.use {
        val header = compose.onNodeWithText("Статистика").fetchSemanticsNode().boundsInRoot
        assertTrue("Statistics title must match the shared scale", header.height > 95f)
        val day = compose.onNodeWithText("Пн").fetchSemanticsNode().boundsInRoot
        val metric = compose.onNodeWithText("Онлайн").fetchSemanticsNode().boundsInRoot
        assertTrue("The chart must precede the metrics", metric.top - day.bottom in 1f..700f)
        saveImage("stats-wide")
    }

    @Test
    @Config(qualifiers = "w512dp-h500dp-xxhdpi")
    fun shortPasswordChangeCanScrollToAction() {
        val state = russianState().copy(accountSecurityState = com.noki.vpn.AccountSecurityUiState(
            com.noki.vpn.AccountSecurityActionState.Password()))
        val viewModel = layoutViewModel()
        render { AccountCredentialChangeScreen(state, viewModel, false) }.use {
            compose.onNodeWithText("Задать пароль").performScrollTo().assertIsDisplayed()
            saveImage("change-password-short")
        }
    }

    @Test
    @Config(qualifiers = "w512dp-h500dp-xxhdpi")
    fun shortRecoveryCanScrollToAction() {
        val state = russianState().let { it.copy(passwordRecoveryForm = it.passwordRecoveryForm.copy(passwordStepVisible = true)) }
        val viewModel = layoutViewModel()
        render { PasswordRecoveryScreen(state, viewModel, false) }.use {
            compose.onNodeWithText("Изменить пароль").performScrollTo().assertIsDisplayed()
            saveImage("recovery-short")
        }
    }

    @Test
    @Config(qualifiers = "w512dp-h500dp-xxhdpi")
    fun shortRegistrationCanScrollToBack() {
        val viewModel = layoutViewModel()
        render { RegistrationScreen(russianState().copy(authStep = AuthStep.REGISTRATION_PASSWORD), viewModel, false) }.use {
            compose.onNodeWithText("Назад").performScrollTo().assertIsDisplayed()
            saveImage("registration-short")
        }
    }

    @Test
    @Config(qualifiers = "w512dp-h500dp-xxhdpi")
    fun shortLoginCanScrollToCodeLogin() {
        val viewModel = layoutViewModel()
        render { LoginScreen(russianState().copy(authStep = AuthStep.EMAIL_LOGIN), viewModel, false, {}, {}, {}, {}) }.use {
            compose.onNodeWithText("Войти по QR-коду или приглашению").performScrollTo().assertIsDisplayed()
            saveImage("login-short")
        }
    }

    @Test
    @Config(qualifiers = "w512dp-h800dp-xxhdpi")
    fun shortStatisticsKeepsChartVisible() = render { StatsScreen(russianState(), false, false) }.use {
        compose.onNodeWithText("Пн").performScrollTo().assertIsDisplayed()
        val day = compose.onNodeWithText("Пн").fetchSemanticsNode().boundsInRoot
        val metric = compose.onNodeWithText("Онлайн").fetchSemanticsNode().boundsInRoot
        assertTrue("Metrics follow the weekly chart", metric.top > day.bottom)
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        assertTrue("Chart must remain above shared navigation", day.bottom < root.bottom - 300f)
        saveImage("stats-short")
    }

    @Test fun avatarCropScalesAndKeepsRotationWorking() {
        val file = File(RuntimeEnvironment.getApplication().cacheDir, "layout-avatar.png")
        val bitmap = android.graphics.Bitmap.createBitmap(300, 400, android.graphics.Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.rgb(122, 231, 199))
        file.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        var quarterTurns = -1
        render {
            AvatarCropScreen(file.toURI().toString(), AppLanguage.RU, false, null, {},
                { _, _, _, _, _, _, rotation -> quarterTurns = rotation })
        }.use {
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasText("Загрузка...")).fetchSemanticsNodes().isEmpty()
            }
            compose.onNodeWithContentDescription("Повернуть вправо на 90°").performClick()
            val action = compose.onNode(hasText("Сохранить") and hasClickAction())
            assertTrue("Crop action must scale", action.fetchSemanticsNode().boundsInRoot.height > 150f)
            saveImage("avatar-crop-wide")
            action.performClick()
            assertEquals(1, quarterTurns)
        }
        file.delete()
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

    private fun checkSettingsWidth(title: String, imageName: String, content: @Composable () -> Unit) = render(content).use {
        val header = compose.onNodeWithText(title).fetchSemanticsNode().boundsInRoot
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        assertTrue("Settings header must match the wide content column", header.width > root.width * 0.8f)
        saveImage(imageName)
    }

    @Test
    @Config(qualifiers = "w512dp-h800dp-xxhdpi")
    fun wideShortHomeKeepsConnectionControlsReachable() = checkShortHome("home-short-512")

    @Test
    @Config(qualifiers = "w480dp-h800dp-xxhdpi")
    fun mediumShortHomeKeepsConnectionControlsReachable() = checkShortHome("home-short-480")

    private fun checkShortHome(imageName: String) = renderHome().use {
        compose.onNodeWithText("Не подключено").performScrollTo().assertIsDisplayed()
        saveImage(imageName)
    }

    @Test
    fun remoteMustHoldConfirmAndShortPressCancels() {
        var count = 0
        render {
            SettingsDialogButton("Удерживать", scale = 1f, isDanger = true, holdDurationMillis = 1200) { count++ }
        }.use {
            val button = compose.onNodeWithText("Удерживать")
            button.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.RequestFocus)
            button.assertIsFocused()
            compose.mainClock.autoAdvance = false
            fun press(action: Int) = compose.runOnIdle {
                val key = android.view.KeyEvent(action, android.view.KeyEvent.KEYCODE_DPAD_CENTER)
                assertTrue(activity.dispatchKeyEvent(key))
                // Deliver key state to the composition before advancing the paused clock.
                androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
            }
            try {
                press(android.view.KeyEvent.ACTION_DOWN)
                compose.mainClock.advanceTimeBy(300)
                press(android.view.KeyEvent.ACTION_UP)
                compose.mainClock.advanceTimeBy(1600)
                assertEquals(0, count)
                press(android.view.KeyEvent.ACTION_DOWN)
                compose.mainClock.advanceTimeBy(1100)
                assertEquals(0, count)
                compose.mainClock.advanceTimeBy(400)
                press(android.view.KeyEvent.ACTION_UP)
                assertEquals(1, count)
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
    }

    // The television qualifier alone leaves the test Activity in touch mode.
    private val remote = object : androidx.compose.ui.input.InputModeManager {
        override val inputMode = androidx.compose.ui.input.InputMode.Keyboard
        override fun requestInputMode(inputMode: androidx.compose.ui.input.InputMode) = inputMode == this.inputMode
    }

    @Test
    @Config(qualifiers = "w960dp-h540dp-land-television-mdpi")
    fun televisionHeaderHasSeparateFocusAndSelectionAndLeavesRoomForHome() {
        var selected by androidx.compose.runtime.mutableIntStateOf(0)
        val model = layoutViewModel()
        render {
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalInputModeManager provides remote) {
                androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
                    assertTrue(navigationRail(maxWidth, maxHeight) == null)
                    Box(Modifier.padding(start = 48.dp, end = 48.dp, top = 80.dp, bottom = 26.dp)) {
                        HomeScreen(russianState(), model, {}, {}, rememberPrismalGlassLayer(),
                            liveGlassEnabled = false, showBackground = false, showBottomNavigation = false)
                    }
                    HomeBottomNavigation(
                        modifier = Modifier.align(androidx.compose.ui.Alignment.TopCenter)
                            .padding(top = 22.dp).size(864.dp, 48.dp),
                        scale = 1f, backdrop = null, liveGlassEnabled = false,
                        selectedTabIndex = selected, language = AppLanguage.RU, onTabSelected = { selected = it },
                    )
                }
            }
        }.use {
            val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
            val home = compose.onNodeWithContentDescription("Главная").assertIsSelected()
            val profile = compose.onNodeWithContentDescription("Профиль")
            val settings = compose.onNodeWithContentDescription("Настройки")
            val power = compose.onNodeWithContentDescription("Подключить VPN").assertIsDisplayed()
                .fetchSemanticsNode().boundsInRoot
            val first = home.fetchSemanticsNode().boundsInRoot
            val last = settings.fetchSemanticsNode().boundsInRoot
            assertTrue(first.right < last.left && last.bottom < power.top)
            assertEquals(first.center.y, last.center.y, 1f)
            assertTrue(first.height >= 48f)
            val quick = compose.onNodeWithText("Настройки соединения").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(quick.right <= root.center.x && quick.top > power.bottom)
            profile.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.RequestFocus)
            profile.assertIsFocused().assertIsNotSelected().performClick()
            profile.assertIsSelected()
            home.assertIsNotSelected()
        }
    }

    @Test
    @Config(qualifiers = "w1280dp-h720dp-land-television-mdpi")
    fun tvKeepsAllConnectionControlsInTheLeftPane() = renderHome().use {
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        val control = compose.onNodeWithText("Настройки соединения").assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot
        val status = compose.onNodeWithText("Не подключено").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(control.right < root.center.x && status.bottom < root.bottom)
        assertTrue(status.bottom < control.top)
        saveImage("home-tv")
    }

    @Test
    @Config(qualifiers = "w960dp-h540dp-land-television-mdpi")
    fun televisionPersonalizationShowsBothColumns() {
        render {
            PersonalizationScreen(russianState(), {}, {}, {}, {}, {}, {},
                rememberPrismalGlassLayer(), liveGlassEnabled = false, showBackground = false)
        }.use {
            val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
            val avatar = compose.onNodeWithContentDescription("Изменить аватарку").assertIsDisplayed()
                .fetchSemanticsNode().boundsInRoot
            val glass = compose.onNodeWithText("Full Glass").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(avatar.right < glass.left && avatar.center.x < root.center.x && glass.center.x > root.center.x)
            assertTrue(glass.bottom < root.bottom && glass.top > root.top)
        }
    }

    @Test
    @Config(qualifiers = "w960dp-h540dp-land-television-mdpi")
    fun televisionProfileShowsBothColumns() = renderProfile().use {
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        val traffic = compose.onNodeWithText("Трафик доп. устройств").assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot
        val actions = compose.onNodeWithText("Выйти из аккаунта").assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot
        assertTrue(traffic.right < root.center.x && actions.left > root.center.x)
        assertTrue(maxOf(traffic.bottom, actions.bottom) < root.bottom - 90f)
    }

    @Test
    @Config(qualifiers = "w390dp-h844dp-mdpi")
    fun neutralButtonRestoresItsOwnFillWhenGlassReturns() {
        var glass by androidx.compose.runtime.mutableStateOf(true)
        render {
            val backdrop = rememberPrismalGlassLayer()
            androidx.compose.runtime.CompositionLocalProvider(LocalNokiBackdrop provides backdrop.takeIf { glass }) {
                SecondaryButton("Назад", Modifier.fillMaxWidth()) {}
            }
        }.use {
            for (enabled in listOf(true, false, true)) {
                compose.runOnIdle { glass = enabled }
                val bounds = compose.onNode(hasClickAction()).fetchSemanticsNode().boundsInRoot
                withRenderedBitmap { bitmap ->
                    val expected = if (enabled) NokiBgSoft else Color(0xFF262626)
                    assertEquals("Full Glass = $enabled", expected.toArgb(),
                        bitmap.getPixel((bounds.left + 20).toInt(), bounds.center.y.toInt()))
                }
            }
        }
    }

    @Test
    @Config(qualifiers = "w390dp-h844dp-mdpi")
    fun phonePowerButtonHidesTheGlobeInEveryState() = checkPowerFill(tv = false)

    @Test
    @Config(qualifiers = "w960dp-h540dp-land-television-mdpi")
    fun tvPowerButtonHidesTheGlobeInEveryState() = checkPowerFill(tv = true)

    private fun checkPowerFill(tv: Boolean) {
        var state by androidx.compose.runtime.mutableStateOf(VpnConnectionState.DISCONNECTED)
        render {
            Box(Modifier.size(if (tv) 394.dp else 164.dp, if (tv) 56.dp else 81.dp)) {
                Box(Modifier.fillMaxSize().background(Color.Black))
                Box(Modifier.fillMaxWidth(.5f).fillMaxSize().background(Color.White))
                HomePowerButton(Modifier.fillMaxSize(), 1f, state, AppLanguage.RU) {}
            }
        }.use {
            for (value in VpnConnectionState.entries) {
                compose.runOnIdle { state = value }
                val expected = when (value) {
                    VpnConnectionState.DISCONNECTED, VpnConnectionState.FAILED -> Color(0xFF2D2E2D)
                    VpnConnectionState.CONNECTING, VpnConnectionState.CONNECTED -> Color(0xFF66C4AA)
                }
                val bounds = compose.onNode(hasClickAction()).fetchSemanticsNode().boundsInRoot
                withRenderedBitmap { image ->
                    for (x in listOf(bounds.left + 12, bounds.right - 12)) {
                        assertEquals(value.name, expected.toArgb(), image.getPixel(x.toInt(), bounds.center.y.toInt()))
                    }
                }
            }
        }
    }

    @Test
    @Config(qualifiers = "w390dp-h844dp-mdpi")
    fun timerLabelFollowsConnectionStateIncludingServerErrors() {
        val base = russianState().copy(connectionReason = "Нет ответа от сервера")
        for (state in VpnConnectionState.entries) {
            val expected = when (state) {
                VpnConnectionState.CONNECTED -> Color(0xFF7AE7C7)
                VpnConnectionState.CONNECTING -> HomeAccentPrimary
                VpnConnectionState.DISCONNECTED, VpnConnectionState.FAILED -> Color(0xFFFF6B6B)
            }
            val tunnelPresent = state == VpnConnectionState.CONNECTED
            renderHome(base.copy(connectionState = state, tunPresent = tunnelPresent)).use {
                val label = homeConnectionStatusLabel(AppLanguage.RU, state, base.connectionReason, tunPresent = tunnelPresent)
                val bounds = compose.onNodeWithText(label).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                saveImage("home-timer-${state.name.lowercase()}")
                withRenderedBitmap { bitmap ->
                    assertTrue(state.name, (bounds.top.toInt() until bounds.bottom.toInt()).any { y ->
                        (bounds.left.toInt() until bounds.right.toInt()).any { x ->
                            bitmap.getPixel(x, y) == expected.toArgb()
                        }
                    })
                }
            }
        }
    }

    @Test
    @Config(qualifiers = "w960dp-h540dp-land-television-mdpi")
    fun tvFirstRunCentersBothStepsAndDrawsOneContinuousButtonEdge() = checkWideFirstRun(tv = true)

    @Test
    @Config(qualifiers = "w1280dp-h800dp-land-mdpi")
    fun tabletCentersBothFirstRunSteps() = checkWideFirstRun(tv = false)

    private fun checkWideFirstRun(tv: Boolean) {
        val model = layoutViewModel()
        for ((step, label) in listOf(
            InstallOnboardingStep.CONSENT to "Accept and continue",
            InstallOnboardingStep.ROUTING to "Продолжить",
        )) {
            val language = if (step == InstallOnboardingStep.CONSENT) AppLanguage.EN else AppLanguage.RU
            val state = AppUiState(
                installOnboardingStep = step,
                personalizationSettings = PersonalizationSettings(language = language, glassMode = GlassMode.SIMPLE),
            )
            render {
                androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalInputModeManager provides remote) {
                    val safe = if (tv) Modifier.padding(horizontal = 48.dp, vertical = 26.dp) else Modifier
                    Box(Modifier.fillMaxSize().then(safe)) {
                        InstallOnboardingScreen(state, model)
                    }
                }
            }.use {
                val action = compose.onNode(hasText(label) and hasClickAction())
                val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
                val bounds = action.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertEquals(54f, bounds.height, 1f)
                assertTrue(bounds.bottom <= root.bottom - 26f)
                action.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.RequestFocus)
                    .assertIsFocused()
                saveImage("${if (tv) "tv" else "tablet"}-first-run-${step.name}")
                assertEquals(root.center.x, bounds.center.x, 1f)
                if (step == InstallOnboardingStep.CONSENT) {
                    val terms = compose.onNode(hasText("Terms of use") and hasClickAction()).fetchSemanticsNode().boundsInRoot
                    assertEquals(root.center.x, terms.center.x, 1f)
                    withRenderedBitmap { bitmap ->
                        // From each corner towards the centre: background, one light arc, then solid fill.
                        for (left in listOf(false, true)) for (top in listOf(false, true)) {
                            val pixels = (0..12).map { offset ->
                                val x = if (left) bounds.left.toInt() + offset else bounds.right.toInt() - 1 - offset
                                val y = if (top) bounds.top.toInt() + offset else bounds.bottom.toInt() - 1 - offset
                                bitmap.getPixel(x, y)
                            }
                            val edge = pixels.indexOfFirst { android.graphics.Color.red(it) > 200 }
                            assertTrue("Focus must follow the 18 dp corners", edge in 5..6)
                            assertTrue("Gap in focused button", pixels.drop(edge).all { android.graphics.Color.green(it) >= 180 })
                            assertEquals(NokiAccentPrimary.toArgb(), pixels.last())
                        }
                    }
                }
            }
        }
    }

    @Test
    @Config(qualifiers = "w960dp-h540dp-land-television-mdpi")
    fun tvWelcomeKeepsSignInAndCodeVisibleBesideTheLogo() {
        val model = layoutViewModel()
        render {
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalInputModeManager provides remote) {
                Box(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 26.dp)) {
                    LoginScreen(russianState().copy(authStep = AuthStep.WELCOME), model, false, {}, {}, {}, {})
                }
            }
        }.use {
            val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
            fun bounds(text: String) = compose.onNode(hasText(text) and hasClickAction())
                .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val login = bounds("Войти")
            val code = bounds("Войти по QR-коду или приглашению")
            assertTrue(login.left > root.center.x && login.right < root.right - 48f)
            assertTrue(bounds("Поддержка").right < root.center.x)
            assertTrue(login.bottom < code.top && code.bottom < root.bottom - 26f)
            fun move(key: Int, expected: String) {
                compose.runOnIdle {
                    activity.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, key))
                    activity.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, key))
                }
                compose.onNodeWithText(expected).assertIsFocused()
            }
            compose.onNodeWithText("Войти")
                .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.RequestFocus).assertIsFocused()
            move(android.view.KeyEvent.KEYCODE_DPAD_DOWN, "Создать аккаунт")
            move(android.view.KeyEvent.KEYCODE_DPAD_DOWN, "Войти с Telegram")
            saveImage("tv-social-focus")
            val pill = bounds("Войти с Telegram")
            withRenderedBitmap { image ->
                // At 45 degrees the centre of a 2 px inner stroke lies 1/sqrt(2) inside the arc.
                val arc = (pill.height * .14645f + .7071f).toInt()
                for (left in listOf(false, true)) for (top in listOf(false, true)) {
                    val x = if (left) pill.left.toInt() + arc else pill.right.toInt() - arc - 1
                    val y = if (top) pill.top.toInt() + arc else pill.bottom.toInt() - arc - 1
                    assertTrue("Missing focus arc at ($x,$y)", (-1..1).any { dy ->
                        android.graphics.Color.green(image.getPixel(x, y + dy)) > 170
                    })
                }
            }
            move(android.view.KeyEvent.KEYCODE_DPAD_RIGHT, "Войти с Google")
            move(android.view.KeyEvent.KEYCODE_DPAD_DOWN, "Войти по QR-коду или приглашению")
            move(android.view.KeyEvent.KEYCODE_DPAD_UP, "Войти с Telegram")
            move(android.view.KeyEvent.KEYCODE_DPAD_UP, "Создать аккаунт")
            move(android.view.KeyEvent.KEYCODE_DPAD_UP, "Войти")
            move(android.view.KeyEvent.KEYCODE_DPAD_UP, "Поддержка")
        }
    }

    @Test
    @Config(qualifiers = "w960dp-h540dp-land-television-mdpi")
    fun tvRecoveryLinkHasRoomInsideTheFocusRing() {
        val model = layoutViewModel()
        render {
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalInputModeManager provides remote) {
                Box(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 26.dp)) {
                    LoginScreen(russianState().copy(authStep = AuthStep.EMAIL_LOGIN), model, false, {}, {}, {}, {})
                }
            }
        }.use {
            val label = "Восстановить пароль"
            val link = compose.onNodeWithText(label)
            link.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.RequestFocus)
            val button = link.assertIsFocused().fetchSemanticsNode().boundsInRoot
            val text = compose.onNodeWithText(label, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            assertEquals(button.center.y, text.center.y, 1f)
            assertTrue(text.left - button.left >= 14f && button.right - text.right >= 14f)
            assertTrue(button.height >= 44f)
            saveImage("tv-recovery-focus")
        }
    }

    @Test
    @Config(qualifiers = "w960dp-h540dp-land-television-mdpi")
    fun tvInviteCentersBothLabelsAndFitsBothModes() {
        val id = "32f9a109-4019-4c33-9acf-726543abcdef"
        val state = russianState().copy(screenStack = listOf(AppDestination.LOGIN, AppDestination.INVITE_DEVICE))
        render {
            Box(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 26.dp)) {
                InviteDeviceContent(state, false, {}, {}, {}) { ready ->
                    ready(id)
                    kotlinx.coroutines.awaitCancellation()
                }
            }
        }.use {
            compose.onNodeWithText("QR-код").assertIsSelected()
            for (label in listOf("Ввести код", "QR-код")) {
                val tab = compose.onNodeWithText(label)
                val target = tab.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                val text = compose.onNodeWithText(label, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
                assertEquals(54f, target.height, 1f)
                assertEquals(target.center.y, text.center.y, 1f)
                assertEquals(target.center.x, text.center.x, 1f)
                tab.performClick().assertIsSelected()
                compose.onNodeWithText("Назад ко входу").assertIsDisplayed()
                if (label == "Ввести код") saveImage("tv-invite-code")
            }
            compose.waitUntil(5000) {
                compose.onAllNodesWithContentDescription("QR-код для входа").fetchSemanticsNodes().isNotEmpty()
            }
            val qr = compose.onNodeWithContentDescription("QR-код для входа")
                .assertIsDisplayed().fetchSemanticsNode().boundsInWindow
            assertTrue(qr.top >= 26f && qr.left > 480f && qr.right <= 912f && qr.bottom <= 514f)
            assertEquals(270f, qr.center.y, 1f)
            saveImage("tv-invite-qr")
            withRenderedBitmap { frame ->
                // Decode the pixels in the final TV frame, after scaling, clipping and layout.
                val side = qr.width.toInt()
                val pixels = IntArray(side * side)
                frame.getPixels(pixels, 0, side, qr.left.toInt(), qr.top.toInt(), side, side)
                val source = com.google.zxing.RGBLuminanceSource(side, side, pixels)
                val bitmap = com.google.zxing.BinaryBitmap(com.google.zxing.common.HybridBinarizer(source))
                val link = com.google.zxing.qrcode.QRCodeReader().decode(bitmap).text
                assertEquals("https://noki.ykino.tech/pair#$id", link)
            }
        }
    }

    @Test
    @Config(qualifiers = "w960dp-h540dp-land-television-mdpi")
    fun tvAppFilterKeepsItsActionsBesideTheAppList() {
        val model = layoutViewModel()
        render {
            Box(Modifier.fillMaxSize().padding(start = 48.dp, end = 48.dp, top = 80.dp, bottom = 26.dp)) {
                AppFilterScreen(russianState(), model, rememberPrismalGlassLayer(), false, false)
            }
        }.use {
            val apply = compose.onNodeWithText("Применить").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val list = compose.onNodeWithText("Приложения").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(apply.right < list.left && list.top < apply.top)
        }
    }

    @Test
    @Config(qualifiers = "w960dp-h540dp-land-television-mdpi")
    fun tvSettingsKeepsTheChartBesideAllFiveMenuRows() {
        val model = layoutViewModel()
        render {
            Box(Modifier.fillMaxSize().padding(start = 48.dp, end = 48.dp, top = 80.dp, bottom = 26.dp)) {
                SettingsScreen(russianState(), model, rememberPrismalGlassLayer(), liveGlassEnabled = false,
                    showBackground = false, showBottomNavigation = false)
            }
        }.use {
            val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
            val chart = compose.onNodeWithText("За 30 дней").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val first = compose.onNodeWithText("Устройства").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val last = compose.onNodeWithText("Поддержка").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(chart.right < first.left && chart.right < last.left)
            assertTrue(first.top >= 80f && last.bottom <= root.bottom - 26f)
        }
    }

    @Test
    @Config(qualifiers = "w760dp-h500dp-land-mdpi")
    fun landscapeHomeWithCompactTabletNavigation() = checkHomeNavigation("compact-tablet", checkMenus = true)

    @Test
    @Config(qualifiers = "w854dp-h392dp-land-mdpi")
    fun landscapeHomeWithShortPhoneNavigation() = checkHomeNavigation("short-phone")

    @Test
    @Config(qualifiers = "w640dp-h360dp-land-mdpi")
    fun landscapeHomeWithSmallPhoneNavigation() = checkHomeNavigation("small-phone", checkMenus = true)

    @Test
    @Config(qualifiers = "w600dp-h280dp-land-mdpi")
    fun landscapeHomeWithLimitedHeight() = checkHomeNavigation("low-height")

    @Test
    @Config(qualifiers = "w1280dp-h800dp-land-mdpi")
    fun landscapeHomeWithWideTabletNavigation() = checkHomeNavigation("wide-tablet")

    @Test
    @Config(qualifiers = "w1120dp-h672dp-land-mdpi")
    fun landscapeHomeWithLargeTabletNavigation() = checkHomeNavigation("large-tablet", checkMenus = true)

    @Test
    @Config(qualifiers = "w390dp-h844dp-port-mdpi")
    fun portraitHomeWithBottomNavigation() = checkHomeNavigation("portrait", side = false)

    private fun checkHomeNavigation(name: String, side: Boolean = true, checkMenus: Boolean = false) {
        val model = layoutViewModel()
        val base = russianState()
        var state by androidx.compose.runtime.mutableStateOf(base.copy(
            screenStack = listOf(AppDestination.HOME), isAuthenticated = true,
            installOnboardingStep = InstallOnboardingStep.COMPLETE,
            personalizationSettings = base.personalizationSettings.copy(glassMode = GlassMode.SIMPLE),
            locations = listOf(com.noki.vpn.data.ServerLocation("dk", "DK", "Дания", "Copenhagen", "dk.example", isOnline = true)),
            userProfile = base.userProfile.copy(selectedCountryCode = "DK", selectedServerCode = "dk",
                serverSelectionMode = com.noki.vpn.data.ServerSelectionMode.COUNTRY,
                username = "Александр", email = "alex@example.com"),
        ))
        render {
            AppScreen(state, model, onGoogleLoginClicked = {}, onTelegramLoginClicked = {},
                onTelegramLinkClicked = {}, onConnectClicked = {}, onTemporaryConnectClicked = {},
                onDisconnectClicked = {}, onOpenVpnSettings = {}, onPickAvatarClicked = {})
        }.use {
            saveImage("home-nav-$name")
            fun node(label: String) = compose.onNodeWithContentDescription(label).assertIsDisplayed()
                .fetchSemanticsNode().boundsInRoot
            val power = node("Подключить VPN")
            val status = compose.onNodeWithText("Не подключено").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val quick = compose.onNodeWithText("Настройки соединения").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertEquals(power.width, status.width, 2f)
            assertTrue(power.height >= 48f && status.bottom <= power.bottom)
            val tabs = listOf("Главная", "Профиль", "Настройки").map { node(it) }
            val gap = power.left - tabs.maxOf { it.right }
            if (side) {
                val (width, spacing) = when (name) {
                    "small-phone", "low-height" -> 88f to 20f
                    "wide-tablet", "large-tablet" -> 104f to 40f
                    else -> 96f to 24f
                }
                assertEquals(if (width == 104f) 8f else 0f, tabs.first().left, 1f)
                assertEquals("$name navigation gap", spacing, gap, 1f)
                tabs.forEach {
                    assertEquals(width, it.width, 1f)
                    assertTrue(it.height >= 80f)
                    assertEquals(tabs.first().height, it.height, 1f)
                }
                tabs.zipWithNext().forEach { (a, b) -> assertEquals(a.bottom, b.top, 1f) }
                val top = tabs.first().top
                val bottom = tabs.last().bottom
                val country = compose.onNodeWithText("Дания").fetchSemanticsNode().boundsInRoot
                val readings = compose.onNodeWithText("Загрузка").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertTrue(country.bottom < power.top && power.bottom < quick.top && quick.bottom < readings.top)
                assertEquals("$name country and rail", country.top, top, 2f)
                assertEquals(compose.onRoot().fetchSemanticsNode().boundsInRoot.center.y, (top + bottom) / 2f, 1f)
                withRenderedBitmap { image ->
                    val center = tabs.first().center
                    val x = tabs.first().right.toInt() - 2
                    for (dy in listOf(-20, 0, 20)) {
                        assertEquals(NokiAccentPrimary.toArgb(), image.getPixel(x, center.y.toInt() + dy))
                    }
                    assertTrue(image.getPixel(x, center.y.toInt() + 24) != NokiAccentPrimary.toArgb())
                    assertTrue(image.getPixel(x - 4, center.y.toInt()) != NokiAccentPrimary.toArgb())
                }
            } else {
                assertTrue(quick.bottom < power.top)
                assertTrue(tabs.zipWithNext().all { (a, b) -> a.right <= b.left })
                assertTrue(tabs.minOf { it.top } - power.bottom >= 8f)
            }
            if (checkMenus) {
                for ((destination, title) in listOf(AppDestination.ACCOUNT to "Профиль", AppDestination.SETTINGS to "Настройки")) {
                    compose.runOnIdle { state = state.copy(screenStack = listOf(destination)) }
                    val heading = compose.onNodeWithText(title).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                    assertEquals(tabs.first(), node("Главная"))
                    assertTrue(heading.left >= tabs.first().right + gap - 1f)
                    saveImage("menu-$name-${destination.name.lowercase()}")
                    val lastAction = if (destination == AppDestination.ACCOUNT) "Выйти из аккаунта" else "Поддержка"
                    compose.onNodeWithText(lastAction).performScrollTo().assertIsDisplayed()
                }
            }
        }
    }

    @Test
    @Config(qualifiers = "w800dp-h1280dp-port-mdpi")
    fun tabletCentersThePortraitControls() = renderHome().use {
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        val control = compose.onNodeWithText("Настройки соединения").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertEquals(root.center.x, control.center.x, 1f)
        assertTrue(control.width <= 480f)
        saveImage("home-tablet")
    }

    @Test
    @Config(qualifiers = "w1280dp-h720dp-land-mdpi")
    fun tabletLandscapeKeepsStatsAndSettingsSideBySide() {
        val viewModel = layoutViewModel()
        val state = russianState().copy(userProfile = com.noki.vpn.data.UserProfile(
            selectedPlanCode = com.noki.vpn.data.PlanCode.PLUS, selectedPlanCodeRaw = "plus-monthly"))
        render {
            SettingsScreen(state, viewModel, rememberPrismalGlassLayer(), liveGlassEnabled = false,
                showBackground = false, showBottomNavigation = false)
        }.use {
            val stats = compose.onNodeWithText("За 30 дней").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val devices = compose.onNodeWithText("Устройства").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(stats.right < devices.left)
            compose.onNodeWithText("Сегодня").assertDoesNotExist()
            compose.onNodeWithText("Выход").assertDoesNotExist()
            compose.onNodeWithText("Поддержка").assertIsDisplayed()
            saveImage("settings-tablet")
        }
    }

    private fun renderHome(state: AppUiState = AppUiState(
        personalizationSettings = PersonalizationSettings(language = AppLanguage.RU),
    )): AutoCloseable {
        val viewModel = layoutViewModel()
        return render {
            HomeScreen(
                state = state,
                viewModel = viewModel, onConnectClicked = {}, onDisconnectClicked = {},
                sharedBackdrop = rememberPrismalGlassLayer(), liveGlassEnabled = false,
                showBackground = false,
                // The shared navigation's RuntimeShader requires hardware rendering.
                showBottomNavigation = false,
            )
        }
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-mdpi")
    fun deviceListScrollsUnderTheFloatingBarAndKeepsSignOutOnOneLine() {
        val model = layoutViewModel()
        val state = russianState().copy(devices = listOf(DeviceSession("phone", "Pixel", "Android", true, true)) +
            (1..9).map { DeviceSession("id$it", "PC $it", "Windows", false, true) })
        render {
            DevicesScreen(state, model, sharedBackdrop = rememberPrismalGlassLayer(),
                showBackground = false, liveGlassEnabled = false)
        }.use {
            val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
            val list = compose.onNode(androidx.compose.ui.test.hasScrollAction(), useUnmergedTree = true)
            assertEquals(root.bottom, list.fetchSemanticsNode().boundsInRoot.bottom, 1f)
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            compose.onNodeWithText("Выйти на всех устройствах, кроме текущего", useUnmergedTree = true)
                .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(layouts) }
            assertEquals(1, layouts.single().lineCount)
            assertFalse(layouts.single().hasVisualOverflow)
            list.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.ScrollBy) { it(0f, 5000f) }
            val end = compose.onNodeWithText("Доп. устройства").assertIsDisplayed().fetchSemanticsNode()
            assertTrue(end.boundsInRoot.bottom <= root.bottom - 60f)
        }
    }

    @Test
    fun deviceActionsKeepTheOriginalOrderAndCurrentPhoneRemainsAccessible() {
        val viewModel = layoutViewModel()
        render {
            DevicesScreen(
                state = AppUiState(
                    personalizationSettings = PersonalizationSettings(language = AppLanguage.RU),
                    devices = listOf(
                        DeviceSession("current", "Google Pixel 6", "Android", true, true),
                        DeviceSession("fixture", "Noki — тестовое устройство", "Android", false, false),
                    ),
                ),
                viewModel = viewModel, sharedBackdrop = rememberPrismalGlassLayer(),
                showBackground = false, liveGlassEnabled = false,
            )
        }.use {
            compose.onNodeWithContentDescription("Управление устройством").assertIsDisplayed()
            compose.onNodeWithText("Переименовать").assertDoesNotExist()
            val phone = compose.onNode(hasText("Google Pixel 6") and hasText("Текущее устройство") and hasClickAction())
                .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            compose.onNodeWithText("Основные устройства").assertIsDisplayed()
            compose.onNodeWithText("В доп. устройства").assertDoesNotExist()
            val exit = compose.onNodeWithText("Выйти на всех устройствах, кроме текущего")
                .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val noki = compose.onNodeWithText("Noki устройства").fetchSemanticsNode().boundsInRoot
            val add = compose.onAllNodesWithText("Добавить устройство")[0].fetchSemanticsNode().boundsInRoot
            val other = compose.onNodeWithText("Noki — тестовое устройство").fetchSemanticsNode().boundsInRoot
            assertTrue(phone.bottom <= exit.top && exit.bottom <= noki.top)
            assertTrue(noki.bottom <= add.top && add.bottom <= other.top)
            compose.onNodeWithText("Доп. устройства").performScrollTo().assertIsDisplayed()
            saveImage("devices-wide")
        }
    }

    @Test
    fun currentDeviceModalOffersPoolTransfer() {
        val viewModel = layoutViewModel()
        val runtime = org.robolectric.util.ReflectionHelpers.getField<com.noki.vpn.AppUiRuntime>(viewModel, "runtime")
        runtime.uiState = russianState().copy(
            devices = listOf(DeviceSession("current", "Phone", "Android", true, true)),
            dialog = com.noki.vpn.AppDialog.RenameDevice("current"),
        )
        render {
            DevicesScreen(
                state = viewModel.uiState,
                viewModel = viewModel, sharedBackdrop = rememberPrismalGlassLayer(),
                showBackground = false, liveGlassEnabled = false,
            )
        }.use {
            compose.onNode(hasText("В доп. устройства") and hasClickAction()).assertIsDisplayed().performClick()
            compose.onNodeWithText("Перенести устройство?").assertIsDisplayed()
            assertEquals(com.noki.vpn.AppDialog.MoveDevice("current", "shared"), viewModel.uiState.dialog)
            assertEquals("primary", viewModel.uiState.devices.single().trafficPool)
            compose.onNodeWithText("Отмена").performClick()
            compose.onNodeWithText("Переименовать").assertIsDisplayed()
            compose.onNodeWithText("Сохранить").assertDoesNotExist()
            assertEquals(com.noki.vpn.AppDialog.RenameDevice("current"), viewModel.uiState.dialog)
            compose.onNodeWithText("В доп. устройства").performClick()
            compose.onNodeWithText("Перенести").performClick()
            val failed = viewModel.uiState.dialog as com.noki.vpn.AppDialog.MoveDevice
            assertFalse(failed.isLoading)
            assertTrue(!failed.error.isNullOrBlank())
            compose.onNodeWithText(failed.error!!).assertIsDisplayed()
            assertEquals("primary", viewModel.uiState.devices.single().trafficPool)
            saveImage("current-device-modal")
        }
    }

    @Test
    fun incyMoveUsesConfirmationAndCancelRestoresItsManagementDialog() {
        val viewModel = layoutViewModel()
        val runtime = org.robolectric.util.ReflectionHelpers.getField<com.noki.vpn.AppUiRuntime>(viewModel, "runtime")
        runtime.uiState = russianState().let { it.copy(incyDevices = it.incyDevices.copy(
            devices = listOf(com.noki.vpn.data.BackendIncyDevice("incy", "Laptop", trafficPool = "shared")),
            selectedDeviceId = "incy", nameInput = "Laptop", isManageDialogVisible = true,
            importLink = com.noki.vpn.data.IncyImportLink.parse("incy://crypt1/" + "A".repeat(48)),
            v2raynSubscriptionUrl = com.noki.vpn.data.V2raynSubscriptionUrl.parse("https://example.test/v2rayn/subscriptions/demo"),
        )) }
        render {
            DevicesScreen(viewModel.uiState, viewModel, sharedBackdrop = rememberPrismalGlassLayer(),
                showBackground = false, liveGlassEnabled = false)
        }.use {
            compose.onNodeWithText("Устройство INCY").assertIsDisplayed()
            compose.onNodeWithText("Ссылка подключения INCY").assertIsDisplayed()
            compose.onNodeWithText("v2rayN").performClick()
            compose.onNodeWithText("Ссылка подписки v2rayN").assertIsDisplayed()
            compose.onNodeWithText("В основные устройства").performClick()
            compose.onNodeWithText("Перенести устройство?").assertIsDisplayed()
            assertEquals(com.noki.vpn.AppDialog.MoveDevice("incy", "primary", isIncy = true), viewModel.uiState.dialog)
            compose.onNodeWithText("Отмена").performClick()
            compose.onNodeWithText("В основные устройства").assertIsDisplayed()
            compose.onNodeWithText("Ссылка подписки v2rayN").assertIsDisplayed()
            assertEquals(null, viewModel.uiState.dialog)
            assertEquals("shared", viewModel.uiState.incyDevices.devices.single().trafficPool)
        }
    }

    @Test
    fun dismissingANoticeRestoresTheUnderlyingSheet() {
        var notice by androidx.compose.runtime.mutableStateOf(false)
        render {
            NokiSheet("Параметры", AppLanguage.RU, {}) {
                NokiRow("Открыть", onClick = { notice = true })
            }
            if (notice) NokiDialog("Нет доступа", { notice = false }) {
                NokiActionButton("Понятно", onClick = { notice = false })
            }
        }.use {
            compose.onNodeWithText("Открыть").performClick()
            compose.onNodeWithText("Параметры").assertDoesNotExist()
            compose.onNodeWithText("Понятно").performClick()
            compose.onNodeWithText("Параметры").assertIsDisplayed()
        }
    }

    @Test
    fun removingAnIncyDeviceRequiresConfirmationOfTheSavedName() {
        var deletions = 0
        val incy = com.noki.vpn.IncyDevicesUiState(
            devices = listOf(com.noki.vpn.data.BackendIncyDevice("incy", "Laptop", trafficPool = "shared")),
            selectedDeviceId = "incy", nameInput = "Черновик", isManageDialogVisible = true,
        )
        render {
            IncyDeviceDialogs(incy, AppLanguage.RU, {}, {}, {}, {}, {}, { deletions++ }, {})
        }.use {
            compose.onNodeWithText("Удалить").performScrollTo().performClick()
            compose.onNodeWithText("Удалить устройство?").assertIsDisplayed()
            compose.onNodeWithText("«Laptop»", substring = true).assertIsDisplayed()
            compose.onNodeWithText("Отмена").performClick()
            compose.onNodeWithText("Устройство INCY").assertIsDisplayed()
            assertEquals(0, deletions)
            compose.onNodeWithText("Удалить").performScrollTo().performClick()
            compose.onNodeWithText("Удалить").performClick()
            assertEquals(1, deletions)
        }
    }

    @Test
    fun moveConfirmationDisablesBothActionsDuringRequest() {
        render {
            DevicesDialog("Перенести устройство?", AppLanguage.RU, "Перенос…",
                onDismiss = {}, onConfirm = {}, isLoading = true) { androidx.compose.material3.Text("Phone") }
        }.use {
            compose.onNodeWithText("Перенос…").assertIsNotEnabled()
            compose.onNodeWithText("Отмена").assertIsNotEnabled()
        }
    }

    @Test
    fun additionalDevicesShowSharedTrafficAndNoCreationActions() {
        val viewModel = layoutViewModel()
        val state = russianState().let { it.copy(
            devices = listOf(
                DeviceSession("current", "Shared phone", "Android", true, true, trafficPool = "shared"),
                DeviceSession("primary", "Primary phone", "Android", false, true),
            ),
            incyDevices = it.incyDevices.copy(devices = listOf(
                com.noki.vpn.data.BackendIncyDevice("shared-incy", "Shared INCY", trafficPool = "shared"),
            )),
            userProfile = it.userProfile.copy(sharedTrafficUsedGb = 0.5, sharedTrafficLimitGb = 2.0,
                sharedPeriodEnd = "2026-11-01T00:00:00+03:00", sharedFreeOnly = true),
        ) }
        render {
            DevicesScreen(state, viewModel, showAdditional = true,
                sharedBackdrop = rememberPrismalGlassLayer(), showBackground = false, liveGlassEnabled = false)
        }.use {
            compose.onNodeWithText("Устройств: 2").assertIsDisplayed()
            compose.onNodeWithText("Общий трафик").assertIsDisplayed()
            compose.onNodeWithText("из 2 ГБ").assertIsDisplayed()
            compose.onNodeWithText("1,5").assertIsDisplayed()
            compose.onNodeWithText("Использовано 0,5 ГБ").assertIsDisplayed()
            compose.onNodeWithText("75%").assertIsDisplayed()
            assertSharedBalance(.75f)
            saveImage("additional-devices-remaining")
            compose.onNodeWithText("Квота обновится", substring = true).assertDoesNotExist()
            compose.onNodeWithText("На все доп. устройства", substring = true).assertDoesNotExist()
            compose.onNodeWithText("До обновления квоты", substring = true).assertDoesNotExist()
            compose.onNodeWithText("Noki устройства").assertIsDisplayed()
            compose.onNodeWithText("Primary phone").assertDoesNotExist()
            compose.onNodeWithText("Shared phone").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Shared INCY").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Добавить устройство").assertDoesNotExist()
            compose.onNodeWithText("Подключить устройство").assertDoesNotExist()
            saveImage("additional-devices")
        }
    }

    private fun layoutViewModel() = MainViewModel(RuntimeEnvironment.getApplication(), SavedStateHandle()).also {
        // Layout uses the supplied state; keep account bootstrap/network work out of this UI fixture.
        it.viewModelScope.cancel()
    }

    @Test
    fun automaticServerCardShowsDestinationOnlyWithConnection() {
        for (ruRelay in listOf(false, true)) {
            val base = russianState().let { it.copy(
                advancedSettings = it.advancedSettings.copy(ruRelayEnabled = ruRelay),
                locations = listOf(com.noki.vpn.data.ServerLocation("lv", "LV", "Латвия", "Riga", "lv.example", isOnline = true)),
                ruForeignNodes = listOf(com.noki.vpn.data.RuForeignNode("lv2", "Латвия 2", "LV")),
                userProfile = it.userProfile.copy(serverSelectionMode = ServerSelectionMode.AUTO,
                    actualCountryCode = "LV", selectedServerCode = if (ruRelay) "lv2" else "lv"),
            ) }
            for (connected in listOf(false, true)) {
                val state = base.copy(connectionState = if (connected) com.noki.vpn.data.VpnConnectionState.CONNECTED
                    else com.noki.vpn.data.VpnConnectionState.DISCONNECTED, tunPresent = connected)
                renderHome(state).use {
                    compose.onNodeWithText("Автовыбор").assertIsDisplayed()
                    if (connected) {
                        compose.onNodeWithText(if (ruRelay) "RU-реле → Латвия 2" else "Латвия").assertIsDisplayed()
                    } else {
                        compose.onNodeWithText("Латвия", substring = true).assertDoesNotExist()
                    }
                    saveImage("automatic-server-card-$ruRelay-$connected")
                }
            }
        }
    }

    @Test
    fun profileOpensHistoryOnSharedBackgroundAndReturnsToTheList() {
        val item = com.noki.vpn.data.BackendAppNotification("1", "Платёж получен", "Оплата прошла", "2026-12-10T12:15:00Z")
        var deleted: String? = null
        renderProfile(notifications = listOf(item), onDelete = { deleted = it }).use {
            compose.onNodeWithContentDescription("Уведомления").performClick()
            compose.onNodeWithText("Текущий тариф").assertDoesNotExist()
            compose.onNodeWithText("Декабрь 2026").assertIsDisplayed()
            compose.onNodeWithText(item.title).performClick()
            compose.onNodeWithText(item.message).assertIsDisplayed()
            compose.onNodeWithText("Удалить уведомление").performClick()
            assertEquals(item.id, deleted)
            compose.onNodeWithText("Уведомление").performClick()
            compose.onNodeWithText("Уведомления").performClick()
            compose.onNodeWithText("Текущий тариф").assertIsDisplayed()
        }
    }

    private val poll by lazy {
        com.noki.vpn.data.AppCampaign("afcbb359-792d-420b-99e9-e9765d6b10f1",
            "e0b0c19d-331b-4d12-8d0b-a38baee03b3e", "poll", "Где вы чаще включаете Noki?",
            "Выберите один вариант", null, listOf("На телефоне", "На компьютере", "На телевизоре"), null, 0, false, true)
    }

    @Test
    @Config(qualifiers = "w390dp-h844dp-mdpi")
    fun campaignBannerOpensOnlyTheTappedWebLinkAndKeepsTheDialog() {
        val opened = mutableListOf<String>()
        val handler = object : androidx.compose.ui.platform.UriHandler {
            override fun openUri(uri: String) { opened.add(uri) }
        }
        val banner = poll.copy(kind = "banner", title = "Сайт https://example.com",
            message = "Инструкция https://example.com/help?lang=ru&v=2, новости https://t.me/example.",
            options = emptyList())
        render {
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalUriHandler provides handler) {
                NokiModalHost { CampaignDialog(banner, AppLanguage.RU, {}, {}, { it }, {}) }
            }
        }.use {
            assertTrue(opened.isEmpty())
            fun tap(text: String, target: String) {
                val node = compose.onNodeWithText(text)
                val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                node.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(layouts) }
                val point = layouts.single().getBoundingBox(text.indexOf(target) + 1).center
                node.performTouchInput { click(point) }
                compose.waitForIdle()
            }
            saveImage("campaign-links", includeDialogs = true)
            tap(banner.message, "новости")
            assertEquals(emptyList<String>(), opened)
            tap(banner.message, "t.me")
            tap(banner.message, "help")
            tap(banner.title, "example")
            assertEquals(listOf("https://t.me/example", "https://example.com/help?lang=ru&v=2", "https://example.com"), opened)
            compose.onNodeWithText("Закрыть").assertIsDisplayed()
        }
    }

    @Test
    @Config(qualifiers = "w390dp-h844dp-mdpi")
    fun campaignPollAcknowledgesOnceAndShowsTheRecordedChoice() {
        var shown = 0
        val answers = mutableListOf<Int>()
        render {
            CampaignDialog(poll, AppLanguage.RU, {}, { shown++ }, { answers.add(it); it }, {})
        }.use {
            compose.onNodeWithText("Ответить").assertIsNotEnabled()
            compose.onNodeWithText("На телевизоре").performClick()
            saveImage("campaign-poll")
            compose.onNodeWithText("Ответить").performClick()
            compose.onNodeWithText("Ваш ответ: На телевизоре").assertIsDisplayed()
            compose.onNodeWithText("Ответить").assertDoesNotExist()
            assertEquals(1, shown)
            assertEquals(listOf(2), answers)
        }
    }

    @Test
    fun campaignHistoryOpensTheSamePublicationEvenForAnImageWithoutText() {
        val item = poll.copy(title = "", message = "", kind = "banner", options = emptyList(),
            image = android.graphics.Bitmap.createBitmap(64, 32, android.graphics.Bitmap.Config.ARGB_8888))
        val entry = item.historyItem(AppLanguage.RU)
        val store = com.noki.vpn.data.AppNotificationHistoryStore
        val once = store.mergeState(com.noki.vpn.data.StoredAppNotificationHistory(), entry)
        val restored = store.decodeState(store.encodeState(store.mergeState(once, entry)))
        assertEquals(1, restored.notifications.size)
        assertEquals(entry.action, restored.notifications.single().action)
        var clicked: String? = null
        renderProfile(notifications = restored.notifications, onCampaign = { clicked = it.id }).use {
            compose.onNodeWithContentDescription("Уведомления").performClick()
            compose.onNodeWithText("Изображение от Noki").performClick()
            assertEquals(item.historyId, clicked)
        }
        render { CampaignDialog(item, AppLanguage.RU, {}, {}, { it }, {}) }.use {
            compose.onNodeWithContentDescription("Изображение от Noki").assertIsDisplayed()
            compose.onNodeWithText("Закрыть").assertIsDisplayed()
        }
    }

    @Test
    @Config(qualifiers = "w360dp-h720dp-mdpi")
    fun campaignEmailLinksOnlyAfterAcknowledgmentAndExplainsTheReward() {
        var links = 0
        render {
            CampaignDialog(poll.copy(kind = "email", title = "", message = "", options = emptyList(), bonusDays = 4),
                AppLanguage.RU, {}, {}, { it }, { links++ })
        }.use {
            compose.onNodeWithText("4 дня подписки", substring = true).assertIsDisplayed()
            compose.onNodeWithText("подключим Plus", substring = true).assertIsDisplayed()
            saveImage("campaign-email")
            compose.onNodeWithText("Привязать почту").performClick()
            assertEquals(1, links)
        }
    }

    @Test
    fun seasonalSnowSettlesOnConnectionSettingsAndShakesOff() {
        assertFalse(snowSeason(java.time.LocalDate.parse("2026-12-24")))
        assertTrue(snowSeason(java.time.LocalDate.parse("2026-12-25")))
        assertTrue(snowSeason(java.time.LocalDate.parse("2027-01-03")))
        assertFalse(snowSeason(java.time.LocalDate.parse("2027-01-04")))
        val snow = HomeSnow(1f, kotlin.random.Random(42))
        val size = androidx.compose.ui.geometry.Size(390f, 844f)
        snow.anchor(androidx.compose.ui.geometry.Rect(20f, 540f, 370f, 592f))
        repeat(900) { snow.step(1f / 30f, size) }
        assertTrue(snow.depth in 3f..8.3f)
        snow.acceleration(0f, 9.81f, 0f)
        snow.acceleration(21f, 0f, 0f)
        assertTrue(snow.depth > 0f)
        repeat(4) { snow.step(1f / 30f, size) }
        snow.acceleration(-22f, 0f, 0f)
        assertEquals(0f, snow.depth, .01f)
        repeat(300) { snow.step(1f / 30f, size) }
        assertTrue(snow.depth > 0f)
    }

    private fun assertSharedBalance(expected: Float) {
        compose.onNode(androidx.compose.ui.test.hasProgressBarRangeInfo(
            androidx.compose.ui.semantics.ProgressBarRangeInfo(expected, 0f..1f),
        ), useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w390dp-h844dp-mdpi")
    fun profileTracksTheRemainingSharedBalanceAsUsageChanges() {
        var profile by androidx.compose.runtime.mutableStateOf(
            com.noki.vpn.data.UserProfile(sharedTrafficUsedGb = 0.0, sharedTrafficLimitGb = 1024.0),
        )
        renderProfile(profile = { profile }).use {
            compose.onNodeWithText("1024 ГБ · 100%").assertIsDisplayed()
            assertSharedBalance(1f)
            saveImage("profile-full-allowance")
            compose.runOnIdle { profile = profile.copy(sharedTrafficUsedGb = 384.0) }
            compose.onNodeWithText("640 ГБ · 62,5%").assertIsDisplayed()
            assertSharedBalance(.625f)
            saveImage("profile-partial-allowance")
            compose.runOnIdle { profile = profile.copy(sharedTrafficUsedGb = 1024.0) }
            compose.onNodeWithText("0 ГБ · 0%").assertIsDisplayed()
            assertSharedBalance(0f)
            saveImage("profile-empty-allowance")
        }
    }

    private fun renderProfile(
        invited: Boolean = false,
        profile: () -> com.noki.vpn.data.UserProfile = { com.noki.vpn.data.UserProfile() },
        notifications: List<com.noki.vpn.data.BackendAppNotification> = emptyList(),
        onCampaign: (com.noki.vpn.data.BackendAppNotification) -> Unit = {},
        onDelete: (String) -> Unit = {},
        checkout: () -> com.noki.vpn.PaymentCheckoutState = { com.noki.vpn.PaymentCheckoutState() },
        applyPromo: (String) -> Unit = {},
        clearPromo: () -> Unit = {},
        logout: () -> Unit = {},
        denied: () -> Unit = {},
    ) = render {
        AccountScreen(
            state = AppUiState(
                userProfile = profile(),
                paymentCheckout = checkout(),
                currentDeviceAccessRole = if (invited) "invited" else "owner",
                appNotificationHistory = notifications,
                personalizationSettings = PersonalizationSettings(language = AppLanguage.RU),
            ),
            sharedBackdrop = null, liveGlassEnabled = false,
            onPersonalizationClicked = {}, onPlansClicked = {}, onDevicesClicked = {}, onSupportClicked = {},
            onSecurityClicked = {}, onNotificationsClicked = {}, onNotificationDeleted = onDelete,
            onCampaignClicked = onCampaign,
            onPaymentHistoryClicked = {}, onApplyPromoCode = applyPromo, onClearPromoCode = clearPromo,
            onRequestLogout = logout, onLogoutConfirmed = {},
            onDeleteAccountClicked = {}, onAccessDenied = denied, onDismissDialog = {}, onConfirmDialog = {},
        )
    }

    @Test
    @Config(qualifiers = "w390dp-h844dp-mdpi")
    fun profileAcceptsPromoInPlaceAndResetsFeedbackWhenEditing() {
        var checkout by androidx.compose.runtime.mutableStateOf(com.noki.vpn.PaymentCheckoutState())
        val submissions = mutableListOf<String>()
        renderProfile(
            checkout = { checkout },
            clearPromo = { checkout = com.noki.vpn.PaymentCheckoutState() },
            applyPromo = { code ->
                submissions.add(code)
                checkout = if (code == "NOKI10") checkout.copy(
                    promo = com.noki.vpn.data.BackendPromo("days", 10, code, null),
                    promoMessage = "Добавлено дней: 10",
                ) else checkout.copy(promoError = "Неверный код")
            },
        ).use {
            val input = compose.onNode(hasSetTextAction()).assertIsDisplayed()
            val apply = compose.onNodeWithText("Применить").assertIsNotEnabled()
            input.performClick().assertIsFocused().performTextInput("NOKI")
            compose.onNodeWithText("Введите промокод").assertDoesNotExist()
            compose.onNodeWithText("Текущий тариф").assertIsDisplayed()
            apply.performClick()
            compose.onNodeWithText("Неверный код").assertIsDisplayed()
            input.performClick().performTextReplacement("NOKI10")
            compose.onNodeWithText("Неверный код").assertDoesNotExist()
            input.performImeAction()
            compose.onNodeWithText("Добавлено дней: 10").assertIsDisplayed()
            compose.onNodeWithText("Применён").assertIsNotEnabled()
            assertEquals(listOf("NOKI", "NOKI10"), submissions)
            input.performTextReplacement("NEW")
            compose.onNodeWithText("Добавлено дней: 10").assertDoesNotExist()
        }
    }

    @Test
    fun invitedProfileKeepsPlanAndTrafficAccessRestrictions() {
        var denied = 0
        renderProfile(invited = true) { denied++ }.use {
            compose.onNodeWithText("Текущий тариф").performClick()
            compose.onNodeWithText("Трафик доп. устройств").performClick()
            compose.onNode(hasSetTextAction()).assertDoesNotExist()
            compose.onNodeWithText("Промокод").performClick()
            compose.onNodeWithText("Применить").performClick()
            assertEquals(4, denied)
        }
    }

    @Test
    @Config(qualifiers = "w390dp-h844dp-mdpi")
    fun profileKeepsSpaceOnBothSidesOfIdentity(): Unit = renderProfile(profile = {
        com.noki.vpn.data.UserProfile(
            username = "Александр", email = "alex@example.com",
            selectedPlanCode = com.noki.vpn.data.PlanCode.PLUS,
            selectedPlanCodeRaw = "plus", selectedPlanName = "Plus",
            subscriptionExpiresAt = "2027-10-28T12:00:00Z", sharedTrafficUsedGb = 0.0, sharedTrafficLimitGb = 2048.0,
        )
    }).use {
        val header = compose.onNodeWithContentDescription("Уведомления").fetchSemanticsNode().boundsInRoot
        val identity = compose.onNode(hasText("Александр") and hasText("alex@example.com") and hasClickAction())
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val plan = compose.onNode(hasText("Текущий тариф") and hasClickAction())
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        compose.onNodeWithText("действует до").assertIsDisplayed()
        assertTrue("Space after title", identity.top - header.bottom >= 28f)
        assertTrue("Space before plan", plan.top - identity.bottom >= 34f)
        assertSimplePanel(plan.left, plan.center.y)
        withRenderedBitmap { bitmap ->
            assertEquals("Simple plan has a uniform fill", NokiSimplePanel.toArgb(),
                bitmap.getPixel((plan.right - 10).toInt(), (plan.top + 26).toInt()))
        }
        saveImage("profile-identity")
        compose.onNodeWithText("Выйти из аккаунта").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun tallProfileStartsAtTop() = renderProfile().use {
        val header = compose.onNodeWithText("Профиль").fetchSemanticsNode().boundsInRoot
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        assertTrue("Profile must begin in the top tenth of the screen", header.top < root.height / 10)
        compose.onNodeWithText("Поддержка").performScrollTo()
        val devices = compose.onNodeWithText("Трафик доп. устройств").fetchSemanticsNode().boundsInRoot
        val support = compose.onNodeWithText("Поддержка").fetchSemanticsNode().boundsInRoot
        assertTrue("Devices must precede support", devices.bottom < support.top)
        saveImage("profile-wide")
    }

    @Test
    fun deviceActionsAreGroupedAboveRemovalAndForwardTheSelectedDevice() {
        var deletions = 0
        var renamed = false
        var moved = false
        var access: Pair<String, Boolean>? = null
        render {
            DeviceActionsSheet(
                device = DeviceSession("fixture", "Тестовое устройство", "Android", false, false, accessRole = "invited"),
                language = AppLanguage.RU,
                onDismiss = {}, onFullAccessChanged = { id, grant -> access = id to grant }, onMove = { moved = true },
                onRename = { renamed = true }, onConfirm = { deletions++ },
            )
        }.use {
            compose.onNodeWithText("Тестовое устройство").assertIsDisplayed()
            compose.onNodeWithText("Основное устройство").assertIsDisplayed()
            val rename = compose.onNode(hasText("Переименовать") and hasClickAction())
            val move = compose.onNode(hasText("В доп. устройства") and hasClickAction())
            val delete = compose.onNode(hasText("Удалить устройство") and hasClickAction())
            val renameBounds = rename.fetchSemanticsNode().boundsInRoot
            val moveBounds = move.fetchSemanticsNode().boundsInRoot
            val deleteBounds = delete.fetchSemanticsNode().boundsInRoot
            assertEquals(deleteBounds.width, renameBounds.width, 1f)
            assertEquals(deleteBounds.left, renameBounds.left, 1f)
            assertTrue(moveBounds.top >= renameBounds.bottom && moveBounds.bottom < deleteBounds.top)
            compose.onNodeWithText("Дать полный доступ").performClick()
            assertEquals("fixture" to true, access)
            saveImage("device-dialog-wide", includeDialogs = true)
            move.performClick()
            assertTrue(moved)
            rename.performClick()
            assertTrue(renamed)
            delete.performClick()
            compose.onNodeWithText("Удалить устройство?").assertIsDisplayed()
            compose.onNodeWithText("«Тестовое устройство»", substring = true).assertIsDisplayed()
            assertEquals(0, deletions)
            compose.onNodeWithText("Отмена").performClick()
            delete.assertIsDisplayed().performClick()
            assertEquals(0, deletions)
            compose.onNodeWithText("Удалить").performClick()
            assertEquals(1, deletions)
        }
    }

    @Test
    fun inviteSheetOnlySharesTheManualCodeAndProvidesACopyAction(): Unit = render {
        DeviceInviteSheet("DEMO1-DEMO2", null, AppLanguage.RU, {})
    }.use {
        compose.onNodeWithContentDescription("QR-код приглашения").assertDoesNotExist()
        val code = compose.onNodeWithText("DEMO1-DEMO2").assertIsDisplayed().fetchSemanticsNode()
        val copy = compose.onNodeWithText("Скопировать код").assertIsDisplayed()
        assertTrue(code.boundsInRoot.bottom < copy.fetchSemanticsNode().boundsInRoot.top)
        saveImage("device-invite", includeDialogs = true)
        copy.performClick()
        compose.onNodeWithText("Скопировано").assertIsDisplayed()
        Unit
    }

    @Test
    @Config(qualifiers = "w390dp-h844dp-mdpi")
    fun localLogsActionStandsOutOnTheOpaqueDiagnosticsPanel() {
        var sends = 0
        render {
            SecurityLoggingRow(
                loggingEnabled = true, anonymousLogsEnabled = true,
                isUploadingLogs = false, logUploadMessage = null,
                backdrop = null, liveGlassEnabled = false, language = AppLanguage.RU,
                onLoggingEnabledChange = {}, onAnonymousLogsChange = {}, onUploadLocalLogs = { sends++ },
            )
        }.use {
            val action = compose.onNodeWithText("Отправить локальные логи").assertIsDisplayed()
            val bounds = action.fetchSemanticsNode().boundsInRoot
            saveImage("diagnostics-opaque")
            withRenderedBitmap { bitmap ->
                val y = bounds.center.y.toInt()
                assertEquals(NokiSimplePanel.toArgb(), bitmap.getPixel(10, y))
                assertEquals(NokiStroke.toArgb(), bitmap.getPixel(36, y))
            }
            action.performClick()
            assertEquals(1, sends)
        }
    }

    @Test
    @Config(qualifiers = "w390dp-h844dp-mdpi")
    fun pairingCameraDenialOffersSettingsOrAnInviteForTheNewDevice() {
        var settings = 0
        var invitations = 0
        render {
            Box(Modifier.fillMaxSize().padding(horizontal = 21.dp), contentAlignment = androidx.compose.ui.Alignment.Center) {
                InviteQrCameraUnavailable(AppLanguage.RU, { settings++ }, { invitations++ })
            }
        }.use {
            compose.onNodeWithText("Нет доступа к камере").assertIsDisplayed()
            compose.onNodeWithText("QR-код нового устройства", substring = true).assertIsDisplayed()
            compose.onNodeWithText("введите его на новом устройстве", substring = true).assertIsDisplayed()
            saveImage("pairing-camera-denied")
            compose.onNodeWithText("Открыть настройки").performClick()
            assertEquals(1, settings)
            assertEquals(0, invitations)
            compose.onNodeWithText("Создать код приглашения").performClick()
            assertEquals(1, invitations)
        }
        render {
            InviteQrCameraUnavailable(AppLanguage.EN, null, { invitations++ })
        }.use {
            compose.onNodeWithText("Camera unavailable").assertIsDisplayed()
            compose.onNodeWithText("Open settings").assertDoesNotExist()
            compose.onNodeWithText("Create invite code").performClick()
            assertEquals(2, invitations)
        }
    }

    @Test
    fun pairingOwnerMustSelectAnActionAndConfirmTheMatchingDevice() {
        var scans = 0
        var invitations = 0
        render {
            DeviceInviteMethods(AppLanguage.RU, { scans++ }, { invitations++ }, {})
        }.use {
            compose.onNodeWithText("Сканировать QR-код").performClick()
            assertEquals(1, scans)
            assertEquals(0, invitations)
            compose.onNodeWithText("Создать код приглашения").performClick()
            assertEquals(1, invitations)
        }
        var approvals = 0
        var dismissals = 0
        render {
            DevicePairingDialog(DevicePairingReview.Confirm("32f9a109-4019-4c33-9acf-726543abcdef", "Android TV", fullAccess = true),
                AppLanguage.RU, { dismissals++ }, { approvals++ })
        }.use {
            compose.onNodeWithText("Android TV").assertIsDisplayed()
            compose.onNodeWithText("на знакомом устройстве", substring = true).assertDoesNotExist()
            compose.onNodeWithText("Устройство получит полный доступ к аккаунту.").assertIsDisplayed()
            compose.onNodeWithText("Отмена").performClick()
            assertEquals(1, dismissals)
            assertEquals(0, approvals)
            compose.onNodeWithText("Разрешить").performClick()
            assertEquals(1, approvals)
        }
    }

    @Test
    fun pairingCannotBeApprovedWhileSignedOutOrUsingAGuestSession() {
        val model = layoutViewModel()
        val runtime = org.robolectric.util.ReflectionHelpers.getField<com.noki.vpn.AppUiRuntime>(model, "runtime")
        val id = "32f9a109-4019-4c33-9acf-726543abcdef"
        runtime.uiState = russianState().copy(screenStack = listOf(AppDestination.LOGIN))
        model.reviewDevicePairing(id)
        assertTrue(model.uiState.inviteDeviceForm.pairingReview is DevicePairingReview.Error)
        model.approveDevicePairing()
        assertFalse(model.uiState.isAuthenticated)
        model.dismissDevicePairing()
        runtime.uiState = russianState().copy(isAuthenticated = true, currentDeviceAccessRole = "invited",
            screenStack = listOf(AppDestination.HOME))
        model.reviewDevicePairing(id)
        assertEquals(com.noki.vpn.AppDialog.AccessDenied, model.uiState.dialog)
        assertEquals(null, model.uiState.inviteDeviceForm.pairingReview)
        runtime.uiState = model.uiState.copy(dialog = null, inviteDeviceForm = model.uiState.inviteDeviceForm.copy(
            pairingReview = DevicePairingReview.Confirm(id, "Android TV", fullAccess = false)))
        model.approveDevicePairing()
        assertEquals(com.noki.vpn.AppDialog.AccessDenied, model.uiState.dialog)
        assertEquals(null, model.uiState.inviteDeviceForm.pairingReview)
    }

    @Test
    fun pairingQrExpiresAndCanBeRefreshedWithoutReusingTheOldRequest() {
        var starts = 0
        var cancelled = false
        render {
            PairingQrPanel(AppLanguage.RU, 250.dp, active = true) { ready ->
                if (++starts == 1) return@PairingQrPanel "Срок действия QR-кода истёк"
                ready("32f9a109-4019-4c33-9acf-726543abcdef")
                try {
                    kotlinx.coroutines.awaitCancellation()
                } finally {
                    cancelled = true
                }
            }
        }.use {
            compose.onNodeWithText("Срок действия QR-кода истёк").assertIsDisplayed()
            compose.onNodeWithText("Обновить QR-код").performClick()
            compose.waitUntil(4000) {
                compose.onAllNodesWithContentDescription("QR-код для входа").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithContentDescription("QR-код для входа").assertIsDisplayed()
            assertEquals(2, starts)
        }
        assertTrue(cancelled)
    }

    private fun render(content: @Composable () -> Unit): AutoCloseable {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        activity = controller.get()
        activity.setContent {
            NokiTheme {
                Box(Modifier.fillMaxSize().background(NokiBgBase)) { content() }
            }
        }
        compose.waitForIdle()
        return AutoCloseable { controller.pause().stop().destroy() }
    }

    private fun assertSimplePanel(left: Float, y: Float) {
        val inset = 9f * activity.resources.displayMetrics.density
        withRenderedBitmap { bitmap ->
            assertEquals("Opaque simple panel", Color(0xFF262626).toArgb(),
                bitmap.getPixel((left + inset).toInt(), y.toInt()))
        }
    }

    private fun saveImage(name: String, includeDialogs: Boolean = false) {
        val directory = File("build-compose-2026/reports/ui-layout").apply { mkdirs() }
        File(directory, "$name.png").outputStream().use { output ->
            withRenderedBitmap(includeDialogs) { bitmap ->
                bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output)
            }
        }
    }

    private fun withRenderedBitmap(includeDialogs: Boolean = false, check: (android.graphics.Bitmap) -> Unit) {
        compose.runOnIdle {
            val view = if (includeDialogs) {
                org.robolectric.shadow.api.Shadow.extract<org.robolectric.shadows.ShadowWindowManagerImpl>(
                    activity.windowManager,
                ).views.last()
            } else activity.window.decorView
            val bitmap = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
            try {
                view.draw(android.graphics.Canvas(bitmap))
                check(bitmap)
            } finally {
                bitmap.recycle()
            }
        }
    }
}
