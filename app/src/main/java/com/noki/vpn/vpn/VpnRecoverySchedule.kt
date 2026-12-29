package com.noki.vpn.vpn

import com.noki.vpn.data.EndpointRankingPolicy
import com.noki.vpn.data.SettingsRepository
import com.noki.vpn.data.StoredSettings
import com.noki.vpn.data.VpnConnectionState
import java.util.Locale

/** One retry budget for account tunnels. A network edge can resume a parked retry once. */
internal class VpnRecoverySchedule(
    private val runtime: VpnConnectionOrchestrator,
    private val scheduler: DelayedTaskScheduler,
    private val source: AndroidUnderlyingNetworkSource,
    private val handover: VpnNetworkHandover,
    private val isCurrentAccount: () -> Boolean,
    private val loadSettings: () -> StoredSettings?,
    private val ensureMonitor: () -> Unit,
    private val refreshMonitor: () -> Unit,
    private val retryFailedUnderlay: (StoredSettings, UnderlyingNetworkSnapshot) -> Unit,
) {
    private val transientOwner = Any()
    private val lockdown = Any()
    @Volatile var attempt = 0
        private set
    @Volatile private var parked: (() -> Unit)? = null
    val isParked get() = parked != null

    fun resume(): Boolean {
        val task = parked ?: return false
        // A retry on a live tunnel requests a health check. The new physical
        // network must still reach handover even if encrypted settings are locked.
        val connected = runtime.currentState() == VpnConnectionState.CONNECTED
        task()
        return !connected
    }

    fun onUserUnlocked() {
        // SCREEN_ON may precede the PIN. Re-observe the network only if there
        // is already work to resume; an unlock alone never starts a tunnel.
        if (isParked) refreshMonitor()
    }

    fun waitForNetwork(task: () -> Unit) {
        parked = task
    }

    fun clearPending() {
        parked = null
    }

    fun runDue() {
        scheduler.runDue(lockdown)
        scheduler.runDue(transientOwner)
    }

    fun cancelLockdown() = scheduler.cancel(lockdown)

    fun resetTransient() {
        parked = null
        scheduler.cancel(transientOwner)
        attempt = 0
    }

    fun cancel() {
        resetTransient()
        cancelLockdown()
    }

    // A locked store resumes on access or network events only; it has no retry deadline.
    fun scheduleLockdown(delayMillis: Long?, session: StoredSettings, task: (StoredSettings) -> Unit) =
        schedule(lockdown, delayMillis, session, retryUnvalidated = false, task = task)

    fun scheduleTransient(
        repository: SettingsRepository,
        session: StoredSettings,
        incidentId: String?,
        minimumDelayMillis: Long,
        retryUnvalidated: Boolean,
        activeEndpointNetworkKind: EndpointRankingPolicy.NetworkKind,
        serverLabel: String,
        task: (VpnPreparationStrategy, StoredSettings) -> Unit,
    ) {
        val previous = attempt
        val delayMillis = ConnectedWatchdogPolicy.transientRetryDelayMillis(previous).coerceAtLeast(minimumDelayMillis)
        attempt = (previous + 1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        repository.recordAppLog(
            category = "vpn",
            message = "control_plane_retry_scheduled",
            details = incidentDetails(
                incidentId,
                "attempt=$attempt; delay_ms=$delayMillis; network_kind=${activeEndpointNetworkKind.name.lowercase(Locale.ROOT)}",
            ),
            serverCountry = serverLabel,
            connectionSuccess = false,
        )
        schedule(transientOwner, delayMillis, session, retryUnvalidated) { latest ->
            task(ConnectedWatchdogPolicy.transientStartDecision(previous), latest)
        }
    }

    private fun schedule(
        owner: Any,
        delayMillis: Long?,
        session: StoredSettings,
        retryUnvalidated: Boolean,
        task: (StoredSettings) -> Unit,
    ) {
        // The failed session is only an ownership guard. Every attempt must
        // read current settings; registering it does not require store access.
        val generationId = runtime.currentGenerationId()
        fun current() = isCurrentAccount() && runtime.isCurrent(generationId) &&
            runtime.transitionSnapshot().operation != VpnConnectionOperation.STOP
        if (!current()) return
        val failedOffline = runtime.currentState() == VpnConnectionState.FAILED &&
            (if (retryUnvalidated) handover.recoveryCandidate() == null else source.currentSnapshot() == null)
        scheduler.cancel(transientOwner)
        scheduler.cancel(lockdown)
        parked = null
        ensureMonitor()
        fun resume() {
            parked = null
            if (!current()) return
            val latest = loadSettings() ?: run {
                // Wait for a real network or wake event. A locked store is not a failed link.
                if (current()) parked = ::resume
                return
            }
            if (!current()) return
            val sameOwner = if (runtime.currentState() == VpnConnectionState.CONNECTED) {
                runtimeAccountUnchanged(session, latest)
            } else sameRuntimeIdentity(session, latest)
            if (!sameOwner) {
                scheduler.cancel(owner)
                return
            }
            val observation = source.currentObservation()
            val candidate = observation.candidate?.takeIf {
                retryUnvalidated && runtime.currentState() == VpnConnectionState.FAILED &&
                    !latest.advancedSettings.ruRelayEnabled && it.network != null &&
                    observation.availability == UnderlyingNetworkAvailability.Unvalidated
            }
            if (observation.availability != UnderlyingNetworkAvailability.Validated && candidate == null) {
                parked = ::resume
                return
            }
            if (runtime.transitionSnapshot().active) {
                scheduler.schedule(owner, VpnNetworkHandover.RETRY_MS, ::resume)
                return
            }
            scheduler.cancel(owner)
            if (candidate != null) retryFailedUnderlay(latest, candidate) else task(latest)
        }
        // A real offline -> validated edge may short-circuit backoff once. A failed
        // retry on an already usable network must still observe the normal backoff.
        if (failedOffline || delayMillis == null) parked = ::resume
        if (delayMillis != null) scheduler.schedule(owner, delayMillis, ::resume)
        refreshMonitor()
    }
}
