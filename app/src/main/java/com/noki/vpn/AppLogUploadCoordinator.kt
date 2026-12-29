package com.noki.vpn

import com.noki.vpn.data.AndroidDeviceInfo
import com.noki.vpn.data.AppDiagnosticLogPolicy
import com.noki.vpn.data.AppLogAttachment
import com.noki.vpn.data.BackendApiClient
import com.noki.vpn.data.SettingsRepository
import com.noki.vpn.data.SettingsUnavailableException
import com.noki.vpn.data.StoredSettings
import com.noki.vpn.data.VpnIncidentReport
import com.noki.vpn.data.hasSameAuthSessionAs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class AppLogUploadCoordinator(
    private val exportLogs: () -> String,
    private val shouldUploadAutomatically: () -> Boolean,
    private val markAutomaticallyUploaded: () -> Unit,
    private val upload: suspend (UploadRequest) -> Unit,
    private val repository: SettingsRepository? = null,
) {
    data class DeviceContext(
        val token: String,
        val deviceId: String?,
        val deviceKey: String?,
        val deviceName: String,
    )

    data class UploadRequest(
        val token: String,
        val deviceId: String?,
        val deviceKey: String?,
        val deviceName: String,
        val logsText: String,
        val incident: VpnIncidentReport? = null,
        val attachments: List<AppLogAttachment> = emptyList(),
    )

    fun captureLogs(): String = exportLogs()

    suspend fun uploadManual(context: DeviceContext, logsText: String? = null) {
        uploadCurrentLogs(context, logsText = logsText, manual = true)
        markUploadedFor(context.token)
    }

    suspend fun uploadAutomatic(context: DeviceContext, logsText: String? = null) {
        uploadCurrentLogs(context, logsText = logsText)
        markUploadedFor(context.token)
    }

    private suspend fun markUploadedFor(token: String) = withContext(Dispatchers.IO) {
        if (repository != null) repository.markAppLogsAutomaticallyUploadedIfCurrent(token)
        else markAutomaticallyUploaded()
    }

    suspend fun uploadIncident(context: DeviceContext, incident: VpnIncidentReport) {
        uploadCurrentLogs(context, incident)
    }

    fun isAutomaticUploadDue(anonymousLogsEnabled: Boolean): Boolean {
        if (!anonymousLogsEnabled) return false
        if (!shouldUploadAutomatically()) return false
        return true
    }

    private suspend fun uploadCurrentLogs(
        context: DeviceContext,
        incident: VpnIncidentReport? = null,
        logsText: String? = null,
        manual: Boolean = false,
    ) {
        val currentRepository = repository
        val generation = currentRepository?.appLogGeneration()
        val ownedLogs = withContext(Dispatchers.IO) {
            if (currentRepository != null) currentRepository.exportAppLogsFor(context.token, manual)
                ?: error("Diagnostic upload no longer permitted")
            else logsText ?: captureLogs()
        }
        val request = UploadRequest(
            token = context.token,
            deviceId = context.deviceId,
            deviceKey = context.deviceKey,
            deviceName = context.deviceName,
            logsText = ownedLogs,
            incident = incident,
        )
        if (currentRepository == null) return upload(request)
        val coreLogs = currentRepository.coreLogs
        coreLogs.uploadLock.withLock {
            val batch = withContext(Dispatchers.IO) {
                if (!currentRepository.mayUploadAppLogsFor(context.token, manual)) {
                    error("Diagnostic upload no longer permitted")
                }
                currentRepository.snapshotCoreLogs(context.token, context.deviceId, manual)
            }
            val attachments = batch?.takeIf { coreLogs.isCurrentConsent(it.generation) }?.attachments.orEmpty()
            check(currentRepository.appLogGeneration() == generation) { "Diagnostic upload owner changed" }
            upload(request.copy(attachments = attachments))
            if (attachments.isNotEmpty() && batch != null) coreLogs.markUploaded(batch)
        }
    }
}

internal class VpnIncidentUploader(
    private val backendApi: BackendApiClient,
    private val backgroundScope: CoroutineScope,
    private val isCurrentService: () -> Boolean,
) {
    private val incidentUploadMutex = Mutex()

    fun enqueue(
        repository: SettingsRepository,
        settings: StoredSettings,
        incident: VpnIncidentReport,
    ) {
        try {
            repository.enqueueVpnIncident(incident, settings)
        } catch (_: SettingsUnavailableException) {
            // Unavailable diagnostics must not abort recovery or overwrite an unreadable queue.
            return
        }
    }

    fun schedule(repository: SettingsRepository, settings: StoredSettings) {
        if (!AppDiagnosticLogPolicy.shouldUploadAutomatically(settings.advancedSettings)) return
        backgroundScope.launch {
            incidentUploadMutex.withLock {
                try {
                    val latest = repository.load()
                    if (isCurrentService() && latest.hasSameAuthSessionAs(settings)) {
                        uploadPendingVpnIncidents(repository, latest)
                    }
                } catch (_: SettingsUnavailableException) {
                    // Leave the queue untouched until the account can be verified.
                    return@withLock
                }
            }
        }
    }

    private suspend fun uploadPendingVpnIncidents(
        repository: SettingsRepository,
        settings: StoredSettings,
    ) {
        if (!AppDiagnosticLogPolicy.shouldUploadAutomatically(settings.advancedSettings)) return
        val token = settings.backendAccessToken?.takeIf(String::isNotBlank) ?: return
        val coordinator = AppLogUploadCoordinator(
            exportLogs = repository::exportAppLogs,
            shouldUploadAutomatically = { false },
            markAutomaticallyUploaded = {},
            upload = { request ->
                val current = repository.load()
                if (!current.hasSameAuthSessionAs(settings) ||
                    !AppDiagnosticLogPolicy.shouldUploadAutomatically(current.advancedSettings)
                ) throw CancellationException("Diagnostic upload no longer permitted")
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
        val context = AppLogUploadCoordinator.DeviceContext(
            token = token,
            deviceId = settings.backendDeviceId.takeIf(String::isNotBlank),
            deviceKey = settings.backendDeviceKey.takeIf(String::isNotBlank),
            deviceName = AndroidDeviceInfo.deviceName(),
        )
        for (incident in repository.loadPendingVpnIncidents()) {
            val uploaded = try {
                coordinator.uploadIncident(context, incident)
                true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            if (!uploaded) return
            repository.removePendingVpnIncident(incident.id)
        }
    }
}
