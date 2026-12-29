package com.noki.vpn.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LocalTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.noki.vpn.AppDestination
import com.noki.vpn.AppDialog
import com.noki.vpn.AppUiState
import com.noki.vpn.MainViewModel
import com.noki.vpn.data.ServerSelectionMode
import com.noki.vpn.data.VpnConnectionState
import com.noki.vpn.data.ruCountryDisplayName
import com.noki.vpn.data.usesRuForeignNodeCatalog
import com.noki.vpn.isCurrentServerSelection
import com.noki.vpn.observedVpnState
import com.styropyr0.prismal.sources.PrismalGlassLayer
import java.util.Locale

@Composable
fun HomeScreen(
    state: AppUiState,
    viewModel: MainViewModel,
    onConnectClicked: () -> Unit,
    onDisconnectClicked: () -> Unit,
    sharedBackdrop: PrismalGlassLayer,
    liveGlassEnabled: Boolean = true,
    showBackground: Boolean = true,
    showBottomNavigation: Boolean = true,
) {
    CompositionLocalProvider(LocalTextStyle provides HomeNoFontPaddingTextStyle) {
        val destinationVisibility = LocalSharedDestinationVisibility.current
        val isSharedPrecomposing = destinationVisibility == SharedDestinationVisibility.Precomposing
        val liveWorkEnabled = destinationVisibility == SharedDestinationVisibility.FullyVisible
        val effectiveLiveGlassEnabled = liveGlassEnabled && !isSharedPrecomposing
        val snow = rememberHomeSnow(liveWorkEnabled && state.currentDestination == AppDestination.HOME)
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .then(if (showBackground) Modifier.background(HomeBgBase) else Modifier)
                .statusBarsPadding()
                .then(snow?.swipe(Modifier) ?: Modifier),
        ) {
            val backdrop = if (showBackground || effectiveLiveGlassEnabled) sharedBackdrop else null
            val rail = LocalNavigationRail.current
            val wide = rail != null || useWideHome(maxWidth, maxHeight)
            val tv = isTelevision
            val adaptiveMetrics = rail?.homeMetrics ?: primaryMetrics(when {
                tv -> 424.dp.coerceAtMost(maxWidth * .5f)
                wide -> (maxWidth * .46f).coerceAtMost(470.dp)
                else -> maxWidth
            })
            val screenMaxHeight = maxHeight
            val language = state.personalizationSettings.language
            val selectedLocation = homeSelectedLocation(state.locations, state.userProfile)
            val ruRelayEnabled = state.advancedSettings.ruRelayEnabled
            val usesRuCatalog = usesRuForeignNodeCatalog(ruRelayEnabled, state.ruForeignNodes)
            val exitCountry = homeExitCountryCode(state)
            val ruCountry = exitCountry
                ?.let { state.ruForeignNodes.ruCountryDisplayName(it, language, state.locations) }
            val multiHop = state.advancedSettings.multiHop
            val canStop = state.hasOwnedVpnSession
            val observedState = observedVpnState(state.connectionState, state.tunPresent)
            val deviceTraffic = rememberDeviceTrafficSnapshot(
                connectionState = state.connectionState,
                enabled = liveWorkEnabled,
            )
            val metrics = currentMetrics(state, deviceTraffic)
            val connectionTimeLabel = rememberConnectionTimeLabel(
                connectionState = observedState,
                connectedAtMillis = state.connectedAtMillis,
                enabled = liveWorkEnabled,
            )
            var isServerMenuExpanded by rememberSaveable { mutableStateOf(false) }
            var connectionSheet by rememberSaveable { mutableStateOf(false) }
            BackHandler(enabled = isServerMenuExpanded && state.dialog == null) { isServerMenuExpanded = false }
            LaunchedEffect(multiHop.enabled) { if (multiHop.enabled) isServerMenuExpanded = false }
            val density = LocalDensity.current
            val navBarBottomInset = with(density) {
                WindowInsets.navigationBars.getBottom(this).toDp()
            }
            val statusBarTopInset = with(density) {
                WindowInsets.statusBars.getTop(this).toDp()
            }
            val bottomContentReserve = if (tv) 0.dp else navBarBottomInset + adaptiveMetrics.bottomNavigationSpace
            val available = (screenMaxHeight - bottomContentReserve).coerceAtLeast(0.dp)
            val scale = when {
                tv -> 1f
                rail != null -> rail.homeScale
                wide && maxHeight < 600.dp -> adaptiveMetrics.contentScale.coerceAtMost(1f)
                else -> adaptiveMetrics.contentScale
            }
            val contentWidth = adaptiveMetrics.contentWidth
            val topGap = designDp(if (wide) 12f else 16f, scale) + 8.dp
            val locationHeight = if (tv) 72.dp else designDp(NokiUiKitPolicy.homeLocationHeightDp, scale)
            val metricsHeight = (if (tv) 52.dp else designDp(NokiUiKitPolicy.homeMetricsHeightDp, scale)) * density.fontScale.coerceAtLeast(1f)
            val navigationHeight = adaptiveMetrics.navigationHeight
            val navigationBottomGap = adaptiveMetrics.navigationGap
            val alignment = if (wide) Alignment.TopStart else Alignment.TopCenter
            val sideInset = if (tv) 12.dp else if (wide && rail == null) maxWidth * .05f else 0.dp
            val statusLabel = homeConnectionStatusLabel(
                language, state.connectionState, state.connectionReason, state.tunPresent, state.blockingTunnel,
            )
            val connecting = observedState == VpnConnectionState.CONNECTING && !(state.tunPresent && state.blockingTunnel)
            val statusColor = when (observedState) {
                VpnConnectionState.CONNECTED -> if (state.isVpnConnected) HomeConnected else HomeWarning
                VpnConnectionState.CONNECTING -> if (connecting) HomeAccentPrimary else HomeWarning
                VpnConnectionState.DISCONNECTED, VpnConnectionState.FAILED -> HomeWarning
            }
            val powerFocus = remember { FocusRequester() }
            val locationFocus = remember { FocusRequester() }
            val quickFocus = remember { FocusRequester() }
            if (tv) {
                var returnTo by remember { mutableStateOf(powerFocus) }
                val overlayVisible = nokiModalVisible
                LaunchedEffect(liveWorkEnabled, isServerMenuExpanded, connectionSheet, state.dialog, overlayVisible) {
                    if (isServerMenuExpanded) returnTo = locationFocus
                    if (connectionSheet) returnTo = quickFocus
                    if (liveWorkEnabled && !isServerMenuExpanded && !connectionSheet && state.dialog == null && !overlayVisible) {
                        returnTo.requestFocus()
                        returnTo = powerFocus
                    }
                }
            }
            if (showBackground) HomeBackground(liveGlassEnabled)
            if (!isServerMenuExpanded && !connectionSheet && !nokiModalVisible) snow?.Layer()
            if (!tv || !isServerMenuExpanded) Column(
                modifier = Modifier.align(alignment)
                    .padding(start = sideInset)
                    .width(contentWidth).fillMaxHeight()
                    .padding(bottom = bottomContentReserve)
                    .verticalScroll(rememberScrollState())
                    .heightIn(min = available)
                    .then(if (tv || rail != null) Modifier
                        else Modifier.padding(top = topGap, bottom = designDp(if (wide) 12f else 26f, scale))),
                verticalArrangement = if (tv || rail != null) Arrangement.Center else Arrangement.Top,
            ) {
                if (tv) {
                    TvConnectionStatus(statusLabel, statusColor, connectionTimeLabel.takeIf {
                        state.isVpnConnected
                    })
                    Spacer(Modifier.height(26.dp))
                }
                HomeLocationCard(
                    modifier = Modifier.fillMaxWidth().height(locationHeight).focusRequester(locationFocus),
                    scale = if (tv) .8f else scale,
                    language = language,
                    expanded = isServerMenuExpanded,
                    onToggle = {
                        if (multiHop.enabled) viewModel.openScreen(AppDestination.MULTIHOP)
                        else {
                            isServerMenuExpanded = !isServerMenuExpanded
                            if (isServerMenuExpanded) viewModel.refreshServerStats()
                        }
                    },
                    backdrop = backdrop,
                    liveGlassEnabled = effectiveLiveGlassEnabled,
                    country = if (multiHop.enabled) "MultiHop" else if (state.userProfile.serverSelectionMode == ServerSelectionMode.AUTO) {
                        tr(language, "Автовыбор", "Automatic")
                    } else (if (usesRuCatalog) ruCountry else selectedLocation?.country)
                        ?: tr(language, "Нет сервера", "No server"),
                    subtitle = homeServerSubtitle(state),
                    automatic = !multiHop.enabled && state.userProfile.serverSelectionMode == ServerSelectionMode.AUTO &&
                        state.connectionState != VpnConnectionState.CONNECTED,
                    countryCode = exitCountry,
                )
                @Composable fun QuickSettings() {
                    HomeQuickSettingsPill(
                        tr(language, "Настройки соединения", "Connection settings"),
                        (snow?.anchor(Modifier) ?: Modifier).fillMaxWidth().focusRequester(quickFocus)
                            .height(if (tv) 54.dp else rail?.quickHeight
                                ?: designDp(NokiUiKitPolicy.homeQuickPillHeightDp, scale).coerceAtLeast(48.dp)),
                        scale, backdrop, effectiveLiveGlassEnabled,
                    ) { connectionSheet = true }
                }
                @Composable fun Power(modifier: Modifier) {
                    HomePowerButton(
                        modifier = modifier.focusRequester(powerFocus),
                        scale = scale, language = language, connectionState = state.connectionState,
                        tunPresent = state.tunPresent,
                        onClick = if (canStop) onDisconnectClicked else onConnectClicked,
                    )
                }
                @Composable fun Readings() {
                    HomeMetricsPanel(Modifier.fillMaxWidth().height(metricsHeight), scale, language, metrics)
                }
                @Composable fun PowerAndTime() {
                    Row(Modifier.fillMaxWidth().height(designDp(NokiUiKitPolicy.homePowerHeightDp, scale) * density.fontScale.coerceAtLeast(1f)),
                        horizontalArrangement = Arrangement.spacedBy(designDp(8f, scale))) {
                        Power(Modifier.weight(1f).fillMaxHeight())
                        HomeStatusCard(
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                            scale = scale, backdrop = backdrop, liveGlassEnabled = effectiveLiveGlassEnabled,
                            timeLabel = connectionTimeLabel.takeUnless { connecting },
                            statusLabel = statusLabel,
                            statusColor = statusColor,
                        )
                    }
                }
                if (tv || rail != null) {
                    val gap = rail?.homeGap ?: 12.dp
                    Spacer(Modifier.height(gap))
                    if (tv) Power(Modifier.fillMaxWidth().height(56.dp)) else PowerAndTime()
                    Spacer(Modifier.height(gap))
                    QuickSettings()
                    Spacer(Modifier.height(if (tv) 26.dp else gap * 2f))
                    Readings()
                } else {
                    Spacer(Modifier.height(designDp(12f, scale)))
                    Readings()
                    Spacer(Modifier.height(16.dp))
                    Spacer(Modifier.weight(1f))
                    QuickSettings()
                    Spacer(Modifier.height(designDp(16f, scale)))
                    PowerAndTime()
                }
            }

            if (connectionSheet) {
                ConnectionSettingsSheet(state, viewModel) { connectionSheet = false }
            }
            if (showBottomNavigation && !tv) {
                HomeBottomNavigation(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = navBarBottomInset + navigationBottomGap)
                        .width(contentWidth)
                        .height(navigationHeight),
                    scale = adaptiveMetrics.navigationScale,
                    backdrop = backdrop,
                    language = language,
                    selectedTabIndex = 0,
                    hasUnreadAppNotifications = state.hasUnreadAppNotifications,
                    isAndroidUpdateAvailable = state.isAndroidUpdateAvailable,
                    onTabSelected = { index ->
                        viewModel.openTopLevelScreen(
                            PrimaryNavigationPolicy.destinationForTab(index),
                        )
                    },
                )
            }

            val serverOverlayBottomReserve = if (tv) 0.dp else bottomContentReserve + designDp(20f, scale)
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .offset(y = -statusBarTopInset)
                    .fillMaxWidth()
                    .height(
                        (screenMaxHeight + statusBarTopInset - serverOverlayBottomReserve)
                            .coerceAtLeast(locationHeight + statusBarTopInset),
                    )
                    .zIndex(20f),
            ) {
                HomeServerDropdownOverlay(
                    modifier = Modifier.align(alignment).padding(start = sideInset)
                        .widthIn(max = if (tv) contentWidth else contentWidth + 40.dp).fillMaxSize(),
                    backdrop = backdrop, liveGlassEnabled = effectiveLiveGlassEnabled,
                    visible = isServerMenuExpanded,
                    scale = scale,
                    language = language,
                    locations = state.locations,
                    foreignNodes = state.ruForeignNodes,
                    ruRelayEnabled = ruRelayEnabled,
                    onCollapse = {
                        isServerMenuExpanded = false
                    },
                    userProfile = state.userProfile,
                    onLocationSelected = { code, mode ->
                        val selectedCode = code.trim()
                        if (isCurrentServerSelection(state.userProfile, selectedCode, mode)) {
                            isServerMenuExpanded = false
                        } else {
                            viewModel.requestServerChange(selectedCode, mode)
                        }
                    },
                )
            }

            (state.dialog as? AppDialog.ChangeServer)?.let { dialog ->
                val code = dialog.locationCode
                val serverName = when (dialog.mode) {
                    ServerSelectionMode.AUTO -> tr(language, "Автовыбор", "Automatic")
                    ServerSelectionMode.COUNTRY -> if (usesRuCatalog) state.ruForeignNodes.ruCountryDisplayName(code, language, state.locations)
                        else state.locations.firstOrNull { it.code.equals(code, true) }?.country ?: code
                    ServerSelectionMode.SERVER -> (if (usesRuCatalog) state.ruForeignNodes.firstOrNull { it.id == code }?.name
                        else state.locations.flatMap { it.servers }.firstOrNull { it.id == code }?.name)
                        ?: tr(language, "Сервер недоступен", "Server unavailable")
                }
                val message = if (state.connectionState == VpnConnectionState.DISCONNECTED) {
                    tr(
                        language,
                        "Выбрать сервер «%s» для следующего подключения?",
                        "Select “%s” for the next connection?",
                    )
                } else {
                    tr(
                        language,
                        "VPN переподключится к серверу «%s». Продолжить?",
                        "VPN will reconnect to “%s”. Continue?",
                    )
                }
                SettingsConfirmDialog(
                    title = tr(language, "Сменить сервер?", "Change server?"),
                    message = String.format(Locale.ROOT, message, serverName),
                    dismissText = tr(language, "Отмена", "Cancel"),
                    confirmText = tr(language, "Сменить", "Change"),
                    confirmIsDanger = false,
                    onDismiss = viewModel::dismissDialog,
                    onConfirm = {
                        viewModel.confirmDialog()
                        isServerMenuExpanded = false
                    },
                )
            }
        }
    }
}
