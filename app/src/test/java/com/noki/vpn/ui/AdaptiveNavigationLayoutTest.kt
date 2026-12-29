package com.noki.vpn.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollTo
import com.noki.vpn.AppDestination
import com.noki.vpn.data.GlassMode
import com.noki.vpn.data.InstallOnboardingStep
import com.styropyr0.prismal.sources.rememberPrismalGlassLayer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class AdaptiveNavigationLayoutTest : AdaptiveScreenLayoutFixture() {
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
}
