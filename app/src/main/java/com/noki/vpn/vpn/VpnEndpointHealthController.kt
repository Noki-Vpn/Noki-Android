package com.noki.vpn.vpn

import android.content.Context
import com.noki.vpn.data.BackendApiClient
import com.noki.vpn.data.BackendVpnSession
import com.noki.vpn.data.EndpointHealthEvent
import com.noki.vpn.data.EndpointHealthEventReporter
import com.noki.vpn.data.EndpointHealthEventType
import com.noki.vpn.data.EndpointHealthEvents
import com.noki.vpn.data.EndpointRankingPolicy
import com.noki.vpn.data.EndpointSelectionMode
import com.noki.vpn.data.EndpointSelector
import com.noki.vpn.data.SettingsRepository
import com.noki.vpn.data.StoredSettings
import com.noki.vpn.data.VpnConnectionState
import com.noki.vpn.data.hasSameAuthSessionAs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal class VpnEndpointHealthController(
    private val scheduler: DelayedTaskScheduler,
    private val intervalMillis: Long,
    private val launchHeartbeat: (RuntimeOwner, StoredSettings) -> CancelableTask?,
) {
    private val scheduleOwner = Any()
    private var activeOwner: RuntimeOwner? = null
    private var settings: StoredSettings? = null
    private var activeTask: CancelableTask? = null

    @Synchronized
    fun start(owner: RuntimeOwner, settings: StoredSettings) {
        stop(null)
        activeOwner = owner
        this.settings = settings
        scheduleNext(owner)
    }

    @Synchronized
    fun stop(owner: RuntimeOwner?) {
        val current = activeOwner
        if (owner != null && current != owner) return
        scheduler.cancel(scheduleOwner)
        activeTask?.cancel()
        activeTask = null
        activeOwner = null
        settings = null
    }

    @Synchronized
    fun accepts(owner: RuntimeOwner): Boolean = activeOwner == owner

    @Synchronized
    fun currentSettings(): StoredSettings? = settings

    private fun scheduleNext(owner: RuntimeOwner) {
        scheduler.schedule(scheduleOwner, intervalMillis) {
            val snapshot = synchronized(this) {
                if (activeOwner != owner) return@schedule
                activeTask?.cancel()
                activeTask = null
                settings
            } ?: return@schedule
            val task = launchHeartbeat(owner, snapshot)
            synchronized(this) {
                if (activeOwner == owner) {
                    activeTask = task
                    scheduleNext(owner)
                } else {
                    task?.cancel()
                }
            }
        }
    }
}

internal class VpnEndpointMeasurements(
    private val context: Context,
    private val backgroundScope: CoroutineScope,
    private val backendApi: BackendApiClient,
    private val connectionOrchestrator: VpnConnectionOrchestrator,
    private val underlyingNetworkSource: AndroidUnderlyingNetworkSource,
    private val networkKind: () -> EndpointRankingPolicy.NetworkKind,
) {
    fun recordStartupTcpPrecheck(
        repository: SettingsRepository,
        selection: EndpointSelector.EndpointSelectionResult,
        settings: StoredSettings,
    ) {
        val failedCodes = selection.precheckFailedEndpointCodes
        if (failedCodes.isEmpty()) return
        val kind = selection.networkKind
        val snapshot = if (selection.precheckShouldPenalizeFailures) null else repository.loadEndpointHealth(kind)
        val events = failedCodes.map { code ->
            val health = if (snapshot != null) snapshot[code] else {
                repository.recordEndpointResult(code, success = false, networkKind = kind)
            }
            EndpointHealthEvent(
                endpointCode = code,
                networkKind = kind,
                eventType = EndpointHealthEventType.STARTUP_PRECHECK_FAIL,
                success = false,
                slow = false,
                scoreBucket = EndpointHealthEvents.scoreBucket(health),
            )
        }
        queueEndpointEvents(repository, settings, events)
        val rating = repository.endpointRatingSnapshot(failedCodes + selection.endpointCode, kind)
        val serverLabel = VpnServiceLogContext.serverLabel(settings)
        repository.recordAppLog(
            category = "vpn",
            level = "error",
            message = VpnCoreIssue.PROXY_TCP_TIMEOUT.logMessage,
            details = "source=startup_precheck; failed_count=${failedCodes.size}; selected=${selection.endpointCode}; penalty=${selection.precheckShouldPenalizeFailures}",
            errorType = VpnCoreIssue.PROXY_TCP_TIMEOUT.logMessage,
            serverCountry = serverLabel,
            connectionSuccess = false,
            endpointRating = rating,
        )
        repository.recordAppLog(
            category = "vpn",
            level = if (selection.precheckShouldPenalizeFailures) "info" else "warning",
            message = if (selection.precheckShouldPenalizeFailures) {
                "endpoint_startup_tcp_precheck_fallback"
            } else {
                "endpoint_startup_tcp_precheck_unreachable"
            },
            details = "failed_tcp=${failedCodes.joinToString(",")}; selected=${selection.endpointCode}; penalty=${selection.precheckShouldPenalizeFailures}",
            serverCountry = serverLabel,
            endpointRating = rating,
        )
    }

    fun recordConnectionResult(
        repository: SettingsRepository,
        settings: StoredSettings,
        success: Boolean,
        latencyMs: Long? = null,
    ) {
        val code = settings.profile.endpointCode
        val kind = networkKind()
        val health = repository.recordEndpointResult(code, success, latencyMs = latencyMs, networkKind = kind)
        val event = EndpointHealthEvent(
            endpointCode = code,
            networkKind = kind,
            eventType = if (success) EndpointHealthEventType.CONNECT_SUCCESS else EndpointHealthEventType.CONNECT_FAIL,
            success = success,
            slow = false,
            scoreBucket = EndpointHealthEvents.scoreBucket(health),
        )
        queueEndpointEvents(repository, settings, listOf(event))
    }

    private fun queueEndpointEvents(
        repository: SettingsRepository,
        settings: StoredSettings,
        events: List<EndpointHealthEvent>,
    ) {
        val reporter = EndpointHealthEventReporter(repository, backendApi)
        reporter.enqueue(settings, events)
        backgroundScope.launch { reporter.flush(settings) }
    }

    fun heartbeat(
        owner: RuntimeOwner,
        settings: StoredSettings,
        isHealthy: (RuntimeOwner) -> Boolean,
    ): CancelableTask {
        val job = backgroundScope.launch {
            if (connectionOrchestrator.currentState() != VpnConnectionState.CONNECTED || !isHealthy(owner)) {
                return@launch
            }
            val repository = SettingsRepository(context)
            val kind = networkKind()
            val code = settings.profile.endpointCode
            val health = repository.loadEndpointHealth(kind)[code]
            if (isHealthy(owner)) {
                EndpointHealthEventReporter(repository, backendApi).recordHeartbeatIfDue(
                    settings = settings,
                    endpointCode = code,
                    networkKind = kind,
                    health = health,
                )
            }
        }
        return CancelableTask(job::cancel)
    }

    fun launchBackgroundEndpointWarmup(
        repository: SettingsRepository,
        session: BackendVpnSession,
        settings: StoredSettings,
        owner: RuntimeOwner,
    ): CancelableTask? {
        if (settings.advancedSettings.multiHop.enabled) return null
        if (settings.advancedSettings.endpointSelectionMode != EndpointSelectionMode.AUTO) return null
        val endpointCode = settings.profile.endpointCode
        val underlaySignature = connectionOrchestrator.currentUnderlaySignature() ?: return null
        val kind = networkKind()
        val isCurrent = {
            val snapshot = connectionOrchestrator.snapshot()
            connectionOrchestrator.isCurrent(owner.generationId) && snapshot.owner == owner &&
                snapshot.state == VpnConnectionState.CONNECTED &&
                snapshot.activeSettings?.hasSameAuthSessionAs(settings) == true &&
                snapshot.activeSettings.profile.endpointCode == endpointCode &&
                snapshot.underlay?.signature == underlaySignature &&
                underlyingNetworkSource.currentSnapshot()?.signature == underlaySignature
        }
        val job = backgroundScope.launch {
            EndpointProbeRunner(context, repository,
                endpointHealthReporter = EndpointHealthEventReporter(repository, backendApi),
            ).probeAutoCandidates(
                session = session,
                settings = settings,
                isCurrent = isCurrent,
                networkKind = kind,
            )
        }
        return CancelableTask(job::cancel)
    }

    fun endpointRatingSnapshot(
        repository: SettingsRepository,
        settings: StoredSettings,
    ): String {
        val codes = settings.endpointOptions.map { it.code }.ifEmpty { listOf(settings.profile.endpointCode) }
        return repository.endpointRatingSnapshot(codes, networkKind())
    }
}
