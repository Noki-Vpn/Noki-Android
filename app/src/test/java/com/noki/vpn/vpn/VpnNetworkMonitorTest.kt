package com.noki.vpn.vpn

import android.net.Network
import com.noki.vpn.data.EndpointRankingPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class VpnNetworkMonitorTest {
    @Test fun failedDefaultSubscriptionRetriesIndependentlyAndStops() {
        val scheduler = RecordingScheduler()
        var attempts = 0
        var refreshes = 0
        var closed = 0
        val registration = VpnNetworkMonitor.registerDefaultWithRetry(scheduler, { refreshes++ }) {
            if (++attempts < 3) null else AutoCloseable { closed++ }
        }
        repeat(4) { scheduler.runPending() }
        assertEquals(3, attempts)
        assertEquals(2, refreshes)
        assertEquals(listOf(1000L, 2000L), scheduler.scheduledDelays)
        registration.close()
        registration.close()
        assertEquals(1, closed)

        val failed = VpnNetworkMonitor.registerDefaultWithRetry(scheduler, { refreshes++ }) {
            attempts++
            null
        }
        val queued = scheduler.takePending().single()
        failed.close()
        queued()
        assertEquals(4, attempts)
        assertEquals(2, refreshes)
    }

    @Test
    fun `successful registration emits initial absence without an Android callback`() {
        val scheduler = RecordingScheduler()
        val emitted = mutableListOf<UnderlyingNetworkAvailability>()
        val monitor = VpnNetworkMonitor(source = { UnderlyingNetworkObservation(UnderlyingNetworkAvailability.None) },
            scheduler = scheduler, debounceMillis = 25L, register = { AutoCloseable {} })
        monitor.start { emitted += it.availability }
        scheduler.runPending()
        assertEquals(listOf(UnderlyingNetworkAvailability.None), emitted)
        monitor.stop()
    }

    @Test
    fun `wake refresh reads immediately and cancels the older debounce`() {
        val scheduler = RecordingScheduler()
        var callback: ((Network?) -> Unit)? = null
        val emitted = mutableListOf<UnderlyingNetworkObservation<UnderlyingNetworkSnapshot>>()
        val monitor = VpnNetworkMonitor(
            source = { observation(UnderlyingNetworkAvailability.Validated, "awake") },
            scheduler = scheduler, debounceMillis = 25L,
            register = { callback = it; AutoCloseable {} },
        )
        monitor.start(onObservation = emitted::add)
        callback?.invoke(null)
        monitor.refresh()
        assertEquals(listOf("awake"), emitted.map { it.candidate?.signature })
        scheduler.runPending()
        assertEquals(1, emitted.size)
        monitor.stop()
        monitor.refresh()
        assertEquals(1, emitted.size)
    }

    @Test
    fun `network events coalesce to one latest immutable snapshot and stop cancels ownership`() {
        val scheduler = RecordingScheduler()
        var registeredCallback: ((Network?) -> Unit)? = null
        var registrationClosed = false
        var snapshot = snapshot(signature = "wifi-old")
        val emitted = mutableListOf<UnderlyingNetworkObservation<UnderlyingNetworkSnapshot>>()
        val monitor = VpnNetworkMonitor(
            source = { observation(UnderlyingNetworkAvailability.Validated, snapshot.signature) },
            scheduler = scheduler,
            debounceMillis = 25L,
            register = { callback ->
                registeredCallback = callback
                AutoCloseable { registrationClosed = true }
            },
        )

        monitor.start(onObservation = emitted::add)
        registeredCallback?.invoke(null)
        snapshot = snapshot(signature = "wifi-new")
        repeat(30) { registeredCallback?.invoke(null) }
        assertEquals(1, scheduler.scheduleCount)
        scheduler.runPending()

        assertEquals(listOf("wifi-new"), emitted.mapNotNull { it.candidate?.signature })

        registeredCallback?.invoke(null)
        monitor.stop()
        scheduler.runPending()

        assertEquals(1, emitted.size)
        assertTrue(registrationClosed)
    }

    @Test
    fun `unvalidated network is rechecked until validated without another Android callback`() {
        val scheduler = RecordingScheduler()
        var registeredCallback: ((Network?) -> Unit)? = null
        val observations = ArrayDeque(
            listOf(
                observation(UnderlyingNetworkAvailability.Unvalidated, "cell-pending"),
                observation(UnderlyingNetworkAvailability.Validated, "cell-ready"),
            ),
        )
        val emitted = mutableListOf<UnderlyingNetworkObservation<UnderlyingNetworkSnapshot>>()
        val monitor = VpnNetworkMonitor(
            source = { observations.removeFirst() },
            scheduler = scheduler,
            debounceMillis = 25L,
            register = { callback ->
                registeredCallback = callback
                AutoCloseable { }
            },
        )

        monitor.start(onObservation = emitted::add)
        registeredCallback?.invoke(null)
        scheduler.runPending()
        assertEquals(listOf(UnderlyingNetworkAvailability.Unvalidated), emitted.map { it.availability })
        assertEquals(listOf(1_000L), scheduler.scheduledDelays)

        scheduler.runPending()

        assertEquals(
            listOf(UnderlyingNetworkAvailability.Unvalidated, UnderlyingNetworkAvailability.Validated),
            emitted.map { it.availability },
        )
        assertEquals("cell-ready", emitted.last().candidate?.signature)
    }

    @Test
    fun `a missing network is rechecked even when Android misses the return callback`() {
        val scheduler = RecordingScheduler()
        var online = false
        val emitted = mutableListOf<UnderlyingNetworkAvailability>()
        val monitor = VpnNetworkMonitor(
            source = {
                if (online) observation(UnderlyingNetworkAvailability.Validated, "cell")
                else UnderlyingNetworkObservation(UnderlyingNetworkAvailability.None)
            },
            scheduler = scheduler, debounceMillis = 25L, register = { AutoCloseable {} },
        )
        monitor.start { emitted += it.availability }
        monitor.refresh()
        online = true
        scheduler.runPending()
        scheduler.runPending()
        assertEquals(listOf(UnderlyingNetworkAvailability.None, UnderlyingNetworkAvailability.Validated), emitted)
        assertEquals(listOf(1_000L), scheduler.scheduledDelays)
        monitor.stop()
    }

    @Test
    fun `UID block renewals stop after two attempts until wake and stop cancels the next attempt`() {
        val scheduler = RecordingScheduler()
        var registrations = 0
        var closed = 0
        val monitor = VpnNetworkMonitor(
            source = { UnderlyingNetworkObservation(UnderlyingNetworkAvailability.Blocked) },
            scheduler = scheduler, debounceMillis = 25L,
            register = { registrations++; AutoCloseable { closed++ } },
        )
        monitor.start { assertEquals(UnderlyingNetworkAvailability.Blocked, it.availability) }
        monitor.refresh()
        repeat(5) { scheduler.runPending() }
        assertEquals(listOf(1_000L, 4_000L), scheduler.scheduledDelays)
        assertEquals(3, registrations)
        assertEquals(2, closed)
        monitor.refresh()
        scheduler.runPending()
        assertEquals(3, registrations)
        monitor.refresh(afterWake = true)
        monitor.refresh(afterWake = true)
        scheduler.runPending()
        assertEquals(4, registrations)
        monitor.stop()
        scheduler.runPending()
        assertEquals(4, registrations)
        assertEquals(4, closed)
    }

    @Test
    fun `a dequeued block recheck cannot replace the next monitor registration`() {
        val scheduler = RecordingScheduler()
        var registrations = 0
        var closed = 0
        val monitor = VpnNetworkMonitor(
            source = { UnderlyingNetworkObservation(UnderlyingNetworkAvailability.Blocked) },
            scheduler = scheduler, debounceMillis = 25L,
            register = { registrations++; AutoCloseable { closed++ } },
        )
        monitor.start { }
        monitor.refresh()
        val obsolete = scheduler.takePending().single()
        monitor.start { }
        monitor.refresh()
        obsolete()
        assertEquals(2, registrations)
        assertEquals(1, closed)
        scheduler.runPending()
        assertEquals(3, registrations)
        monitor.stop()
        assertEquals(3, closed)
    }

    @Test
    fun `a failed UID block renewal uses the normal callback registration retry`() {
        val scheduler = RecordingScheduler()
        var registrations = 0
        var closed = 0
        val emitted = mutableListOf<UnderlyingNetworkAvailability>()
        val monitor = VpnNetworkMonitor(
            source = {
                if (registrations < 3) UnderlyingNetworkObservation(UnderlyingNetworkAvailability.Blocked)
                else observation(UnderlyingNetworkAvailability.Validated, "cell")
            },
            scheduler = scheduler, debounceMillis = 25L,
            register = { if (++registrations == 2) null else AutoCloseable { closed++ } },
        )
        monitor.start { emitted += it.availability }
        monitor.refresh()
        scheduler.runPending()
        assertEquals(2, registrations)
        assertEquals(UnderlyingNetworkAvailability.Blocked, emitted.last())
        scheduler.runPending()
        scheduler.runPending()
        assertEquals(3, registrations)
        assertEquals(UnderlyingNetworkAvailability.Validated, emitted.last())
        monitor.stop()
        assertEquals(2, closed)
    }

    @Test
    fun `registration failure samples the network and retries until registered or stopped`() {
        val scheduler = RecordingScheduler()
        var registrations = 0
        var closed = 0
        var online = false
        val observed = mutableListOf<UnderlyingNetworkAvailability>()
        val monitor = VpnNetworkMonitor(
            source = {
                if (online) observation(UnderlyingNetworkAvailability.Validated, "cell")
                else UnderlyingNetworkObservation(UnderlyingNetworkAvailability.None)
            },
            scheduler = scheduler,
            debounceMillis = 25L,
            register = { if (++registrations == 3) AutoCloseable { closed++ } else null },
        )
        monitor.start { observed += it.availability }
        scheduler.runPending()
        assertEquals(2, registrations)
        assertEquals(listOf(UnderlyingNetworkAvailability.None), observed)
        online = true
        scheduler.runPending()
        assertEquals(3, registrations)
        assertEquals(UnderlyingNetworkAvailability.Validated, observed.last())
        val before = observed.size
        scheduler.runPending()
        assertEquals(before, observed.size)
        monitor.stop()
        assertEquals(1, closed)
        monitor.start { error("stale registration") }
        monitor.stop()
        scheduler.runPending()
        assertEquals(4, registrations)
    }

    @Test
    fun `validation recheck backs off and stop cancels it`() {
        val scheduler = RecordingScheduler()
        var registeredCallback: ((Network?) -> Unit)? = null
        val monitor = VpnNetworkMonitor(
            source = { observation(UnderlyingNetworkAvailability.Unvalidated, "cell-pending") },
            scheduler = scheduler,
            debounceMillis = 25L,
            register = { callback ->
                registeredCallback = callback
                AutoCloseable { }
            },
        )

        monitor.start { }
        registeredCallback?.invoke(null)
        repeat(6) { scheduler.runPending() }

        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 15_000L, 15_000L), scheduler.scheduledDelays)

        monitor.stop()
        scheduler.runPending()
        assertEquals(6, scheduler.scheduledDelays.size)
    }

    @Test
    fun `callback released after stop does not read emit or reschedule`() {
        val scheduler = RecordingScheduler()
        var registeredCallback: ((Network?) -> Unit)? = null
        val sourceReads = AtomicInteger()
        val emitted = mutableListOf<UnderlyingNetworkObservation<UnderlyingNetworkSnapshot>>()
        val monitor = VpnNetworkMonitor(
            source = {
                sourceReads.incrementAndGet()
                observation(UnderlyingNetworkAvailability.Unvalidated, "cell-pending")
            },
            scheduler = scheduler,
            debounceMillis = 25L,
            register = { callback ->
                registeredCallback = callback
                AutoCloseable { }
            },
        )
        val callbackPaused = CountDownLatch(1)
        val releaseCallback = CountDownLatch(1)

        monitor.start(onObservation = emitted::add)
        val callbackThread = Thread {
            callbackPaused.countDown()
            releaseCallback.await()
            requireNotNull(registeredCallback).invoke(null)
        }
        callbackThread.start()
        assertTrue(callbackPaused.await(1, TimeUnit.SECONDS))

        monitor.stop()
        releaseCallback.countDown()
        callbackThread.join(1_000L)
        assertTrue(!callbackThread.isAlive)
        scheduler.runPending()

        assertEquals(0, sourceReads.get())
        assertEquals(emptyList<UnderlyingNetworkObservation<UnderlyingNetworkSnapshot>>(), emitted)
        assertEquals(1, scheduler.scheduleCount) // only the cancelled initial sample
    }

    @Test
    fun `stop invalidates an observation already blocked in the source`() {
        val scheduler = RecordingScheduler()
        var registeredCallback: ((Network?) -> Unit)? = null
        val sourceStarted = CountDownLatch(1)
        val releaseSource = CountDownLatch(1)
        val stopStarted = CountDownLatch(1)
        val stopReturned = CountDownLatch(1)
        val emitted = mutableListOf<UnderlyingNetworkObservation<UnderlyingNetworkSnapshot>>()
        val monitor = VpnNetworkMonitor(
            source = {
                sourceStarted.countDown()
                releaseSource.await()
                observation(UnderlyingNetworkAvailability.Unvalidated, "cell-stale")
            },
            scheduler = scheduler,
            debounceMillis = 25L,
            register = { callback ->
                registeredCallback = callback
                AutoCloseable { }
            },
        )

        monitor.start(onObservation = emitted::add)
        registeredCallback?.invoke(null)
        val observationThread = Thread { scheduler.runPending() }
        observationThread.start()
        assertTrue(sourceStarted.await(1, TimeUnit.SECONDS))

        val stopThread = Thread {
            stopStarted.countDown()
            monitor.stop()
            stopReturned.countDown()
        }
        stopThread.start()
        assertTrue(stopStarted.await(1, TimeUnit.SECONDS))
        val returnedBeforeSourceFinished = stopReturned.await(100, TimeUnit.MILLISECONDS)

        releaseSource.countDown()
        observationThread.join(1_000L)
        stopThread.join(1_000L)

        assertTrue(!returnedBeforeSourceFinished)
        assertTrue(!observationThread.isAlive)
        assertTrue(!stopThread.isAlive)
        assertEquals(emptyList<UnderlyingNetworkObservation<UnderlyingNetworkSnapshot>>(), emitted)
        scheduler.runPending()
        assertEquals(1, scheduler.scheduleCount)
    }

    private fun snapshot(signature: String) = UnderlyingNetworkSnapshot(
        kind = EndpointRankingPolicy.NetworkKind.WIFI,
        signature = signature,
        vpnShouldBeMetered = false,
        details = signature,
    )

    private fun observation(
        availability: UnderlyingNetworkAvailability,
        signature: String,
    ) = UnderlyingNetworkObservation(
        availability = availability,
        candidate = snapshot(signature),
    )
}

private class RecordingScheduler : DelayedTaskScheduler {
    private val pending = mutableMapOf<Any, () -> Unit>()
    val scheduledDelays = mutableListOf<Long>()
    var scheduleCount = 0

    override fun schedule(owner: Any, delayMillis: Long, task: () -> Unit) {
        scheduleCount += 1
        pending[owner] = task
        if (delayMillis != 25L) scheduledDelays += delayMillis
    }

    override fun cancel(owner: Any) {
        pending.remove(owner)
    }

    fun takePending(): List<() -> Unit> {
        val tasks = pending.values.toList()
        pending.clear()
        return tasks
    }

    fun runPending() = takePending().forEach { it() }
}
