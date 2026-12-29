package com.noki.vpn

import android.content.Context
import android.content.Intent
import android.net.VpnService
import com.noki.vpn.data.RuntimeProfilePolicy
import com.noki.vpn.data.StoredSettings
import com.noki.vpn.data.SettingsUnavailableException
import com.noki.vpn.vpn.AppVpnService
import com.noki.vpn.vpn.RuWireGuardConnectionCoordinator
import com.noki.vpn.data.VpnConnectionState
import com.noki.vpn.vpn.VpnRuntimeMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

internal fun AppUiRuntime.showVpnConflict() {
    uiState = uiState.copy(dialog = AppDialog.VpnConflict, inlineMessage = null)
}

internal fun AppUiRuntime.withVpnSnapshot(
    state: AppUiState,
    live: AppVpnService.LiveRuntimeState = AppVpnService.liveRuntimeState(),
): AppUiState {
    lastVpnPublicationRevision = live.revision
    return state.copy(
        connectionState = observedVpnState(live.state, live.tunPresent),
        tunPresent = live.tunPresent,
        blockingTunnel = live.tunPresent && live.blockingTunnel,
        connectionReason = AppErrorMapper.localizeConnectionReason(
            state.personalizationSettings.language, live.reason.orEmpty(), failed = live.state == VpnConnectionState.FAILED,
        ),
        vpnRuntimeMode = live.runtimeMode,
        connectedAtMillis = live.connectedAtMillis,
        connectionLatencyMs = live.latencyMs,
        nokiNvCarrier = live.nokiNvCarrier,
    )
}

internal fun AppUiRuntime.updateConnectionState(
    state: VpnConnectionState,
    reason: String = "",
    connectedAtMillis: Long? = null,
    runtimeMode: VpnRuntimeMode = uiState.vpnRuntimeMode,
    latencyMs: Int? = null,
    nokiNvCarrier: String = "",
    tunPresent: Boolean = state == VpnConnectionState.CONNECTED,
    blockingTunnel: Boolean = false,
    isSnapshot: Boolean = false,
    publicationRevision: Long? = null,
) {
    if (publicationRevision != null) {
        if (publicationRevision < lastVpnPublicationRevision ||
            (!isSnapshot && publicationRevision == lastVpnPublicationRevision)) return
        lastVpnPublicationRevision = publicationRevision
    }
    val observed = observedVpnState(state, tunPresent)
    if (!uiState.isReady || uiState.settingsUnavailable) {
        // Startup and unreadable encrypted settings must not perform repository mutations.
        uiState = uiState.copy(connectionState = observed, vpnRuntimeMode = runtimeMode,
            tunPresent = tunPresent, blockingTunnel = tunPresent && blockingTunnel,
            connectedAtMillis = connectedAtMillis, connectionLatencyMs = latencyMs)
        return
    }
    if (observed == VpnConnectionState.CONNECTED && uiState.connectionState == state && reason.isBlank() &&
        connectedAtMillis == uiState.connectedAtMillis && runtimeMode == uiState.vpnRuntimeMode &&
        latencyMs == uiState.connectionLatencyMs && nokiNvCarrier != uiState.nokiNvCarrier) {
        uiState = uiState.copy(nokiNvCarrier = nokiNvCarrier, tunPresent = tunPresent, blockingTunnel = false)
        if (nokiNvCarrier.isBlank() || uiState.profile.proxyType != "nokinv") syncRuntimeSettingsFromRepository()
        return
    }
    try {
    when (val transition = connectionStateTransition(observed, reason, connectedAtMillis, latencyMs, isSnapshot, tunPresent, blockingTunnel)) {
        is ConnectionStateReducer.Transition.TrafficLimit -> {
            uiState = withFreeTrafficLimitNotice(
                transition.state.copy(vpnRuntimeMode = runtimeMode),
                forceDialog = true,
            )
            if (!uiState.tunPresent) repository.clearVpnRuntimeState()
        }
        is ConnectionStateReducer.Transition.DeviceLimit -> {
            uiState = transition.state.copy(vpnRuntimeMode = runtimeMode, dialog = AppDialog.DeviceLimitReached)
            if (!uiState.tunPresent) repository.clearVpnRuntimeState()
        }
        is ConnectionStateReducer.Transition.EmptySelectedApps -> {
            uiState = transition.state.copy(vpnRuntimeMode = runtimeMode)
            if (!uiState.tunPresent) repository.clearVpnRuntimeState()
        }
        is ConnectionStateReducer.Transition.Normal -> applyConnectionTransition(transition, runtimeMode)
    }
    uiState = uiState.copy(nokiNvCarrier = nokiNvCarrier.takeIf {
        uiState.connectionState == VpnConnectionState.CONNECTED
    }.orEmpty())
    if (reason == "client_update_required") refreshAndroidUpdateStatus(afterRejection = true)
    } catch (_: SettingsUnavailableException) {
        showSettingsUnavailable()
    }
}

internal fun AppUiRuntime.connectionStateTransition(
    state: VpnConnectionState,
    reason: String,
    connectedAtMillis: Long?,
    latencyMs: Int? = null,
    isSnapshot: Boolean = false,
    tunPresent: Boolean = state == VpnConnectionState.CONNECTED,
    blockingTunnel: Boolean = false,
): ConnectionStateReducer.Transition {
    return connectionUiCoordinator.reduce(
        current = uiState,
        state = state,
        reason = ConnectionReason.parse(reason),
        connectedAtMillis = connectedAtMillis,
        nowMillis = System.currentTimeMillis(),
        dailyStats = repository.loadDailyStats(),
        endpointRating = repository.endpointRatingSnapshot(uiState.endpointOptions.map { it.code }),
        latencyMs = latencyMs,
        isSnapshot = isSnapshot,
        tunPresent = tunPresent,
        blockingTunnel = blockingTunnel,
    )
}

internal fun AppUiRuntime.applyConnectionTransition(
    transition: ConnectionStateReducer.Transition.Normal,
    runtimeMode: VpnRuntimeMode,
) {
    val previousState = uiState.connectionState
    uiState = transition.state.copy(
        vpnRuntimeMode = if (transition.state.connectionState == VpnConnectionState.DISCONNECTED) {
            VpnRuntimeMode.ACCOUNT
        } else {
            runtimeMode
        },
    )
    if (transition.state.connectionState != VpnConnectionState.CONNECTED &&
        transition.state.connectionState != VpnConnectionState.CONNECTING
    ) {
        val staleRuntimeSettingsSync = runtimeSettingsSyncJob
        runtimeSettingsSyncJob = null
        staleRuntimeSettingsSync?.cancel()
    }
    when (transition.runtimeAction) {
        ConnectionStateReducer.RuntimeAction.Clear -> if (!uiState.tunPresent) repository.clearVpnRuntimeState()
        ConnectionStateReducer.RuntimeAction.None -> Unit
    }
    transition.logAction?.let(::recordConnectionLog)
    if (previousState != VpnConnectionState.DISCONNECTED &&
        uiState.connectionState == VpnConnectionState.DISCONNECTED) prepareVpnInAdvance()
    if (transition.state.connectionState == VpnConnectionState.CONNECTED &&
        runtimeMode == VpnRuntimeMode.ACCOUNT
    ) {
        syncRuntimeSettingsFromRepository()
    }
}

internal data class RuntimeSettingsSyncKey(
    val profile: com.noki.vpn.data.VlessProfile,
    val selectedCountryCode: String,
    val serverSelectionMode: com.noki.vpn.data.ServerSelectionMode,
    val selectedNodeId: String,
    val selectedPlanCode: com.noki.vpn.data.PlanCode,
    val selectedPlanCodeRaw: String,
    val deviceAccessRole: String,
    val protocol: com.noki.vpn.data.VpnProtocol,
    val endpointSelectionMode: com.noki.vpn.data.EndpointSelectionMode,
    val manualEndpointCode: String,
    val manualEndpointGroupKey: String,
    val endpointOptions: List<com.noki.vpn.data.VpnEndpointOption>,
    val gamingModeEnabled: Boolean,
    val ruRelayEnabled: Boolean,
    val multiHop: com.noki.vpn.data.MultiHopSettings,
)

internal fun runtimeSettingsSyncKey(state: AppUiState): RuntimeSettingsSyncKey = RuntimeSettingsSyncKey(
    profile = state.profile,
    selectedCountryCode = state.userProfile.selectedCountryCode,
    serverSelectionMode = state.userProfile.serverSelectionMode,
    selectedNodeId = state.userProfile.selectedNodeId,
    selectedPlanCode = state.userProfile.selectedPlanCode,
    selectedPlanCodeRaw = state.userProfile.selectedPlanCodeRaw,
    deviceAccessRole = state.currentDeviceAccessRole,
    protocol = state.advancedSettings.protocol,
    endpointSelectionMode = state.advancedSettings.endpointSelectionMode,
    manualEndpointCode = state.advancedSettings.manualEndpointCode,
    manualEndpointGroupKey = state.advancedSettings.manualEndpointGroupKey,
    endpointOptions = state.endpointOptions,
    gamingModeEnabled = state.advancedSettings.gamingModeEnabled,
    ruRelayEnabled = state.advancedSettings.ruRelayEnabled,
    multiHop = state.advancedSettings.multiHop,
)

internal fun applyRuntimeOwnedSettingsSnapshot(
    current: AppUiState,
    stored: StoredSettings,
): AppUiState = current.copy(
    profile = stored.profile,
    endpointOptions = stored.endpointOptions,
    endpointOptionsCountryCode = current.userProfile.selectedCountryCode,
    userProfile = current.userProfile.copy(
        selectedPlanCode = stored.userProfile.selectedPlanCode,
        selectedPlanCodeRaw = stored.userProfile.selectedPlanCodeRaw,
        selectedServerCode = stored.userProfile.selectedServerCode,
        actualCountryCode = stored.userProfile.actualCountryCode,
    ),
    advancedSettings = current.advancedSettings.copy(
        manualEndpointCode = stored.advancedSettings.manualEndpointCode,
        manualEndpointGroupKey = stored.advancedSettings.manualEndpointGroupKey,
    ),
    currentDeviceAccessRole = stored.backendDeviceAccessRole.ifBlank { current.currentDeviceAccessRole },
)

internal fun AppUiRuntime.syncRuntimeSettingsFromRepository() {
    if (runtimeSettingsSyncJob != null) return
    val attempt = authSessionCoordinator.attempt() ?: return
    val expectedUiKey = runtimeSettingsSyncKey(uiState)
    val job = scope.launch(start = CoroutineStart.LAZY) {
        val ownerJob = currentCoroutineContext()[Job]
            ?: error("Runtime settings sync coroutine has no Job")
        fun isCurrent() = runtimeSettingsSyncJob === ownerJob && ownerJob.isActive &&
            authSessionCoordinator.isCurrent(attempt) && runtimeSettingsSyncKey(uiState) == expectedUiKey &&
            (uiState.connectionState == VpnConnectionState.CONNECTED ||
                uiState.connectionState == VpnConnectionState.CONNECTING)
        try {
            val stored = withContext(Dispatchers.IO) { RuntimeProfilePolicy.normalize(repository.load()) }
            if (!isCurrent()) return@launch
            authSessionCoordinator.restore(stored)
            backendDeviceKey = stored.backendDeviceKey
            backendDeviceId = stored.backendDeviceId
            uiState = applyRuntimeOwnedSettingsSnapshot(uiState, stored)
            backendDeviceAccessRole = uiState.currentDeviceAccessRole
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SettingsUnavailableException) {
            if (isCurrent()) showSettingsUnavailable()
        } finally {
            if (runtimeSettingsSyncJob === ownerJob) runtimeSettingsSyncJob = null
        }
    }
    runtimeSettingsSyncJob = job
    job.start()
}

internal fun AppUiRuntime.getVpnPermissionIntent(context: Context): Intent? {
    return VpnService.prepare(context)
}

internal fun AppUiRuntime.completeVpnPermission(granted: Boolean) {
    pendingVpnStartModeState.recordResult(granted)
    resumePendingVpnPermission()
}

internal fun AppUiRuntime.resumePendingVpnPermission() {
    if (!uiState.isReady || uiState.settingsUnavailable || uiState.currentDestination == AppDestination.SPLASH) return
    val (mode, granted) = pendingVpnStartModeState.consumeResult() ?: return
    val live = AppVpnService.liveRuntimeState()
    if (live.tunPresent || live.state == VpnConnectionState.CONNECTED || live.state == VpnConnectionState.CONNECTING) return
    if (!granted || VpnService.prepare(application) != null) {
        updateConnectionState(VpnConnectionState.FAILED, reason = "permission_denied", runtimeMode = mode)
        return
    }
    when (mode) {
        VpnRuntimeMode.ACCOUNT -> startVpn()
        VpnRuntimeMode.AUTH_TEMP -> startTemporaryVpn()
    }
}

internal fun AppUiRuntime.startVpn() {
    if (!uiState.isReady || uiState.settingsUnavailable) return
    if (uiState.androidUpdate.requiresUpdate) {
        uiState = uiState.copy(inlineMessage = null)
        refreshAndroidUpdateStatus()
        return
    }
    val token = authSessionCoordinator.snapshot().accessToken
    if (token.isNullOrBlank()) {
        uiState = VpnStartStateReducer.notAuthenticatedState(uiState)
        return
    }
    if (VpnStartStateReducer.freeTrafficLimitReached(uiState)) {
        uiState = withFreeTrafficLimitNotice(
            VpnStartStateReducer.freeTrafficLimitState(uiState),
            forceDialog = true,
        )
        return
    }

    uiState = VpnStartStateReducer.connectingState(uiState)
    recordAppLog(
        category = "vpn",
        message = "connect_start",
        details = "country=${uiState.userProfile.selectedCountryCode}; protocol=${uiState.advancedSettings.protocol.name.lowercase(Locale.ROOT)}",
    )

    vpnCommands.start()
}

internal fun AppUiRuntime.prepareVpnInAdvance(enabledRelay: StoredSettings? = null) {
    if (uiState.isAuthenticated && uiState.connectionState != VpnConnectionState.DISCONNECTED) return
    // Ordinary bootstrap/latency refreshes neither start nor interrupt an explicit RU preparation.
    if (uiState.advancedSettings.ruRelayEnabled && enabledRelay == null && uiState.isAuthenticated &&
        !uiState.androidUpdate.requiresUpdate) return
    vpnPreparationJob?.cancel()
    if (uiState.androidUpdate.requiresUpdate || !uiState.isAuthenticated || uiState.connectionState != VpnConnectionState.DISCONNECTED ||
        uiState.advancedSettings.multiHop.enabled) return
    val attempt = authSessionCoordinator.attempt() ?: return
    if (enabledRelay != null) {
        if (attempt.accessToken != enabledRelay.backendAccessToken || enabledRelay.backendDeviceId != backendDeviceId ||
            enabledRelay.backendDeviceKey != backendDeviceKey) return
        vpnPreparationJob = scope.launch(Dispatchers.IO) {
            try {
                withTimeoutOrNull(2_500L) {
                    RuWireGuardConnectionCoordinator(application, repository, backendApi).prepareKeyOnEnable(enabledRelay)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* The actual start can register or refresh the key as usual. */ }
        }
        return
    }
    vpnPreparationJob = scope.launch {
        kotlinx.coroutines.delay(350)
        try {
            withContext(Dispatchers.IO) { com.noki.vpn.vpn.GeositeAsset.ensureBundledFallback(application) }
            authSessionCoordinator.run(attempt) { token ->
                vpnStartCoordinator.prepareInAdvance(token, repository.load(), syncedDevices)
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { /* Connecting retains the normal fresh-session path. */ }
    }
}

internal fun AppUiRuntime.startTemporaryVpn() {
    if (!uiState.isReady || uiState.settingsUnavailable) return
    if (uiState.isAuthenticated) {
        startVpn()
        return
    }
    uiState = VpnStartStateReducer.connectingState(uiState).copy(
        vpnRuntimeMode = VpnRuntimeMode.AUTH_TEMP,
    )
    recordAppLog(category = "vpn", message = "temporary_vpn_connect_requested")
    vpnCommands.startTemporary()
}

internal fun AppUiRuntime.disconnect() {
    pendingVpnStartModeState.clear()
    if (uiState.advancedSettings.ruRelayEnabled) vpnPreparationJob?.cancel()
    vpnCommands.stop()
    recordAppLog("vpn", message = "disconnect_requested")
    uiState = uiState.copy(
        inlineMessage = tr(uiState.personalizationSettings.language, "Отключение VPN…", "Disconnecting VPN…"),
    )
}

internal fun AppUiRuntime.withFreeTrafficLimitNotice(
    newState: AppUiState,
    forceDialog: Boolean = false,
): AppUiState {
    var state = newState
    val limitReached = VpnStartStateReducer.freeTrafficLimitReached(state)
    val legacyNotice = connectionUiCoordinator.limitNotice(limitReached, forceDialog, state.dialog != null)
    val profile = state.userProfile
    val trialExhausted = state.isAuthenticated && profile.isFreePlan && profile.freeLocationsOnly &&
        profile.trialTrafficRemainingGb?.let { it.isFinite() && it <= 0.0 } == true
    if (!limitReached && !trialExhausted) return state
    val notice = if (trialExhausted) ConnectionUiCoordinator.LimitNoticeDecision(
        showNotification = repository.claimFreeTrialNotification(profile.backendUserId),
        showDialog = state.dialog == null && repository.claimFreeTrialDialog(profile.backendUserId),
    ) else legacyNotice

    val language = state.personalizationSettings.language
    if (limitReached && state.vpnRuntimeMode == VpnRuntimeMode.ACCOUNT &&
        (state.connectionState == VpnConnectionState.CONNECTED || state.connectionState == VpnConnectionState.CONNECTING)
    ) {
        vpnCommands.trafficLimitReached(profile.backendUserId)
        state = VpnStartStateReducer.freeTrafficLimitState(state)
    }
    if (notice.showNotification) {
        FreeTrafficLimitNotifier.show(
            context = application,
            title = tr(language, "Пробный трафик закончился", "Trial traffic used up"),
            message = tr(
                language,
                "Вы использовали пробный трафик. Можно остаться на Free или выбрать подписку с полным доступом.",
                "You have used your trial traffic. You can stay on Free or choose a subscription with full access.",
            ),
        )
    }

    if (!notice.showDialog) return state

    return state.copy(
        dialog = AppDialog.FreeTrafficLimitReached,
        inlineMessage = null,
    )
}
