package com.noki.vpn.vpn

import com.noki.vpn.VpnIncidentUploader
import com.noki.vpn.data.SettingsRepository
import com.noki.vpn.data.StoredSettings
import com.noki.vpn.data.VpnIncidentReport
import com.noki.vpn.data.VpnSessionSelection
import java.time.Instant
import java.util.UUID

/** One watchdog incident keeps its own target order, exclusions and upload identity. */
internal class VpnRecoveryIncident(
    private val repository: SettingsRepository,
    private val previousSettings: StoredSettings,
    private val incidents: VpnIncidentUploader,
    private val serverLabel: () -> String,
) {
    val id = UUID.randomUUID().toString()
    private val countryCode = previousSettings.userProfile.selectedCountryCode
    private val failedLocationCode = previousSettings.userProfile.selectedServerCode
    private val failedNodeIds = mutableSetOf<String>()
    val targets = ConnectedWatchdogPolicy.recoveryTargets(failedLocationCode)

    init {
        exclude(previousSettings)
    }

    fun exclude(settings: StoredSettings) {
        settings.endpointOptions.firstOrNull { it.code == settings.profile.endpointCode }
            ?.nodeId?.takeIf(String::isNotBlank)?.let(failedNodeIds::add)
    }

    fun selection(index: Int): VpnSessionSelection? {
        val attempt = index + 1
        val target = targets[index]
        val selection = target.selection(countryCode, previousSettings.userProfile.serverSelectionMode, failedNodeIds)
        repository.recordAppLog(
            category = "vpn",
            message = "watchdog_recovery_attempt",
            details = "incident_id=$id; attempt=$attempt; country=$countryCode; " +
                "location=${selection?.locationCode ?: failedLocationCode}; exclude=${selection?.excludeLocationCode.orEmpty()}",
            serverCountry = serverLabel(),
            connectionSuccess = false,
        )
        return selection
    }

    fun recovered(prepared: PreparedVpnSession, attempt: Int) {
        val connected = prepared.candidateSettings
        val fromCache = prepared.pendingWarmupSession == null
        repository.recordAppLog(
            category = "vpn",
            message = if (fromCache) "watchdog_cached_success" else "watchdog_recovery_success",
            details = "incident_id=$id; attempt=$attempt; location=${connected.userProfile.selectedServerCode}",
            serverCountry = serverLabel(),
            connectionSuccess = true,
        )
        reportIncident(connected, attempt, "recovered")
        incidents.schedule(repository, connected)
    }

    fun exhausted() {
        repository.recordAppLog(
            category = "vpn",
            level = "error",
            message = "watchdog_recovery_exhausted",
            details = "incident_id=$id; attempts=${targets.size}; location=$failedLocationCode",
            errorType = "runtime_readiness_probe_failed",
            serverCountry = serverLabel(),
            connectionSuccess = false,
        )
        reportIncident(previousSettings, targets.size, "failed")
    }

    private fun reportIncident(settings: StoredSettings, attempt: Int, outcome: String) {
        incidents.enqueue(repository, settings, VpnIncidentReport(
            id = id,
            reason = "runtime_readiness_probe_failed",
            countryCode = countryCode,
            locationCode = failedLocationCode,
            recoveryAttempts = attempt,
            outcome = outcome,
            occurredAt = Instant.now().toString(),
        ))
    }
}
