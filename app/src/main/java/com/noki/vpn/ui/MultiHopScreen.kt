package com.noki.vpn.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.style.TextOverflow
import com.noki.vpn.AppUiState
import com.noki.vpn.MainViewModel
import com.noki.vpn.data.AppLanguage
import com.noki.vpn.data.HopSelection
import com.noki.vpn.data.MultiHopSettings
import com.noki.vpn.data.ServerLocation
import com.noki.vpn.data.ServerSelectionMode
import com.noki.vpn.data.VpnServer
import com.styropyr0.prismal.sources.PrismalGlassLayer
import com.styropyr0.prismal.sources.prismalGlassLayer

internal fun multiHopUnavailableText(language: AppLanguage): String = tr(language,
    "Выключите RU-реле, чтобы включить MultiHop.", "Turn off RU relay to enable MultiHop.")

internal fun multiHopNodes(state: AppUiState, entryRole: Boolean): List<VpnServer> =
    state.locations.flatMap(ServerLocation::servers).filter {
        it.isOnline && if (entryRole) it.multiHopEntryAvailable else it.multiHopExitAvailable
    }

internal fun multiHopSelectionError(settings: MultiHopSettings, nodes: List<VpnServer>, exits: List<VpnServer> = nodes): String? {
    if (!settings.enabled) return null
    val entry = settings.entry ?: return "choose_entry"
    val exit = settings.exit ?: return "choose_exit"
    if (entry.kind != ServerSelectionMode.SERVER) return "choose_entry"
    if (exit.kind != ServerSelectionMode.SERVER) return "choose_exit"
    fun candidates(selection: HopSelection, available: List<VpnServer>): Set<String> = available
        .filter { it.isOnline }
        .filter { it.id == selection.nodeId }
        .map(VpnServer::id)
        .toSet()
    val entries = candidates(entry, nodes)
    val exitIds = candidates(exit, exits)
    if (entries.isEmpty()) return "entry_unavailable"
    if (exitIds.isEmpty()) return "exit_unavailable"
    if (entries.none { itEntry -> exitIds.any { itExit -> itEntry != itExit } }) return "same_node"
    return null
}

@Composable
fun MultiHopScreen(
    state: AppUiState,
    viewModel: MainViewModel,
    sharedBackdrop: PrismalGlassLayer,
    liveGlassEnabled: Boolean = true,
    showBackground: Boolean = true,
) {
    val language = state.personalizationSettings.language
    var draft by remember(state.advancedSettings.multiHop) { mutableStateOf(state.advancedSettings.multiHop) }
    var attemptedSave by remember { mutableStateOf(false) }
    var openedPicker by remember { mutableStateOf<String?>(null) }
    val available = !state.advancedSettings.ruRelayEnabled
    LaunchedEffect(available, state.isAuthenticated) {
        if (available && state.isAuthenticated) viewModel.refreshServers()
        if (!available) openedPicker = null
    }
    val entries = remember(state.locations) {
        multiHopNodes(state, entryRole = true)
    }
    val exits = remember(state.locations) {
        multiHopNodes(state, entryRole = false)
    }
    val error = multiHopSelectionError(draft, entries, exits)

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val tv = isTelevision
        val metrics = primaryMetrics(if (tv) maxWidth / 2 else maxWidth)
        if (showBackground) {
            Box(Modifier.fillMaxSize().prismalGlassLayer(sharedBackdrop)) {
                HomeBackground(liveGlassEnabled = liveGlassEnabled)
            }
        }
        Column(
            modifier = Modifier.fillMaxSize().statusBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = if (tv) 0.dp else metrics.contentStart)
                .navigationBarsPadding().padding(top = 8.dp, bottom = metrics.bottomNavigationSpace + 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(if (tv) 14.dp else metrics.dp(18f)),
        ) {
            NokiHeader("MultiHop", viewModel::goBack)
            val contentModifier = if (tv) Modifier.fillMaxWidth() else Modifier.widthIn(max = metrics.dp(370f)).fillMaxWidth()
            if (!available) {
                AdvancedText(
                    text = multiHopUnavailableText(language),
                    fontSize = 16f, lineHeight = 20f, color = AdvancedTextSecondary,
                    modifier = contentModifier,
                )
                return@Column
            }
            val entry = entries.firstOrNull { it.id == draft.entry?.nodeId }
            val exit = exits.firstOrNull { it.id == draft.exit?.nodeId }
            val panel = sharedBackdrop.takeIf { liveGlassEnabled }
            @Composable fun Explanation() {
                Text(
                    tr(language, "Трафик проходит через два разных сервера. Для MultiHop отключите RU-реле.",
                        "Traffic passes through two different servers. Turn off RU relay to use MultiHop."),
                    color = NokiTextSecondary, fontSize = 13.sp, lineHeight = 19.sp,
                    modifier = contentModifier.padding(horizontal = 4.dp),
                )
            }
            NokiSections(14.dp, first = {
                if (draft.enabled) {
                    NokiPanel(backdrop = panel) {
                        HopDiagram(entry, exit, state.locations, language)
                    }
                }
                if (tv) Explanation()
            }, second = {
                AdvancedToggleCard(
                    enabled = draft.enabled,
                    title = tr(language, "Включить MultiHop", "Enable MultiHop"),
                    backdrop = sharedBackdrop,
                    liveGlassEnabled = liveGlassEnabled,
                    modifier = contentModifier.height(62.dp)
                        .semantics { contentDescription = "MultiHop" },
                    onEnabledChanged = { draft = draft.copy(enabled = it) },
                )
                if (draft.enabled) {
                    NokiPanel(backdrop = panel) {
                        HopPicker(tr(language, "Входной сервер", "Entry server"), entry, language) { openedPicker = "entry" }
                        NokiRule()
                        HopPicker(tr(language, "Выходной сервер", "Exit server"), exit, language) { openedPicker = "exit" }
                    }
                    if (attemptedSave && error != null) AdvancedText(
                        text = when (error) {
                            "choose_entry" -> tr(language, "Выберите вход", "Choose an entry")
                            "choose_exit" -> tr(language, "Выберите выход", "Choose an exit")
                            "entry_unavailable" -> tr(language, "Входная нода недоступна", "Entry node is unavailable")
                            "exit_unavailable" -> tr(language, "Выходная нода недоступна", "Exit node is unavailable")
                            else -> tr(language, "Нужны две разные ноды", "Choose two different nodes")
                        }, color = MaterialTheme.colorScheme.error,
                        fontSize = 12f, lineHeight = 16f, maxLines = 2,
                        modifier = contentModifier.padding(horizontal = metrics.dp(18f)),
                    )
                }
                if (!tv) Explanation()
                Row(contentModifier, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    SettingsDialogButton(tr(language, "Отмена", "Cancel"), metrics.contentScale, false,
                        modifier = Modifier.weight(1f), onClick = viewModel::goBack)
                    SettingsDialogButton(tr(language, "Сохранить", "Save"), metrics.contentScale, false,
                        modifier = Modifier.weight(1f), primary = true) {
                        attemptedSave = true
                        if (error == null) {
                            viewModel.setMultiHop(draft)
                            viewModel.goBack()
                        }
                    }
                }
            })
        }
        if (available && openedPicker != null) MultiHopServerDialog(
            isEntry = openedPicker == "entry",
            title = if (openedPicker == "entry") tr(language, "Входной сервер", "Entry server") else tr(language, "Выходной сервер", "Exit server"),
            selection = if (openedPicker == "entry") draft.entry else draft.exit,
            nodes = if (openedPicker == "entry") entries else exits,
            excludedNodeId = (if (openedPicker == "entry") draft.exit else draft.entry)
                ?.takeIf { it.kind == ServerSelectionMode.SERVER }?.nodeId,
            language = language,
            onDismiss = { openedPicker = null },
            onSelect = { selected ->
                draft = if (openedPicker == "entry") draft.copy(entry = selected) else draft.copy(exit = selected)
                openedPicker = null
            },
        )
    }
}

@Composable
private fun HopDiagram(entry: VpnServer?, exit: VpnServer?, locations: List<ServerLocation>, language: AppLanguage) {
    fun place(server: VpnServer?): String = server?.let {
        locations.firstOrNull { location -> location.countryCode.equals(it.countryCode, true) &&
            location.servers.any { node -> node.id == it.id } }?.city?.takeIf { city -> city.isNotBlank() }
            ?: it.countryCode
    } ?: "—"

    Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(22.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(tr(language, "Вход", "Entry"), color = NokiTextSecondary, fontSize = 13.sp)
            Text(tr(language, "Выход", "Exit"), color = NokiTextSecondary, fontSize = 13.sp)
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            HopMarker(entry, 52f)
            Box(Modifier.weight(1f).height(2.dp).background(NokiAccentPrimary.copy(alpha = .4f)))
            NokiChevron()
            HopMarker(exit, 52f)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(place(entry), Modifier.weight(1f), color = NokiTextPrimary, fontSize = 17.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(place(exit), Modifier.weight(1f), color = NokiTextPrimary, fontSize = 17.sp,
                textAlign = androidx.compose.ui.text.style.TextAlign.End, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun HopMarker(node: VpnServer?, size: Float) {
    if (node == null) AutomaticServerMarker(1f, size) else CountryFlagMarker(node.countryCode, 1f, size)
}

@Composable
private fun HopPicker(title: String, node: VpnServer?, language: AppLanguage, onExpand: () -> Unit) {
    val label = node?.name ?: tr(language, "Выбрать", "Choose")
    NokiRow(title, onExpand, subtitle = label,
        modifier = Modifier.heightIn(min = 80.dp).semantics { contentDescription = "$title: $label" },
        leading = {
            Box(Modifier.size(38.dp).background(NokiGlassTint, RoundedCornerShape(13.dp)), contentAlignment = Alignment.Center) {
                HopMarker(node, 22f)
            }
        },
    )
}

@Composable
private fun MultiHopServerDialog(
    isEntry: Boolean,
    title: String,
    selection: HopSelection?,
    nodes: List<VpnServer>,
    excludedNodeId: String?,
    language: AppLanguage,
    onDismiss: () -> Unit,
    onSelect: (HopSelection) -> Unit,
) {
    val metrics = nokiAdaptiveMetrics(LocalConfiguration.current.screenWidthDp.dp)
    var expandedCountry by remember { mutableStateOf<String?>(null) }
    val menuLocations = remember(nodes, excludedNodeId, language) {
        serverMenuLocations(nodes = nodes, language = language, excludedNodeId = excludedNodeId)
    }
    NokiSheet(
        if (isEntry) tr(language, "Выберите вход", "Choose entry") else tr(language, "Выберите выход", "Choose exit"),
        language, onDismiss, closeDescription = tr(language, "Закрыть выбор сервера", "Close server picker"),
    ) {
        Text(
            if (isEntry) tr(language, "Первый сервер маршрута", "First server in the route")
            else tr(language, "Последний сервер маршрута", "Last server in the route"),
            color = NokiTextSecondary, fontSize = 14.sp,
            modifier = Modifier.semantics { contentDescription = "MultiHop server picker: $title" },
        )
        if (menuLocations.isEmpty()) Text(
            tr(language, "Нет доступных серверов", "No available servers"), color = NokiTextSecondary,
        )
        HomeServerCountryList(
            modifier = Modifier.fillMaxWidth().heightIn(max = LocalConfiguration.current.screenHeightDp.dp * .58f),
            scale = metrics.contentScale, language = language, entries = menuLocations,
            selectionMode = selection?.kind, selectedCountryCode = selection?.countryCode,
            selectedNodeId = selection?.nodeId, expandedCountry = expandedCountry,
            onExpandedCountryChange = { expandedCountry = it },
            onNodeSelected = { onSelect(HopSelection(ServerSelectionMode.SERVER, nodeId = it)) },
        )
    }
}
