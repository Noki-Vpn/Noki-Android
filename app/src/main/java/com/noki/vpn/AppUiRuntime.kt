package com.noki.vpn

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.SavedStateHandle
import com.noki.vpn.data.AuthTokenRefresher
import com.noki.vpn.data.AuthRefreshRejectedException
import com.noki.vpn.data.AppLanguage
import com.noki.vpn.data.BackendApiClient
import com.noki.vpn.data.BackendDevice
import com.noki.vpn.data.BackendLocation
import com.noki.vpn.data.BackendPlan
import com.noki.vpn.data.BootstrapStateMapper
import com.noki.vpn.data.ClientLatencySampler
import com.noki.vpn.data.PendingLogoutRevocationWorker
import com.noki.vpn.data.RuntimeProfilePolicy
import com.noki.vpn.data.SettingsRepository
import com.noki.vpn.data.SettingsUnavailableException
import com.noki.vpn.data.VpnConnectionState
import com.noki.vpn.vpn.AppVpnService
import com.noki.vpn.vpn.PendingRuWireGuardRevokeWorker
import com.noki.vpn.vpn.VpnRuntimeMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine

internal class AppUiRuntime(
    val application: Application,
    savedStateHandle: SavedStateHandle,
    val scope: CoroutineScope,
) {
    internal val pendingVpnStartModeState = PendingVpnStartModeState(savedStateHandle)
    internal val telegramAuthPurposeState = TelegramAuthPurposeState(savedStateHandle)

    val pendingVpnStartMode: VpnRuntimeMode
        get() = pendingVpnStartModeState.mode

    internal val repository = SettingsRepository(application)
    internal var backgroundMutationJob: Job? = null
    internal val backendApi = BackendApiClient()
    internal val vpnCommands = AndroidVpnServiceCommandGateway(application)
    internal val accountRecoveryWorkflow = AccountRecoveryCoordinator(backendApi)
    internal val authTokenRefresher = AuthTokenRefresher(
        store = repository,
        api = backendApi,
        captureFailureLogger = {
            val generation = repository.appLogGeneration()
            fun(error: Throwable) {
                repository.recordAppLog(
                    category = "auth",
                    level = "error",
                    message = "token_refresh_fail",
                    errorType = AppErrorMapper.readableErrorType(error),
                    expectedGeneration = generation,
                )
            }
        },
        onRevocationPending = {
            PendingLogoutRevocationWorker.enqueue(application)
        },
    )
    internal val authSessionCoordinator = AuthSessionCoordinator(
        store = repository,
        refresher = authTokenRefresher,
        onRevocationPending = {
            PendingLogoutRevocationWorker.enqueue(application)
        },
    )
    internal val accountDeletionCoordinator = AccountDeletionCoordinator(authSessionCoordinator, backendApi)
    internal val settingsMutationCoordinator = SettingsMutationCoordinator(repository)
    internal val clientLatencySampler = ClientLatencySampler(context = application)
    internal var vpnPreparationJob: Job? = null
    internal val vpnStartCoordinator = com.noki.vpn.data.VpnStartCoordinator(
        application, repository, backendApi, startupTcpPrecheckTimeoutMs = 500,
    )
    internal val appLogUploadCoordinator = AppLogUploadCoordinator(
        exportLogs = { repository.exportAppLogs() },
        shouldUploadAutomatically = { repository.shouldUploadAppLogsAutomatically() },
        markAutomaticallyUploaded = { repository.markAppLogsAutomaticallyUploaded() },
        upload = { request ->
            backendApi.uploadAppLogs(
                token = request.token,
                deviceId = request.deviceId,
                deviceKey = request.deviceKey,
                deviceName = request.deviceName,
                logsText = request.logsText,
                incident = request.incident,
                attachments = request.attachments,
            )
        },
        repository = repository,
    )
    internal val androidUpdateCoordinator = AndroidUpdateCoordinator(
        app = application,
        repository = repository,
        backendApi = backendApi,
        authRunner = authSessionCoordinator,
        logEvent = { event ->
            recordAppLog(
                category = "android_update",
                message = event.message,
                details = event.details,
                errorType = event.errorType,
            )
        },
    )
    internal val profileAvatarCoordinator = ProfileAvatarCoordinator(
        app = application,
        backendApi = backendApi,
    )
    internal val backendSyncCoordinator = BackendSyncCoordinator(
        bootstrapLoader = backendApi,
        androidUpdateLoader = androidUpdateCoordinator,
        profileAvatarLoader = profileAvatarCoordinator,
        ruCatalogLoader = { token, device, key -> backendApi.ruRelayCatalog(token, device, key) },
        networkSignature = { try { clientLatencySampler.networkSignature() } catch (_: SecurityException) { null } },
    )

    internal var backendDeviceKey: String = ""
    internal var backendDeviceId: String = ""
    internal var backendDeviceAccessRole: String = "owner"
    internal var syncedDevices: List<BackendDevice> = emptyList()
    internal var syncedLocations: List<BackendLocation> = emptyList()
    internal var syncedPlans: List<BackendPlan> = emptyList()
    internal var registrationCodeCooldownJob: Job? = null
    internal var registrationCodeRequestJob: Job? = null
    internal var registrationCodeVerificationJob: Job? = null
    internal var registrationUsernameCheckJob: Job? = null
    internal val registrationWorkflow = RegistrationWorkflowCoordinator()
    internal val deviceWorkflow = DeviceWorkflowCoordinator()
    internal val connectionUiCoordinator = ConnectionUiCoordinator()
    internal var passwordRecoveryCooldownJob: Job? = null
    internal var passwordRecoveryOperationJob: Job? = null
    internal var runtimeSettingsSyncJob: Job? = null
    internal var clientLatencyRefreshJob: Job? = null
    internal var clientLatencyRefreshTarget: List<String>? = null
    internal var clientLatencyNetworkSignature: String? = null
    internal var sessionOperationJob: Job? = null
    internal var sessionOperationAllowsReplacement: Boolean = false
    internal var logUploadJob: Job? = null
    internal var logUploadIsAutomatic: Boolean = false
    internal var automaticLogUploadPending: Boolean = false
    internal var manualLogUploadPending: Boolean = false
    internal var endpointOptionsRefreshJob: Job? = null
    internal var endpointOptionsRefreshCountryCode: String? = null
    internal var appNotificationPollJob: Job? = null
    internal val telegramLoginGateway = TelegramLoginGateway()
    internal var androidUpdateJob: Job? = null
    internal var androidUpdateRevision: Long = 0L
    internal var avatarMutationJob: Job? = null
    internal var backendRefreshJob: Job? = null
    internal var backendRefreshTrigger: BackendRefreshTrigger? = null
    internal val backendRefreshRequestTracker = BackendSyncRequestTracker()
    internal var lastServerStatsRefreshElapsedMs: Long = 0L
    internal var clientLatencyByTarget: Map<String, Int> = emptyMap()
    internal var lastVpnPublicationRevision = -1L

    internal var _uiState by mutableStateOf(
        SettingsPreparedStatePolicy.withPreparedSettingsState(AppUiState()),
    )
    var uiState: AppUiState
        get() = _uiState
        internal set(value) {
            _uiState = SettingsPreparedStatePolicy.withPreparedSettingsState(
                requireStartupFlow(value, _uiState),
            )
        }

    internal val accountSecurityUiWorkflow = AccountSecurityUiWorkflow(
        scope = scope,
        currentState = { uiState },
        publishState = { uiState = it },
        isInvitedDevice = { isCurrentDeviceInvited() },
        currentAuthAttempt = { authSessionCoordinator.attempt() },
        sendCurrentEmailCode = { attempt, email ->
            authSessionCoordinator.run(attempt) { token ->
                accountSecurityCoordinator().sendEmailCode(
                    context = accountSecurityContext(token),
                    email = email,
                    currentEmail = null,
                    currentVerificationCode = null,
                    purpose = "account_email_change_current",
                )
            }
        },
        verifyCurrentEmailCode = { attempt, email, code ->
            authSessionCoordinator.run(attempt) { token ->
                accountSecurityCoordinator().verifyCurrentEmailCode(accountSecurityContext(token), email, code)
            }
        },
        sendEmailCode = { attempt, email, currentEmail, currentCode ->
            authSessionCoordinator.run(attempt) { token ->
                accountSecurityCoordinator().sendEmailCode(accountSecurityContext(token), email, currentEmail, currentCode)
            }
        },
        changeEmail = { attempt, email, code, currentEmail, currentCode ->
            authSessionCoordinator.run(attempt) { token ->
                accountSecurityCoordinator().changeEmail(accountSecurityContext(token), email, code, currentEmail, currentCode)
            }
        },
        changePassword = { attempt, password ->
            authSessionCoordinator.run(attempt) { token ->
                accountSecurityCoordinator().changePassword(
                    context = accountSecurityContext(token),
                    authAttempt = attempt,
                    currentPassword = null,
                    newPassword = password,
                ).user
            }
        },
        changeUsername = { attempt, username ->
            authSessionCoordinator.run(attempt) { token ->
                accountSecurityCoordinator().changeUsername(accountSecurityContext(token), username)
            }
        },
        applyUser = { user, returnToSecurity ->
            applyAccountSecurityUser(user = user, returnToSecurity = returnToSecurity)
        },
    )

    private val supportGuestToken by lazy { repository.ensureSupportGuestToken() }
    internal val supportChatWorkflow = SupportChatWorkflow(
        scope = scope,
        currentState = { uiState },
        publishState = { uiState = it },
        currentAuthAttempt = { authSessionCoordinator.supportAttempt(allowGuest = !uiState.isAuthenticated) { supportGuestToken } },
        isCurrent = authSessionCoordinator::isCurrentSupportAttempt,
        load = { attempt, before ->
            authSessionCoordinator.runSupport(attempt) { token -> backendApi.supportChat(token, before) }
        },
        send = { attempt, content, requestId, attachments ->
            authSessionCoordinator.runSupport(attempt) { token ->
                if (attachments.isEmpty()) backendApi.sendSupportMessage(token, content, requestId)
                else backendApi.sendSupportAttachments(token, content, requestId, attachments)
            }
        },
        stageAttachment = { uri -> SupportChatFiles.stage(application, uri) },
        downloadAttachment = { attempt, attachment ->
            val destination = SupportChatFiles.destination(application)
            try {
                authSessionCoordinator.runSupport(attempt) { token -> backendApi.downloadSupportAttachment(token, attachment, destination) }.also {
                    it.setExecutable(false, false)
                }.path
            } catch (error: Throwable) {
                SupportChatFiles.delete(application, destination.path)
                throw error
            }
        },
        openAttachment = { path, mime -> SupportChatFiles.open(application, path, mime) },
        exportAttachment = { path, uri -> SupportChatFiles.export(application, path, uri) },
        deleteFile = { path -> SupportChatFiles.delete(application, path) },
        isFileAvailable = { path -> SupportChatFiles.isAvailable(application, path) },
    ).also { SupportChatFiles.prepareCache(application) }

    internal val paymentCheckoutWorkflow = PaymentCheckoutWorkflow(
        scope = scope,
        currentState = { uiState },
        publishState = { uiState = it },
        currentAuthAttempt = { authSessionCoordinator.attempt() },
        isCurrent = authSessionCoordinator::isCurrent,
        loadConfig = backendApi::paymentConfig,
        create = { attempt, planCode, method, promoCode ->
            val deviceId = backendDeviceId
            val deviceKey = backendDeviceKey
            authSessionCoordinator.run(attempt) { token ->
                backendApi.createPayment(token, planCode, method, deviceId, deviceKey, promoCode)
            }
        },
        loadPayments = { attempt ->
            val deviceId = backendDeviceId
            val deviceKey = backendDeviceKey
            authSessionCoordinator.run(attempt) { token -> backendApi.payments(token, deviceId, deviceKey) }
        },
        restorePaymentId = {
            savedStateHandle.get<String>("checkout.device")?.takeIf { it == backendDeviceId && it.isNotBlank() }
                ?.let { savedStateHandle.get<String>("checkout.payment") }
        },
        savePaymentId = { id ->
            savedStateHandle["checkout.device"] = if (id == null) null else backendDeviceId
            savedStateHandle["checkout.payment"] = id
        },
        onPaid = { refreshAllData(showNetworkFailureInline = false) },
        applyPromo = { attempt, code, planCode, redeem ->
            val deviceId = backendDeviceId
            val deviceKey = backendDeviceKey
            authSessionCoordinator.run(attempt) { token -> backendApi.promo(token, code, planCode, redeem, deviceId, deviceKey) }
        },
    )

    private var initializationJob: Job? = null
    private var androidUpdateObserverJob: Job? = null

    init {
        initialize()
    }

    internal fun initialize() {
        if (initializationJob?.isActive == true || (uiState.isReady && !uiState.settingsUnavailable)) return
        uiState = uiState.copy(settingsUnavailable = false)
        initializationJob = scope.launch {
            try {
            val hasPendingLogoutRevocation = withContext(Dispatchers.IO) {
                // The worker distinguishes unavailable keys from corrupt data.
                repository.hasPendingLogoutRevocations()
            }
            if (hasPendingLogoutRevocation) {
                try {
                    PendingLogoutRevocationWorker.enqueue(application)
                } catch (_: Exception) {
                    // The encrypted tombstone remains and will be scheduled on the next app start.
                }
            }
            val hasPendingRuRevoke = withContext(Dispatchers.IO) {
                val live = AppVpnService.liveRuntimeState()
                runCatching {
                    repository.recoverProvisionalRuWireGuardRevokes(
                        activeSessionId = live.ruSessionId,
                        preparationActive = live.state == VpnConnectionState.CONNECTING,
                    )
                }.getOrDefault(false)
            }
            if (hasPendingRuRevoke) {
                try {
                    PendingRuWireGuardRevokeWorker.enqueue(application)
                } catch (_: Exception) {
                    // The encrypted queue remains for the next app start.
                }
            }
            val settings = withContext(Dispatchers.IO) { repository.load() }
            val installOnboardingStep = withContext(Dispatchers.IO) { repository.loadInstallOnboardingStep() }
            val prepared = RuntimeProfilePolicy.normalize(settings)
            val liveVpnRuntimeState = AppVpnService.liveRuntimeState()
            if (liveVpnRuntimeState.state == VpnConnectionState.DISCONNECTED) {
                repository.clearVpnRuntimeState()
            }
            val dailyStats = repository.loadDailyStats()
            val notificationHistoryState = repository.loadAppNotificationHistoryState(prepared)
            authSessionCoordinator.restore(prepared)
            backendDeviceKey = repository.ensureBackendDeviceKey(prepared.backendDeviceKey)
            backendDeviceId = prepared.backendDeviceId
            backendDeviceAccessRole = prepared.backendDeviceAccessRole.ifBlank { "owner" }
            val interruptedTelegramPurpose = telegramAuthPurposeState.interruptedPurpose

            uiState = withVpnSnapshot(AppUiState(
                installOnboardingStep = installOnboardingStep,
                isReady = true,
                screenStack = listOf(AppDestination.SPLASH),
                profile = prepared.profile,
                filterMode = prepared.filterMode,
                selectedPackages = prepared.selectedPackages,
                installedApps = emptyList(),
                userProfile = prepared.userProfile,
                personalizationSettings = prepared.personalizationSettings,
                securitySettings = prepared.securitySettings,
                advancedSettings = prepared.advancedSettings,
                endpointOptions = prepared.endpointOptions,
                isAuthenticated = prepared.isAuthenticated && authSessionCoordinator.attempt() != null,
                telegramLoginState = interruptedTelegramPurpose?.let { purpose ->
                    TelegramLoginStateReducer.error(
                        AppErrorMapper.readableTelegramSdkError(
                            prepared.personalizationSettings.language,
                            "callback_not_received",
                        ),
                        purpose,
                    )
                } ?: TelegramLoginState.Idle,
                plans = BootstrapStateMapper.initialPlans(),
                devices = BootstrapStateMapper.initialDevices(),
                appNotificationHistory = notificationHistoryState.notifications,
                hasUnreadAppNotifications = notificationHistoryState.hasUnread,
                locations = BootstrapStateMapper.initialLocations(),
                usageBars = BootstrapStateMapper.initialUsageBars(),
                dailyStats = dailyStats,
                currentDeviceAccessRole = backendDeviceAccessRole,
                isAndroidUpdateAvailable = repository.isAndroidUpdateAvailable(),
            ))

            if (backendDeviceKey != prepared.backendDeviceKey) {
                repository.updateSettings { latest -> latest.copy(backendDeviceKey = backendDeviceKey) }
            }

            val firstScreenStack = when {
                uiState.isAuthenticated && interruptedTelegramPurpose == TelegramAuthPurpose.LINK ->
                    listOf(AppDestination.HOME, AppDestination.SECURITY)
                uiState.isAuthenticated -> listOf(AppDestination.HOME)
                else -> listOf(AppDestination.LOGIN)
            }

            // Make the local UI available before doing network-dependent authentication work.
            uiState = uiState.copy(screenStack = firstScreenStack)
            resumePendingVpnPermission()

            withContext(Dispatchers.IO) { androidUpdateCoordinator.clearSameOrOlderCachedApks() }
            androidUpdateObserverJob?.cancel()
            androidUpdateObserverJob = scope.launch {
                combine(androidUpdateCoordinator.observeDownloads(), snapshotFlow { uiState.androidUpdate.update }) { items, offer ->
                    offer to androidUpdateCoordinator.matchingDownload(items, offer)
                }.collect { (offer, work) ->
                    if (!uiState.isReady || uiState.androidUpdate.update != offer) return@collect
                    val next = uiState.androidUpdate.copy(
                        isDownloading = work != null && !work.state.isFinished,
                        isReadyToInstall = androidUpdateCoordinator.readyFile(work, offer) != null,
                        error = if (work?.state == androidx.work.WorkInfo.State.FAILED) {
                            work.outputData.getString("error")
                        } else uiState.androidUpdate.error,
                    )
                    if (next != uiState.androidUpdate) {
                        advanceAndroidUpdateRevision()
                        uiState = uiState.copy(androidUpdate = next)
                    }
                }
            }

            if (uiState.isAuthenticated && authSessionCoordinator.attempt() != null) {
                authSessionCoordinator.attempt()?.let { attempt ->
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) { authSessionCoordinator.refreshExpiring(attempt) }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: AuthRefreshRejectedException) {
                            if (authSessionCoordinator.isCurrent(attempt)) logout()
                        } catch (_: SettingsUnavailableException) {
                            if (authSessionCoordinator.isCurrent(attempt)) showSettingsUnavailable()
                        } catch (_: Exception) {
                            // Offline start is allowed; authenticated calls retry refresh if needed.
                        }
                    }
                }
                startAppNotificationPolling()
                syncFcmTokenIfAvailable()
                launchBackendRefresh(BackendRefreshTrigger.Initial)
            }
            } catch (_: SettingsUnavailableException) {
                showSettingsUnavailable()
            }
        }
    }

    internal fun showSettingsUnavailable() {
        pendingVpnStartModeState.clear()
        cancelBackendRefresh()
        appNotificationPollJob?.cancel()
        appNotificationPollJob = null
        uiState = withVpnSnapshot(uiState.copy(
            settingsUnavailable = true,
            isReady = false,
            isAuthenticated = false,
            screenStack = listOf(AppDestination.SPLASH),
        ))
    }

    companion object {
        internal val EMAIL_PATTERN = Regex("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$")
    }
}

internal fun AppUiRuntime.tr(
    language: AppLanguage,
    russian: String,
    english: String,
): String = if (language == AppLanguage.RU) russian else english

internal fun AppUiRuntime.isValidEmailAddress(value: String): Boolean =
    AppUiRuntime.EMAIL_PATTERN.matches(value.trim())
