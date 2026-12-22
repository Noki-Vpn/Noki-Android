package com.noki.vpn.vpn

import com.noki.vpn.data.StoredSettings

internal sealed interface WatchdogAction {
    data object None : WatchdogAction

    data object Refresh : WatchdogAction

    data object WaitForUnderlay : WatchdogAction

    data class EnterLockdownFailure(val retryDelayMillis: Long) : WatchdogAction

    data object ReleaseOutsideLockdown : WatchdogAction
}

internal enum class WatchdogEvidence {
    VPN_PROBE,
    UID_TRAFFIC,
}

internal sealed interface WatchdogProbeOutcome {
    data object Ignored : WatchdogProbeOutcome
    data object Healthy : WatchdogProbeOutcome
    data class Unhealthy(val action: WatchdogAction, val recoveryLease: CancelableTask? = null) : WatchdogProbeOutcome
}

internal class VpnWatchdogController(
    private val scheduler: DelayedTaskScheduler,
    private val nowMillis: () -> Long,
    private val launchProbe: (ConnectedWatchdogPolicy.Owner, StoredSettings, List<VpnProbePlanPolicy.ProbeTarget>) -> CancelableTask?,
    private val isLockdown: () -> Boolean,
    private val evidenceFreshMillis: Long = 5 * 60_000L,
    private val onOverdueProbe: (Long) -> CancelableTask? = { null },
) {
    private val scheduleOwner = Any()
    private var activeOwner: ConnectedWatchdogPolicy.Owner? = null
    private var settings: StoredSettings? = null
    private var activeProbe: CancelableTask? = null
    private var overdueProbeLease: CancelableTask? = null
    private var failureCount = 0
    private var screenOn = false
    private var targetIndex = 0
    private val intervalMillis: Long
        get() = if (screenOn) ConnectedWatchdogPolicy.INTERACTIVE_CHECK_INTERVAL_MS else ConnectedWatchdogPolicy.CHECK_INTERVAL_MS
    private var lastVpnEvidenceMillis: Long? = null
    private val recoveryTimes = ArrayDeque<Long>()

    @Synchronized
    fun start(
        owner: ConnectedWatchdogPolicy.Owner,
        settings: StoredSettings,
        initialVpnEvidence: Boolean,
    ) {
        stop(null)
        activeOwner = owner
        this.settings = settings
        failureCount = 0
        if (initialVpnEvidence) recordEvidence(WatchdogEvidence.VPN_PROBE) else scheduleNext(owner)
    }

    @Synchronized
    fun stop(owner: ConnectedWatchdogPolicy.Owner?) {
        val current = activeOwner
        if (owner != null && current != owner) return
        scheduler.cancel(scheduleOwner)
        val probe = activeProbe
        activeProbe = null
        activeOwner = null
        settings = null
        failureCount = 0
        lastVpnEvidenceMillis = null
        releaseOverdueProbeLease()
        probe?.cancel()
    }

    fun runDue() = scheduler.runDue(scheduleOwner)

    @Synchronized
    fun setScreenOn(value: Boolean) {
        if (screenOn == value) return
        screenOn = value
        val owner = activeOwner ?: return
        if (activeProbe != null || failureCount != 0) return
        val elapsed = lastVpnEvidenceMillis?.let { nowMillis() - it } ?: 0L
        scheduleNext(owner, (intervalMillis - elapsed).coerceIn(0L, intervalMillis))
    }

    @Synchronized
    fun forceProbe() {
        val owner = activeOwner ?: return
        val snapshot = settings ?: return
        launchOwnedProbe(owner, snapshot)
    }

    @Synchronized
    fun onWake() {
        resetNetworkEvidence(preserveHealthyEvidence = true)
        forceProbe()
    }

    @Synchronized
    fun discardProbe(owner: ConnectedWatchdogPolicy.Owner) {
        if (activeOwner != owner) return
        resetNetworkEvidence(preserveHealthyEvidence = true)
        activeOwner?.let { scheduleNext(it, ConnectedWatchdogPolicy.FAILURE_RETRY_MS, forceProbe = true) }
    }

    @Synchronized
    fun resetNetworkEvidence(preserveHealthyEvidence: Boolean = false) {
        val probe = activeProbe
        activeProbe = null
        val owner = activeOwner
        val updated = owner?.copy(networkRevision = owner.networkRevision + 1)
        activeOwner = updated
        releaseOverdueProbeLease()
        probe?.cancel()
        failureCount = 0
        if (!preserveHealthyEvidence) lastVpnEvidenceMillis = null
        if (updated == null) return
        scheduler.cancel(scheduleOwner)
        scheduleNext(updated)
    }

    @Synchronized
    fun completeProbe(
        owner: ConnectedWatchdogPolicy.Owner,
        latencyMs: Long?,
        underlayValidated: Boolean = true,
        measurementBusy: Boolean = false,
    ): WatchdogProbeOutcome {
        if (activeOwner != owner || activeProbe == null) {
            return WatchdogProbeOutcome.Ignored
        }
        activeProbe = null
        if (measurementBusy) {
            // No network result. Preserve any failure still awaiting confirmation.
            scheduleNext(owner, ConnectedWatchdogPolicy.FAILURE_RETRY_MS, forceProbe = true)
            return WatchdogProbeOutcome.Ignored
        }
        val healthy = VpnReadinessPolicy.accept(latencyMs)
        if (healthy) {
            recordEvidence(WatchdogEvidence.VPN_PROBE)
            return WatchdogProbeOutcome.Healthy
        }
        return when (ConnectedWatchdogPolicy.probeDecision(false, failureCount)) {
            ConnectedWatchdogPolicy.ProbeDecision.Healthy -> error("Failed probe cannot be healthy")
            ConnectedWatchdogPolicy.ProbeDecision.Retry -> {
                failureCount += 1
                scheduleNext(owner, ConnectedWatchdogPolicy.FAILURE_RETRY_MS, forceProbe = true)
                WatchdogProbeOutcome.Unhealthy(WatchdogAction.None)
            }
            ConnectedWatchdogPolicy.ProbeDecision.Recover -> {
                if (!underlayValidated) {
                    releaseOverdueProbeLease()
                    failureCount = 0
                    return WatchdogProbeOutcome.Unhealthy(WatchdogAction.WaitForUnderlay)
                }
                failureCount += 1
                val now = nowMillis()
                while (recoveryTimes.isNotEmpty() &&
                    now - recoveryTimes.first() >= ConnectedWatchdogPolicy.RECOVERY_WINDOW_MS
                ) {
                    recoveryTimes.removeFirst()
                }
                val action = when (ConnectedWatchdogPolicy.recoveryDecision(recoveryTimes, now)) {
                    ConnectedWatchdogPolicy.RecoveryDecision.Recover -> {
                        recoveryTimes.addLast(now)
                        WatchdogAction.Refresh
                    }
                    ConnectedWatchdogPolicy.RecoveryDecision.FailClosed -> {
                        if (isLockdown()) {
                            WatchdogAction.EnterLockdownFailure(
                                ConnectedWatchdogPolicy.lockdownRetryDelayMillis(recoveryTimes, now),
                            )
                        } else {
                            WatchdogAction.ReleaseOutsideLockdown
                        }
                    }
                }
                // Hand off only the existing time-limited lease. The transition releases
                // it on completion, even if a replacement stops this controller first.
                val lease = if (action == WatchdogAction.Refresh) overdueProbeLease else null
                if (lease != null) overdueProbeLease = null else releaseOverdueProbeLease()
                WatchdogProbeOutcome.Unhealthy(action, lease)
            }
        }
    }

    @Synchronized
    fun recordEvidence(evidence: WatchdogEvidence) {
        val owner = activeOwner ?: return
        if (evidence != WatchdogEvidence.VPN_PROBE) return
        releaseOverdueProbeLease()
        lastVpnEvidenceMillis = nowMillis()
        failureCount = 0
        // Measure the next interval from completion, even for slow probes.
        scheduleNext(owner)
    }

    @Synchronized
    fun hasFreshVpnEvidence(): Boolean {
        val evidenceAt = lastVpnEvidenceMillis ?: return false
        return nowMillis() - evidenceAt in 0..evidenceFreshMillis
    }

    @Synchronized
    fun accepts(owner: ConnectedWatchdogPolicy.Owner): Boolean = activeOwner == owner

    @Synchronized
    fun currentOwner(): ConnectedWatchdogPolicy.Owner? = activeOwner

    @Synchronized
    fun currentSettings(): StoredSettings? = settings

    @Synchronized
    fun lockdownRetryDelayMillis(): Long {
        return ConnectedWatchdogPolicy.lockdownRetryDelayMillis(recoveryTimes, nowMillis())
    }

    private fun scheduleNext(
        owner: ConnectedWatchdogPolicy.Owner,
        delayMillis: Long = intervalMillis,
        forceProbe: Boolean = false,
        retryIfBusy: Boolean = true,
    ) {
        val dueAt = nowMillis() + delayMillis
        scheduler.schedule(scheduleOwner, delayMillis) {
            synchronized(this) {
                if (activeOwner != owner) return@schedule
                val snapshot = settings ?: return@schedule
                // Arm ordinary cadence first: synchronous completion may replace it with confirmation.
                scheduleNext(owner)
                val lastHealthy = lastVpnEvidenceMillis
                val now = nowMillis()
                if (forceProbe || lastHealthy == null ||
                    ConnectedWatchdogPolicy.probeScheduleDecision(now - lastHealthy, intervalMillis) ==
                        ConnectedWatchdogPolicy.TrafficDecision.Probe
                ) {
                    launchOwnedProbe(owner, snapshot, scheduled = !forceProbe, retryIfBusy = retryIfBusy)
                    // A probe that was running when the phone slept can also need time to finish.
                    if (now - dueAt >= ConnectedWatchdogPolicy.CHECK_INTERVAL_MS &&
                        activeOwner == owner && activeProbe != null && overdueProbeLease == null
                    ) overdueProbeLease = onOverdueProbe(now - dueAt)
                }
            }
        }
    }

    private fun launchOwnedProbe(
        owner: ConnectedWatchdogPolicy.Owner,
        settings: StoredSettings,
        scheduled: Boolean = false,
        retryIfBusy: Boolean = true,
    ) {
        if (activeProbe != null || activeOwner != owner) return
        val targets = VpnProbePlanPolicy.connectedTargets(recovery = false)
        // Spread the same three requests over a minute. Confirm failures against all targets.
        val rotate = scheduled && screenOn && failureCount == 0
        val candidates = if (rotate) listOf(targets[targetIndex]) else targets
        val launching = CancelableTask {}
        activeProbe = launching
        val launched = launchProbe(owner, settings, candidates)
        if (launched != null && rotate) targetIndex = (targetIndex + 1) % targets.size
        if (activeProbe === launching) {
            activeProbe = launched
            if (launched == null) {
                releaseOverdueProbeLease()
                // A short lifecycle transition can refuse a check, including a failure confirmation.
                if (retryIfBusy) scheduleNext(owner, ConnectedWatchdogPolicy.FAILURE_RETRY_MS,
                    forceProbe = true, retryIfBusy = false)
            }
        }
    }

    private fun releaseOverdueProbeLease() {
        overdueProbeLease?.cancel()
        overdueProbeLease = null
    }
}
