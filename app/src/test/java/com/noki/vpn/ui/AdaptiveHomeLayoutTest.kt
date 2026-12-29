package com.noki.vpn.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import com.noki.vpn.AppDestination
import com.noki.vpn.data.AppLanguage
import com.noki.vpn.data.ServerSelectionMode
import com.noki.vpn.data.VpnConnectionState
import com.styropyr0.prismal.sources.prismalGlassLayer
import com.styropyr0.prismal.sources.rememberPrismalGlassLayer
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class AdaptiveHomeLayoutTest : AdaptiveScreenLayoutFixture() {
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
}
