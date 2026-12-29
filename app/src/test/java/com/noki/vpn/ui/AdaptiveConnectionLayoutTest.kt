package com.noki.vpn.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.noki.vpn.data.SettingsRepository
import com.styropyr0.prismal.sources.rememberPrismalGlassLayer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class AdaptiveConnectionLayoutTest : AdaptiveScreenLayoutFixture() {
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
                else com.noki.vpn.vpn.VpnServiceCommands.restartIntent(application).action, command?.action)
            assertEquals(null, shadow.nextStartedService)
            viewModel.changeProtocol(com.noki.vpn.data.VpnProtocol.TLS)
            assertEquals(com.noki.vpn.data.VpnProtocol.TLS, runtime.repository.load().advancedSettings.protocol)
            assertEquals(if (connection == com.noki.vpn.data.VpnConnectionState.DISCONNECTED) null
                else com.noki.vpn.vpn.VpnServiceCommands.restartIntent(application).action, shadow.nextStartedService?.action)
            assertEquals(null, shadow.nextStartedService)
        }
    }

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
}
