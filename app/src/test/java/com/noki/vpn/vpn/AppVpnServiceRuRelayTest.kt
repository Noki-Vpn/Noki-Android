package com.noki.vpn.vpn

import android.os.Looper
import com.noki.vpn.data.BackendApiClient
import com.noki.vpn.data.BackendRuWireGuardSession
import com.noki.vpn.data.SettingsRepository
import com.noki.vpn.data.EndpointSelectionMode
import com.noki.vpn.data.EndpointRankingPolicy
import com.noki.vpn.data.VpnConnectionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf

internal class AppVpnServiceRuRelayTest : AppVpnServiceTestFixture() {
    @Test fun onlyExplicitNativeEntryFailuresClassifyRelayAndExitRetries() {
        assertEquals(VpnCoreIssue.MEASUREMENT_BUSY,
            VpnCoreIssue.fromThrowable(IllegalStateException("measurement is busy")))
        assertEquals(VpnCoreIssue.ENTRY_ROUTE_EXIT_REJECTED,
            VpnCoreIssue.fromThrowable(IllegalStateException("wrapper", IllegalStateException("entry_route_exit_rejected"))))
        assertEquals(VpnCoreIssue.ENTRY_ROUTE_NO_HANDSHAKE,
            VpnCoreIssue.fromThrowable(IllegalStateException("entry_route_no_handshake")))
        assertNull(VpnCoreIssue.fromThrowable(IllegalStateException("untrusted response entry_route_exit_rejected")))
        assertNull(VpnCoreIssue.fromThrowable(IllegalStateException("entry_route_not_confirmed")))
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun coldEntryRouteKeepsLateNativeAckWithinTheSharedStartDeadline() = kotlinx.coroutines.test.runTest {
        val fixture = Fixture(this)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val completed = java.util.concurrent.CountDownLatch(1)
        fixture.entryRouteProbe = VpnReadinessProbe(measure = {
            entered.countDown()
            try {
                check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                VpnProbeResult(9_000L)
            } finally { completed.countDown() }
        }, cancel = { release.countDown() })
        val deadline = android.os.SystemClock.elapsedRealtime() + 30_000L
        val selection = async { fixture.selectEntryRoute("11111111-1111-4111-8111-111111111111", true, deadline) }
        try {
            testScheduler.runCurrent()
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(9_000L))
            testScheduler.advanceTimeBy(9_000L)
            testScheduler.runCurrent()
            assertFalse("Cold enrollment must retain the native third ACK window", selection.isCompleted)
            release.countDown()
            assertTrue(completed.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val wallDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            while (!selection.isCompleted && System.nanoTime() < wallDeadline) {
                testScheduler.runCurrent()
                Thread.yield()
            }
            assertTrue(selection.isCompleted)
            assertEquals(9_000L, selection.await())
            assertEquals(listOf(true), fixture.entryRouteEnrollments)
        } finally { release.countDown(); selection.cancel() }
    }

    @Test
    fun ruStartWithoutAnUnderlayRegistersRecoveryBeforeWaiting() = runBlocking {
        val fixture = Fixture(this)
        fixture.enableRuStartup()
        fixture.orchestrator.updateState(VpnConnectionState.DISCONNECTED)
        fixture.orchestrator.replaceTunnel(null)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.None)
        val callbacks = fixture.recordNetworkRegistrations()

        fixture.startAccount()
        fixture.orchestrator.activeTransitionJob()?.join()

        assertTrue(callbacks.isNotEmpty())
        assertEquals(VpnConnectionState.CONNECTING, fixture.orchestrator.currentState())
        assertEquals(true, fixture.recovery.isParked)
        assertEquals(0, fixture.ruBackendCalls)
    }

    @Test
    fun ruConnectingLossCancelsTheOldAttemptAndKeepsRecoveryOnTheReplacementMonitor() = runBlocking {
        val fixture = Fixture(this)
        fixture.enableRuStartup()
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.orchestrator.updateUnderlay(AndroidUnderlyingNetworkSource(fixture.service).currentSnapshot())
        fixture.orchestrator.updateState(VpnConnectionState.CONNECTING)
        val callbacks = fixture.recordNetworkRegistrations()
        val old = fixture.orchestrator.launchTransition(this, VpnConnectionOperation.CONNECTION,
            onError = { _, error -> throw error }) { awaitCancellation() }
        yield()
        try {
            fixture.observeNetwork(UnderlyingNetworkAvailability.None)
            assertTrue("loss must cancel the startup rather than wait for its probe timeout", old.isCancelled)
            fixture.orchestrator.activeTransitionJob()?.join()
            assertEquals(VpnConnectionState.CONNECTING, fixture.orchestrator.currentState())
            assertEquals(true, fixture.recovery.isParked)
            assertTrue(callbacks.isNotEmpty())
            assertEquals(0, fixture.runtimeRebinds)
            assertEquals(0, fixture.ruBackendCalls)
        } finally {
            old.cancel()
            fixture.orchestrator.activeTransitionJob()?.cancel()
        }
    }

    @Test
    fun ruRegistrationGapIsSampledAndANewerStopRejectsTheOldAvailableCallback() = runBlocking {
        val fixture = Fixture(this)
        fixture.enableRuStartup()
        fixture.orchestrator.updateState(VpnConnectionState.DISCONNECTED)
        fixture.orchestrator.replaceTunnel(null)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        var firstRegistration = true
        val callbacks = fixture.recordNetworkRegistrations {
            if (firstRegistration) {
                firstRegistration = false
                fixture.setNetworkAvailability(UnderlyingNetworkAvailability.None)
            }
        }

        fixture.startAccount()
        yield()
        fixture.orchestrator.activeTransitionJob()?.join()
        assertTrue("initial snapshot must be read after registration", callbacks.isNotEmpty())
        assertEquals(VpnConnectionState.CONNECTING, fixture.orchestrator.currentState())
        assertEquals(true, fixture.recovery.isParked)
        assertEquals(0, fixture.ruBackendCalls)
        val oldAvailableCallback = callbacks.last()

        fixture.stop(17)
        fixture.orchestrator.activeTransitionJob()?.join()
        val stoppedGeneration = fixture.orchestrator.currentGenerationId()
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        oldAvailableCallback()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(stoppedGeneration, fixture.orchestrator.currentGenerationId())
        assertEquals(VpnConnectionState.DISCONNECTED, fixture.orchestrator.currentState())
        assertEquals(false, fixture.recovery.isParked)
        assertEquals(callbacks.size, fixture.networkRegistrationsClosed)
        assertEquals(0, fixture.ruBackendCalls)
    }

    @Test
    fun theInitialSelectedRuNetworkDoesNotRestartTheConnectingAttempt() = runBlocking {
        val fixture = Fixture(this)
        fixture.enableRuStartup()
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.orchestrator.updateState(VpnConnectionState.CONNECTING)
        fixture.orchestrator.updateUnderlay(AndroidUnderlyingNetworkSource(fixture.service).currentSnapshot())
        val generation = fixture.orchestrator.beginTransition()

        fixture.observeNetwork(UnderlyingNetworkAvailability.Validated)

        assertEquals(generation, fixture.orchestrator.currentGenerationId())
        assertNull(fixture.orchestrator.activeTransitionJob())
        assertEquals(0, fixture.runtimeRebinds)
    }

    @Test
    fun ruWaitingForNetworkCanResumeWithAnUpdatedPlan(): Unit = runBlocking {
        val fixture = Fixture(this)
        fixture.enableRuStartup()
        fixture.orchestrator.updateState(VpnConnectionState.DISCONNECTED)
        fixture.orchestrator.replaceTunnel(null)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.None)
        fixture.recordNetworkRegistrations()
        fixture.startAccount()
        fixture.orchestrator.activeTransitionJob()?.join()
        try {
            val generation = fixture.orchestrator.currentGenerationId()
            val settings = fixture.savedSettings()
            fixture.saveSettings(settings.copy(userProfile = settings.userProfile.copy(selectedPlanCodeRaw = "changed-plan")))
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated, networkId = 102)
            assertEquals(generation + 1, fixture.orchestrator.currentGenerationId())
            assertEquals(false, fixture.recovery.isParked)
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun pendingRuRecoveryResumesOnceAndStopCancelsTheQueuedRestart() = runBlocking {
        val fixture = Fixture(this)
        fixture.enableRuStartup()
        fixture.orchestrator.updateState(VpnConnectionState.DISCONNECTED)
        fixture.orchestrator.replaceTunnel(null)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.None)
        val callbacks = fixture.recordNetworkRegistrations()
        fixture.startAccount()
        fixture.orchestrator.activeTransitionJob()?.join()
        assertEquals(true, fixture.recovery.isParked)
        val waitingGeneration = fixture.orchestrator.currentGenerationId()
        fixture.orchestrator.lifecycleMutex.lock()
        try {
            fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated, networkId = 102)
            callbacks.last()()
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(1))
            val resumedGeneration = fixture.orchestrator.currentGenerationId()
            assertEquals(waitingGeneration + 1, resumedGeneration)
            assertEquals(false, fixture.recovery.isParked)
            callbacks.last()()
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(1))
            assertEquals(resumedGeneration, fixture.orchestrator.currentGenerationId())
            fixture.stop(18)
        } finally {
            fixture.orchestrator.lifecycleMutex.unlock()
            fixture.orchestrator.activeTransitionJob()?.join()
        }
        assertEquals(VpnConnectionState.DISCONNECTED, fixture.orchestrator.currentState())
        assertEquals(false, fixture.recovery.isParked)
        assertEquals(callbacks.size, fixture.networkRegistrationsClosed)
        assertEquals(0, fixture.ruBackendCalls)
    }

    @Test
    fun replacementOfTheSelectedRuNetworkCancelsStartupWithoutRebindingIt() = runBlocking {
        val fixture = Fixture(this)
        fixture.enableRuStartup()
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated, networkId = 101)
        fixture.orchestrator.updateUnderlay(AndroidUnderlyingNetworkSource(fixture.service).currentSnapshot())
        fixture.orchestrator.updateState(VpnConnectionState.CONNECTING)
        val old = fixture.orchestrator.launchTransition(this, VpnConnectionOperation.CONNECTION,
            onError = { _, error -> throw error }) { awaitCancellation() }
        yield()
        val callbacks = fixture.recordNetworkRegistrations()
        fixture.invoke("startNetworkChangeMonitor", EndpointRankingPolicy.NetworkKind.OTHER)
        fixture.orchestrator.lifecycleMutex.lock()
        try {
            fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated, networkId = 102)
            callbacks.last()()
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(1))
            assertTrue(old.isCancelled)
            assertEquals(0, fixture.runtimeRebinds)
            val replacementGeneration = fixture.orchestrator.currentGenerationId()
            callbacks.last()()
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(1))
            assertEquals(replacementGeneration, fixture.orchestrator.currentGenerationId())
            fixture.stop(19)
        } finally {
            old.cancel()
            fixture.orchestrator.lifecycleMutex.unlock()
            fixture.orchestrator.activeTransitionJob()?.join()
        }
        assertEquals(VpnConnectionState.DISCONNECTED, fixture.orchestrator.currentState())
        assertEquals(0, fixture.ruBackendCalls)
    }

    @Test
    fun backgroundRuNetworkObservationWaitsForMainAndCannotSupersedeStop() = runBlocking {
        val fixture = Fixture(this)
        fixture.enableRuStartup()
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.orchestrator.updateUnderlay(AndroidUnderlyingNetworkSource(fixture.service).currentSnapshot())
        fixture.orchestrator.updateState(VpnConnectionState.CONNECTING)
        val old = fixture.orchestrator.launchTransition(this, VpnConnectionOperation.CONNECTION,
            onError = { _, error -> throw error }) { awaitCancellation() }
        yield()
        fixture.recordNetworkRegistrations()
        fixture.invoke("startNetworkChangeMonitor", EndpointRankingPolicy.NetworkKind.OTHER)
        val generation = fixture.orchestrator.currentGenerationId()
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.None)
        val backgroundRefresh = Thread { fixture.refreshNetworkMonitor() }
        backgroundRefresh.start()
        backgroundRefresh.join()
        try {
            assertEquals("IO observation must admit its restart on main", generation,
                fixture.orchestrator.currentGenerationId())
            fixture.stop(20)
            fixture.orchestrator.activeTransitionJob()?.join()
            val stoppedGeneration = fixture.orchestrator.currentGenerationId()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(stoppedGeneration, fixture.orchestrator.currentGenerationId())
            assertEquals(VpnConnectionState.DISCONNECTED, fixture.orchestrator.currentState())
            assertEquals(false, fixture.recovery.isParked)
            assertEquals(0, fixture.ruBackendCalls)
        } finally {
            old.cancel()
            fixture.orchestrator.activeTransitionJob()?.cancel()
        }
    }

    @Test
    fun ruNotificationKeepsConfirmedExitAcrossSharedSettingsActivation() = runBlocking {
        val fixture = Fixture(this)
        fixture.useRuSession(ruSession(System.currentTimeMillis() + 3_600_000L))
        val settings = fixture.savedSettings().let { it.copy(profile = it.profile.copy(remark = "Noki Латвия6")) }
        fixture.set("notificationServerLabel", "Латвия7")
        fixture.finishConnectedSettings(settings)
        val notification = AppVpnService::class.java.getDeclaredMethod("createActiveNotification")
            .apply { isAccessible = true }.invoke(fixture.service) as android.app.Notification
        org.junit.Assert.assertTrue(notification.extras.getCharSequence(android.app.Notification.EXTRA_TEXT)
            .toString().startsWith("Латвия7   "))
        assertEquals("Noki Латвия6", fixture.orchestrator.currentSettings()?.profile?.remark)
        fixture.stop(1)
        fixture.orchestrator.activeTransitionJob()?.join()
        assertNull(fixture.ruSession())
    }

    @Test
    fun ruNetworkLossAndReturnRebindTheSameRuntimeAndTunnel() = runBlocking {
        val fixture = Fixture(this)
        val session = ruSession(System.currentTimeMillis() + 3_600_000L)
        fixture.useRuSession(session)
        val tunnel = fixture.orchestrator.currentTunnel()
        val generation = fixture.orchestrator.currentGenerationId()
        fixture.orchestrator.updateUnderlay(UnderlyingNetworkSnapshot(
            EndpointRankingPolicy.NetworkKind.CELLULAR, "old-cellular", true, "old"))
        try {
            fixture.observeNetwork(UnderlyingNetworkAvailability.None)
            yield()
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            assertEquals("old-cellular", fixture.orchestrator.currentUnderlaySignature())
            assertEquals(0, fixture.runtimeStops)
            assertEquals(0, fixture.runtimeRebinds)
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated)
            yield()
            assertEquals(1, fixture.runtimeRebinds)
            fixture.awaitHandover()
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            assertEquals(generation, fixture.orchestrator.currentGenerationId())
            org.junit.Assert.assertNotNull(fixture.ruSession())
            assertEquals(0, fixture.runtimeStops)
            assertEquals(0, fixture.tunnelsCreated)
            assertEquals(emptyList<String>(), fixture.startedEndpoints)
            org.junit.Assert.assertNotNull(fixture.orchestrator.currentUnderlay())
        } finally { fixture.invoke("cancelDelayedVpnCallbacks") }
    }

    @Test
    fun ruFailedSocketRebindRetriesWithoutRestartingTheCore() = runBlocking {
        val fixture = Fixture(this)
        fixture.useRuSession(ruSession(System.currentTimeMillis() + 3_600_000L))
        val tunnel = fixture.orchestrator.currentTunnel()
        fixture.runtimeRebindSucceeds = false
        try {
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated)
            yield()
            assertEquals(1, fixture.runtimeRebinds)
            assertNull(fixture.orchestrator.currentUnderlay())
            assertEquals(0, fixture.runtimeStops)
            fixture.runtimeRebindSucceeds = true
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
            yield()
            assertEquals(2, fixture.runtimeRebinds)
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            assertEquals(0, fixture.runtimeStops)
            assertEquals(0, fixture.tunnelsCreated)
            assertEquals(emptyList<String>(), fixture.startedEndpoints)
        } finally { fixture.invoke("cancelDelayedVpnCallbacks") }
    }

    @Test
    fun busyRuRouteConfirmationDoesNotRebindOrRestartTheTunnel(): Unit = runBlocking {
        val fixture = Fixture(this)
        fixture.useRuSession(ruSession(System.currentTimeMillis() + 120_000L))
        val confirmed = kotlinx.coroutines.CompletableDeferred<Unit>()
        var calls = 0
        fixture.entryRouteProbe = VpnReadinessProbe(measure = {
            if (++calls <= 2) VpnProbeResult(null, VpnCoreIssue.MEASUREMENT_BUSY) else {
                confirmed.complete(Unit)
                VpnProbeResult(10)
            }
        }, cancel = {})
        try {
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated)
            // Preparing a probe precedes its measurement on the native worker.
            kotlinx.coroutines.withTimeout(5_000L) { confirmed.await() }
            assertEquals(3, calls)
            assertEquals(1, fixture.runtimeRebinds)
            assertEquals(0, fixture.runtimeStops)
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
        } finally { fixture.invoke("cancelDelayedVpnCallbacks") }
    }

    @Test
    fun ruSocketRebindKeepsTunnelWhenLocalRouteIsAcknowledged() = runBlocking {
        val fixture = Fixture(this)
        val session = ruSession()
        fixture.useRuSession(session)
        fixture.workingEndpoint = null
        var probes = 0
        fixture.onProbe = { probes++ }
        val tunnel = fixture.orchestrator.currentTunnel()
        val generation = fixture.orchestrator.currentGenerationId()
        try {
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated)
            yield()
            assertEquals(1, fixture.runtimeRebinds)
            fixture.awaitHandover()
            assertEquals(0, probes)
            org.junit.Assert.assertNotNull(fixture.orchestrator.currentUnderlay())
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            assertEquals(generation, fixture.orchestrator.currentGenerationId())
            org.junit.Assert.assertNotNull(fixture.ruSession())
            assertEquals(true, fixture.runtimeRunning)
            assertEquals(0, fixture.runtimeStops)
            assertEquals(emptyList<String>(), fixture.startedEndpoints)

            fixture.workingEndpoint = "ru"
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
            yield()
            assertEquals(1, fixture.runtimeRebinds)
            fixture.awaitHandover()
            org.junit.Assert.assertNotNull(fixture.orchestrator.currentUnderlay())
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            assertEquals(generation, fixture.orchestrator.currentGenerationId())
            org.junit.Assert.assertNotNull(fixture.ruSession())
            assertEquals(true, fixture.runtimeRunning)
            assertEquals(0, fixture.runtimeStops)
            assertEquals(0, fixture.tunnelsCreated)
            assertEquals(emptyList<String>(), fixture.startedEndpoints)
        } finally { fixture.invoke("cancelDelayedVpnCallbacks") }
    }

    @Test
    fun recoveredRuTunnelChecksItsOwnLeaseBeforeAndAfterTheRouteAck() = runBlocking {
        val fixture = Fixture(this)
        val repository = SettingsRepository(fixture.service)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.useRuSession(ruSession(2_000L))
        val settings = fixture.savedSettings()
        val method = AppVpnService::class.java.declaredMethods.single { it.name == "confirmRuntimeReadiness" }
            .apply { isAccessible = true }
        suspend fun confirm(profileExpiry: Long): Long? = suspendCoroutineUninterceptedOrReturn { continuation ->
            method.invoke(fixture.service, repository,
                settings.copy(profile = settings.profile.copy(entryRouteExpiresAt = profileExpiry)), false, continuation)
        }
        val now = java.util.concurrent.atomic.AtomicLong(1_000L)
        fixture.set("entryRouteNowMillis", { now.get() })
        assertEquals(30L, confirm(profileExpiry = 500L))
        fixture.workingEndpoint = null
        assertNull("A gateway ACK alone cannot recover a dead exit", confirm(profileExpiry = Long.MAX_VALUE))
        fixture.workingEndpoint = "ru"
        fixture.onProbe = { now.set(2_000L) }
        assertNull("The lease must survive the external probe", confirm(profileExpiry = Long.MAX_VALUE))
        now.set(1_000L)
        fixture.entryRouteProbe = VpnReadinessProbe(measure = {
            now.set(2_000L)
            VpnProbeResult(10)
        }, cancel = {})
        assertNull(confirm(profileExpiry = Long.MAX_VALUE))
        assertNull(confirm(profileExpiry = Long.MAX_VALUE))
        assertEquals(listOf(false, false, false, false), fixture.entryRouteEnrollments)
        assertEquals(3, fixture.readinessCandidates.size)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun standbyBoundsTheSilentSelectionWithoutStartingExternalProbes() = kotlinx.coroutines.test.runTest {
        val fixture = Fixture(this)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        val entered = java.util.concurrent.CountDownLatch(1)
        val cancelled = java.util.concurrent.CountDownLatch(1)
        fixture.entryRouteProbe = VpnReadinessProbe(measure = {
            entered.countDown()
            cancelled.await(5, java.util.concurrent.TimeUnit.SECONDS)
            VpnProbeResult(null)
        }, cancel = { cancelled.countDown() })
        val deadline = android.os.SystemClock.elapsedRealtime() + 30_000L
        val selection = async {
            fixture.probes.probeRuRoute(SettingsRepository(fixture.service), ruSession().identity.exitNodeId,
                Long.MAX_VALUE, enrollment = true, deadline = deadline, hasStandby = true)
        }
        try {
            testScheduler.runCurrent()
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            testScheduler.advanceTimeBy(3_900L)
            testScheduler.runCurrent()
            assertFalse(selection.isCompleted)
            testScheduler.advanceTimeBy(200L)
            testScheduler.runCurrent()
            assertTrue(selection.isCompleted)
            assertEquals(VpnCoreIssue.PROXY_TCP_TIMEOUT, selection.await()?.issue)
            assertEquals(0L, cancelled.count)
            assertEquals(listOf(true), fixture.entryRouteEnrollments)
            assertTrue(fixture.readinessCandidates.isEmpty())
        } finally { cancelled.countDown(); selection.cancel() }
    }

    @Test
    fun coldRuEntryWaitsForExitAuthorizationWithoutSelectingTheRouteAgain() = runBlocking {
        val fixture = Fixture(this, workingEndpoint = null)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.runtimeRunning = true
        fixture.startedEndpoints += "ru"
        fixture.onProbe = { if (fixture.readinessCandidates.size == 2) fixture.workingEndpoint = "ru" }
        suspend fun start(deadline: Long): VpnProbeResult? =
            fixture.probes.probeRuRoute(SettingsRepository(fixture.service), ruSession().identity.exitNodeId,
                Long.MAX_VALUE, enrollment = true, deadline = deadline)
        assertEquals(30L, start(android.os.SystemClock.elapsedRealtime() + 30_000L)?.delayMs)
        assertEquals(listOf(true), fixture.entryRouteEnrollments)
        assertEquals(2, fixture.readinessCandidates.size)
        assertTrue(fixture.readinessCandidates.all { urls -> urls == VpnProbePlanPolicy.connectedTargets(true).map { it.url } })
        fixture.entryRouteProbe = VpnReadinessProbe(measure = {
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(2))
            VpnProbeResult(2_000L)
        }, cancel = {})
        assertNull(start(android.os.SystemClock.elapsedRealtime() + 1_000L))
        assertEquals(2, fixture.readinessCandidates.size)
    }

    @Test
    fun expiredRuEntryWaitsForNetworkAndRetriesWithoutUsingTheExpiredPeer() = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1")
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.None)
        fixture.useRuSession(ruSession(System.currentTimeMillis() - 1L))
        fixture.prepareRuDeviceKey()
        fixture.respondToRuRenewal(403)
        try {
            fixture.checkRuStatus()
            fixture.orchestrator.activeTransitionJob()?.join()
            assertFalse(fixture.runtimeRunning)
            assertFalse(shadowOf(fixture.service).isStoppedBySelf)
            assertEquals(true, fixture.recovery.isParked)
            assertEquals(0, fixture.ruBackendCalls)

            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated)
            fixture.orchestrator.activeTransitionJob()?.join()
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated)
            assertEquals(1, fixture.ruBackendCalls)
            assertEquals(false, fixture.recovery.isParked)
            assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun stickyRuRestartRetriesTemporaryServiceFailureAndStopsOnAuthorizationRefusal() = runBlocking {
        val fixture = Fixture(this)
        fixture.enableRuStartup()
        fixture.useTemporaryPreparation()
        fixture.prepareRuDeviceKey()
        fixture.respondToRuRenewal(503, 403)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.orchestrator.updateState(VpnConnectionState.DISCONNECTED)
        fixture.orchestrator.replaceTunnel(null)
        SettingsRepository(fixture.service).setVpnRunRequested(true)
        try {
            assertEquals(android.app.Service.START_STICKY, fixture.service.onStartCommand(null, 0, 1))
            fixture.orchestrator.activeTransitionJob()?.join()
            assertEquals(1, fixture.ruBackendCalls)
            assertEquals(1, fixture.recoveryAttempt())
            assertFalse(shadowOf(fixture.service).isStoppedBySelf)

            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(15))
            fixture.orchestrator.activeTransitionJob()?.join()
            assertEquals(2, fixture.ruBackendCalls)
            assertEquals(0, fixture.recoveryAttempt())
            assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMinutes(10))
            assertEquals(2, fixture.ruBackendCalls)
        } finally { fixture.stop(2); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun renewableRuEntryArmsOneEarlyWakeupAndStopCancelsIt() = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1")
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        fixture.useRuSession(ruSession(System.currentTimeMillis() + 7_200_000L))
        val alarms = vpnAlarms(fixture)
        val owner = checkNotNull(fixture.orchestrator.snapshot().owner)
        try {
            fixture.entryLease.schedule(owner, fixture.savedSettings())
            val alarm = requireSingleAlarm(alarms)
            fixture.entryLease.schedule(owner, fixture.savedSettings())
            assertTrue(alarm === alarms.scheduledAlarms.single())
            assertEquals(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, alarm.getType())
            assertTrue(alarm.isAllowWhileIdle())
            assertEquals(0L, alarm.getIntervalMs())
            val untilWakeup = alarm.getTriggerAtMs() - android.os.SystemClock.elapsedRealtime()
            assertTrue(untilWakeup in 1_790_000L..1_800_000L)
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
        assertTrue(alarms.scheduledAlarms.isEmpty())
    }

    @Test
    fun earlyRuWakeupRenewsBeforeTheOrdinaryHandlerAndDoesNotScheduleAnotherWakeupOnFailure() = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1")
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        val wallAtStart = System.currentTimeMillis()
        val elapsedAtStart = android.os.SystemClock.elapsedRealtime()
        val wallNow = { wallAtStart + android.os.SystemClock.elapsedRealtime() - elapsedAtStart }
        fixture.set("entryRouteNowMillis", wallNow)
        val expiresAt = wallAtStart + 7_200_000L
        fixture.useRuSession(ruSession(expiresAt))
        fixture.respondToRuRenewal(503)
        val alarms = vpnAlarms(fixture)
        val owner = checkNotNull(fixture.orchestrator.snapshot().owner)
        try {
            fixture.entryLease.schedule(owner, fixture.savedSettings())
            val alarm = requireSingleAlarm(alarms)
            val main = shadowOf(Looper.getMainLooper())
            main.idleFor(java.time.Duration.ofMinutes(30))
            assertEquals(0, fixture.ruBackendCalls)
            assertEquals(5_400_000L, expiresAt - wallNow())
            alarms.fireAlarm(alarm)
            main.idle()
            @Suppress("DEPRECATION")
            val operation = alarm.operation
            assertTrue("the renewal receiver must consume its one-shot token", shadowOf(operation).isCanceled)
            kotlinx.coroutines.withTimeout(5_000) {
                while (fixture.ruBackendCalls == 0) yield()
            }
            assertEquals(1, fixture.ruBackendCalls)
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
            assertTrue(alarms.scheduledAlarms.isEmpty())
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun expiredRuEntryAttemptsOneFreshStartOnValidatedNetworkAndStopsOnRefusal(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.enableKillSwitch()
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        fixture.useRuSession(ruSession(System.currentTimeMillis() - 1L))
        fixture.prepareRuDeviceKey()
        fixture.respondToRuRenewal(403)
        val tunnel = fixture.orchestrator.currentTunnel()
        try {
            fixture.checkRuStatus()
            fixture.orchestrator.activeTransitionJob()?.join()
            assertEquals(1, fixture.ruBackendCalls)
            assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            assertFalse(fixture.runtimeRunning)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofHours(1))
            assertEquals(1, fixture.ruBackendCalls)
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun changedPlanRequestsFreshRuAuthorizationInsteadOfReportingRevocation(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.enableKillSwitch()
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        fixture.useRuSession(ruSession(System.currentTimeMillis() + 3_600_000L))
        val active = fixture.savedSettings()
        fixture.saveSettings(active.copy(userProfile = active.userProfile.copy(selectedPlanCodeRaw = "changed-plan")))
        fixture.orchestrator.updateSettings(active)
        fixture.prepareRuDeviceKey()
        fixture.respondToRuRenewal(403)
        try {
            fixture.checkRuStatus()
            fixture.orchestrator.activeTransitionJob()?.join()
            assertEquals(1, fixture.ruBackendCalls)
            assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
            assertFalse(fixture.runtimeRunning)
            assertNotNull(fixture.orchestrator.currentTunnel())
            assertEquals(false, fixture.recovery.isParked)
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun ruRenewalHonorsAuthorizationRefusalBeforeLocalExpiryAndKeepsKillSwitch(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.enableKillSwitch()
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        fixture.useRuSession(ruSession(System.currentTimeMillis() + 120_000L))
        fixture.respondToRuRenewal(403)
        val tunnel = fixture.orchestrator.currentTunnel()
        try {
            fixture.checkRuStatus()
            assertEquals(1, fixture.ruBackendCalls)
            assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            assertFalse(fixture.runtimeRunning)
            fixture.checkRuStatus()
            assertEquals(1, fixture.ruBackendCalls)
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun lockedSettingsPreserveAValidRuLeaseUntilItsActualDeadline(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        val now = System.currentTimeMillis()
        var clock = now
        fixture.set("entryRouteNowMillis", { clock })
        fixture.useRuSession(ruSession(now + 4_000L))
        val tunnel = checkNotNull(fixture.orchestrator.currentTunnel())
        fixture.settingsUnavailable = true
        try {
            fixture.checkRuStatus()
            assertTrue(fixture.runtimeRunning)
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
            clock += 4_000L
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(4))
            yield()
            assertFalse(fixture.runtimeRunning)
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
            assertEquals(0, fixture.ruBackendCalls)
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun lockedSettingsCannotExtendAnExpiredRuLeaseOrReleaseTheTun(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.enableKillSwitch()
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        fixture.useRuSession(ruSession(System.currentTimeMillis() - 1_000L))
        val tunnel = checkNotNull(fixture.orchestrator.currentTunnel())
        fixture.settingsUnavailable = true
        try {
            fixture.checkRuStatus()
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            assertFalse(fixture.runtimeRunning)
            assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
            assertEquals("settings_unavailable", AppVpnService.liveRuntimeState().reason)
            assertTrue(AppVpnService.liveRuntimeState().blockingTunnel)
            assertEquals(0, fixture.ruBackendCalls)
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
        assertNull(fixture.orchestrator.currentTunnel())
    }

    @Test
    fun transientRuRenewalFailurePreservesLiveRouteAndIsThrottled(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        fixture.useRuSession(ruSession(System.currentTimeMillis() + 120_000L))
        fixture.respondToRuRenewal(503)
        val tunnel = fixture.orchestrator.currentTunnel()
        try {
            fixture.checkRuStatus()
            fixture.checkRuStatus()
            assertEquals(1, fixture.ruBackendCalls)
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            assertTrue(fixture.runtimeRunning)
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun staleRuRouteConfirmationCannotStopTheTunnelAfterAnotherNetworkChange() = runBlocking {
        val fixture = Fixture(this)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated, 101)
        fixture.useRuSession(ruSession(System.currentTimeMillis() + 3_600_000L))
        val underlay = AndroidUnderlyingNetworkSource(fixture.service)
        fixture.orchestrator.updateUnderlay(underlay.currentSnapshot())
        val tunnel = fixture.orchestrator.currentTunnel()
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        fixture.entryRouteProbe = VpnReadinessProbe(measure = {
            entered.complete(Unit)
            check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
            VpnProbeResult(null)
        }, cancel = { release.countDown() })
        try {
            fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated, 102)
            fixture.handover.handleUnderlyingNetworkSnapshot(checkNotNull(underlay.currentSnapshot()))
            kotlinx.coroutines.withTimeout(5_000L) { entered.await() }
            fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated, 103)
            release.countDown()
            fixture.awaitHandover()
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
            assertEquals(0, fixture.runtimeStops)
        } finally {
            release.countDown()
            fixture.stop(1)
            fixture.orchestrator.activeTransitionJob()?.join()
        }
    }

    private fun Fixture.useStoredRuEntry(repository: SettingsRepository): com.noki.vpn.data.RuEntryCredential {
        val session = ruSession(System.currentTimeMillis() + 3_600_000L)
        val credential = com.noki.vpn.data.RuEntryCredential(session.identity.relayNodeId,
            session.wireguard.copy(address = "10.240.1.2/32"), "10.240.1.1",
            System.currentTimeMillis() + 3_600_000L, session.identity.publicKeyId, 7)
        useRuSession(session, credential)
        val settings = repository.load()
        repository.saveRuEntry("account", settings.backendDeviceId, "persistent-public-key", credential, emptyList())
        return credential
    }

    @Test
    fun unreadableRuReleaseQueueDoesNotInterruptDirectStop() = checkStopWithUnreadableQueue(relay = false)

    @Test
    fun unreadableRuReleaseQueueDoesNotLoseActiveCredentialOnStop() = checkStopWithUnreadableQueue(relay = true)

    private fun checkStopWithUnreadableQueue(relay: Boolean): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1")
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        val repository = SettingsRepository(fixture.service)
        if (relay) fixture.useStoredRuEntry(repository)
        val credential = repository.ruEntryForStop()?.toString()
        assertEquals(relay, credential != null)
        val preferences = fixture.service.getSharedPreferences(
            com.noki.vpn.data.SETTINGS_PREFERENCES_NAME, android.content.Context.MODE_PRIVATE)
        val key = "ru_entry_pending_releases"
        assertTrue(preferences.edit().putString(key, "corrupt").commit())

        fixture.stop(1)
        fixture.orchestrator.activeTransitionJob()?.join()
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse(fixture.runtimeRunning)
        assertNull(fixture.orchestrator.currentTunnel())
        assertNull(fixture.ruSession())
        assertEquals(VpnConnectionState.DISCONNECTED, fixture.orchestrator.currentState())
        assertTrue(shadowOf(fixture.service).isStoppedBySelf)
        // A release which could not be durably queued must still be retryable.
        assertEquals(credential, repository.ruEntryForStop()?.toString())
        assertEquals("corrupt", preferences.getString(key, null))
    }

    @Test
    fun ruToggleOffReleasesTheExactStoppedEntryEvenWhenDirectStartupFails() = runBlocking {
        val fixture = Fixture(this)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        val repository = SettingsRepository(fixture.service)
        val credential = fixture.useStoredRuEntry(repository)
        androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(fixture.service)
        fixture.selectRuForNextStart(false)
        var directAttempted = false
        fixture.useOfflinePreparation(onPrepare = {
            directAttempted = true
            assertFalse(fixture.runtimeRunning)
            assertNull(repository.ruEntryForStop())
        })
        fixture.invoke("restartVpn", VpnPreparationStrategy.FreshOnly)
        fixture.orchestrator.activeTransitionJob()!!.join()
        assertTrue(directAttempted)
        assertTrue(fixture.runtimeStops > 0)
        assertNull(fixture.ruSession())
        val pending = repository.loadPendingRuEntryReleases().single()
        assertEquals(credential.relayNodeId, pending.getString("relay_node_id"))
        assertEquals(credential.publicKeyId, pending.getString("public_key_id"))
        assertEquals(7L, pending.getLong("lease_generation"))
        assertEquals("10.240.1.2/32", pending.getJSONObject("wireguard").getString("address"))
    }

    @Test
    fun ruDisconnectKeepsRenewableEntryCredentialAndDoesNotStageSessionRevoke() = runBlocking {
        val fixture = Fixture(this)
        fixture.useRuSession(ruSession())
        fixture.stop(1)
        fixture.orchestrator.activeTransitionJob()?.join()
        assertTrue(SettingsRepository(fixture.service).loadPendingRuWireGuardRevokes().isEmpty())
        assertNull(fixture.ruSession())
        assertEquals(VpnConnectionState.DISCONNECTED, fixture.orchestrator.currentState())
    }

    @Test
    fun persistentRuRevokeQueueRetainsEverySessionAcrossAccountChanges() {
        val repository = SettingsRepository(Fixture(CoroutineScope(kotlinx.coroutines.SupervisorJob())).service)
        val first = com.noki.vpn.data.PendingRuWireGuardRevoke(
            "11111111-1111-4111-8111-111111111111", "revoke-token-1")
        val second = first.copy(sessionId = "22222222-2222-4222-8222-222222222222",
            revokeToken = "revoke-token-2")
        repository.stageRuWireGuardRevoke(first)
        repository.stageRuWireGuardRevoke(second)
        assertEquals(listOf(first, second), repository.loadPendingRuWireGuardRevokes())
        repository.clearPendingRuWireGuardRevoke(second.sessionId)
        assertEquals(listOf(first), repository.loadPendingRuWireGuardRevokes())
    }

    @Test
    fun persistentRuActivationMarkerSurvivesCrashButDoesNotRevokeLivePreparation() {
        val repository = SettingsRepository(Fixture(CoroutineScope(kotlinx.coroutines.SupervisorJob())).service)
        val session = com.noki.vpn.data.PendingRuWireGuardRevoke(
            "11111111-1111-4111-8111-111111111111", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            provisional = true)
        repository.stageRuWireGuardRevoke(session)
        assertFalse(repository.recoverProvisionalRuWireGuardRevokes(null, preparationActive = true))
        assertEquals(session, repository.loadPendingRuWireGuardRevokes().single())
        assertFalse(repository.recoverProvisionalRuWireGuardRevokes(session.sessionId, preparationActive = false))
        assertEquals(session, repository.loadPendingRuWireGuardRevokes().single())
        assertEquals(true, repository.recoverProvisionalRuWireGuardRevokes(null, preparationActive = false))
        assertEquals(session.copy(provisional = false), repository.loadPendingRuWireGuardRevokes().single())
        repository.stageRuWireGuardRevoke(session)
        repository.clearProvisionalRuWireGuardRevoke(session.sessionId, session.revokeToken)
        assertEquals(session.copy(provisional = false), repository.loadPendingRuWireGuardRevokes().single())
        repository.clearPendingRuWireGuardRevoke(session.sessionId)
        repository.stageRuWireGuardRevoke(session)
        repository.clearProvisionalRuWireGuardRevoke(session.sessionId, session.revokeToken)
        assertEquals(emptyList<com.noki.vpn.data.PendingRuWireGuardRevoke>(),
            repository.loadPendingRuWireGuardRevokes())
    }

    @Test
    fun persistentRuReadyOnLastPollIsAccepted() = runBlocking {
        val ready = ruSession()
        val pending = BackendRuWireGuardSession.Pending(ready.identity.copy(
            leaseExpiresAtEpochMillis = System.currentTimeMillis() + 60_000L))
        var polls = 0
        assertEquals(ready, awaitRuWireGuardReady(pending,
            poll = { if (++polls == 15) ready else pending }, pause = {}))
        assertEquals(15, polls)
    }

    @Test
    fun persistentRuRevokeOnlyTreatsConfirmedOrCleanedSessionAsTerminal() = runBlocking {
        val entry = com.noki.vpn.data.PendingRuWireGuardRevoke(
            "11111111-1111-4111-8111-111111111111", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA")
        for ((code, terminal) in listOf(200 to true, 403 to false, 404 to true, 503 to false)) {
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(code).message("test")
                    .body("{}".toResponseBody("application/json".toMediaType())).build()
            }.build()
            assertEquals("HTTP $code", terminal,
                revokePendingRuWireGuardSession(BackendApiClient(client, "https://api.example"), entry))
        }
    }
}
