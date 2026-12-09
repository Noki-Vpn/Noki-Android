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
    private val validationRecheckOwner = Any()
    private val callbackDepthByThread = IdentityHashMap<Thread, Int>()
    private var registration: AutoCloseable? = null
    private var listener: ((UnderlyingNetworkObservation<UnderlyingNetworkSnapshot>) -> Unit)? = null
    private var validationRecheckAttempt = 0
    private var nextEpoch = 0L
    private var startedEpoch = 0L
    private var activeCallbacks = 0

    val isStarted: Boolean get() = lifecycleLock.withLock { startedEpoch != 0L }

    fun start(
        onNetworkLost: (Network) -> Unit = {},
        onObservation: (UnderlyingNetworkObservation<UnderlyingNetworkSnapshot>) -> Unit,
    ) {
        stop()
        val epoch = lifecycleLock.withLock {
            nextEpoch = if (nextEpoch == Long.MAX_VALUE) 1L else nextEpoch + 1L
            startedEpoch = nextEpoch
            listener = onObservation
            validationRecheckAttempt = 0
            startedEpoch
        }
        val newRegistration = register { event -> scheduleSnapshot(epoch, event, onNetworkLost) }
        val staleRegistration = lifecycleLock.withLock {
            if (isCurrent(epoch)) {
                registration = newRegistration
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
            validationRecheckAttempt = 0
            trackedNetworks?.clearTrackedNetworks()
            scheduler.cancel(debounceOwner)
            scheduler.cancel(validationRecheckOwner)
            currentRegistration
        }
        activeRegistration?.close()
        awaitOtherCallbacks()
    }

    fun refresh() {
        val epoch = lifecycleLock.withLock {
            if (startedEpoch == 0L) return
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
                    is NetworkEvent.Blocked -> trackedNetworks?.updateBlockedStatus(event.network, event.blocked) == true
                }
            }
            if (!shouldSchedule) return
            if (event is NetworkEvent.Lost) onNetworkLost(event.network)
            lifecycleLock.withLock {
                if (!isCurrent(epoch)) return@withLock
                validationRecheckAttempt = 0
                scheduler.cancel(validationRecheckOwner)
                scheduler.schedule(debounceOwner, debounceMillis) {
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
                if (observation.availability == UnderlyingNetworkAvailability.Unvalidated) {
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
                register = { onChanged -> manager?.registerChangeCallback(onChanged) },
            )
        }

        private fun ConnectivityManager.registerChangeCallback(onChanged: (NetworkEvent) -> Unit): AutoCloseable? {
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
                AutoCloseable {
                    runCatching { unregisterNetworkCallback(callback) }
                }
            }.onFailure { error ->
                SafeLog.w("NokiVpnNetworkMonitor", "Failed to register network change callback", error)
            }.getOrNull()
        }
    }
}
