package com.noki.vpn.vpn

import com.noki.vpn.data.DefaultStoredSettingsFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnWatchdogControllerTest {
    @Test
    fun `interactive checks rotate all targets and confirm a stall even after screen off`() {
        val scheduler = WatchdogScheduler()
        var now = 0L
        val batches = mutableListOf<List<VpnProbePlanPolicy.ProbeTarget>>()
        val controller = VpnWatchdogController(scheduler, { now }, { _, _, targets ->
            batches += targets
            CancelableTask {}
        }, { false })
        val owner = watchdogOwner(1L)
        controller.start(owner, DefaultStoredSettingsFactory.create(), initialVpnEvidence = true)
        now = 5_000L
        controller.setScreenOn(true)
        assertEquals(15_000L, scheduler.nextDelayMillis())
        val all = VpnProbePlanPolicy.connectedTargets(false)
        repeat(3) { index ->
            now += checkNotNull(scheduler.nextDelayMillis())
            scheduler.runPending()
            assertEquals(listOf(all[index]), batches.last())
            if (index < 2) assertEquals(WatchdogProbeOutcome.Healthy, controller.completeProbe(owner, 10L))
        }
        assertEquals(60_000L, now)
        assertEquals(all, batches.flatten())
        assertEquals(WatchdogProbeOutcome.Unhealthy(WatchdogAction.None), controller.completeProbe(owner, null))
        controller.setScreenOn(false)
        assertEquals(2_000L, scheduler.nextDelayMillis())
        now += 2_000L
        scheduler.runPending()
        assertEquals(all, batches.last())
        assertEquals(WatchdogProbeOutcome.Healthy, controller.completeProbe(owner, 50L))
        assertEquals(60_000L, scheduler.nextDelayMillis())
    }

    @Test
    fun `temporarily refused check retries once without spending recovery budget or polling offline`() {
        val scheduler = WatchdogScheduler()
        var now = 0L
        var launches = 0
        val controller = VpnWatchdogController(scheduler, { now }, { _, _, _ ->
            if (++launches <= 2) null else CancelableTask {}
        }, { false })
        val owner = watchdogOwner(2L)
        controller.start(owner, DefaultStoredSettingsFactory.create(), initialVpnEvidence = true)
        now = 60_000L
        scheduler.runPending()
        assertEquals(2_000L, scheduler.nextDelayMillis())
        now += 2_000L
        scheduler.runPending()
        assertEquals(60_000L, scheduler.nextDelayMillis())
        assertEquals(WatchdogAction.None, failedProbe(controller, owner))
    }

    @Test
    fun `a busy transition cannot postpone failure confirmation by a full minute`() {
        val scheduler = WatchdogScheduler()
        var launches = 0
        val controller = VpnWatchdogController(scheduler, { 0L }, { _, _, _ ->
            if (++launches == 2) null else CancelableTask {}
        }, { false })
        val owner = watchdogOwner(4L)
        controller.start(owner, DefaultStoredSettingsFactory.create(), initialVpnEvidence = true)
        assertEquals(WatchdogAction.None, failedProbe(controller, owner))
        scheduler.runPending()
        assertEquals(2_000L, scheduler.nextDelayMillis())
        scheduler.runPending()
        assertEquals(WatchdogProbeOutcome.Unhealthy(WatchdogAction.Refresh), controller.completeProbe(owner, null))
    }

    @Test
    fun `busy measurement neither consumes nor clears a real failure`() {
        val scheduler = WatchdogScheduler()
        val controller = VpnWatchdogController(scheduler, { 0L }, { _, _, _ -> CancelableTask {} }, { false })
        val owner = watchdogOwner(5L)
        controller.start(owner, DefaultStoredSettingsFactory.create(), initialVpnEvidence = true)
        assertEquals(WatchdogAction.None, failedProbe(controller, owner))
        scheduler.runPending()
        assertEquals(WatchdogProbeOutcome.Ignored, controller.completeProbe(owner, null, measurementBusy = true))
        assertEquals(2_000L, scheduler.nextDelayMillis())
        scheduler.runPending()
        assertEquals(WatchdogProbeOutcome.Unhealthy(WatchdogAction.Refresh), controller.completeProbe(owner, null))
    }

    @Test
    fun `probe overtaken by a transition is retried without accepting a stale result`() {
        val scheduler = WatchdogScheduler()
        val controller = VpnWatchdogController(scheduler, { 0L }, { _, _, _ -> CancelableTask {} }, { false })
        val owner = watchdogOwner(3L)
        controller.start(owner, DefaultStoredSettingsFactory.create(), initialVpnEvidence = true)
        controller.forceProbe()
        controller.discardProbe(owner)
        assertEquals(2_000L, scheduler.nextDelayMillis())
        scheduler.runPending()
        assertEquals(WatchdogProbeOutcome.Ignored, controller.completeProbe(owner, null))
        assertEquals(WatchdogProbeOutcome.Healthy, controller.completeProbe(checkNotNull(controller.currentOwner()), 10L))
    }

    @Test
    fun `background probe repeats one minute after success and confirms a failure in two seconds`() {
        var now = 0L
        val scheduler = WatchdogScheduler()
        var probes = 0
        val owner = watchdogOwner(10L)
        val controller = VpnWatchdogController(scheduler, { now }, { _, _, _ ->
            probes++
            CancelableTask {}
        }, { false })
        controller.start(owner, DefaultStoredSettingsFactory.create(), initialVpnEvidence = true)
        now = 60_000L
        scheduler.runPending()
        assertEquals(1, probes)
        now += 450
        assertEquals(WatchdogProbeOutcome.Healthy, controller.completeProbe(owner, 450L))
        now += checkNotNull(scheduler.nextDelayMillis())
        scheduler.runPending()
        assertEquals(2, probes)
        assertEquals(WatchdogProbeOutcome.Unhealthy(WatchdogAction.None), controller.completeProbe(owner, null))
        assertEquals(2_000L, scheduler.nextDelayMillis())
        now += 2_000
        scheduler.runPending()
        assertEquals(3, probes)
        assertEquals(WatchdogProbeOutcome.Unhealthy(WatchdogAction.Refresh), controller.completeProbe(owner, null))
    }

    @Test
    fun `sleep during a probe keeps one check in flight and releases its lease on replacement`() {
        var now = 0L
        val scheduler = WatchdogScheduler()
        val overdue = mutableListOf<Long>()
        var probes = 0
        var releases = 0
        val controller = VpnWatchdogController(
            scheduler, { now }, { _, _, _ -> probes++; CancelableTask {} }, { false },
            onOverdueProbe = { late -> overdue.add(late); CancelableTask { releases++ } },
        )
        val owner = watchdogOwner(10L)
        val settings = DefaultStoredSettingsFactory.create()
        controller.start(owner, settings, initialVpnEvidence = true)
        now = 60_000L
        scheduler.runPending()
        assertTrue(overdue.isEmpty())
        now += 360_000L
        scheduler.runPending()
        assertEquals(1, probes)
        assertEquals(listOf(300_000L), overdue)
        assertEquals(WatchdogAction.None, failedProbe(controller, owner))
        assertEquals(0, releases)
        controller.start(watchdogOwner(11L), settings, initialVpnEvidence = true)
        assertEquals(1, releases)
        assertEquals(WatchdogProbeOutcome.Ignored, controller.completeProbe(owner, 1))
        controller.stop(null)
        assertEquals(1, releases)
    }

    @Test
    fun `overdue probe hands its bounded lease to recovery until the transition completes`() {
        var now = 0L
        val scheduler = WatchdogScheduler()
        var releases = 0
        val controller = VpnWatchdogController(
            scheduler, { now }, { _, _, _ -> CancelableTask {} }, { false },
            onOverdueProbe = { CancelableTask { releases++ } },
        )
        val owner = watchdogOwner(10L)
        controller.start(owner, DefaultStoredSettingsFactory.create(), initialVpnEvidence = true)
        now = 360_000L
        scheduler.runPending()
        assertEquals(WatchdogAction.None, failedProbe(controller, owner))
        now += 2_000L
        scheduler.runPending()
        val result = controller.completeProbe(owner, null) as WatchdogProbeOutcome.Unhealthy
        assertEquals(WatchdogAction.Refresh, result.action)
        controller.stop(null)
        assertEquals(0, releases)
        checkNotNull(result.recoveryLease).cancel()
        assertEquals(1, releases)
    }

    @Test
    fun `wake invalidates old probes but does not discard or refresh healthy evidence`() {
        var now = 0L
        var cancelled = 0
        val controller = VpnWatchdogController(
            scheduler = WatchdogScheduler(), nowMillis = { now },
            launchProbe = { _, _, _ -> CancelableTask { cancelled++ } },
            isLockdown = { false }, evidenceFreshMillis = 10_000L,
        )
        val owner = watchdogOwner(1L)
        controller.start(owner, DefaultStoredSettingsFactory.create(), initialVpnEvidence = true)
        controller.forceProbe()
        now = 5_000L
        controller.onWake()
        assertEquals(1, cancelled)
        assertEquals(WatchdogProbeOutcome.Ignored, controller.completeProbe(owner, null))
        assertTrue(controller.hasFreshVpnEvidence())
        now = 10_001L
        assertFalse(controller.hasFreshVpnEvidence())
    }

    @Test
    fun `wake starts fresh failure evidence and preserves recovery budget`() {
        val scheduler = WatchdogScheduler()
        val controller = VpnWatchdogController(
            scheduler, { 1_000L }, { _, _, _ -> CancelableTask {} }, { false },
        )
        repeat(ConnectedWatchdogPolicy.MAX_RECOVERIES_IN_WINDOW) { index ->
            val owner = watchdogOwner(30L + index)
            controller.start(owner, DefaultStoredSettingsFactory.create(), initialVpnEvidence = true)
            assertEquals(WatchdogAction.None, failedProbe(controller, owner))
            controller.onWake()
            val current = checkNotNull(controller.currentOwner())
            assertEquals(WatchdogProbeOutcome.Unhealthy(WatchdogAction.None), controller.completeProbe(current, null))
            scheduler.runPending()
            assertEquals(WatchdogProbeOutcome.Unhealthy(WatchdogAction.Refresh), controller.completeProbe(current, null))
        }
        controller.start(watchdogOwner(40L), DefaultStoredSettingsFactory.create(), initialVpnEvidence = true)
        assertEquals(WatchdogAction.None, failedProbe(controller, checkNotNull(controller.currentOwner())))
        controller.onWake()
        val current = checkNotNull(controller.currentOwner())
        assertEquals(WatchdogProbeOutcome.Unhealthy(WatchdogAction.None), controller.completeProbe(current, null))
        scheduler.runPending()
        assertEquals(WatchdogProbeOutcome.Unhealthy(WatchdogAction.ReleaseOutsideLockdown), controller.completeProbe(current, null))
    }

    @Test
    fun `wake confirmation bypasses healthy throttle once even with synchronous completion`() {
        val scheduler = WatchdogScheduler()
        var launches = 0
        lateinit var controller: VpnWatchdogController
        controller = VpnWatchdogController(scheduler, { 0L }, { owner, _, _ ->
            launches++
            controller.completeProbe(owner, if (launches == 1) null else 25L)
            CancelableTask {}
        }, { false })
        controller.start(watchdogOwner(50L), DefaultStoredSettingsFactory.create(), initialVpnEvidence = true)
        controller.onWake()
        assertEquals(1, launches)
        assertEquals(2_000L, scheduler.nextDelayMillis())
        scheduler.runPending()
        assertEquals(2, launches)
        assertEquals(ConnectedWatchdogPolicy.CHECK_INTERVAL_MS, scheduler.nextDelayMillis())
        scheduler.runPending()
        assertEquals(2, launches)
    }

    @Test
    fun `stop cancels wake confirmation and ignores synchronous late cancellation result`() {
        val scheduler = WatchdogScheduler()
        var launches = 0
        var cancelledResult: WatchdogProbeOutcome? = null
        lateinit var controller: VpnWatchdogController
        controller = VpnWatchdogController(scheduler, { 0L }, { owner, _, _ ->
            launches++
            CancelableTask { cancelledResult = controller.completeProbe(owner, 25L) }
        }, { false })
        val old = watchdogOwner(60L)
        controller.start(old, DefaultStoredSettingsFactory.create(), initialVpnEvidence = false)
        controller.forceProbe()
        controller.onWake()
        assertEquals(WatchdogProbeOutcome.Ignored, cancelledResult)
        val wakeOwner = checkNotNull(controller.currentOwner())
        assertEquals(WatchdogProbeOutcome.Unhealthy(WatchdogAction.None), controller.completeProbe(wakeOwner, null))
        assertEquals(2_000L, scheduler.nextDelayMillis())
        controller.stop(null)
        scheduler.runPending()
        controller.onWake()
        assertEquals(2, launches)
        assertEquals(WatchdogProbeOutcome.Ignored, controller.completeProbe(wakeOwner, 25L))
        assertFalse(controller.hasFreshVpnEvidence())
    }

    @Test
    fun `manual server requests bounded recovery after two failures`() {
        for (lockdown in listOf(false, true)) {
            val controller = VpnWatchdogController(
                scheduler = WatchdogScheduler(), nowMillis = { 1_000L },
                launchProbe = { _, _, _ -> CancelableTask {} }, isLockdown = { lockdown },
            )
            val owner = watchdogOwner(20L)
            val settings = DefaultStoredSettingsFactory.create().let { it.copy(
                userProfile = it.userProfile.copy(serverSelectionMode = com.noki.vpn.data.ServerSelectionMode.SERVER),
            ) }
            controller.start(owner, settings, initialVpnEvidence = false)
            assertEquals(WatchdogAction.None, failedProbe(controller, owner))
            assertEquals(WatchdogAction.Refresh, failedProbe(controller, owner))
            assertEquals(owner, controller.currentOwner())
            controller.forceProbe()
            assertEquals(WatchdogProbeOutcome.Healthy, controller.completeProbe(owner, 30L))
        }
    }

    @Test
    fun `network handover cancels old evidence without losing the runtime owner`() {
        var cancelled = 0
        val controller = VpnWatchdogController(
            scheduler = WatchdogScheduler(), nowMillis = { 1_000L },
            launchProbe = { _, _, _ -> CancelableTask { cancelled++ } }, isLockdown = { false },
        )
        val owner = watchdogOwner(7L)
        controller.start(owner, DefaultStoredSettingsFactory.create(), initialVpnEvidence = true)
        controller.forceProbe()
        controller.resetNetworkEvidence()
        assertEquals(1, cancelled)
        val updated = owner.copy(networkRevision = 1L)
        assertEquals(updated, controller.currentOwner())
        assertFalse(controller.accepts(owner))
        assertFalse(controller.hasFreshVpnEvidence())
        assertEquals(WatchdogProbeOutcome.Ignored, controller.completeProbe(owner, null))
        assertEquals(WatchdogAction.None, failedProbe(controller, updated))
        controller.recordEvidence(WatchdogEvidence.VPN_PROBE)
        assertTrue(controller.hasFreshVpnEvidence())
    }

    @Test
    fun `completed recovery decision from the old network cannot replace the rebound runtime`() {
        val controller = VpnWatchdogController(
            scheduler = WatchdogScheduler(), nowMillis = { 1_000L },
            launchProbe = { _, _, _ -> CancelableTask {} }, isLockdown = { false },
        )
        val owner = watchdogOwner(8L)
        controller.start(owner, DefaultStoredSettingsFactory.create(), initialVpnEvidence = true)
        assertEquals(WatchdogAction.None, failedProbe(controller, owner))
        assertEquals(WatchdogAction.Refresh, failedProbe(controller, owner))
        controller.resetNetworkEvidence()
        assertFalse(controller.accepts(owner))
        val current = checkNotNull(controller.currentOwner())
        assertEquals(owner.generationId, current.generationId)
        assertEquals(owner.coreIdentity, current.coreIdentity)
        assertEquals(owner.tunnelIdentity, current.tunnelIdentity)
        assertEquals(WatchdogAction.None, failedProbe(controller, current))
    }

    @Test
    fun `forced and scheduled requests coalesce to one in-flight VPN probe`() {
        var now = 0L
        val scheduler = WatchdogScheduler()
        val launched = mutableListOf<ConnectedWatchdogPolicy.Owner>()
        val controller = VpnWatchdogController(
            scheduler = scheduler,
            nowMillis = { now },
            launchProbe = { owner, _, _ ->
                launched += owner
                CancelableTask {}
            },
            isLockdown = { false },
        )
        val owner = watchdogOwner(core = 1L)
        controller.start(owner, DefaultStoredSettingsFactory.create(), initialVpnEvidence = true)

        now = ConnectedWatchdogPolicy.CHECK_INTERVAL_MS
        scheduler.runPending()
        controller.forceProbe()

        assertEquals(listOf(owner), launched)

        controller.completeProbe(owner, latencyMs = 25L)
        controller.forceProbe()

        assertEquals(listOf(owner, owner), launched)
    }

    @Test
    fun `replacement rejects stale probe completion`() {
        val controller = VpnWatchdogController(
            scheduler = WatchdogScheduler(),
            nowMillis = { 1_000L },
            launchProbe = { _, _, _ -> CancelableTask {} },
            isLockdown = { false },
        )
        val first = watchdogOwner(core = 1L)
        val second = watchdogOwner(core = 2L)
        controller.start(first, DefaultStoredSettingsFactory.create(), initialVpnEvidence = true)
        controller.forceProbe()
        controller.start(second, DefaultStoredSettingsFactory.create(), initialVpnEvidence = true)

        val stale = controller.completeProbe(first, latencyMs = null)

        assertEquals(WatchdogProbeOutcome.Ignored, stale)
    }

    @Test
    fun `UID traffic cannot replace VPN probe evidence`() {
        var now = 1_000L
        val controller = VpnWatchdogController(
            scheduler = WatchdogScheduler(),
            nowMillis = { now },
            launchProbe = { _, _, _ -> CancelableTask {} },
            isLockdown = { false },
            evidenceFreshMillis = 5_000L,
        )
        val owner = watchdogOwner(core = 3L)
        controller.start(owner, DefaultStoredSettingsFactory.create(), initialVpnEvidence = false)

        controller.recordEvidence(WatchdogEvidence.UID_TRAFFIC)
        assertFalse(controller.hasFreshVpnEvidence())

        controller.recordEvidence(WatchdogEvidence.VPN_PROBE)
        assertTrue(controller.hasFreshVpnEvidence())

        now += 5_001L
        assertFalse(controller.hasFreshVpnEvidence())
    }

    @Test
    fun `failed probes on an unvalidated path wait without spending the recovery budget`() {
        val controller = VpnWatchdogController(
            scheduler = WatchdogScheduler(),
            nowMillis = { 1_000L },
            launchProbe = { _, _, _ -> CancelableTask {} },
            isLockdown = { false },
        )
        val owner = watchdogOwner(core = 4L)
        controller.start(owner, DefaultStoredSettingsFactory.create(), initialVpnEvidence = true)
        repeat(ConnectedWatchdogPolicy.MAX_RECOVERIES_IN_WINDOW + 1) {
            assertEquals(WatchdogAction.None, failedProbe(controller, owner))
            controller.forceProbe()
            assertEquals(WatchdogProbeOutcome.Unhealthy(WatchdogAction.WaitForUnderlay),
                controller.completeProbe(owner, latencyMs = null, underlayValidated = false))
        }
        assertEquals(WatchdogAction.None, failedProbe(controller, owner))
        assertEquals(WatchdogAction.Refresh, failedProbe(controller, owner))
    }

    @Test
    fun `recovery budget produces typed lifecycle actions`() {
        var now = 1_000L
        val controller = VpnWatchdogController(
            scheduler = WatchdogScheduler(),
            nowMillis = { now },
            launchProbe = { _, _, _ -> CancelableTask {} },
            isLockdown = { false },
        )
        val owner = watchdogOwner(core = 4L)
        controller.start(owner, DefaultStoredSettingsFactory.create(), initialVpnEvidence = true)

        repeat(ConnectedWatchdogPolicy.MAX_RECOVERIES_IN_WINDOW) {
            assertEquals(WatchdogAction.None, failedProbe(controller, owner))
            assertEquals(WatchdogAction.Refresh, failedProbe(controller, owner))
            now += 1L
            controller.start(owner, DefaultStoredSettingsFactory.create(), initialVpnEvidence = true)
        }

        assertEquals(WatchdogAction.None, failedProbe(controller, owner))
        assertEquals(WatchdogAction.ReleaseOutsideLockdown, failedProbe(controller, owner))
    }

    @Test
    fun `completion without an in-flight probe is rejected`() {
        val controller = VpnWatchdogController(
            scheduler = WatchdogScheduler(),
            nowMillis = { 1_000L },
            launchProbe = { _, _, _ -> CancelableTask {} },
            isLockdown = { false },
        )
        val owner = watchdogOwner(core = 5L)
        controller.start(owner, DefaultStoredSettingsFactory.create(), initialVpnEvidence = true)

        assertEquals(WatchdogProbeOutcome.Ignored, controller.completeProbe(owner, latencyMs = 25L))
    }

    @Test
    fun `probe may complete before launcher returns its cancellation handle`() {
        lateinit var controller: VpnWatchdogController
        lateinit var completion: WatchdogProbeOutcome
        controller = VpnWatchdogController(
            scheduler = WatchdogScheduler(),
            nowMillis = { 1_000L },
            launchProbe = { owner, _, _ ->
                completion = controller.completeProbe(owner, latencyMs = 25L)
                CancelableTask {}
            },
            isLockdown = { false },
        )
        val owner = watchdogOwner(core = 6L)
        controller.start(owner, DefaultStoredSettingsFactory.create(), initialVpnEvidence = true)

        controller.forceProbe()

        assertEquals(WatchdogProbeOutcome.Healthy, completion)
    }

    private fun failedProbe(
        controller: VpnWatchdogController,
        owner: ConnectedWatchdogPolicy.Owner,
    ): WatchdogAction {
        controller.forceProbe()
        return (controller.completeProbe(owner, latencyMs = null) as WatchdogProbeOutcome.Unhealthy).action
    }

    private fun watchdogOwner(core: Long) = ConnectedWatchdogPolicy.Owner(
        generationId = core,
        tunnelIdentity = core.toInt(),
        coreIdentity = core,
    )
}

private class WatchdogScheduler : DelayedTaskScheduler {
    private val pending = mutableMapOf<Any, Pair<Long, () -> Unit>>()

    override fun schedule(owner: Any, delayMillis: Long, task: () -> Unit) {
        pending[owner] = delayMillis to task
    }

    override fun cancel(owner: Any) {
        pending.remove(owner)
    }

    fun runPending() {
        val tasks = pending.values.toList()
        pending.clear()
        tasks.forEach { it.second() }
    }

    fun nextDelayMillis(): Long? = pending.values.singleOrNull()?.first
}
