package com.noki.vpn.ui

import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noki.vpn.AppDestination
import com.noki.vpn.AppUiState
import com.noki.vpn.MainViewModel
import com.noki.vpn.data.EndpointSelectionMode
import com.noki.vpn.data.appRoutingModeLabel
import com.noki.vpn.manualEndpointOptionsForCurrentCountry
import com.styropyr0.prismal.sources.PrismalGlassLayer

internal val AdvancedTextPrimary = NokiTextPrimary
internal val AdvancedTextSecondary = NokiTextSecondary

@Composable
fun AdvancedSettingsScreen(
    state: AppUiState,
    viewModel: MainViewModel,
    sharedBackdrop: PrismalGlassLayer,
    cardBackdrop: PrismalGlassLayer? = null,
    liveGlassEnabled: Boolean = true,
    showBackground: Boolean = true,
    onAppFilterClicked: () -> Unit = {},
    onAlwaysOnRulesClicked: () -> Unit = {},
    onBypassRulesClicked: () -> Unit = {},
    onMultiHopClicked: () -> Unit = {},
) {
    val language = state.personalizationSettings.language
    val advanced = state.advancedSettings
    val activeBackdrop = if (liveGlassEnabled) cardBackdrop ?: sharedBackdrop else null
    var child by rememberSaveable { mutableStateOf<ConnectionPage?>(null) }
    val protocolAvailable = !advanced.ruRelayEnabled && !advanced.gamingModeEnabled
    val automatic = advanced.endpointSelectionMode == EndpointSelectionMode.AUTO
    val context = LocalContext.current
    LaunchedEffect(state.isAuthenticated, state.userProfile.selectedCountryCode,
        state.userProfile.selectedNodeId, state.userProfile.serverSelectionMode,
        advanced.multiHop, advanced.ruRelayEnabled, advanced.gamingModeEnabled) {
        if (state.isAuthenticated && protocolAvailable) viewModel.refreshEndpointOptions(context)
        if (!protocolAvailable && child == ConnectionPage.Protocol) child = null
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val metrics = primaryMetrics(maxWidth)
        if (showBackground) HomeBackground(liveGlassEnabled)
        Column(
            Modifier.align(Alignment.TopCenter).width(if (isTelevision) maxWidth else metrics.contentWidth)
                .statusBarsPadding().navigationBarsPadding().verticalScroll(rememberScrollState())
                .padding(top = 8.dp, bottom = metrics.bottomNavigationSpace + 20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            NokiHeader(tr(language, "Расширенные настройки", "Advanced settings"), viewModel::goBack)
            NokiSections(8.dp, first = {
                if (protocolAvailable) {
                    NokiPanel(backdrop = activeBackdrop) {
                        NokiRow(tr(language, "Протокол", "Protocol"), { child = ConnectionPage.Protocol },
                            value = protocolCardLabel(state, automatic))
                    }
                }
                NokiPanel(backdrop = activeBackdrop) {
                    NokiRow(tr(language, "Фильтр по приложениям", "App filter"), { child = ConnectionPage.Routing },
                        subtitle = appRoutingModeLabel(state.filterMode, language))
                }
                RuleLinks(state, activeBackdrop, onAlwaysOnRulesClicked, onBypassRulesClicked)
            }, second = {
                Text(tr(language, "Параметры соединения", "Connection options"), color = NokiTextSecondary, fontSize = 14.sp)
                NokiPanel(backdrop = activeBackdrop) {
                    ConnectionToggles(state, viewModel, quick = false, onMultiHopClicked)
                }
            })
        }
        ConnectionSubpage(child, state, viewModel, onAppFilterClicked, onAlwaysOnRulesClicked,
            onBypassRulesClicked) { child = null }
    }
}

private enum class ConnectionPage { Protocol, Routing }

@Composable
internal fun ConnectionSettingsSheet(state: AppUiState, viewModel: MainViewModel, close: () -> Unit) {
    val language = state.personalizationSettings.language
    val advanced = state.advancedSettings
    var child by rememberSaveable { mutableStateOf<ConnectionPage?>(null) }
    fun open(destination: AppDestination) {
        close()
        viewModel.openScreen(destination)
    }
    if (child == null) {
        val tv = isTelevision
        val title = tr(language, "Настройки соединения", "Connection settings")
        @Composable fun Options() {
            NokiRow(tr(language, "Протокол", "Protocol"), { child = ConnectionPage.Protocol },
                enabled = !advanced.ruRelayEnabled && !advanced.gamingModeEnabled,
                inset = if (tv) 16.dp else 0.dp, valueColor = NokiAccentPrimary,
                value = protocolCardLabel(state, advanced.endpointSelectionMode == EndpointSelectionMode.AUTO))
            NokiRule(inset = if (tv) 16.dp else 0.dp)
            NokiRow(tr(language, "Маршрутизация", "Routing"), { child = ConnectionPage.Routing },
                inset = if (tv) 16.dp else 0.dp, subtitle = tr(language, "Домены, IP и приложения", "Domains, IPs and apps"))
        }
        @Composable fun More() {
            TextButton(onClick = { open(AppDestination.ADVANCED_SETTINGS) },
                modifier = Modifier.nokiFocus(), contentPadding = PaddingValues(horizontal = if (tv) 12.dp else 0.dp)) {
                Text(tr(language, "Расширенные настройки", "Advanced settings"))
            }
        }
        if (tv) {
            NokiDialog(title, close, maxWidth = 800.dp) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                    Column(Modifier.weight(.91f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        NokiPanel { Options() }
                        if (!state.userProfile.isFreePlan) {
                            NokiPanel { MultiHopRow(state, 16.dp) { open(AppDestination.MULTIHOP) } }
                        }
                        More()
                    }
                    NokiPanel(Modifier.weight(1f)) {
                        ConnectionToggles(state, viewModel, quick = true)
                    }
                }
            }
        } else {
            NokiSheet(title, language, close, minHeight = 636.dp) {
                Column { Options() }
                Text(tr(language, "Дополнительно", "More"), color = NokiTextSecondary, fontSize = 14.sp)
                Column { ConnectionToggles(state, viewModel, quick = true) { open(AppDestination.MULTIHOP) } }
                More()
            }
        }
    } else {
        ConnectionSubpage(child, state, viewModel,
            { open(AppDestination.APP_FILTER) }, { open(AppDestination.SITE_RULES_ALWAYS_ON) },
            { open(AppDestination.SITE_RULES_BYPASS) }) { child = null }
    }
}

@Composable
private fun MultiHopRow(state: AppUiState, inset: androidx.compose.ui.unit.Dp, onClick: () -> Unit) {
    val settings = state.advancedSettings
    val language = state.personalizationSettings.language
    NokiRow("MultiHop", onClick, enabled = !settings.ruRelayEnabled, inset = inset,
        value = if (settings.multiHop.enabled) tr(language, "Вкл.", "On") else tr(language, "Выкл.", "Off"),
        subtitle = if (settings.ruRelayEnabled) multiHopUnavailableText(language) else null)
}

@Composable
private fun ConnectionToggles(
    state: AppUiState, viewModel: MainViewModel, quick: Boolean, onMultiHop: (() -> Unit)? = null,
) {
    val language = state.personalizationSettings.language
    val settings = state.advancedSettings
    val paid = !state.userProfile.isFreePlan
    @Composable fun Relay() = ConnectionToggle(tr(language, "RU-реле", "RU relay"),
        settings.ruRelayEnabled, viewModel::setRuRelayEnabled,
        if (quick) tr(language, "Альтернативный маршрут через российский сервер", "Route via a Russian server") else null)
    @Composable fun Youtube() = ConnectionToggle(tr(language, "YouTube без рекламы", "YouTube without ads"),
        settings.youtubeNoAdsEnabled, viewModel::setYoutubeNoAdsEnabled,
        if (quick) tr(language, "Отдельный режим для YouTube", "Dedicated mode for YouTube") else null)
    if (paid) {
        if (quick) Relay() else Youtube()
        NokiRule(inset = if (quick) 0.dp else 16.dp)
    }
    ConnectionToggle("Kill-switch", settings.killSwitchEnabled, viewModel::setKillSwitchEnabled,
        if (quick) tr(language, "Блокировать интернет при потере VPN-соединения", "Block internet if VPN disconnects") else null)
    if (paid) {
        NokiRule(inset = if (quick) 0.dp else 16.dp)
        if (quick) {
            Youtube()
            if (onMultiHop != null) NokiRule(inset = 0.dp)
        }
        if (onMultiHop != null) MultiHopRow(state, if (quick) 0.dp else NokiUiKitPolicy.rowInset, onMultiHop)
        if (!quick) {
            NokiRule()
            Relay()
            NokiRule()
            ConnectionToggle(tr(language, "Игровой режим", "Gaming mode"), settings.gamingModeEnabled, viewModel::setGamingModeEnabled)
        }
    }
}

@Composable
private fun ConnectionToggle(title: String, checked: Boolean, change: (Boolean) -> Unit, detail: String? = null) {
    val backdrop = LocalNokiBackdrop.current
    NokiRow(title, { change(!checked) }, subtitle = detail, inset = if (detail == null || isTelevision) 16.dp else 0.dp, trailing = {
        Box(Modifier.clearAndSetSemantics {}) {
            NokiLiquidToggle(checked, change, backdrop, liveGlassEnabled = backdrop != null)
        }
    }, modifier = Modifier.semantics {
        role = Role.Switch
        toggleableState = ToggleableState(checked)
    })
}

@Composable
private fun RuleLinks(state: AppUiState, backdrop: PrismalGlassLayer?, onAlways: () -> Unit, onBypass: () -> Unit) {
    val language = state.personalizationSettings.language
    val rules = state.advancedSettings
    Text(tr(language, "Правила для сайтов", "Site rules"), color = NokiTextSecondary, fontSize = 14.sp)
    NokiPanel(backdrop = backdrop) {
        AdvancedDomainRuleWideCard(tr(language, "Всегда включать", "Always on"), rules.alwaysOnDomains.size,
            language, onAlways,
            if (rules.alwaysOnDomains.any { it.startsWith("geosite:") || it.startsWith("regexp:") })
                customRuleSummary(language, rules.alwaysOnDomains.size) else null)
        NokiRule()
        AdvancedDomainRuleWideCard(tr(language, "Всегда выключать", "Always off"), rules.bypassDomains.size,
            language, onBypass)
    }
}

@Composable
private fun ConnectionSubpage(
    page: ConnectionPage?, state: AppUiState, viewModel: MainViewModel,
    apps: () -> Unit, always: () -> Unit, bypass: () -> Unit, dismiss: () -> Unit,
) {
    val language = state.personalizationSettings.language
    val context = LocalContext.current
    fun leave(action: () -> Unit) { dismiss(); action() }
    when (page) {
        null -> Unit
        ConnectionPage.Routing -> NokiSheet(tr(language, "Маршрутизация", "Routing"), language, dismiss) {
            val backdrop = LocalNokiBackdrop.current
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(tr(language, "Приложения", "Apps"), color = NokiTextPrimary, fontSize = 17.sp)
                Text(tr(language, "Выберите, какие приложения будут использовать VPN.", "Choose which apps use the VPN."),
                    color = NokiTextSecondary, fontSize = 14.sp, lineHeight = 19.sp)
            }
            AdvancedFilterCard(state.filterMode, language, state.selectedPackages.size, backdrop,
                viewModel::updateFilterMode) { leave(apps) }
            RuleLinks(state, backdrop, { leave(always) }, { leave(bypass) })
        }
        ConnectionPage.Protocol -> {
            LaunchedEffect(Unit) { viewModel.refreshEndpointOptions(context, force = true) }
            val automatic = state.advancedSettings.endpointSelectionMode == EndpointSelectionMode.AUTO
            AdvancedProtocolSheet(automatic, manualEndpointOptionsForCurrentCountry(state),
                selectedEndpointGroupKey(state), language, dismiss) { selected ->
                dismiss()
                if (selected == null) {
                    if (!automatic) viewModel.toggleAutoEndpointSelection(true)
                } else viewModel.selectManualEndpoint(selected)
            }
        }
    }
}
