package com.noki.vpn

import com.noki.vpn.data.AppLogAttachment
import com.noki.vpn.data.SettingsRepository
import com.noki.vpn.data.VpnIncidentReport
import kotlinx.coroutines.Dispatchers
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

    suspend fun uploadManual(context: DeviceContext, logsText: String = captureLogs()) {
        uploadCurrentLogs(context, logsText = logsText, manual = true)
        markAutomaticallyUploaded()
    }

    suspend fun uploadAutomatic(context: DeviceContext, logsText: String = captureLogs()) {
        uploadCurrentLogs(context, logsText = logsText)
        markAutomaticallyUploaded()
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
        logsText: String = captureLogs(),
        manual: Boolean = false,
    ) {
        val request = UploadRequest(
            token = context.token,
            deviceId = context.deviceId,
            deviceKey = context.deviceKey,
            deviceName = context.deviceName,
            logsText = logsText,
            incident = incident,
        )
        val currentRepository = repository ?: return upload(request)
        val coreLogs = currentRepository.coreLogs
        coreLogs.uploadLock.withLock {
            val batch = withContext(Dispatchers.IO) {
                currentRepository.snapshotCoreLogs(context.token, context.deviceId, manual)
            }
            val attachments = batch?.takeIf { coreLogs.isCurrentConsent(it.generation) }?.attachments.orEmpty()
            upload(request.copy(attachments = attachments))
            if (attachments.isNotEmpty() && batch != null) coreLogs.markUploaded(batch)
        }
    }
}
