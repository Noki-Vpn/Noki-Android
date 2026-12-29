package com.noki.vpn.vpn

import android.net.Network
import android.os.Handler
import android.os.SystemClock
import com.noki.vpn.data.EndpointRankingPolicy
import com.noki.vpn.data.SettingsRepository
import com.noki.vpn.data.StoredSettings
import com.noki.vpn.data.VpnConnectionState
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Owns the observed path, its proof and one cancellable change per tunnel, including retry gaps. */
internal class VpnNetworkHandover(
    private val connectionOrchestrator: VpnConnectionOrchestrator,
    private val underlyingNetworkSource: AndroidUnderlyingNetworkSource,
    private val delayedTaskScheduler: DelayedTaskScheduler,
    private val backgroundScope: CoroutineScope,
    private val notificationHandler: Handler,
    private val repository: SettingsRepository,
    private val probes: VpnReadinessProbes,
    private val events: Events,
) {
    class Route(val exit: String?, val matches: () -> Boolean)

    interface Events {
        val mode: VpnRuntimeMode
        val watchdog: VpnWatchdogController
        fun route(): Route
        fun isCurrentService(): Boolean
        fun holdForRuntimeChanges(): Boolean
        fun refreshMonitor()
        fun onLoss(revision: Long)
        // True when startup handled the change itself and the established tunnel must not act.
        fun onObservation(observation: UnderlyingNetworkObservation<UnderlyingNetworkSnapshot>, unavailable: Boolean): Boolean
        fun resumeRecovery(runDue: Boolean): Boolean
        fun waitForUnderlay()
        fun onPathChanged(next: UnderlyingNetworkSnapshot, logChange: Boolean = true)
        fun setUnderlyingNetwork(network: Network): Boolean
        fun onVerified()
        fun onRebound(reused: Boolean)
        fun restart(temporary: Boolean)
        fun reconnect(routeTimedOut: Boolean)
        fun diagnostic(message: String, details: String, level: String = "info")
    }

    private val currentState get() = connectionOrchestrator.currentState()
    private val tunnel get() = connectionOrchestrator.currentTunnel()
    private val activeUnderlyingNetworkSignature get() = connectionOrchestrator.currentUnderlaySignature()
    private val lock = Any()
    @Volatile private var current: Change? = null
    private val underlayLossRevision = AtomicLong()
    @Volatile private var reboundLossRevision: Long? = 0L
    @Volatile private var confirmedUnvalidatedUnderlay: String? = null
    private var lastUnderlyingAvailability: UnderlyingNetworkAvailability? = null
    private var lastUnvalidatedSignature: String? = null
    private val underlayOutageOwner = Any()
    private val wifiReturn = VpnHandoverPolicy.WifiReturn()
    private val metadataRetryOwner = Any()
    private val tunSampleOwner = Any()
    private val publishNetworkOwner = Any()
    private val reboundEntryCheck = AtomicReference<Job?>()

    val lossRevision get() = underlayLossRevision.get()
    val pathBound get() = lossRevision == reboundLossRevision
    val wasBlocked get() = lastUnderlyingAvailability == UnderlyingNetworkAvailability.Blocked
    private val wakeProbeInFlight = AtomicBoolean(false)
    private val wakeCheckPending = AtomicBoolean(false)
    val verificationPending get() = pending || reboundEntryCheck.get() != null || wakeCheckPending.get()

    fun requestHealthCheck() {
        wakeCheckPending.set(true)
        checkConnectionAfterWake()
    }

    private fun checkConnectionAfterWake() {
        if (!wakeCheckPending.get()) return
        val generation = connectionOrchestrator.currentGenerationId()
        val activeTunnel = tunnel ?: return
        val network = networkForHealthCheck() ?: return
        fun admitted(): Boolean = events.isCurrentService() && connectionOrchestrator.isCurrent(generation) && tunnel === activeTunnel &&
            currentState == VpnConnectionState.CONNECTED && !connectionOrchestrator.transitionSnapshot().active &&
            activeUnderlyingNetworkSignature == network.signature &&
            pathBound &&
            networkForHealthCheck()?.signature == network.signature
        if (!admitted() || !wakeProbeInFlight.compareAndSet(false, true)) return
        backgroundScope.launch {
            try {
                val resumed = connectionOrchestrator.withLifecycleLock {
                    if (!admitted()) false else {
                        if (!wakeCheckPending.compareAndSet(true, false)) return@withLifecycleLock false
                        connectionOrchestrator.wake()
                        if (events.mode == VpnRuntimeMode.ACCOUNT) events.watchdog.onWake()
                        else events.watchdog.resetNetworkEvidence(preserveHealthyEvidence = true)
                        true
                    }
                }
                if (!resumed) return@launch
                if (events.mode == VpnRuntimeMode.ACCOUNT) return@launch
                val owner = events.watchdog.currentOwner()
                val latency = probes.measureRuntimeReadiness(recovery = false, watchdog = true)
                connectionOrchestrator.withLifecycleLock {
                    if (!admitted() || (owner != null && !events.watchdog.accepts(owner))) return@withLifecycleLock
                    if (VpnReadinessPolicy.accept(latency)) events.watchdog.recordEvidence(WatchdogEvidence.VPN_PROBE)
                    // A failed HTTP target does not prove existing application sockets are broken.
                    repository.recordAppLog("vpn", message = "vpn_wake_probe",
                        details = "healthy=${VpnReadinessPolicy.accept(latency)}; runtime_preserved=true")
                }
            } finally {
                wakeProbeInFlight.set(false)
                checkConnectionAfterWake()
            }
        }
    }

    fun launchWatchdogProbe(
        owner: ConnectedWatchdogPolicy.Owner,
        settings: StoredSettings,
        targets: List<VpnProbePlanPolicy.ProbeTarget>,
        loadDesiredRuntimeSettings: () -> StoredSettings?,
        onComplete: (WatchdogProbeOutcome, StoredSettings, Long?) -> Unit,
    ): CancelableTask? {
        val probeGeneration = connectionOrchestrator.currentGenerationId()
        val runtimeOwner = RuntimeOwner(owner.generationId, owner.coreIdentity)
        fun ownsRuntime() = events.isCurrentService() && connectionOrchestrator.isCurrent(probeGeneration) &&
            connectionOrchestrator.snapshot().owner == runtimeOwner &&
            tunnel?.let(System::identityHashCode) == owner.tunnelIdentity
        fun refreshUnderlay() {
            // A delayed or missing network callback must not leave the watchdog skipping every check.
            notificationHandler.post {
                if (ownsRuntime() && canMaintainUnderlay()) events.refreshMonitor()
            }
        }
        val networkSignature = networkForHealthCheck()?.signature
        if (networkSignature == null || activeUnderlyingNetworkSignature != networkSignature ||
            !pathBound || waitingForUnderlay()
        ) {
            refreshUnderlay()
            return null
        }
        fun admittedSettings(): StoredSettings? {
            if (!ownsRuntime() || currentState != VpnConnectionState.CONNECTED ||
                connectionOrchestrator.transitionSnapshot().active || pending ||
                connectionOrchestrator.currentSettings()?.profile != settings.profile || !events.watchdog.accepts(owner)
            ) return null
            return loadDesiredRuntimeSettings()?.takeIf { persisted ->
                ownsRuntime() && VpnSettingsTransactionPolicy.sameRuntimeOwner(settings, persisted)
            }
        }
        if (admittedSettings() == null) return null
        val job = backgroundScope.launch {
            val result = try {
                probes.probeWatchdog(targets)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // Feed exceptions into the same confirmation path instead of stranding activeProbe.
                SafeLog.w("AppVpnService", "Watchdog readiness check failed", error)
                VpnProbeResult(null, VpnCoreIssue.fromThrowable(error))
            }
            if (!currentCoroutineContext().isActive) return@launch
            connectionOrchestrator.withLifecycleLock {
                if (!currentCoroutineContext().isActive) return@withLifecycleLock
                val desired = admittedSettings()
                if (desired == null) {
                    events.watchdog.discardProbe(owner)
                    return@withLifecycleLock
                }
                // The physical network can change before its debounced callback arrives.
                val observation = underlyingNetworkSource.currentObservation()
                if (networkForHealthCheck(observation)?.signature != networkSignature ||
                    !pathBound
                ) {
                    events.watchdog.resetNetworkEvidence()
                    refreshUnderlay()
                    return@withLifecycleLock
                }
                val latencyMs = result.delayMs
                val outcome = events.watchdog.completeProbe(
                    owner, latencyMs,
                    underlayValidated = observation.availability == UnderlyingNetworkAvailability.Validated,
                    measurementBusy = result.issue == VpnCoreIssue.MEASUREMENT_BUSY,
                )
                onComplete(outcome, desired, latencyMs)
                if (outcome is WatchdogProbeOutcome.Unhealthy && outcome.action == WatchdogAction.WaitForUnderlay) {
                    refreshUnderlay()
                }
            }
        }
        return CancelableTask(job::cancel)
    }

    fun clearValidation() {
        confirmedUnvalidatedUnderlay = null
    }

    fun onActivated() {
        reboundLossRevision = underlayLossRevision.get()
        // Activation follows a successful readiness probe. Preserve that evidence for the same
        // current unvalidated network; a later loss or different candidate still invalidates it.
        val observation = underlyingNetworkSource.currentObservation()
        confirmedUnvalidatedUnderlay = connectionOrchestrator.currentUnderlaySignature()?.takeIf {
            observation.availability == UnderlyingNetworkAvailability.Unvalidated && observation.candidate?.signature == it
        }
    }

    fun stopMonitoring() {
        wifiReturn.remainingMillis(null, SystemClock.elapsedRealtime())
        delayedTaskScheduler.cancel(wifiReturn)
        delayedTaskScheduler.cancel(metadataRetryOwner)
        cancel()
        delayedTaskScheduler.cancel(underlayOutageOwner)
        lastUnderlyingAvailability = null
        lastUnvalidatedSignature = null
    }

    fun cancelRecovery() {
        cancelPublication()
        wakeCheckPending.set(false)
        delayedTaskScheduler.cancel(underlayOutageOwner)
        cancel()
        cancelReboundEntryCheck()
    }

    fun runDue() {
        delayedTaskScheduler.runDue(underlayOutageOwner)
        delayedTaskScheduler.runDue(wifiReturn)
        delayedTaskScheduler.runDue(metadataRetryOwner)
        current?.let { delayedTaskScheduler.runDue(it) }
        delayedTaskScheduler.runDue(publishNetworkOwner)
        delayedTaskScheduler.runDue(tunSampleOwner)
    }

    fun cancelPublication() = delayedTaskScheduler.cancel(publishNetworkOwner)

    // Publishing the upstream to Android is separate from binding the core sockets.
    // A framework rejection must not trigger another destructive rebind.
    fun publishUnderlyingNetwork(owner: RuntimeOwner?, snapshot: UnderlyingNetworkSnapshot?, attempt: Int = 0) {
        cancelPublication()
        val network = snapshot?.network ?: return
        if (runCatching { events.setUnderlyingNetwork(network) }.getOrDefault(false)) return
        if (attempt >= 2) {
            events.diagnostic("underlay_publish_failed", "attempts=${attempt + 1}", level = "warn")
            return
        }
        delayedTaskScheduler.schedule(publishNetworkOwner, RETRY_MS) {
            backgroundScope.launch {
                connectionOrchestrator.withLifecycleLock {
                    if (events.isCurrentService() && connectionOrchestrator.snapshot().owner == owner &&
                        canMaintainUnderlay() && activeUnderlyingNetworkSignature == snapshot.signature &&
                        currentRuntimeUnderlay()?.signature == snapshot.signature
                    ) publishUnderlyingNetwork(owner, snapshot, attempt + 1)
                }
            }
        }
    }

    private fun markNetworkLost() {
        events.onLoss(underlayLossRevision.incrementAndGet())
        confirmedUnvalidatedUnderlay = null
    }

    fun onNetworkLost(network: Network) {
        if (!canMaintainUnderlay() || !lost(network, connectionOrchestrator.currentUnderlay()?.network)) return
        cancel()
        markNetworkLost()
        lastUnvalidatedSignature = null
        events.watchdog.resetNetworkEvidence()
        cancelReboundEntryCheck()
    }

    val pending: Boolean get() = current != null
    val activeJob: Job? get() = synchronized(lock) { current?.job }

    private fun matches(owner: RuntimeOwner?, signature: String, revision: Long): Boolean =
        current?.let { it.owner == owner && it.next.signature == signature && it.revision == revision } == true

    // After a bind the old network may report onLost before the new route is confirmed.
    private fun lost(network: Network, previouslyPublished: Network?): Boolean {
        val change = current ?: return network == previouslyPublished
        return network == change.next.network || (!change.bound && network == previouslyPublished)
    }

    fun cancel() {
        val old = synchronized(lock) { current.also { current = null } }
        old?.cancel()
    }

    private fun start(
        owner: RuntimeOwner?,
        next: UnderlyingNetworkSnapshot,
        revision: Long,
        step: suspend Change.() -> Unit,
    ) {
        val change = Change(owner, next, revision, step)
        val old = synchronized(lock) {
            if (matches(owner, next.signature, revision)) return
            current.also { current = change }
        }
        old?.cancel()
        change.launchStep()
    }

    private inner class Change(
        val owner: RuntimeOwner?,
        val next: UnderlyingNetworkSnapshot,
        val revision: Long,
        private val step: suspend Change.() -> Unit,
    ) {
        var job: Job? = null
        private var scheduled = false
        @Volatile var bound = false
        var failures = 0

        fun isCurrent(): Boolean = current === this

        fun finish() = synchronized(lock) {
            if (!isCurrent()) return@synchronized false
            current = null
            true
        }

        fun cancel() {
            delayedTaskScheduler.cancel(this)
            job?.cancel()
        }

        fun launchStep() {
            val task = synchronized(lock) {
                if (!isCurrent()) return
                scheduled = false
                backgroundScope.launch(start = CoroutineStart.LAZY) { step() }.also { job = it }
            }
            task.invokeOnCompletion {
                synchronized(lock) {
                    if (isCurrent() && job === task && !scheduled) current = null
                }
            }
            task.start()
        }

        fun retryAfter(delayMs: Long) = schedule(delayMs, ::launchStep)

        // Reconnect on the scheduler thread. Keep the path claimed until the replacement owns it.
        fun reconnectWhenIdle(busy: () -> Boolean, reconnect: () -> Job?) {
            fun reconnectIfIdle() {
                if (!isCurrent()) return
                if (busy()) {
                    schedule(RETRY_MS, ::reconnectIfIdle)
                    return
                }
                val transition = reconnect()
                if (transition == null) finish() else transition.invokeOnCompletion { finish() }
            }
            schedule(0, ::reconnectIfIdle)
        }

        private fun schedule(delayMs: Long, action: () -> Unit) {
            synchronized(lock) {
                if (!isCurrent()) return
                scheduled = true
                delayedTaskScheduler.schedule(this, delayMs, action)
            }
        }
    }

    fun waitingForUnderlay(): Boolean = currentState == VpnConnectionState.CONNECTING &&
        connectionOrchestrator.snapshot().owner != null && tunnel != null &&
        !connectionOrchestrator.transitionSnapshot().active

    fun canMaintainUnderlay(): Boolean = currentState == VpnConnectionState.CONNECTED || waitingForUnderlay()

    fun currentRuntimeUnderlay(
        observation: UnderlyingNetworkObservation<UnderlyingNetworkSnapshot> = underlyingNetworkSource.currentObservation(),
    ): UnderlyingNetworkSnapshot? = observation.candidate?.takeIf {
        observation.availability == UnderlyingNetworkAvailability.Validated ||
            (observation.availability == UnderlyingNetworkAvailability.Unvalidated &&
                it.signature == confirmedUnvalidatedUnderlay && pathBound)
    }

    private fun retainedCellularNetwork(candidate: UnderlyingNetworkSnapshot): UnderlyingNetworkSnapshot? {
        if (candidate.kind != EndpointRankingPolicy.NetworkKind.WIFI ||
            currentState != VpnConnectionState.CONNECTED || events.mode != VpnRuntimeMode.ACCOUNT ||
            !pathBound
        ) return null
        return connectionOrchestrator.currentUnderlay()?.takeIf {
            it.kind == EndpointRankingPolicy.NetworkKind.CELLULAR && underlyingNetworkSource.stillValidated(it)
        }
    }

    // Probes follow the bound path while the return to Wi-Fi is being stabilised.
    // The core still receives the actual candidate for binding and metadata updates.
    fun networkForHealthCheck(
        observation: UnderlyingNetworkObservation<UnderlyingNetworkSnapshot> = underlyingNetworkSource.currentObservation(),
    ): UnderlyingNetworkSnapshot? {
        val candidate = currentRuntimeUnderlay(observation) ?: return null
        if (candidate.kind != EndpointRankingPolicy.NetworkKind.WIFI ||
            !wifiReturn.canKeepCellular(candidate.signature, SystemClock.elapsedRealtime())
        ) return candidate
        return retainedCellularNetwork(candidate) ?: candidate
    }

    fun recoveryCandidate(): UnderlyingNetworkSnapshot? = underlyingNetworkSource.currentObservation().let {
        it.candidate.takeIf { _ -> it.availability == UnderlyingNetworkAvailability.Validated ||
            it.availability == UnderlyingNetworkAvailability.Unvalidated }
    }

    fun requireRecoveryNetwork(expected: UnderlyingNetworkSnapshot): Network {
        val selected = recoveryCandidate()
        check(selected?.signature == expected.signature) { "underlay_interface_changed" }
        return checkNotNull(selected.network) { "underlay_unavailable" }
    }

    fun observe(
        observation: UnderlyingNetworkObservation<UnderlyingNetworkSnapshot>,
    ) {
        // An earlier VPN probe only vouches for the current unvalidated interval.
        if (observation.availability == UnderlyingNetworkAvailability.Validated) confirmedUnvalidatedUnderlay = null
        val usableUnderlay = currentRuntimeUnderlay(observation)
        val availability = if (usableUnderlay != null) UnderlyingNetworkAvailability.Validated else observation.availability
        val previousAvailability = lastUnderlyingAvailability
        val unvalidatedSignature = observation.candidate?.signature.takeIf {
            availability == UnderlyingNetworkAvailability.Unvalidated
        }
        val pathChanged = previousAvailability != availability || lastUnvalidatedSignature != unvalidatedSignature
        lastUnderlyingAvailability = availability
        lastUnvalidatedSignature = unvalidatedSignature
        if (currentState == VpnConnectionState.FAILED && availability == UnderlyingNetworkAvailability.Unvalidated) {
            events.resumeRecovery(runDue = false)
            return
        }
        val wifi = usableUnderlay?.takeIf { retainedCellularNetwork(it) != null }
        val remaining = wifiReturn.remainingMillis(wifi?.signature, SystemClock.elapsedRealtime())
        delayedTaskScheduler.cancel(wifiReturn)
        if (remaining > 0L) {
            delayedTaskScheduler.schedule(wifiReturn, remaining) { events.refreshMonitor() }
            return
        }
        val unavailable = previousAvailability != availability && availability != UnderlyingNetworkAvailability.Validated
        if (events.onObservation(observation, unavailable)) return
        if (usableUnderlay == null && canMaintainUnderlay()) {
            val waiting = waitingForUnderlay()
            if (availability == UnderlyingNetworkAvailability.None && previousAvailability != availability) {
                markNetworkLost()
            }
            if (pathChanged) events.watchdog.resetNetworkEvidence()
            if (pathChanged || observation.candidate == null) {
                cancel()
            }
            cancelReboundEntryCheck()
            if (waiting && availability == UnderlyingNetworkAvailability.Unvalidated) {
                observation.candidate?.let { handleUnderlyingNetworkSnapshot(it) }
            } else if (!waiting && pathChanged) {
                scheduleUnderlayOutage()
            }
            return
        }
        if (usableUnderlay != null) {
            delayedTaskScheduler.cancel(underlayOutageOwner)
            if (events.resumeRecovery(runDue = true)) return
            // The same cellular Network can regain VALIDATED with dead sockets and no onLost.
            val verifyExisting = observation.availability == UnderlyingNetworkAvailability.Validated &&
                (previousAvailability == UnderlyingNetworkAvailability.Blocked ||
                    previousAvailability == UnderlyingNetworkAvailability.Unvalidated)
            handleUnderlyingNetworkSnapshot(usableUnderlay, verifyExisting = verifyExisting)
        }
    }

    private fun scheduleUnderlayOutage() {
        val owner = connectionOrchestrator.snapshot().owner ?: return
        val grace = if (lastUnderlyingAvailability == UnderlyingNetworkAvailability.Blocked) {
            UID_BLOCKED_GRACE_MS
        } else UNDERLAY_OUTAGE_GRACE_MS
        delayedTaskScheduler.schedule(underlayOutageOwner, grace) {
            backgroundScope.launch {
                connectionOrchestrator.withLifecycleLock {
                    if (!events.isCurrentService() ||
                        currentState != VpnConnectionState.CONNECTED || connectionOrchestrator.snapshot().owner != owner
                    ) return@withLifecycleLock
                    val latest = underlyingNetworkSource.currentObservation()
                    if (currentRuntimeUnderlay(latest) != null) return@withLifecycleLock
                    if (connectionOrchestrator.transitionSnapshot().active) {
                        scheduleUnderlayOutage()
                        return@withLifecycleLock
                    }
                    // Losing VALIDATED alone does not invalidate existing TCP connections.
                    val candidate = latest.candidate
                    val revision = underlayLossRevision.get()
                    if (latest.availability == UnderlyingNetworkAvailability.Unvalidated &&
                        candidate != null && candidate.signature == activeUnderlyingNetworkSignature &&
                        revision == reboundLossRevision
                    ) {
                        rebindUnderlyingNetwork(candidate, revision, checkExisting = true)
                        return@withLifecycleLock
                    }
                    if (latest.availability == UnderlyingNetworkAvailability.None) {
                        markNetworkLost()
                    }
                    events.waitForUnderlay()
                    if (latest.availability == UnderlyingNetworkAvailability.Unvalidated) {
                        candidate?.let { handleUnderlyingNetworkSnapshot(it) }
                    }
                }
            }
        }
    }

    fun handleUnderlyingNetworkSnapshot(
        nextUnderlyingSnapshot: UnderlyingNetworkSnapshot,
        verifyExisting: Boolean = false,
    ) {
        if (!canMaintainUnderlay()) return
        val previousUnderlay = connectionOrchestrator.currentUnderlay()
        val previousSignature = previousUnderlay?.signature
        val lossRevision = underlayLossRevision.get()
        // Android may repeat the same snapshot faster than the retry timer fires.
        // Keep the original deadline and failure count for this physical path.
        if (pending) {
            if (matches(connectionOrchestrator.snapshot().owner, nextUnderlyingSnapshot.signature, lossRevision)) return
            cancel()
        }
        val action = VpnHandoverPolicy.action(
            hasTunnel = tunnel != null,
            activeSignature = previousSignature.takeIf { lossRevision == reboundLossRevision },
            nextSignature = nextUnderlyingSnapshot.signature,
        )
        if (action == VpnHandoverPolicy.Action.NoAction) {
            if (verifyExisting || waitingForUnderlay()) {
                rebindUnderlyingNetwork(nextUnderlyingSnapshot, lossRevision, checkExisting = true)
                return
            }
            if (previousUnderlay?.sameMetadata(nextUnderlyingSnapshot) != true) {
                refreshUnderlyingMetadata(nextUnderlyingSnapshot)
            } else {
                connectionOrchestrator.updateUnderlay(nextUnderlyingSnapshot)
            }
            checkConnectionAfterWake()
            return
        }
        events.onPathChanged(nextUnderlyingSnapshot)
        val temporary = events.mode == VpnRuntimeMode.AUTH_TEMP
        if (action == VpnHandoverPolicy.Action.FreshStart) {
            events.restart(temporary)
        } else {
            // Temporary access has no periodic watchdog to verify the new transport.
            rebindUnderlyingNetwork(nextUnderlyingSnapshot, lossRevision, checkExisting = temporary)
        }
    }

    private fun applyUnderlyingMetadata(next: UnderlyingNetworkSnapshot): Boolean {
        val previous = connectionOrchestrator.currentUnderlay() ?: return false
        if (previous.signature != next.signature) return false
        val metadataChanged = previous.linkSignature != next.linkSignature ||
            previous.vpnShouldBeMetered != next.vpnShouldBeMetered
        return (!metadataChanged || connectionOrchestrator.refreshNetworkMetadata(next)) &&
            (previous.dnsSignature == next.dnsSignature || connectionOrchestrator.invalidateDns())
    }

    private fun retryUnderlyingMetadata(next: UnderlyingNetworkSnapshot, attempt: Int) {
        if (attempt >= 3) return
        val owner = connectionOrchestrator.snapshot().owner
        delayedTaskScheduler.schedule(metadataRetryOwner, RETRY_MS shl attempt) {
            if (events.isCurrentService() && connectionOrchestrator.snapshot().owner == owner) {
                refreshUnderlyingMetadata(next, attempt + 1)
            }
        }
    }

    private fun refreshUnderlyingMetadata(next: UnderlyingNetworkSnapshot, attempt: Int = 0) {
        val owner = connectionOrchestrator.snapshot().owner
        val revision = underlayLossRevision.get()
        backgroundScope.launch {
            connectionOrchestrator.withLifecycleLock {
                val latest = currentRuntimeUnderlay()
                if (currentState != VpnConnectionState.CONNECTED ||
                    !events.isCurrentService() || connectionOrchestrator.snapshot().owner != owner ||
                    activeUnderlyingNetworkSignature != next.signature || revision != underlayLossRevision.get() ||
                    latest?.signature != next.signature || !latest.sameMetadata(next)
                ) return@withLifecycleLock
                val previous = connectionOrchestrator.currentUnderlay() ?: return@withLifecycleLock
                val linksChanged = previous.linkSignature != next.linkSignature
                val metadataChanged = linksChanged || previous.vpnShouldBeMetered != next.vpnShouldBeMetered
                if (!applyUnderlyingMetadata(next)) {
                    retryUnderlyingMetadata(next, attempt)
                    return@withLifecycleLock
                }
                delayedTaskScheduler.cancel(metadataRetryOwner)
                connectionOrchestrator.updateUnderlay(next)
                if (metadataChanged) publishUnderlyingNetwork(owner, next)
                // DHCP/RAs can modify routes on the same interface. Confirm a broken path, rather
                // than close existing connections simply because an address or route appeared.
                if (linksChanged) {
                    if (events.mode == VpnRuntimeMode.AUTH_TEMP) {
                        rebindUnderlyingNetwork(next, revision, checkExisting = true)
                    } else requestHealthCheck()
                }
            }
        }
    }

    private fun rebindUnderlyingNetwork(
        next: UnderlyingNetworkSnapshot,
        lossRevision: Long,
        checkExisting: Boolean = false,
    ) {
        val owner = connectionOrchestrator.snapshot().owner
        val activeTunnel = tunnel ?: return
        val route = events.route()
        val mode = events.mode
        val verify = waitingForUnderlay() || checkExisting
        val exit = route.exit

        fun admitted(): Boolean {
            if (!events.isCurrentService() || tunnel !== activeTunnel || events.mode != mode ||
                connectionOrchestrator.snapshot().owner != owner || underlayLossRevision.get() != lossRevision ||
                !route.matches() || !canMaintainUnderlay()
            ) return false
            val operation = connectionOrchestrator.transitionSnapshot().operation
            if (operation == VpnConnectionOperation.STOP || operation == VpnConnectionOperation.RESTART) return false
            val candidate = if (verify) recoveryCandidate() else networkForHealthCheck()
            return candidate?.signature == next.signature
        }

        start(owner, next, lossRevision) {
            fun valid() = isCurrent() && admitted()
            suspend fun <T> whileOwned(block: () -> T): T? = connectionOrchestrator.withLifecycleLock {
                if (valid() && !events.holdForRuntimeChanges()) block() else null
            }

            var metadataApplied = true
            val samePath = whileOwned {
                val applied = activeUnderlyingNetworkSignature == next.signature && reboundLossRevision == lossRevision
                if (applied && checkExisting) {
                    connectionOrchestrator.wake()
                    metadataApplied = applyUnderlyingMetadata(next)
                } else if (failures == 0 && !bound && !checkExisting) {
                    cancelReboundEntryCheck()
                    events.watchdog.resetNetworkEvidence()
                }
                applied
            } ?: return@start

            if (samePath) {
                if (!checkExisting) return@start
                val result = probes.confirmRecoveredUnderlay(next, exit, EXISTING_PATH_CHECK_MS)
                if (!valid()) return@start
                if (result.issue == VpnCoreIssue.MEASUREMENT_BUSY) {
                    retryAfter(RETRY_MS)
                    return@start
                }
                if (VpnReadinessPolicy.accept(result.delayMs)) {
                    whileOwned {
                        if (finish()) completeHandover(next, lossRevision, verified = true, reused = true, metadataApplied)
                    }
                    return@start
                }
                // A failed probe on an unchanged network is not enough to close working sockets.
                if (failures == 0) {
                    failures++
                    retryAfter(ConnectedWatchdogPolicy.FAILURE_RETRY_MS)
                    return@start
                }
            }

            if (!bound) {
                bound = whileOwned {
                    // The native binding may change even if the operation reports a failure.
                    reboundLossRevision = null
                    connectionOrchestrator.rebindNetwork(next)
                } ?: return@start
            }
            if (bound && verify && !valid()) {
                refreshAfterStaleBinding(owner, activeTunnel)
                return@start
            }
            // After a successful bind, retry only the proof on this path. Rebinding tears down TCP.
            val result = if (bound && verify) probes.confirmRecoveredUnderlay(next, exit) else null
            if (!valid()) {
                refreshAfterStaleBinding(owner, activeTunnel)
                return@start
            }
            if (result?.issue == VpnCoreIssue.MEASUREMENT_BUSY) {
                retryAfter(RETRY_MS)
                return@start
            }
            if (bound && (!verify || VpnReadinessPolicy.accept(result?.delayMs))) {
                whileOwned {
                    if (finish()) {
                        completeHandover(next, lossRevision, verified = verify, reused = false)
                        if (!verify) {
                            if (exit != null) confirmReboundEntryRoute(exit, ::admitted)
                            else requestHealthCheck()
                        }
                    }
                }
                return@start
            }

            val validated = currentRuntimeUnderlay()?.signature == next.signature
            if (!validated && !waitingForUnderlay()) whileOwned { events.waitForUnderlay() } ?: return@start
            failures++
            if (failures < 3) {
                retryAfter(if (validated) RETRY_MS else UNVALIDATED_RETRY_MS)
            } else {
                reconnectWhenIdle(busy = { connectionOrchestrator.transitionSnapshot().active }) {
                    if (valid()) {
                        events.reconnect(routeTimedOut = false)
                        connectionOrchestrator.activeTransitionJob()
                    } else null
                }
            }
        }
    }

    private fun refreshAfterStaleBinding(owner: RuntimeOwner?, activeTunnel: TunHandle) {
        notificationHandler.post {
            if (events.isCurrentService() && connectionOrchestrator.snapshot().owner == owner &&
                tunnel === activeTunnel && canMaintainUnderlay() && reboundLossRevision == null
            ) events.refreshMonitor()
        }
    }

    private fun completeHandover(
        next: UnderlyingNetworkSnapshot,
        revision: Long,
        verified: Boolean,
        reused: Boolean,
        metadataApplied: Boolean = true,
    ) {
        // Only publish metadata that was actually installed, even when the probe succeeded.
        if (metadataApplied) {
            delayedTaskScheduler.cancel(metadataRetryOwner)
            connectionOrchestrator.updateUnderlay(next)
            publishUnderlyingNetwork(connectionOrchestrator.snapshot().owner, next)
        }
        events.onPathChanged(next, logChange = false)
        reboundLossRevision = revision
        val observed = underlyingNetworkSource.currentObservation()
        if (verified) {
            confirmedUnvalidatedUnderlay = next.signature.takeIf {
                observed.availability == UnderlyingNetworkAvailability.Unvalidated && observed.candidate?.signature == it
            }
            wakeCheckPending.set(false)
            events.onVerified()
        }
        // DHCP and route changes can arrive while a probe is in flight on this same network.
        val latest = observed.candidate?.takeIf { it.signature == next.signature }
        if (!metadataApplied) retryUnderlyingMetadata(latest ?: next, 0)
        else if (latest != null && !next.sameMetadata(latest)) refreshUnderlyingMetadata(latest)
        if (!reused && events.mode == VpnRuntimeMode.ACCOUNT) checkReboundTraffic(next.signature, revision)
        events.onRebound(reused)
    }

    private fun confirmReboundEntryRoute(exit: String, admitted: () -> Boolean) {
        // Keep ownership during the retry gap. Release the lifecycle lock between
        // checks so STOP and a newer network can supersede this generation.
        val check = backgroundScope.launch(start = CoroutineStart.LAZY) {
            var failures = 0
            var onlyTimeouts = true
            while (isActive) {
                if (!admitted()) return@launch
                val proof = probes.checkReboundRoute(exit)
                if (!admitted()) return@launch
                if (VpnReadinessPolicy.accept(proof.delayMs)) {
                    requestHealthCheck()
                    return@launch
                }
                if (proof.issue != VpnCoreIssue.MEASUREMENT_BUSY) {
                    failures++
                    onlyTimeouts = onlyTimeouts && proof.issue == VpnCoreIssue.PROXY_TCP_TIMEOUT
                    repository.recordAppLog("vpn", message = "entry_route_recheck_failed",
                        details = "attempt=$failures; issue=${proof.issue?.name.orEmpty()}")
                    if (failures >= 2) {
                        notificationHandler.post {
                            if (admitted()) events.reconnect(routeTimedOut = onlyTimeouts)
                        }
                        return@launch
                    }
                }
                delay(VpnProbePlanPolicy.HANDOVER_RETRY_MS)
            }
        }
        reboundEntryCheck.getAndSet(check)?.cancel()
        check.invokeOnCompletion { reboundEntryCheck.compareAndSet(check, null) }
        check.start()
    }

    private fun checkReboundTraffic(network: String, revision: Long) {
        val owner = connectionOrchestrator.snapshot().owner ?: return
        val started = SystemClock.elapsedRealtime()
        delayedTaskScheduler.schedule(tunSampleOwner, VpnProbePlanPolicy.TUN_SAMPLE_MS) {
            backgroundScope.launch {
                connectionOrchestrator.withLifecycleLock {
                    val elapsed = SystemClock.elapsedRealtime() - started
                    if (!events.isCurrentService() || currentState != VpnConnectionState.CONNECTED ||
                        connectionOrchestrator.snapshot().owner != owner || connectionOrchestrator.transitionSnapshot().active ||
                        revision != underlayLossRevision.get() || networkForHealthCheck()?.signature != network ||
                        activeUnderlyingNetworkSignature != network || elapsed > 30_000L
                    ) return@withLifecycleLock
                    // No traffic is normal on a locked phone. Several silent destinations
                    // warrant a fresh watchdog check, never a blind disconnect.
                    val state = connectionOrchestrator.tunResponseState(elapsed)
                    events.diagnostic("handover_tun",
                        "window_ms=$elapsed; tcp=" + when {
                            state > 0 -> "reply"
                            state < 0 -> "unanswered"
                            else -> "unknown"
                        })
                    if (state < 0 && !verificationPending) requestHealthCheck()
                }
            }
        }
    }

    fun cancelReboundEntryCheck() {
        delayedTaskScheduler.cancel(tunSampleOwner)
        reboundEntryCheck.getAndSet(null)?.cancel()
    }

    companion object {
        const val RETRY_MS = 1_000L
        private const val UNVALIDATED_RETRY_MS = 5_000L
        private const val UNDERLAY_OUTAGE_GRACE_MS = 2_000L
        private const val UID_BLOCKED_GRACE_MS = 30_000L
        private const val EXISTING_PATH_CHECK_MS = 2_000L
    }
}
