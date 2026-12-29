package com.noki.vpn

import android.os.SystemClock
import com.noki.vpn.data.SettingsUnavailableException
import com.noki.vpn.data.VpnConnectionState
import com.noki.vpn.vpn.AppVpnService
import com.noki.vpn.vpn.VpnRuntimeMode
import com.noki.vpn.data.AndroidDeviceInfo
import com.noki.vpn.data.AppDiagnosticLogPolicy
import com.noki.vpn.data.AppCampaign
import com.noki.vpn.data.BackendAppNotification
import com.noki.vpn.data.BackendException
import com.noki.vpn.data.campaignId
import kotlinx.coroutines.async
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val APP_NOTIFICATION_POLL_INTERVAL_MS = 60_000L

internal enum class ManualLogUploadAction {
    Start,
    QueueAfterAutomatic,
    Ignore,
}

internal fun manualLogUploadAction(
    isManualUploadVisible: Boolean,
    hasActiveLane: Boolean,
    laneIsAutomatic: Boolean,
): ManualLogUploadAction = when {
    isManualUploadVisible -> ManualLogUploadAction.Ignore
    !hasActiveLane -> ManualLogUploadAction.Start
    laneIsAutomatic -> ManualLogUploadAction.QueueAfterAutomatic
    else -> ManualLogUploadAction.Ignore
}

internal fun AppUiRuntime.refreshAppNotificationHistoryState() {
    if (!uiState.isReady || uiState.settingsUnavailable) return
    val history = try {
        repository.loadAppNotificationHistoryState()
    } catch (_: SettingsUnavailableException) {
        showSettingsUnavailable()
        return
    }
    uiState = uiState.copy(
        appNotificationHistory = history.notifications,
        hasUnreadAppNotifications = history.hasUnread,
    )
}

internal fun AppUiRuntime.handleAppNotificationAction(action: String?, nonce: String?) {
    val settings = try {
        repository.load()
    } catch (_: SettingsUnavailableException) {
        showSettingsUnavailable()
        return
    }
    if (AppNotificationAction.parse(action) == AppNotificationAction.OpenSupportChat &&
        (!uiState.isAuthenticated || !settings.isAuthenticated ||
            uiState.userProfile.backendUserId != settings.userProfile.backendUserId)
    ) return
    when (AppNotificationActionNonceStore.validateAndConsume(
        context = application, action = action, nonce = nonce,
        userId = settings.userProfile.backendUserId, deviceId = settings.backendDeviceId,
    )) {
        AppNotificationAction.OpenSecurityUpdate -> {
            markAndroidUpdateAvailable()
            openScreen(AppDestination.SECURITY)
        }
        AppNotificationAction.OpenSupportChat -> {
            openScreen(AppDestination.SUPPORT)
            supportChatWorkflow.open()
        }
        null -> Unit
    }
}

internal fun AppUiRuntime.openAppNotificationHistory() {
    val history = try {
        repository.openAppNotificationHistory()
    } catch (_: SettingsUnavailableException) {
        showSettingsUnavailable()
        return
    }
    uiState = uiState.copy(
        appNotificationHistory = history.notifications,
        hasUnreadAppNotifications = history.hasUnread,
    )
}

internal fun AppUiRuntime.deleteAppNotification(notificationId: String) {
    val history = try {
        repository.deleteAppNotification(notificationId)
    } catch (_: SettingsUnavailableException) {
        showSettingsUnavailable()
        return
    }
    uiState = uiState.copy(
        appNotificationHistory = history.notifications,
        hasUnreadAppNotifications = history.hasUnread,
    )
}

// Only the foreground UI requests these. FCM and the VPN service never start a campaign poll.
internal suspend fun AppUiRuntime.loadCampaign(userId: String, history: BackendAppNotification?): AppCampaign? {
    val attempt = authSessionCoordinator.attempt() ?: return null
    if (uiState.userProfile.backendUserId != userId || backendDeviceId.isBlank() || backendDeviceKey.isBlank()) return null
    val id = history?.let { requireNotNull(it.campaignId) }
    // Retry persisted receipts before asking for another delivery, even after a process restart.
    // The server accepts duplicate confirmations for the same claim without moving shown_at.
    val pending = uiState.appNotificationHistory.filter { it.campaignId != null && it.action != null }
    if (pending.isNotEmpty()) {
        val settings = repository.load()
        if (settings.userProfile.backendUserId != userId || settings.backendDeviceId != backendDeviceId) return null
        for (item in pending) {
            try {
                authSessionCoordinator.run(attempt) { token ->
                    backendApi.confirmCampaign(token, requireNotNull(item.campaignId), requireNotNull(item.action))
                }
            } catch (e: BackendException) { if (e.statusCode != 404) throw e }
            if (!authSessionCoordinator.isCurrent(attempt)) return null
            repository.finishCampaignDelivery(item, settings)
        }
        refreshAppNotificationHistoryState()
    }
    val result = authSessionCoordinator.run(attempt) { token ->
        if (id == null) backendApi.nextCampaign(token, backendDeviceId, backendDeviceKey)
        else backendApi.openCampaign(token, id)
    }
    return result?.takeIf { authSessionCoordinator.isCurrent(attempt) && uiState.userProfile.backendUserId == userId }
}

internal suspend fun AppUiRuntime.campaignShown(userId: String, item: BackendAppNotification) {
    val id = requireNotNull(item.campaignId)
    val claim = requireNotNull(item.action)
    val attempt = checkNotNull(authSessionCoordinator.attempt())
    check(uiState.userProfile.backendUserId == userId)
    val stored = repository.load()
    check(stored.userProfile.backendUserId == userId && stored.backendDeviceId == backendDeviceId)
    check(repository.acceptAppNotification(item, stored) {})
    refreshAppNotificationHistoryState()
    // The user can close immediately. Finish this bounded write in the runtime scope.
    scope.async {
        authSessionCoordinator.run(attempt) { token -> backendApi.confirmCampaign(token, id, claim) }
        if (authSessionCoordinator.isCurrent(attempt)) {
            repository.finishCampaignDelivery(item, stored)
            refreshAppNotificationHistoryState()
        }
    }.await()
}

internal suspend fun AppUiRuntime.voteCampaign(userId: String, campaign: AppCampaign, answer: Int): Int {
    val attempt = checkNotNull(authSessionCoordinator.attempt())
    check(userId == uiState.userProfile.backendUserId && answer in campaign.options.indices)
    val saved = authSessionCoordinator.run(attempt) { token -> backendApi.voteCampaign(token, campaign.id, answer) }
    check(authSessionCoordinator.isCurrent(attempt) && saved in campaign.options.indices)
    return saved
}

internal fun AppUiRuntime.uploadLocalLogs() {
    val language = uiState.personalizationSettings.language
    when (manualLogUploadAction(
        isManualUploadVisible = uiState.isUploadingLogs,
        hasActiveLane = logUploadJob != null,
        laneIsAutomatic = logUploadIsAutomatic,
    )) {
        ManualLogUploadAction.Ignore -> return
        ManualLogUploadAction.QueueAfterAutomatic -> {
            manualLogUploadPending = true
            uiState = uiState.copy(
                isUploadingLogs = true,
                logUploadMessage = tr(language, "Отправка логов…", "Sending logs…"),
            )
            logUploadJob?.cancel()
            return
        }
        ManualLogUploadAction.Start -> Unit
    }
    val attempt = authSessionCoordinator.attempt()
    if (attempt == null) {
        uiState = uiState.copy(
            logUploadMessage = tr(language, "Сначала войдите в аккаунт", "Please sign in first"),
        )
        return
    }
    val job = scope.launch(start = CoroutineStart.LAZY) {
        val ownerJob = currentCoroutineContext()[Job]
            ?: error("Log upload coroutine has no Job")
        try {
            appLogUploadCoordinator.uploadManual(
                context = appLogUploadContext(attempt.accessToken),
            )
            if (!isCurrentLogUpload(ownerJob, attempt)) return@launch
            recordAppLog("support", message = "local_logs_uploaded")
            uiState = uiState.copy(
                isUploadingLogs = false,
                logUploadMessage = tr(language, "Логи отправлены", "Logs sent"),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            if (isCurrentLogUpload(ownerJob, attempt)) {
                recordAppLog(
                    category = "support",
                    level = "error",
                    message = "local_logs_upload_failed",
                    details = error.message,
                    errorType = AppErrorMapper.readableErrorType(error),
                )
                uiState = uiState.copy(
                    isUploadingLogs = false,
                    logUploadMessage = AppErrorMapper.readableNetworkError(language, error),
                )
            }
        } finally {
            val retryAutomaticUpload = logUploadJob === ownerJob && automaticLogUploadPending
            if (logUploadJob === ownerJob) {
                logUploadJob = null
                logUploadIsAutomatic = false
            }
            if (retryAutomaticUpload) {
                automaticLogUploadPending = false
                maybeUploadLogsAutomatically()
            }
        }
    }
    logUploadIsAutomatic = false
    logUploadJob = job
    uiState = uiState.copy(
        isUploadingLogs = true,
        logUploadMessage = tr(language, "Отправка логов…", "Sending logs…"),
    )
    job.start()
}

internal fun AppUiRuntime.maybeUploadLogsAutomatically() {
    val attempt = authSessionCoordinator.attempt() ?: return
    val due = appLogUploadCoordinator.isAutomaticUploadDue(
        AppDiagnosticLogPolicy.shouldUploadAutomatically(uiState.advancedSettings),
    )
    if (!due) {
        automaticLogUploadPending = false
        return
    }
    if (logUploadJob != null) {
        if (!logUploadIsAutomatic) automaticLogUploadPending = true
        return
    }

    val job = scope.launch(start = CoroutineStart.LAZY) {
        val ownerJob = currentCoroutineContext()[Job]
            ?: error("Automatic log upload coroutine has no Job")
        try {
            if (
                !authSessionCoordinator.isCurrent(attempt) ||
                !AppDiagnosticLogPolicy.shouldUploadAutomatically(uiState.advancedSettings)
            ) {
                return@launch
            }
            if (!authSessionCoordinator.isCurrent(attempt) ||
                !AppDiagnosticLogPolicy.shouldUploadAutomatically(repository.load().advancedSettings)
            ) return@launch
            appLogUploadCoordinator.uploadAutomatic(
                context = appLogUploadContext(attempt.accessToken),
            )
            if (isCurrentLogUpload(ownerJob, attempt)) {
                recordAppLog("support", message = "automatic_logs_uploaded")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            if (isCurrentLogUpload(ownerJob, attempt)) {
                recordAppLog(
                    category = "support",
                    level = "error",
                    message = "automatic_logs_upload_failed",
                    details = error.message,
                    errorType = AppErrorMapper.readableErrorType(error),
                )
            }
        } finally {
            val startPendingManualUpload = logUploadJob === ownerJob && manualLogUploadPending
            if (logUploadJob === ownerJob) {
                logUploadJob = null
                logUploadIsAutomatic = false
            }
            if (startPendingManualUpload) {
                manualLogUploadPending = false
                uiState = uiState.copy(isUploadingLogs = false)
                uploadLocalLogs()
            }
        }
    }
    automaticLogUploadPending = false
    logUploadIsAutomatic = true
    logUploadJob = job
    job.start()
}

internal fun AppUiRuntime.cancelAutomaticLogUpload() {
    automaticLogUploadPending = false
    if (!logUploadIsAutomatic) return
    logUploadJob?.cancel()
}

private fun AppUiRuntime.isCurrentLogUpload(ownerJob: Job, attempt: AuthSessionAttempt): Boolean =
    logUploadJob === ownerJob && ownerJob.isActive && authSessionCoordinator.isCurrent(attempt)

internal fun AppUiRuntime.appLogUploadContext(token: String): AppLogUploadCoordinator.DeviceContext {
    return AppLogUploadCoordinator.DeviceContext(
        token = token,
        deviceId = backendDeviceId.takeIf { it.isNotBlank() },
        deviceKey = backendDeviceKey.takeIf { it.isNotBlank() },
        deviceName = AndroidDeviceInfo.deviceName(),
    )
}

internal fun AppUiRuntime.recordConnectionLog(action: ConnectionStateReducer.LogAction) {
    recordAppLog(
        category = action.category,
        level = action.level,
        message = action.message,
        details = action.details,
        errorType = action.errorType,
        connectionSuccess = action.connectionSuccess,
        endpointRating = action.endpointRating,
    )
}

internal fun AppUiRuntime.recordAppLog(
    category: String,
    level: String = "info",
    message: String,
    details: String? = null,
    errorType: String? = null,
    apiResponseTimeMs: Long? = null,
    connectionSuccess: Boolean? = null,
    endpointRating: String? = null,
) {
    runCatching {
        repository.recordAppLog(
            category = category,
            level = level,
            message = message,
            details = details,
            errorType = errorType,
            serverCountry = currentServerCountry(),
            apiResponseTimeMs = apiResponseTimeMs,
            connectionSuccess = connectionSuccess,
            endpointRating = endpointRating,
        )
    }
}

internal fun AppUiRuntime.currentServerCountry(): String? {
    val selectedCode = uiState.userProfile.selectedCountryCode
    return uiState.locations.firstOrNull { it.code == selectedCode }
        ?.country
        ?.takeIf { it.isNotBlank() }
}

internal fun AppUiRuntime.elapsedSince(startedAtMs: Long): Long {
    return (SystemClock.elapsedRealtime() - startedAtMs).coerceAtLeast(0L)
}

internal fun serviceOwnsNotificationPolling(state: VpnConnectionState, runtimeMode: VpnRuntimeMode): Boolean =
    state == VpnConnectionState.CONNECTED && runtimeMode == VpnRuntimeMode.ACCOUNT

private fun uiOwnsNotificationPolling(): Boolean {
    val live = AppVpnService.liveRuntimeState()
    return !serviceOwnsNotificationPolling(live.state, live.runtimeMode)
}

internal fun AppUiRuntime.startAppNotificationPolling() {
    if (appNotificationPollJob?.isActive == true) return
    val app = application
    appNotificationPollJob = scope.launch {
        // Login/startup already request a fresh FCM token. Only retry after a full tick.
        refreshAppNotificationHistoryState()
        while (isActive) {
            delay(APP_NOTIFICATION_POLL_INTERVAL_MS)
            val attempt = authSessionCoordinator.attempt() ?: break
            if (!uiState.isAuthenticated || uiState.settingsUnavailable) break
            try {
                AppNotificationPoller.retryRegistrationIfNeeded(app, repository, backendApi) {
                    isActive && authSessionCoordinator.isCurrent(attempt) && uiOwnsNotificationPolling()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SettingsUnavailableException) {
                if (isActive && authSessionCoordinator.isCurrent(attempt)) showSettingsUnavailable()
                return@launch
            } catch (_: Exception) {
                Unit
            }
            if (!isActive || !authSessionCoordinator.isCurrent(attempt)) continue
            refreshAppNotificationHistoryState()
        }
    }
}

internal fun AppUiRuntime.syncFcmTokenIfAvailable() {
    FcmTokenRegistrar.syncCurrentTokenIfAvailable(
        context = application,
        repository = repository,
        backendApi = backendApi,
    )
}
