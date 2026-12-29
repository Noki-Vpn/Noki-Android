package com.noki.vpn.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.util.IdentityHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal class VpnNetworkMonitor private constructor(
    private val source: () -> UnderlyingNetworkObservation<UnderlyingNetworkSnapshot>,
    private val scheduler: DelayedTaskScheduler,
    private val debounceMillis: Long,
    private val trackedNetworks: AndroidUnderlyingNetworkSource?,
    private val register: ((NetworkEvent) -> Unit) -> AutoCloseable?,
) {
    constructor(
        source: () -> UnderlyingNetworkObservation<UnderlyingNetworkSnapshot>,
        scheduler: DelayedTaskScheduler,
        debounceMillis: Long,
        register: ((Network?) -> Unit) -> AutoCloseable?,
    ) : this(source, scheduler, debounceMillis, null, { onEvent ->
        register { lost -> onEvent(if (lost == null) NetworkEvent.Changed else NetworkEvent.Lost(lost)) }
    })

    private sealed interface NetworkEvent {
        data object Changed : NetworkEvent
        data class Available(val network: Network) : NetworkEvent
        data class Lost(val network: Network) : NetworkEvent
        data class Blocked(val network: Network, val blocked: Boolean) : NetworkEvent
    }

    private val lifecycleLock = ReentrantLock()
    private val callbacksIdle = lifecycleLock.newCondition()
    private val debounceOwner = Any()
    private val registrationRetryOwner = Any()
    private val validationRecheckOwner = Any()
    private val callbackDepthByThread = IdentityHashMap<Thread, Int>()
    private var registration: AutoCloseable? = null
    private var listener: ((UnderlyingNetworkObservation<UnderlyingNetworkSnapshot>) -> Unit)? = null
    private var lossListener: ((Network) -> Unit)? = null
    private var validationRecheckAttempt = 0
    private var blockedRecheckAttempt = 0
    private var blockedRecheckOwner: Any? = null
    private var snapshotPending = false
    private var nextEpoch = 0L
    private var startedEpoch = 0L
    private var activeCallbacks = 0

    val registrationEpoch: Long? get() = lifecycleLock.withLock { startedEpoch.takeIf { it != 0L } }
    val isStarted: Boolean get() = registrationEpoch != null

    fun start(
        onNetworkLost: (Network) -> Unit = {},
        onObservation: (UnderlyingNetworkObservation<UnderlyingNetworkSnapshot>) -> Unit,
    ) {
        stop()
        val epoch = lifecycleLock.withLock {
            listener = onObservation
            lossListener = onNetworkLost
            validationRecheckAttempt = 0
            advanceEpoch()
        }
        registerCallback(epoch, attempt = 0)
        // A successful registration may have no matching networks and therefore no initial callbacks.
        if (lifecycleLock.withLock { isCurrent(epoch) && registration != null }) {
            scheduleSnapshot(epoch, NetworkEvent.Changed, onNetworkLost)
        }
    }

    private fun advanceEpoch(): Long {
        nextEpoch = if (nextEpoch == Long.MAX_VALUE) 1L else nextEpoch + 1L
        startedEpoch = nextEpoch
        return startedEpoch
    }

    private fun registerCallback(epoch: Long, attempt: Int) {
        val onNetworkLost = lifecycleLock.withLock { lossListener?.takeIf { isCurrent(epoch) } } ?: return
        val newRegistration = register { event -> scheduleSnapshot(epoch, event, onNetworkLost) }
        val staleRegistration = lifecycleLock.withLock {
            if (isCurrent(epoch)) {
                registration = newRegistration
                if (newRegistration == null) {
                    scheduler.schedule(registrationRetryOwner, validationRecheckDelayMillis(attempt)) {
                        if (!beginCallback(epoch)) return@schedule
                        try {
                            registerCallback(epoch, attempt + 1)
                            emitCurrentObservation(epoch)
                        } finally {
                            endCallback()
                        }
                    }
                }
                null
            } else {
                newRegistration
            }
        }
        staleRegistration?.close()
    }

    fun stop() {
        val activeRegistration = lifecycleLock.withLock {
            startedEpoch = 0L
            val currentRegistration = registration
            registration = null
            listener = null
            lossListener = null
            validationRecheckAttempt = 0
            cancelBlockedRecheck()
            snapshotPending = false
            trackedNetworks?.clearTrackedNetworks()
            scheduler.cancel(debounceOwner)
            scheduler.cancel(registrationRetryOwner)
            scheduler.cancel(validationRecheckOwner)
            currentRegistration
        }
        activeRegistration?.close()
        awaitOtherCallbacks()
    }

    fun refresh(afterWake: Boolean = false) {
        val epoch = lifecycleLock.withLock {
            if (startedEpoch == 0L) return
            // Screen/idle exit can follow a long sleep with an old or exhausted recheck.
            if (afterWake && blockedRecheckAttempt > 0) cancelBlockedRecheck()
            snapshotPending = false
            scheduler.cancel(debounceOwner)
            scheduler.cancel(validationRecheckOwner)
            startedEpoch
        }
        emitCurrentObservation(epoch)
    }

    private fun scheduleSnapshot(epoch: Long, event: NetworkEvent, onNetworkLost: (Network) -> Unit) {
        if (!beginCallback(epoch)) return
        try {
            val shouldSchedule = lifecycleLock.withLock {
                if (!isCurrent(epoch)) return@withLock false
                when (event) {
                    NetworkEvent.Changed -> true
                    is NetworkEvent.Available -> {
                        trackedNetworks?.trackNetwork(event.network)
                        true
                    }
                    is NetworkEvent.Lost -> {
                        trackedNetworks?.untrackNetwork(event.network)
                        true
                    }
                    is NetworkEvent.Blocked -> {
                        val changed = trackedNetworks?.updateBlockedStatus(event.network, event.blocked) == true
                        if (changed && !event.blocked) cancelBlockedRecheck()
                        changed
                    }
                }
            }
            if (!shouldSchedule) return
            if (event is NetworkEvent.Lost) onNetworkLost(event.network)
            lifecycleLock.withLock {
                if (!isCurrent(epoch)) return@withLock
                validationRecheckAttempt = 0
                scheduler.cancel(validationRecheckOwner)
                // Read the latest state at the first event's deadline even under a callback storm.
                val unblocked = event is NetworkEvent.Blocked && !event.blocked
                if (snapshotPending && !unblocked) return@withLock
                snapshotPending = true
                scheduler.schedule(debounceOwner, if (unblocked) 0L else debounceMillis) {
                    lifecycleLock.withLock {
                        if (isCurrent(epoch)) snapshotPending = false
                    }
                    emitCurrentObservation(epoch)
                }
            }
        } finally {
            endCallback()
        }
    }

    private fun emitCurrentObservation(epoch: Long) {
        if (!beginCallback(epoch)) return
        try {
            val observation = source()
            val currentListener = lifecycleLock.withLock {
                listener.takeIf { isCurrent(epoch) }
            } ?: return
            currentListener(observation)

            lifecycleLock.withLock {
                if (!isCurrent(epoch)) return@withLock
                if (observation.availability == UnderlyingNetworkAvailability.Blocked) {
                    scheduleBlockedRecheck(epoch)
                } else {
                    cancelBlockedRecheck()
                }
                if (observation.availability == UnderlyingNetworkAvailability.Unvalidated ||
                    observation.availability == UnderlyingNetworkAvailability.None
                ) {
                    val delay = validationRecheckDelayMillis(validationRecheckAttempt++)
                    scheduler.schedule(validationRecheckOwner, delay) {
                        emitCurrentObservation(epoch)
                    }
                } else {
                    validationRecheckAttempt = 0
                    scheduler.cancel(validationRecheckOwner)
                }
            }
        } finally {
            endCallback()
        }
    }

    private fun cancelBlockedRecheck() {
        blockedRecheckOwner?.let(scheduler::cancel)
        blockedRecheckAttempt = 0
        blockedRecheckOwner = null
    }

    // A snapshot can only repeat a cached UID block. A fresh registration asks Android
    // for the initial blocked status again. Keep the block until Android says otherwise.
    private fun scheduleBlockedRecheck(epoch: Long) {
        if (registration == null || blockedRecheckOwner != null || blockedRecheckAttempt >= 2) return
        val owner = Any()
        blockedRecheckOwner = owner
        scheduler.schedule(owner, if (blockedRecheckAttempt == 0) 1_000L else 4_000L) {
            if (!beginCallback(epoch)) return@schedule
            try {
                val blocked = source().availability == UnderlyingNetworkAvailability.Blocked
                val next = lifecycleLock.withLock {
                    if (!isCurrent(epoch) || blockedRecheckOwner !== owner) return@schedule
                    blockedRecheckOwner = null
                    if (!blocked) return@withLock null
                    val old = registration ?: return@schedule
                    blockedRecheckAttempt++
                    registration = null
                    trackedNetworks?.clearTrackedNetworks()
                    snapshotPending = false
                    scheduler.cancel(debounceOwner)
                    scheduler.cancel(validationRecheckOwner)
                    advanceEpoch() to old
                }
                if (next == null) {
                    emitCurrentObservation(epoch)
                } else {
                    val (renewedEpoch, previous) = next
                    previous.close()
                    registerCallback(renewedEpoch, attempt = 0)
                    emitCurrentObservation(renewedEpoch)
                }
            } finally {
                endCallback()
            }
        }
    }

    private fun beginCallback(epoch: Long): Boolean = lifecycleLock.withLock {
        if (!isCurrent(epoch)) return@withLock false
        val thread = Thread.currentThread()
        activeCallbacks += 1
        callbackDepthByThread[thread] = (callbackDepthByThread[thread] ?: 0) + 1
        true
    }

    private fun endCallback() {
        lifecycleLock.withLock {
            val thread = Thread.currentThread()
            val depth = checkNotNull(callbackDepthByThread[thread]) - 1
            if (depth == 0) {
                callbackDepthByThread.remove(thread)
            } else {
                callbackDepthByThread[thread] = depth
            }
            activeCallbacks -= 1
            callbacksIdle.signalAll()
        }
    }

    private fun awaitOtherCallbacks() {
        lifecycleLock.withLock {
            val currentThreadDepth = callbackDepthByThread[Thread.currentThread()] ?: 0
            while (activeCallbacks > currentThreadDepth) {
                callbacksIdle.awaitUninterruptibly()
            }
        }
    }

    private fun isCurrent(epoch: Long): Boolean = startedEpoch == epoch && epoch != 0L

    companion object {
        internal fun validationRecheckDelayMillis(attempt: Int): Long = when (attempt) {
            0 -> 1_000L
            1 -> 2_000L
            2 -> 4_000L
            3 -> 8_000L
            else -> 15_000L
        }

        fun android(
            context: Context,
            source: AndroidUnderlyingNetworkSource,
            scheduler: DelayedTaskScheduler,
            debounceMillis: Long,
        ): VpnNetworkMonitor {
            val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            return VpnNetworkMonitor(
                source = source::currentObservation,
                scheduler = scheduler,
                debounceMillis = debounceMillis,
                trackedNetworks = source,
                register = { onChanged -> manager?.registerChangeCallback(scheduler, onChanged) },
            )
        }

        internal class DefaultNetworkCallback(private val onChange: () -> Unit) : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = onChange()
            override fun onLost(network: Network) = onChange()
        }

        // A failed default subscription must not tear down the physical callback or
        // forget UID blocks. Retry only the missing subscription, then poll sparingly.
        internal fun registerDefaultWithRetry(
            scheduler: DelayedTaskScheduler, refresh: () -> Unit, register: () -> AutoCloseable?,
        ): AutoCloseable {
            val owner = Any()
            var stopped = false
            var subscription: AutoCloseable? = null
            fun attempt(index: Int) {
                synchronized(owner) {
                    if (stopped || subscription != null) return
                    subscription = register()
                    if (subscription == null) {
                        val delay = if (index < 5) validationRecheckDelayMillis(index) else 60_000L
                        scheduler.schedule(owner, delay) { attempt((index + 1).coerceAtMost(5)) }
                    }
                }
                if (index > 0) refresh()
            }
            attempt(0)
            return AutoCloseable {
                val old = synchronized(owner) {
                    stopped = true
                    scheduler.cancel(owner)
                    subscription.also { subscription = null }
                }
                old?.close()
            }
        }

        private fun ConnectivityManager.registerChangeCallback(
            scheduler: DelayedTaskScheduler, onChanged: (NetworkEvent) -> Unit,
        ): AutoCloseable? {
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = onChanged(NetworkEvent.Available(network))

                override fun onLost(network: Network) = onChanged(NetworkEvent.Lost(network))

                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) =
                    onChanged(NetworkEvent.Changed)

                override fun onCapabilitiesChanged(
                    network: Network,
                    networkCapabilities: NetworkCapabilities,
                ) = onChanged(NetworkEvent.Changed)

                override fun onBlockedStatusChanged(network: Network, blocked: Boolean) =
                    onChanged(NetworkEvent.Blocked(network, blocked))
            }
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            return runCatching {
                registerNetworkCallback(request, callback)
                // The physical callback reports membership and properties, not all changes of the OS default.
                // The default callback is a refresh trigger only; its VPN/default loss is not a physical loss.
                val defaultCallback = DefaultNetworkCallback { onChanged(NetworkEvent.Changed) }
                val defaults = registerDefaultWithRetry(scheduler, { onChanged(NetworkEvent.Changed) }) {
                    runCatching {
                        registerDefaultNetworkCallback(defaultCallback)
                        AutoCloseable { runCatching { unregisterNetworkCallback(defaultCallback) } }
                    }.onFailure { SafeLog.w("NokiVpnNetworkMonitor", "Failed to register default network callback", it) }
                        .getOrNull()
                }
                AutoCloseable {
                    defaults.close()
                    runCatching { unregisterNetworkCallback(callback) }
                }
            }.onFailure { error ->
                SafeLog.w("NokiVpnNetworkMonitor", "Failed to register network change callback", error)
            }.getOrNull()
        }
    }
}
