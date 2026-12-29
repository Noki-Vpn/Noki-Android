package com.noki.vpn.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.noki.vpn.AppDestination
import com.noki.vpn.AppUiState
import com.noki.vpn.AuthStep
import com.noki.vpn.MainViewModel
import com.noki.vpn.data.InstallOnboardingStep
import com.noki.vpn.data.VpnConnectionState
import com.noki.vpn.showsInstallAppearanceDialog
import com.noki.vpn.vpn.VpnRuntimeMode
import com.styropyr0.prismal.sources.PrismalGlassLayer
import com.styropyr0.prismal.sources.prismalGlassLayer
import com.styropyr0.prismal.sources.rememberPrismalGlassLayer

private data class SettingsDestinationArgs(
    val state: AppUiState,
    val viewModel: MainViewModel,
    val sharedBackdrop: PrismalGlassLayer,
    val menuRowsBackdrop: PrismalGlassLayer,
    val liveGlassEnabled: Boolean,

    val onDevicesClicked: () -> Unit,
    val onSecurityClicked: () -> Unit,
    val onSupportClicked: () -> Unit,
    val onPersonalizationClicked: () -> Unit,
    val onAdvancedClicked: () -> Unit,
    val onStatsClicked: () -> Unit,
)

private data class HomeDestinationArgs(
    val state: AppUiState,
    val viewModel: MainViewModel,
    val sharedBackdrop: PrismalGlassLayer,
    val liveGlassEnabled: Boolean,
    val onConnectClicked: () -> Unit,
    val onDisconnectClicked: () -> Unit,
)

internal fun shouldShowConnectedAurora(
    liveGlassEnabled: Boolean,
    connected: Boolean,
    appearanceChooserVisible: Boolean = false,
): Boolean = liveGlassEnabled && (connected || appearanceChooserVisible)

internal fun refreshVisibleScreenData(
    destination: AppDestination,
    refreshAllData: (refreshClientLatency: Boolean) -> Unit,
    refreshIncyDevices: () -> Unit,
) {
    refreshAllData(destination == AppDestination.HOME)
    if (destination == AppDestination.DEVICES || destination == AppDestination.EXTRA_DEVICES) refreshIncyDevices()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppScreen(
    state: AppUiState,
    viewModel: MainViewModel,
    onGoogleLoginClicked: () -> Unit,
    onTelegramLoginClicked: () -> Unit,
    onTelegramLinkClicked: () -> Unit,
    onConnectClicked: () -> Unit,
    onTemporaryConnectClicked: () -> Unit,
    onDisconnectClicked: () -> Unit,
    onOpenVpnSettings: () -> Unit,
    onPickAvatarClicked: () -> Unit,
    onPickSupportAttachmentClicked: (mediaOnly: Boolean) -> Unit = {},
    onSaveSupportAttachment: (com.noki.vpn.SupportAttachmentSaveRequest) -> Unit = {},
    onCustomBackgroundRequested: () -> Unit = {},
) {
    if (state.settingsUnavailable) {
        val russian = LocalConfiguration.current.locales[0].language == "ru"
        Column(
            Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars).verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(if (russian) "Не удалось прочитать сохранённые настройки. Данные не удалены." else
                "Could not read saved settings. Your data has not been deleted.")
            Button(onClick = viewModel::retrySettingsLoad) { Text(if (russian) "Повторить" else "Retry") }
            if (state.hasOwnedVpnSession) {
                Button(onClick = onDisconnectClicked) { Text(if (russian) "Остановить VPN" else "Stop VPN") }
            }
        }
        return
    }
    LaunchedEffect(state.supportChat.saveRequest?.id, state.supportChat.savePickerPending) {
        val request = state.supportChat.saveRequest
        if (request != null && state.supportChat.savePickerPending) {
            viewModel.markSupportSavePickerLaunched()
            onSaveSupportAttachment(request)
        }
    }
    var plansCheckoutVisible by remember { mutableStateOf(false) }
    val sharedBackdrop = rememberPrismalGlassLayer {
        drawRect(NokiBgBase)
        drawContent()
    }
    val sharedBackgroundBackdrop = rememberPrismalGlassLayer {
        drawRect(NokiBgBase)
        drawContent()
    }
    val glassMode = state.personalizationSettings.glassMode
    val hostState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val campaignUser = state.userProfile.backendUserId.takeIf {
        it.isNotBlank() && state.isAuthenticated && state.isReady &&
            state.installOnboardingStep == InstallOnboardingStep.COMPLETE
    }
    var historyCampaign by remember(campaignUser) { mutableStateOf<com.noki.vpn.data.BackendAppNotification?>(null) }
    val foreground = hostState.isAtLeast(Lifecycle.State.STARTED)
    val liveGlassEnabled = foreground && glassMode.liveGlassEnabled
    val simpleTransitions = glassMode.simpleTransitions
    val initialOnboardingComplete = state.installOnboardingStep == InstallOnboardingStep.COMPLETE ||
        state.installOnboardingStep == InstallOnboardingStep.APPEARANCE
    val appearanceChooserVisible = showsInstallAppearanceDialog(state)
    val menu = initialOnboardingComplete && PrimaryNavigationPolicy.showsHomeBackground(
        state.isAuthenticated, state.currentDestination, state.passwordRecoveryPurpose,
    )
    val secondary = menu && state.currentDestination != AppDestination.HOME
    val frost = secondary && liveGlassEnabled
    val showSharedNavigation = initialOnboardingComplete && PrimaryNavigationPolicy.showsSharedNavigation(
        isAuthenticated = state.isAuthenticated,
        destination = state.currentDestination,
    )
    val supportChatVisible = state.currentDestination == AppDestination.SUPPORT && state.supportChat.isOpen
    val showSharedBottomNavigation = !supportChatVisible && initialOnboardingComplete && PrimaryNavigationPolicy.showsBottomNavigation(
        isAuthenticated = state.isAuthenticated,
        destination = state.currentDestination,
        dialogVisible = state.dialog != null,
        plansCheckoutVisible = plansCheckoutVisible,
    )
    val selectedBottomTabIndex = PrimaryNavigationPolicy.selectedTabIndex(state.currentDestination)
    val hasAppBackStack = state.screenStack.size > 1
    val hasGeneratedDeviceInvite =
        state.currentDestination == AppDestination.DEVICES &&
            !state.inviteDeviceForm.generatedInviteCode.isNullOrBlank()
    val hasAuthBackStack =
        !state.isAuthenticated &&
            (
                (state.currentDestination == AppDestination.LOGIN && state.authStep != AuthStep.WELCOME) ||
                    state.currentDestination == AppDestination.REGISTRATION
            )

    BackHandler(
        enabled = state.pendingAvatarCropUri != null ||
            state.dialog != null ||
            hasGeneratedDeviceInvite ||
            hasAppBackStack ||
            appearanceChooserVisible ||
            hasAuthBackStack,
    ) {
        if (state.pendingAvatarCropUri != null) {
            viewModel.cancelAvatarCrop()
        } else if (state.dialog != null) {
            viewModel.dismissDialog()
        } else if (hasGeneratedDeviceInvite) {
            viewModel.dismissGeneratedDeviceInvite()
        } else {
            viewModel.goBack()
        }
    }

    fun openSharedDestination(destination: AppDestination) {
        if (state.currentDestination != destination) {
            viewModel.openScreen(destination)
        }
    }

    val settingsDestinationContent = remember {
        movableContentOf<SettingsDestinationArgs> { args ->
            SettingsScreen(
                state = args.state,
                viewModel = args.viewModel,
                sharedBackdrop = args.sharedBackdrop,
                menuRowsBackdrop = args.menuRowsBackdrop,
                liveGlassEnabled = args.liveGlassEnabled,
                showBackground = false,
                showBottomNavigation = false,

                onDevicesClicked = args.onDevicesClicked,
                onSecurityClicked = args.onSecurityClicked,
                onSupportClicked = args.onSupportClicked,
                onPersonalizationClicked = args.onPersonalizationClicked,
                onAdvancedClicked = args.onAdvancedClicked,
                onStatsClicked = args.onStatsClicked,
            )
        }
    }
    val homeDestinationContent = remember {
        movableContentOf<HomeDestinationArgs> { args ->
            HomeScreen(
                state = args.state,
                viewModel = args.viewModel,
                onConnectClicked = args.onConnectClicked,
                onDisconnectClicked = args.onDisconnectClicked,
                sharedBackdrop = args.sharedBackdrop,
                liveGlassEnabled = args.liveGlassEnabled,
                showBackground = false,
                showBottomNavigation = false,
            )
        }
    }
    val homeArgs = HomeDestinationArgs(
        state = state,
        viewModel = viewModel,
        sharedBackdrop = sharedBackgroundBackdrop,
        liveGlassEnabled = liveGlassEnabled,
        onConnectClicked = onConnectClicked,
        onDisconnectClicked = onDisconnectClicked,
    )
    val settingsArgs = SettingsDestinationArgs(
        state = state,
        viewModel = viewModel,
        sharedBackdrop = sharedBackgroundBackdrop,
        menuRowsBackdrop = sharedBackgroundBackdrop,
        liveGlassEnabled = liveGlassEnabled,

        onDevicesClicked = {
            openSharedDestination(AppDestination.DEVICES)
        },
        onSecurityClicked = {
            openSharedDestination(AppDestination.SECURITY)
        },
        onSupportClicked = {
            openSharedDestination(AppDestination.SUPPORT)
        },
        onPersonalizationClicked = {
            openSharedDestination(AppDestination.PERSONALIZATION)
        },
        onAdvancedClicked = {
            openSharedDestination(AppDestination.ADVANCED_SETTINGS)
        },
        onStatsClicked = {
            openSharedDestination(AppDestination.STATS)
        },
    )

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(NokiBgBase),
    ) {
        val safeBars = WindowInsets.systemBars.union(WindowInsets.displayCutout)
        val horizontal = safeBars.only(WindowInsetsSides.Horizontal)
        val padding = horizontal.asPaddingValues()
        val direction = LocalLayoutDirection.current
        val safeWidth = maxWidth - padding.calculateLeftPadding(direction) - padding.calculateRightPadding(direction)
        val tv = isTelevision
        val tvHeader = tv && showSharedNavigation && !supportChatVisible && !plansCheckoutVisible
        val selectedTabFocus = remember { FocusRequester() }
        val contentFocus = remember { FocusRequester() }
        val verticalPadding = safeBars.asPaddingValues()
        val safeHeight = maxHeight - verticalPadding.calculateTopPadding() - verticalPadding.calculateBottomPadding()
        val windowRail = navigationRail(safeWidth, maxHeight, safeHeight)
        val rail = windowRail.takeIf { showSharedNavigation && !supportChatVisible && !plansCheckoutVisible }
        val navigationMetrics = nokiAdaptiveMetrics(maxWidth)
        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(
                    if (!tv && rail == null && showSharedBottomNavigation && liveGlassEnabled && android.os.Build.VERSION.SDK_INT >= 31) {
                        Modifier.prismalGlassLayer(sharedBackdrop)
                    } else {
                        Modifier
                    },
                ),
        ) {
            // The authenticated menu shares one scene outside the navigation hosts.
            BoxWithConstraints(
                Modifier.fillMaxSize().then(
                    if (liveGlassEnabled && android.os.Build.VERSION.SDK_INT >= 31) Modifier.prismalGlassLayer(sharedBackgroundBackdrop) else Modifier,
                ),
            ) {
                if (menu) {
                    val custom = state.personalizationSettings.customBackground?.takeIf { it.isNotBlank() }
                    val wide = windowRail != null || useWideHome(maxWidth, maxHeight)
                    val scene = if (custom == null && windowRail != null) {
                        val inset = windowRail.panoramaInset(maxWidth, padding.calculateLeftPadding(direction))
                        Modifier.background(NokiBgBase).padding(start = inset)
                    } else Modifier.background(homeBackgroundColor(liveGlassEnabled))
                    Box(Modifier.fillMaxSize().then(scene).then(if (frost) Modifier.blur(NokiPanoramaBlur) else Modifier)) {
                        if (custom == null) {
                            EarthViewport(
                                homeEarthView(state, wide, animate = android.animation.ValueAnimator.areAnimatorsEnabled()),
                                frosted = frost,
                            )
                        } else if (hostState.isAtLeast(Lifecycle.State.RESUMED)) {
                            PersonalizationBackgroundMedia(custom)
                        }
                    }
                    if (secondary) {
                        Box(Modifier.fillMaxSize().background(if (frost) NokiPanoramaShade else NokiBgBase.copy(alpha = .90f)))
                    }
                }
                if (appearanceChooserVisible && liveGlassEnabled) {
                    AuroraOverlay(
                        scale = nokiAdaptiveMetrics(maxWidth).contentScale,
                        visible = shouldShowConnectedAurora(liveGlassEnabled, false, appearanceChooserVisible),
                    )
                }
            }
            val destinationContent: @Composable (AppDestination) -> Unit = { destination ->
                    when (destination) {
                        AppDestination.SPLASH -> SplashScreen()
                        AppDestination.ONBOARDING -> InstallOnboardingScreen(
                            state = state,
                            viewModel = viewModel,
                        )
                        AppDestination.LOGIN -> LoginScreen(
                            state = state,
                            viewModel = viewModel,
                            liveGlassEnabled = liveGlassEnabled,
                            onGoogleClick = onGoogleLoginClicked,
                            onTelegramClick = onTelegramLoginClicked,
                            onTemporaryVpnClick = {
                                if (state.vpnRuntimeMode == VpnRuntimeMode.AUTH_TEMP &&
                                    state.hasOwnedVpnSession
                                ) {
                                    onDisconnectClicked()
                                } else {
                                    onTemporaryConnectClicked()
                                }
                            },
                            onSupportClick = { viewModel.openScreen(AppDestination.SUPPORT) },
                        )
                        AppDestination.REGISTRATION -> RegistrationScreen(
                            state = state,
                            viewModel = viewModel,
                            liveGlassEnabled = liveGlassEnabled,
                        )
                        AppDestination.PASSWORD_RECOVERY -> PasswordRecoveryScreen(
                            state = state,
                            viewModel = viewModel,
                            liveGlassEnabled = liveGlassEnabled,
                        )
                        AppDestination.ACCOUNT_CREDENTIAL_CHANGE -> AccountCredentialChangeScreen(
                            state = state,
                            viewModel = viewModel,
                            liveGlassEnabled = liveGlassEnabled,
                        )
                        AppDestination.INVITE_DEVICE -> InviteDeviceScreen(
                            state = state,
                            viewModel = viewModel,
                            liveGlassEnabled = liveGlassEnabled,
                        )
                        AppDestination.INVITE_QR_SCANNER -> InviteQrScannerScreen(state, viewModel)
                        AppDestination.SETTINGS -> settingsDestinationContent(settingsArgs)
                        AppDestination.PLANS -> PlansScreen(
                            state = state,
                            viewModel = viewModel,
                            sharedBackdrop = sharedBackgroundBackdrop,
                            liveGlassEnabled = liveGlassEnabled,
                            showBackground = false,
                            onCheckoutVisibilityChanged = { plansCheckoutVisible = it },
                        )
                        AppDestination.ADVANCED_SETTINGS -> AdvancedSettingsScreen(
                            state = state,
                            viewModel = viewModel,
                            sharedBackdrop = sharedBackgroundBackdrop,
                            cardBackdrop = sharedBackgroundBackdrop,
                            liveGlassEnabled = liveGlassEnabled,
                            showBackground = false,
                            onAppFilterClicked = {
                                openSharedDestination(AppDestination.APP_FILTER)
                            },
                            onAlwaysOnRulesClicked = {
                                openSharedDestination(AppDestination.SITE_RULES_ALWAYS_ON)
                            },
                            onBypassRulesClicked = {
                                openSharedDestination(AppDestination.SITE_RULES_BYPASS)
                            },
                            onMultiHopClicked = {
                                openSharedDestination(AppDestination.MULTIHOP)
                            },
                        )
                        AppDestination.MULTIHOP -> MultiHopScreen(
                            state = state,
                            viewModel = viewModel,
                            sharedBackdrop = sharedBackgroundBackdrop,
                            liveGlassEnabled = liveGlassEnabled,
                            showBackground = false,
                        )
                        AppDestination.APP_FILTER -> AppFilterScreen(
                            state = state,
                            viewModel = viewModel,
                            sharedBackdrop = sharedBackgroundBackdrop,
                            liveGlassEnabled = liveGlassEnabled,
                            showBackground = false,
                            onDone = if (initialOnboardingComplete) null else viewModel::goBack,
                        )
                        AppDestination.SITE_RULES_ALWAYS_ON -> SiteRulesScreen(
                            state = state,
                            viewModel = viewModel,
                            mode = SiteRulesMode.ALWAYS_ON,
                            sharedBackdrop = sharedBackgroundBackdrop,
                            liveGlassEnabled = liveGlassEnabled,
                            showBackground = false,
                        )
                        AppDestination.SITE_RULES_BYPASS -> SiteRulesScreen(
                            state = state,
                            viewModel = viewModel,
                            mode = SiteRulesMode.BYPASS,
                            sharedBackdrop = sharedBackgroundBackdrop,
                            liveGlassEnabled = liveGlassEnabled,
                            showBackground = false,
                        )
                        AppDestination.SECURITY -> SecurityScreen(
                            state = state,
                            viewModel = viewModel,
                            onTelegramLinkClick = onTelegramLinkClicked,
                            sharedBackdrop = sharedBackgroundBackdrop,
                            menuRowsBackdrop = sharedBackgroundBackdrop,
                            liveGlassEnabled = liveGlassEnabled,
                            showBackground = false,
                        )
                        AppDestination.SUPPORT -> SupportScreen(
                            state = state,
                            sharedBackdrop = sharedBackgroundBackdrop,
                            liveGlassEnabled = liveGlassEnabled,
                            showBackground = false,
                            onOpenChat = viewModel::openSupportChat,
                            onCloseChat = viewModel::closeSupportChat,
                            onRefreshChat = viewModel::refreshSupportChat,
                            onDraftChanged = viewModel::updateSupportChatDraft,
                            onSendMessage = viewModel::sendSupportMessage,
                            onPickAttachment = onPickSupportAttachmentClicked,
                            onRemoveAttachment = viewModel::removeSupportAttachment,
                            onPreviewAttachment = viewModel::previewSupportAttachment,
                            onOpenAttachment = viewModel::openSupportAttachment,
                            onSaveAttachment = viewModel::saveSupportAttachment,
                        )
                        AppDestination.PERSONALIZATION -> PersonalizationScreen(
                            state = state,
                            onLanguageChanged = viewModel::setLanguage,
                            onGlassModeChanged = viewModel::setGlassMode,
                            onVpnStatusNotificationChanged = viewModel::setVpnStatusNotificationEnabled,
                            onPickAvatarClicked = onPickAvatarClicked,
                            onDeleteAvatarClicked = viewModel::deleteAvatar,
                            onAvatarEditDenied = viewModel::showCurrentDeviceAccessDenied,
                            onCustomBackgroundRequested = onCustomBackgroundRequested,
                            sharedBackdrop = sharedBackgroundBackdrop,
                            liveGlassEnabled = liveGlassEnabled,
                            showBackground = false,
                        )
                        AppDestination.DEVICES, AppDestination.EXTRA_DEVICES -> DevicesScreen(
                            state = state,
                            viewModel = viewModel,
                            showAdditional = destination == AppDestination.EXTRA_DEVICES,
                            showBackground = false,
                            sharedBackdrop = sharedBackgroundBackdrop,
                            deviceRowsBackdrop = sharedBackgroundBackdrop,
                            liveGlassEnabled = liveGlassEnabled,
                        )
                        AppDestination.ACCOUNT -> AccountScreen(
                            state = state,
                            sharedBackdrop = sharedBackgroundBackdrop,
                            liveGlassEnabled = liveGlassEnabled,
                            onPersonalizationClicked = {
                                openSharedDestination(AppDestination.PERSONALIZATION)
                            },
                            onPlansClicked = { openSharedDestination(AppDestination.PLANS) },
                            onDevicesClicked = { openSharedDestination(AppDestination.EXTRA_DEVICES) },
                            onSupportClicked = { openSharedDestination(AppDestination.SUPPORT) },
                            onSecurityClicked = { openSharedDestination(AppDestination.SECURITY) },
                            onNotificationsClicked = viewModel::openAppNotificationHistory,
                            onPaymentHistoryClicked = viewModel::loadPaymentHistory,
                            onApplyPromoCode = { viewModel.applyPromoCode(it) },
                            onClearPromoCode = viewModel::clearPromoCode,
                            onNotificationDeleted = viewModel::deleteAppNotification,
                            onCampaignClicked = { historyCampaign = it },
                            onRequestLogout = viewModel::requestLogout,
                            onLogoutConfirmed = {
                                onDisconnectClicked()
                                viewModel.confirmDialog()
                            },
                            onDeleteAccountClicked = viewModel::requestAccountDeletion,
                            onAccessDenied = viewModel::showCurrentDeviceAccessDenied,
                            onDismissDialog = viewModel::dismissDialog,
                            onConfirmDialog = viewModel::confirmDialog,
                        )
                        AppDestination.STATS -> StatsScreen(
                            state = state,
                            liveGlassEnabled = liveGlassEnabled,
                            showBackground = false,
                            onRefreshStats = viewModel::refreshOfflineStats,
                        )
                        AppDestination.HOME -> homeDestinationContent(homeArgs)
                    }
            }

            val appContent: @Composable () -> Unit = {
                if (showSharedNavigation) {
                    SharedDestinationHost(
                        destination = state.currentDestination,
                        modifier = Modifier.fillMaxSize(),
                        useSlideTransition = { previousDestination, destination ->
                            !simpleTransitions &&
                                previousDestination.isPrimaryNavigationDestination() &&
                                destination.isPrimaryNavigationDestination()
                        },
                        useFadeTransition = { previousDestination, destination ->
                            simpleTransitions &&
                                previousDestination.isPrimaryNavigationDestination() &&
                                destination.isPrimaryNavigationDestination()
                        },
                    ) { destination ->
                        destinationContent(destination)
                    }
                } else {
                    AnimatedContent(
                        targetState = state.currentDestination,
                        transitionSpec = {
                            fadeIn(
                                tween(durationMillis = 96, easing = FastOutSlowInEasing),
                            ).togetherWith(
                                fadeOut(tween(durationMillis = 72, easing = FastOutSlowInEasing)),
                            )
                        },
                        label = "appDestinationTransition",
                    ) { destination ->
                        destinationContent(destination)
                    }
                }
            }

            CompositionLocalProvider(
                LocalNokiBackdrop provides sharedBackgroundBackdrop.takeIf { liveGlassEnabled },
                LocalFrostedBackdrop provides sharedBackgroundBackdrop.takeIf { frost },
                LocalNavigationRail provides rail,
                LocalBottomNavigationMetrics provides navigationMetrics,
            ) {
                val frame = when {
                    tvHeader -> Modifier.windowInsetsPadding(safeBars)
                        .padding(start = 48.dp, end = 48.dp, top = 80.dp, bottom = 26.dp)
                        .focusRequester(contentFocus).focusProperties {
                            onExit = {
                                if (requestedFocusDirection == FocusDirection.Up && showSharedBottomNavigation) {
                                    selectedTabFocus.requestFocus()
                                }
                            }
                        }.focusGroup()
                    tv -> Modifier.windowInsetsPadding(safeBars).padding(horizontal = 48.dp, vertical = 26.dp)
                    rail != null -> Modifier.windowInsetsPadding(horizontal)
                        .padding(start = rail.contentStart, end = rail.margin)
                    else -> Modifier
                }
                Box(Modifier.fillMaxSize().then(frame)) {
                    if (!tv && showSharedNavigation && state.isAuthenticated && !supportChatVisible) {
                        PullToRefreshBox(
                            isRefreshing = state.isRefreshingData,
                            onRefresh = {
                                refreshVisibleScreenData(
                                    destination = state.currentDestination,
                                    refreshAllData = { latency -> viewModel.refreshAllData(refreshClientLatency = latency) },
                                    refreshIncyDevices = viewModel::refreshIncyDevices,
                                )
                            },
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            appContent()
                        }
                    } else {
                        appContent()
                    }
                }
            }
        }

        if (showSharedBottomNavigation) {
            val bar = if (tv) {
                Modifier.align(Alignment.TopCenter).windowInsetsPadding(safeBars)
                    .padding(start = 48.dp, end = 48.dp, top = 22.dp).fillMaxWidth().height(48.dp)
            } else if (rail != null) {
                Modifier.align(Alignment.CenterStart).windowInsetsPadding(safeBars)
                    .padding(start = rail.start).width(rail.width).height(rail.height)
            } else {
                val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + navigationMetrics.navigationGap
                BottomNavigationShade(
                    modifier = Modifier.offset(y = maxHeight - bottom - navigationMetrics.navigationHeight)
                        .fillMaxWidth().height(navigationMetrics.dp(220f)),
                )
                Modifier.align(Alignment.BottomCenter).padding(bottom = bottom)
                    .width(navigationMetrics.contentWidth).height(navigationMetrics.navigationHeight)
            }
            HomeBottomNavigation(
                modifier = bar,
                scale = rail?.iconScale ?: navigationMetrics.navigationScale,
                rail = rail,
                selectedTabFocus = selectedTabFocus,
                contentFocus = contentFocus,
                backdrop = sharedBackdrop,
                liveGlassEnabled = liveGlassEnabled,
                language = state.personalizationSettings.language,
                selectedTabIndex = selectedBottomTabIndex,
                hasUnreadAppNotifications = state.hasUnreadAppNotifications,
                isAndroidUpdateAvailable = state.isAndroidUpdateAvailable,
                onTabSelected = { index ->
                    viewModel.openTopLevelScreen(PrimaryNavigationPolicy.destinationForTab(index))
                },
            )
        }

        state.pendingAvatarCropUri?.let { sourceUri ->
            AvatarCropScreen(
                sourceUri = sourceUri,
                language = state.personalizationSettings.language,
                isUploading = state.isUploadingAvatar,
                message = state.avatarUploadMessage,
                onCancel = viewModel::cancelAvatarCrop,
                onConfirm = { previewWidthPx, previewHeightPx, cropCircleSizePx, cropScale, cropOffsetX, cropOffsetY, rotationQuarterTurns ->
                    viewModel.uploadCroppedAvatar(
                        sourceUri = sourceUri,
                        previewWidthPx = previewWidthPx,
                        previewHeightPx = previewHeightPx,
                        cropCircleSizePx = cropCircleSizePx,
                        cropScale = cropScale,
                        cropOffsetX = cropOffsetX,
                        cropOffsetY = cropOffsetY,
                        rotationQuarterTurns = rotationQuarterTurns,
                    )
                },
            )
        }

        CompositionLocalProvider(LocalNokiBackdrop provides sharedBackgroundBackdrop.takeIf { liveGlassEnabled }) {
            AppDialogHost(state, viewModel, onOpenVpnSettings)
            if (campaignUser != null) androidx.compose.runtime.key(campaignUser) {
                CampaignHost(campaignUser, viewModel, state.personalizationSettings.language,
                    resumed = hostState.isAtLeast(Lifecycle.State.RESUMED),
                    blocked = state.inviteDeviceForm.pairingReview != null ||
                        state.currentDestination == AppDestination.INVITE_QR_SCANNER ||
                        state.pendingAvatarCropUri != null || state.androidUpdate.requiresUpdate,
                    history = historyCampaign, onCloseHistory = { historyCampaign = null })
            }
        }
    }
}
