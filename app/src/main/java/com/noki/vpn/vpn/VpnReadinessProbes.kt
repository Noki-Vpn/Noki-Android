package com.noki.vpn.vpn

import android.os.SystemClock
import com.noki.vpn.data.EndpointRankingPolicy
import com.noki.vpn.data.SettingsRepository
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** All native measurements share one slot. Recovery never waits for a periodic measurement. */
internal class VpnReadinessProbes(
    private val connectionOrchestrator: VpnConnectionOrchestrator,
    private val underlyingNetworkSource: AndroidUnderlyingNetworkSource,
    private val repository: SettingsRepository,
    private val currentRuntimeUnderlay: () -> UnderlyingNetworkSnapshot?,
    private val recoveryMeasurementPending: () -> Boolean,
    private val relayActive: () -> Boolean,
    private val entryRouteNowMillis: () -> Long,
    private val networkKind: () -> EndpointRankingPolicy.NetworkKind,
    private val diagnostic: (SettingsRepository, String, String, String) -> Unit,
) {
    private val readinessMutex = Mutex()
    private val tunnel get() = connectionOrchestrator.currentTunnel()

    suspend fun <T> withSlot(check: suspend () -> T): T = readinessMutex.withLock { check() }

    suspend fun probeWatchdog(targets: List<VpnProbePlanPolicy.ProbeTarget>): VpnProbeResult = readinessMutex.withLock {
        measureReadinessInSlot(recovery = false, watchdog = true, connectedTargets = targets)
    }

    suspend fun confirmCurrentPath(): VpnProbeResult = withRecoveryMeasurement {
        measureReadinessInSlot(recovery = false, watchdog = true)
    }

    suspend fun checkReboundRoute(exit: String): VpnProbeResult = withRecoveryMeasurement {
        checkReboundRouteInSlot(exit)
    }

    suspend fun measureRuntimeReadiness(
        recovery: Boolean,
        fastStartup: Boolean = false,
        watchdog: Boolean = false,
    ): Long? = readinessMutex.withLock {
        if (!recovery && !watchdog && recoveryMeasurementPending()) return@withLock null
        measureReadinessInSlot(recovery, fastStartup, watchdog)
            .delayMs.takeIf(VpnReadinessPolicy::accept)
    }

    // The blocking native call can outlive its cancelled coroutine. A timeout before
    // dispatch (or a busy libbox slot) says nothing about network reachability.
    private suspend fun runTimedProbe(probe: VpnReadinessProbe, budgetMs: Long): VpnProbeResult {
        val started = AtomicBoolean()
        return try {
            withTimeoutOrNull(budgetMs) {
                EndpointProbeRunner.awaitNativeProbe(measure = {
                    started.set(true)
                    probe.measure()
                }, cancel = probe.cancel)
            } ?: VpnProbeResult(null, if (started.get()) VpnCoreIssue.PROXY_TCP_TIMEOUT else VpnCoreIssue.MEASUREMENT_BUSY)
        } finally {
            probe.cancel()
        }
    }

    private suspend fun measureReadinessInSlot(
        recovery: Boolean,
        fastStartup: Boolean = false,
        watchdog: Boolean,
        connectedTargets: List<VpnProbePlanPolicy.ProbeTarget> = VpnProbePlanPolicy.connectedTargets(recovery),
        budgetMs: Long = when {
            watchdog -> VpnProbePlanPolicy.WATCHDOG_TOTAL_TIMEOUT_MILLIS
            fastStartup -> VpnProbePlanPolicy.STARTUP_TOTAL_TIMEOUT_MILLIS
            else -> VpnProbePlanPolicy.TOTAL_TIMEOUT_MILLIS
        },
    ): VpnProbeResult {
        val checkedTunnel = tunnel
        if (watchdog && checkedTunnel?.isAvailable() != true) {
            diagnostic(repository, "watchdog_probe", "issue=tun_unavailable", "error")
            return VpnProbeResult(null)
        }
        val startedAt = SystemClock.elapsedRealtime()
        val probe = connectionOrchestrator.prepareReadinessCandidates(connectedTargets.map { it.url }, budgetMs, watchdog)
        val result = runTimedProbe(probe, budgetMs)
        currentCoroutineContext().ensureActive()
        if (watchdog && (tunnel !== checkedTunnel || checkedTunnel?.isAvailable() != true)) {
            diagnostic(repository, "watchdog_probe", "issue=tun_unavailable", "error")
            return VpnProbeResult(null)
        }
        diagnostic(
            repository,
            if (watchdog) "watchdog_probe" else "readiness_probe",
            readinessDiagnosticDetails(
                targetKey = connectedTargets.joinToString(",") { it.key },
                result = result,
                recovery = recovery,
                elapsedMs = SystemClock.elapsedRealtime() - startedAt,
            ),
            if (VpnReadinessPolicy.accept(result.delayMs) || result.issue == VpnCoreIssue.MEASUREMENT_BUSY) "info" else "error",
        )
        return result
    }

    private fun readinessDiagnosticDetails(
        targetKey: String,
        result: VpnProbeResult,
        recovery: Boolean,
        elapsedMs: Long,
    ): String = buildString {
        append("target=").append(targetKey)
        append("; recovery=").append(recovery)
        append("; fallback=false")
        append("; delay_ms=").append(result.delayMs ?: -1L)
        append("; elapsed_ms=").append(elapsedMs)
        append("; issue=").append(result.issue?.logMessage.orEmpty())
        append("; state=").append(connectionOrchestrator.currentState().name.lowercase(Locale.ROOT))
        append("; endpoint=").append(connectionOrchestrator.currentSettings()?.profile?.endpointCode.orEmpty())
        append("; network_kind=").append(networkKind().name.lowercase(Locale.ROOT))
        append("; underlay=").append(underlyingNetworkSource.currentSnapshot()?.details.orEmpty())
    }

    // Do not wait on stats/YouTube or hold the lifecycle lock during a probe.
    private suspend fun withRecoveryMeasurement(check: suspend () -> VpnProbeResult): VpnProbeResult {
        if (!readinessMutex.tryLock()) return VpnProbeResult(null, VpnCoreIssue.MEASUREMENT_BUSY)
        try {
            return check()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            SafeLog.w("AppVpnService", "Underlay verification failed", error)
            return VpnProbeResult(null, VpnCoreIssue.fromThrowable(error))
        } finally {
            readinessMutex.unlock()
        }
    }

    suspend fun confirmRecoveredUnderlay(
        next: UnderlyingNetworkSnapshot,
        exit: String?,
        budgetMs: Long = VpnProbePlanPolicy.WATCHDOG_TOTAL_TIMEOUT_MILLIS,
    ): VpnProbeResult = withRecoveryMeasurement {
        if (exit != null) {
            val proof = checkReboundRouteInSlot(exit)
            if (proof.issue == VpnCoreIssue.MEASUREMENT_BUSY) return@withRecoveryMeasurement proof
            if (!VpnReadinessPolicy.accept(proof.delayMs)) {
                diagnostic(repository, "underlay_entry_route_check",
                    "issue=${proof.issue?.logMessage ?: "entry_route_not_confirmed"}", "warn")
                return@withRecoveryMeasurement proof
            }
            val observation = underlyingNetworkSource.currentObservation()
            if (observation.availability == UnderlyingNetworkAvailability.Blocked ||
                observation.candidate?.signature != next.signature) return@withRecoveryMeasurement VpnProbeResult(null)
        }
        measureReadinessInSlot(recovery = false, watchdog = true, budgetMs = budgetMs)
    }

    private suspend fun checkReboundRouteInSlot(exit: String): VpnProbeResult {
        // A healthy relay may need 3 s for the acknowledgement, separately from the external probe.
        val probe = connectionOrchestrator.prepareEntryRoute(exit, repository.nextEntryRouteGeneration(), false)
        val budget = if (relayActive()) VpnProbePlanPolicy.ENTRY_ROUTE_RECHECK_TIMEOUT_MILLIS
            else VpnProbePlanPolicy.DIRECT_HANDOVER_ACK_MS
        return runTimedProbe(probe, budget)
    }

    suspend fun probeRuRoute(
        repository: SettingsRepository, exitNodeId: String, expiresAt: Long, enrollment: Boolean, deadline: Long?,
        hasStandby: Boolean = false,
    ): VpnProbeResult? {
        val network = currentRuntimeUnderlay()?.signature ?: return null
        fun valid() = expiresAt > entryRouteNowMillis() && currentRuntimeUnderlay()?.signature == network
        if (!valid()) return null
        val ackStarted = SystemClock.elapsedRealtime()
        val ack = probeEntryRoute(repository, exitNodeId, enrollment, deadline, hasStandby)
        val ackAt = SystemClock.elapsedRealtime()
        if (deadline != null) diagnostic(repository, "ru_route_ack",
            "elapsed_ms=${ackAt - ackStarted} accepted=${VpnReadinessPolicy.accept(ack?.delayMs)} " +
                "standby=$hasStandby issue=${ack?.issue?.logMessage.orEmpty()}", "info")
        if (!VpnReadinessPolicy.accept(ack?.delayMs)) return ack
        // The gateway can acknowledge the route before the exit has received the new authorization.
        // Retry only the external check, keeping the same route generation and startup deadline.
        val remaining = deadline?.minus(SystemClock.elapsedRealtime()) ?: VpnProbePlanPolicy.WATCHDOG_TOTAL_TIMEOUT_MILLIS
        return withTimeoutOrNull(remaining) {
            var failedChecks = 0
            while (valid()) {
                val latency = measureRuntimeReadiness(recovery = true, fastStartup = true)
                if (!valid()) return@withTimeoutOrNull null
                if (latency != null) return@withTimeoutOrNull VpnProbeResult(latency)
                if (!enrollment) break
                val wait = VpnProbePlanPolicy.exitRetryDelayMs(++failedChecks, SystemClock.elapsedRealtime() - ackAt)
                    ?: break
                delay(wait)
            }
            null
        }
    }

    suspend fun probeEntryRoute(
        repository: SettingsRepository,
        exitNodeId: String,
        enrollment: Boolean,
        deadline: Long? = null,
        hasStandby: Boolean = false,
    ): VpnProbeResult? = if (deadline != null) {
        withTimeoutOrNull((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(1L)) {
            probeEntryRoute(repository, exitNodeId, enrollment, hasStandby = hasStandby)
        }
    } else readinessMutex.withLock {
        val network = currentRuntimeUnderlay()?.signature ?: return@withLock null
        val probe = connectionOrchestrator.prepareEntryRoute(exitNodeId, repository.nextEntryRouteGeneration(), enrollment)
        val result = if (hasStandby) runTimedProbe(probe, VpnProbePlanPolicy.FIRST_RELAY_ACK_MILLIS)
        else try {
            EndpointProbeRunner.awaitNativeProbe(probe.measure, probe.cancel)
        } finally {
            probe.cancel()
        }
        result.takeIf { currentRuntimeUnderlay()?.signature == network }
    }
}
