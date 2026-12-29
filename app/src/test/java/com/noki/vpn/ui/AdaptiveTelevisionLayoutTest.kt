package com.noki.vpn.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import com.noki.vpn.AppDestination
import com.noki.vpn.AppUiState
import com.noki.vpn.AuthStep
import com.noki.vpn.data.AppLanguage
import com.noki.vpn.data.GlassMode
import com.noki.vpn.data.InstallOnboardingStep
import com.noki.vpn.data.PersonalizationSettings
import com.styropyr0.prismal.sources.rememberPrismalGlassLayer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class AdaptiveTelevisionLayoutTest : AdaptiveScreenLayoutFixture() {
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
}
