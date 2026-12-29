package com.noki.vpn.vpn

import android.os.Looper
import android.util.AtomicFile
import com.noki.vpn.data.AtomicStoredSettingsStore
import com.noki.vpn.data.BackendVpnSession
import com.noki.vpn.data.BackendDevice
import com.noki.vpn.data.BackendApiClient
import com.noki.vpn.data.BackendException
import com.noki.vpn.data.BackendRuWireGuardConfig
import com.noki.vpn.data.BackendRuWireGuardIdentity
import com.noki.vpn.data.BackendRuWireGuardSession
import com.noki.vpn.data.RuRelaySelection
import com.noki.vpn.data.EndpointHealthEvent
import com.noki.vpn.data.EndpointHealthEventReporter
import com.noki.vpn.data.EndpointHealthEventType
import com.noki.vpn.data.EndpointScoreBucket
import com.noki.vpn.data.EndpointSelector
import com.noki.vpn.data.SettingsRepository
import com.noki.vpn.data.SettingsUnavailableException
import com.noki.vpn.data.TemporaryVpnSessionCoordinator
import com.noki.vpn.data.VpnStartCoordinator
import com.noki.vpn.data.EndpointSelectionMode
import com.noki.vpn.data.hysteriaCandidate
import com.noki.vpn.data.tcpCandidate
import com.noki.vpn.data.DefaultStoredSettingsFactory
import com.noki.vpn.data.RuntimeProfilePolicy
import com.noki.vpn.data.EndpointRankingPolicy
import com.noki.vpn.data.StoredSettings
import com.noki.vpn.data.VpnConnectionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.coroutines.launch
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import org.json.JSONObject
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyStore
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.Security
import java.security.cert.Certificate
import java.util.Collections
import java.util.Date
import javax.crypto.spec.SecretKeySpec
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
class AppVpnServiceCommandTest {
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
    fun publicationRevisionsMatchSnapshotsAndIncreaseAcrossServiceReplacement(): Unit = runBlocking {
        val first = Fixture(this)
        var revision = AppVpnService.liveRuntimeState().revision
        fun checkPublication(fixture: Fixture, state: VpnConnectionState) {
            fixture.publishState(state)
            val live = AppVpnService.liveRuntimeState()
            val event = shadowOf(fixture.service).broadcastIntents.last { it.action == AppVpnService.ACTION_STATE_CHANGED }
            assertTrue(live.revision > revision)
            assertEquals(live.revision, event.getLongExtra(AppVpnService.EXTRA_PUBLICATION_REVISION, -1L))
            revision = live.revision
        }
        checkPublication(first, VpnConnectionState.CONNECTING)
        checkPublication(first, VpnConnectionState.CONNECTED)
        checkPublication(Fixture(this), VpnConnectionState.CONNECTING)
    }

    @Test
    fun oldServiceCleanupClosesItsTunnelWithoutPublishingOverTheReplacement() = runBlocking {
        val old = Fixture(this)
        var oldTunnelClosed = false
        old.orchestrator.replaceTunnel(object : TunHandle {
            override val fd = 11
            override fun close() { oldTunnelClosed = true }
        })
        val replacement = Fixture(this)
        replacement.set("connectedAtMillis", 1234L)
        replacement.publishState(VpnConnectionState.CONNECTED)
        val broadcastsBefore = shadowOf(replacement.service).broadcastIntents.size
        val preferences = SettingsRepository(replacement.service).let { repository ->
            SettingsRepository::class.java.getDeclaredField("preferences").apply { isAccessible = true }
                .get(repository) as android.content.SharedPreferences
        }
        preferences.edit().putString("vpn_runtime_state", "replacement").commit()

        old.orchestrator.withLifecycleLock { old.releaseResources() }

        assertTrue(oldTunnelClosed)
        assertTrue(old.runtimeStops > 0)
        assertEquals(VpnConnectionState.CONNECTED, AppVpnService.liveRuntimeState().state)
        assertEquals(1234L, AppVpnService.liveRuntimeState().connectedAtMillis)
        assertEquals("replacement", preferences.getString("vpn_runtime_state", null))
        assertEquals(broadcastsBefore, shadowOf(replacement.service).broadcastIntents.size)
    }

    @Test
    fun oldServiceCannotRollbackRuntimeDomainsAfterTheReplacementOwnsSettings() {
        val old = Fixture(CoroutineScope(SupervisorJob()))
        val previous = old.savedSettings()
        val candidate = previous.copy(advancedSettings = previous.advancedSettings.copy(
            alwaysOnDomains = listOf("domain:example.test"),
        ))
        val replacement = Fixture(CoroutineScope(SupervisorJob()))
        replacement.saveSettings(candidate)

        old.invoke("restoreRuntimeDomainSettings", SettingsRepository(old.service), previous, candidate)

        assertEquals(candidate.advancedSettings.alwaysOnDomains,
            SettingsRepository(replacement.service).load().advancedSettings.alwaysOnDomains)
    }

    @Test
    fun lockedSettingsDoNotRestartInterruptedRuStartupOrOverrideStop(): Unit = runBlocking {
        val fixture = Fixture(this)
        fixture.enableRuStartup()
        fixture.orchestrator.updateState(VpnConnectionState.DISCONNECTED)
        fixture.orchestrator.replaceTunnel(null)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.None)
        fixture.startAccount()
        fixture.orchestrator.activeTransitionJob()?.join()
        assertNotNull(fixture.pendingNetworkRecovery())
        fixture.settingsUnavailable = true
        try {
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated)
            assertEquals("settings_unavailable", AppVpnService.liveRuntimeState().reason)
            assertEquals(0, fixture.ruBackendCalls)
            assertTrue(fixture.startedEndpoints.isEmpty())
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
        fixture.settingsUnavailable = false
        fixture.observeNetwork(UnderlyingNetworkAvailability.Validated)
        assertNull(fixture.pendingNetworkRecovery())
        assertEquals(VpnConnectionState.DISCONNECTED, fixture.orchestrator.currentState())
        assertEquals(0, fixture.ruBackendCalls)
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
        assertNotNull(fixture.pendingNetworkRecovery())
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
            assertNotNull(fixture.pendingNetworkRecovery())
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
        assertNotNull(fixture.pendingNetworkRecovery())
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
        assertNull(fixture.pendingNetworkRecovery())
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
            assertNull(fixture.pendingNetworkRecovery())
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
        assertNotNull(fixture.pendingNetworkRecovery())
        val waitingGeneration = fixture.orchestrator.currentGenerationId()
        fixture.orchestrator.lifecycleMutex.lock()
        try {
            fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated, networkId = 102)
            callbacks.last()()
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(1))
            val resumedGeneration = fixture.orchestrator.currentGenerationId()
            assertEquals(waitingGeneration + 1, resumedGeneration)
            assertNull(fixture.pendingNetworkRecovery())
            callbacks.last()()
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(1))
            assertEquals(resumedGeneration, fixture.orchestrator.currentGenerationId())
            fixture.stop(18)
        } finally {
            fixture.orchestrator.lifecycleMutex.unlock()
            fixture.orchestrator.activeTransitionJob()?.join()
        }
        assertEquals(VpnConnectionState.DISCONNECTED, fixture.orchestrator.currentState())
        assertNull(fixture.pendingNetworkRecovery())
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
            assertNull(fixture.pendingNetworkRecovery())
            assertEquals(0, fixture.ruBackendCalls)
        } finally {
            old.cancel()
            fixture.orchestrator.activeTransitionJob()?.cancel()
        }
    }

    @Test
    fun requiredClientUpdateFailsBeforeCreatingARuntimeAndBroadcastsUpdateReason() = runBlocking {
        val fixture = Fixture(this)
        fixture.orchestrator.withLifecycleLock {
            fixture.orchestrator.releaseResourcesWhileOwned(VpnConnectionState.DISCONNECTED)
        }
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.useOfflinePreparation(BackendException("client_update_required", 426))

        fixture.startAccount()
        fixture.orchestrator.activeTransitionJob()!!.join()

        val failure = shadowOf(fixture.service).broadcastIntents.last {
            it.action == AppVpnService.ACTION_STATE_CHANGED &&
                it.getStringExtra(AppVpnService.EXTRA_STATE) == VpnConnectionState.FAILED.name
        }
        assertEquals("client_update_required", failure.getStringExtra(AppVpnService.EXTRA_REASON))
        assertEquals(emptyList<String>(), fixture.startedEndpoints)
        assertEquals(0, fixture.tunnelsCreated)
        assertEquals(0, fixture.recoveryAttempt())
    }

    @Test
    fun queryStateOnColdServiceDoesNotInitializeTheRoutingAsset() {
        val controller = Robolectric.buildService(AppVpnService::class.java)
        val service = controller.get()
        AtomicFile(GeositeAsset.file(service)).delete()
        try {
            controller.create()
            service.onStartCommand(AppVpnService.queryStateIntent(service), 0, 1)

            assertFalse(GeositeAsset.file(service).exists())
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun coldAccountStartInstallsTheRoutingAssetDuringSessionPreparation() = runBlocking {
        val fixture = Fixture(this)
        fixture.orchestrator.withLifecycleLock {
            fixture.orchestrator.releaseResourcesWhileOwned(VpnConnectionState.DISCONNECTED)
        }
        AtomicFile(GeositeAsset.file(fixture.service)).delete()
        fixture.useOfflinePreparation()

        fixture.startAccount()
        fixture.orchestrator.activeTransitionJob()!!.join()

        val bundled = fixture.service.assets.open("geodata.zip").use(GeositeAsset::decodeRelease)
        assertEquals(bundled.version, GeositeAsset.currentVersion(fixture.service))
        assertEquals(emptyList<String>(), fixture.startedEndpoints)
        assertEquals(0, fixture.tunnelsCreated)
    }

    @Test
    fun cancelledColdBootstrapCannotFailOrCloseANewerConnection() = runBlocking {
        val dispatcher = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
            Thread(task, "geosite-cancel-test")
        }.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val fixture = Fixture(scope)
            val preparationStarted = java.util.concurrent.CountDownLatch(1)
            val releasePreparation = java.util.concurrent.CountDownLatch(1)
            fixture.useOfflinePreparation {
                preparationStarted.countDown()
                check(releasePreparation.await(5, java.util.concurrent.TimeUnit.SECONDS))
            }
            fixture.orchestrator.withLifecycleLock {
                fixture.orchestrator.releaseResourcesWhileOwned(VpnConnectionState.DISCONNECTED)
            }
            AtomicFile(GeositeAsset.file(fixture.service)).delete()
            var newerTunnelClosed = false
            val newerTunnel = object : TunHandle {
                override val fd = 9
                override fun close() { newerTunnelClosed = true }
            }
            val cancelledStart: Job
            val newerGeneration: Long
            synchronized(GeositeAsset) {
                fixture.startAccount()
                cancelledStart = fixture.orchestrator.activeTransitionJob()!!
                assertTrue(preparationStarted.await(5, java.util.concurrent.TimeUnit.SECONDS))
                cancelledStart.cancel()
                newerGeneration = fixture.orchestrator.invalidate()
                fixture.orchestrator.replaceTunnel(newerTunnel)
                fixture.orchestrator.updateState(VpnConnectionState.CONNECTED)
                releasePreparation.countDown()
            }
            cancelledStart.join()

            assertEquals(newerGeneration, fixture.orchestrator.currentGenerationId())
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
            assertEquals(newerTunnel, fixture.orchestrator.currentTunnel())
            assertFalse(newerTunnelClosed)
            assertFalse(shadowOf(fixture.service).isStoppedBySelf)
        } finally {
            scope.cancel()
            dispatcher.close()
        }
    }

    @Test
    fun lateTemporaryFailureCallbackCannotStopNewAccountTunnel() = runBlocking {
        val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1")
            fixture.useTemporaryPreparation()
            fixture.set("destroyCleanupScope", cleanup)
            fixture.set("currentRuntimeMode", VpnRuntimeMode.AUTH_TEMP)
            fixture.prepareFailure(IllegalStateException("temporary_vpn_prepare_error"))
            cleanup.coroutineContext[Job]!!.children.forEach { it.join() }
            assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())

            fixture.startPrepared()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(shadowOf(fixture.service).isStoppedBySelf)
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
            assertTrue(fixture.runtimeRunning)
        } finally {
            cleanup.cancel()
        }
    }

    @Test
    fun temporaryRestartAssetFailureUsesOwnedFailureCleanup() = runBlocking {
        val uncaught = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, error ->
            uncaught.add(error)
        })
        val fixture = Fixture(scope)
        fixture.useTemporaryPreparation()
        fixture.set("destroyCleanupScope", scope)
        val directory = fixture.service.noBackupFilesDir
        val backup = java.io.File(directory.parentFile, directory.name + "-geosite-test")
        check(directory.renameTo(backup))
        try {
            directory.writeText("blocked test asset directory")
            fixture.invoke("restartTemporaryVpn")
            fixture.orchestrator.activeTransitionJob()!!.join()
            scope.coroutineContext[Job]!!.children.forEach { it.join() }
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(emptyList<Throwable>(), uncaught.toList())
            assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
            assertNull(fixture.orchestrator.currentTunnel())
            assertEquals(emptyList<String>(), fixture.startedEndpoints)
            org.junit.Assert.assertTrue(shadowOf(fixture.service).isStoppedBySelf)
        } finally {
            scope.cancel()
            check(directory.delete())
            check(backup.renameTo(directory))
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
            fixture.orchestrator.withLifecycleLock {}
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
        var calls = 0
        fixture.entryRouteProbe = VpnReadinessProbe(measure = {
            if (++calls <= 2) VpnProbeResult(null, VpnCoreIssue.MEASUREMENT_BUSY) else VpnProbeResult(10)
        }, cancel = {})
        try {
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated)
            for (attempt in 1..3) {
                kotlinx.coroutines.withTimeout(5_000L) { while (fixture.entryRouteEnrollments.size < attempt) yield() }
                fixture.orchestrator.withLifecycleLock {}
                if (attempt < 3) shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1))
            }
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
            fixture.orchestrator.withLifecycleLock {}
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
            fixture.orchestrator.withLifecycleLock {}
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
    fun restartFailureReportsFailedStateWithoutEscapingTheServiceScope() = runBlocking {
        val escaped = mutableListOf<Throwable>()
        val scope = CoroutineScope(kotlinx.coroutines.SupervisorJob() +
            kotlinx.coroutines.Dispatchers.Unconfined +
            kotlinx.coroutines.CoroutineExceptionHandler { _, error -> escaped += error })
        val fixture = Fixture(scope)
        var closes = 0
        fixture.orchestrator.replaceTunnel(object : TunHandle {
            override val fd = 7
            override fun close() {
                if (closes++ == 0) throw java.io.IOException("TUN close failed")
            }
        })
        try {
            fixture.invoke("restartVpn", VpnPreparationStrategy.FreshOnly)
            fixture.orchestrator.activeTransitionJob()?.join()
            assertEquals(emptyList<Throwable>(), escaped)
            assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
            assertNull(fixture.orchestrator.currentTunnel())
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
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
        val method = AppVpnService::class.java.declaredMethods.single { it.name == "probeRuRoute" }
            .apply { isAccessible = true }
        val selection = async<VpnProbeResult?> {
            suspendCoroutineUninterceptedOrReturn { continuation ->
                method.invoke(fixture.service, SettingsRepository(fixture.service), ruSession().identity.exitNodeId,
                    Long.MAX_VALUE, true, deadline, true, continuation)
            }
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
        val method = AppVpnService::class.java.declaredMethods.single { it.name == "probeRuRoute" }
            .apply { isAccessible = true }
        suspend fun start(deadline: Long): VpnProbeResult? = suspendCoroutineUninterceptedOrReturn { continuation ->
            method.invoke(fixture.service, SettingsRepository(fixture.service), ruSession().identity.exitNodeId,
                Long.MAX_VALUE, true, deadline, false, continuation)
        }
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
            assertNotNull(fixture.pendingNetworkRecovery())
            assertEquals(0, fixture.ruBackendCalls)

            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated)
            fixture.orchestrator.activeTransitionJob()?.join()
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated)
            assertEquals(1, fixture.ruBackendCalls)
            assertNull(fixture.pendingNetworkRecovery())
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
            fixture.invoke("scheduleEntryRouteExpiry", owner, fixture.savedSettings())
            val alarm = requireSingleAlarm(alarms)
            fixture.invoke("scheduleEntryRouteExpiry", owner, fixture.savedSettings())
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
            fixture.invoke("scheduleEntryRouteExpiry", owner, fixture.savedSettings())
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

    private fun vpnAlarms(fixture: Fixture): org.robolectric.shadows.ShadowAlarmManager {
        val application = org.robolectric.RuntimeEnvironment.getApplication()
        shadowOf(application).grantPermissions("${application.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        return shadowOf(checkNotNull(fixture.service.getSystemService(android.app.AlarmManager::class.java)))
    }

    private fun requireSingleAlarm(
        alarms: org.robolectric.shadows.ShadowAlarmManager,
    ): org.robolectric.shadows.ShadowAlarmManager.ScheduledAlarm {
        val scheduled = alarms.scheduledAlarms
        val armFailure = org.robolectric.shadows.ShadowLog.getLogsForTag("AppVpnService").lastOrNull()?.msg
        assertEquals(armFailure, 1, scheduled.size)
        return scheduled.single()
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
            assertNull(fixture.pendingNetworkRecovery())
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun freeTrafficCutoffStopsTheCoreAndRetainsOnlyProtectedTunnels(): Unit = runBlocking {
        for (killSwitch in listOf(false, true)) {
            val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
            fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
            if (killSwitch) fixture.enableKillSwitch()
            fixture.startPrepared(EndpointSelectionMode.MANUAL)
            val tunnel = checkNotNull(fixture.orchestrator.currentTunnel())
            try {
                fixture.setFreeTrafficLimit()
                fixture.service.onStartCommand(AppVpnService.trafficLimitIntent(fixture.service, "owner"), 0, 1)
                fixture.orchestrator.activeTransitionJob()?.join()
                val live = AppVpnService.liveRuntimeState()
                assertEquals(VpnConnectionState.FAILED, live.state)
                assertEquals("traffic_limit", live.reason)
                assertEquals(killSwitch, live.tunPresent)
                assertEquals(killSwitch, live.blockingTunnel)
                assertFalse(fixture.runtimeRunning)
                assertEquals(if (killSwitch) tunnel else null, fixture.orchestrator.currentTunnel())
            } finally {
                fixture.stop(2)
                fixture.orchestrator.activeTransitionJob()?.join()
            }
            assertNull(fixture.orchestrator.currentTunnel())
        }
    }

    @Test
    fun staleLimitOfAnotherAccountAndExhaustedTrialCannotStopAnActiveFreeLocation(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1")
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        val tunnel = checkNotNull(fixture.orchestrator.currentTunnel())
        try {
            fixture.setFreeTrafficLimit()
            assertFalse(RuntimeProfilePolicy.isCachedProfileUsable(fixture.savedSettings()))
            fixture.service.onStartCommand(AppVpnService.trafficLimitIntent(fixture.service, "previous"), 0, 1)
            fixture.orchestrator.activeTransitionJob()?.join()
            assertTrue(fixture.runtimeRunning)
            fixture.setFreeTrafficLimit(freeLocationsOnly = true)
            assertTrue(RuntimeProfilePolicy.isCachedProfileUsable(fixture.savedSettings()))
            fixture.service.onStartCommand(AppVpnService.trafficLimitIntent(fixture.service, "owner"), 0, 2)
            fixture.orchestrator.activeTransitionJob()?.join()
            assertTrue(fixture.runtimeRunning)
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
        } finally { fixture.stop(3); fixture.orchestrator.activeTransitionJob()?.join() }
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
            fixture.invoke("handleUnderlyingNetworkSnapshot", checkNotNull(underlay.currentSnapshot()), false)
            kotlinx.coroutines.withTimeout(5_000L) { entered.await() }
            fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated, 103)
            release.countDown()
            fixture.orchestrator.withLifecycleLock { }
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
            assertEquals(0, fixture.runtimeStops)
        } finally {
            release.countDown()
            fixture.stop(1)
            fixture.orchestrator.activeTransitionJob()?.join()
        }
    }

    @Test
    fun ruToggleOffReleasesTheExactStoppedEntryEvenWhenDirectStartupFails() = runBlocking {
        val fixture = Fixture(this)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        val session = ruSession(System.currentTimeMillis() + 3_600_000L)
        val credential = com.noki.vpn.data.RuEntryCredential(session.identity.relayNodeId,
            session.wireguard.copy(address = "10.240.1.2/32"), "10.240.1.1",
            System.currentTimeMillis() + 3_600_000L, session.identity.publicKeyId, 7)
        fixture.useRuSession(session, credential)
        val repository = SettingsRepository(fixture.service)
        val settings = repository.load()
        repository.saveRuEntry("account", settings.backendDeviceId, "persistent-public-key", credential, emptyList())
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

    private fun ruSession(expiry: Long? = null) = BackendRuWireGuardSession.Ready(
        BackendRuWireGuardIdentity("11111111-1111-4111-8111-111111111111",
            "22222222-2222-4222-8222-222222222222", 1,
            "33333333-3333-4333-8333-333333333333", RuRelaySelection.Auto,
            "44444444-4444-4444-8444-444444444444", "55555555-5555-4555-8555-555555555555",
            1, "66666666-6666-4666-8666-666666666666", 1, null, expiry,
            "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"),
        BackendRuWireGuardConfig("192.0.2.1:51820", java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 7 }),
            "10.87.0.2/32", listOf("1.1.1.1"), 1280, listOf("0.0.0.0/0")),
    )

    @Test
    fun candidateWarmupRespectsProtocolAndManualSelection() = runBlocking {
        val context = Fixture(this).service
        val repository = SettingsRepository(context)
        val candidate = hysteriaCandidate("tls").copy(path = null)
        val session = BackendVpnSession(
            canConnect = true, profileCode = "auto", locationCode = "lv1", locationName = "Latvia",
            endpointCode = candidate.code, entryHost = candidate.entryHost, entryPort = candidate.entryPort,
            serverName = candidate.serverName, proxyType = candidate.proxyType, transport = candidate.transport,
            transportMode = candidate.transportMode, security = candidate.security, fingerprint = null,
            requestHost = null, path = null, alpn = null, allowInsecure = false, enableMux = false,
            randomUserAgent = false, publicKey = null, shortId = null, vpnUsername = "test",
            vpnSecret = "test-secret", flow = null, planCode = null,
            endpointCandidates = listOf(candidate, tcpCandidate("reality").copy(
                transport = "xhttp", transportMode = "stream-up", path = "/noki", flow = null,
            )),
        )
        for (mode in EndpointSelectionMode.entries) {
            for (protocol in com.noki.vpn.data.VpnProtocol.entries) {
                val settings = repository.updateSettings {
                    it.copy(isAuthenticated = true, backendAccessToken = "probe-token",
                        advancedSettings = it.advancedSettings.copy(
                            endpointSelectionMode = mode, protocol = protocol))
                }
                val calls = java.util.concurrent.atomic.AtomicInteger()
                val runner = EndpointProbeRunner(
                    context = context, repository = repository,
                    measureTcpDelay = { _, _, _ -> 10 },
                    measureNativeDelay = { _, _ -> calls.incrementAndGet(); 20L },
                )
                val result = runCatching {
                    runner.probeAutoCandidates(session, settings, isCurrent = { true },
                        networkKind = EndpointRankingPolicy.NetworkKind.WIFI, staggerMillis = 0L)
                }
                if (mode == EndpointSelectionMode.AUTO && protocol == com.noki.vpn.data.VpnProtocol.WIREGUARD) {
                    assertEquals(IllegalArgumentException::class.java, result.exceptionOrNull()?.javaClass)
                    assertEquals("wireguard_requires_ru_relay", result.exceptionOrNull()?.message)
                    assertEquals(0, calls.get())
                    continue
                }
                val outcomes = result.getOrThrow()
                val expected = if (mode == EndpointSelectionMode.MANUAL) emptySet() else when (protocol) {
                    com.noki.vpn.data.VpnProtocol.AUTO -> setOf("tls", "reality")
                    com.noki.vpn.data.VpnProtocol.TLS -> setOf("tls")
                    com.noki.vpn.data.VpnProtocol.REALITY -> setOf("reality")
                    com.noki.vpn.data.VpnProtocol.NOKINV -> emptySet()
                    com.noki.vpn.data.VpnProtocol.NAIVE -> emptySet()
                    com.noki.vpn.data.VpnProtocol.WIREGUARD -> emptySet()
                }
                assertEquals("$mode/$protocol", expected, outcomes.map { it.endpointCode }.toSet())
                assertEquals(expected.size, calls.get())
            }
        }
    }

    @Test
    fun candidateDeadlineRetainsCompletedAlternativeAndCancelsStalledProbe() = runBlocking {
        val started = mutableListOf<String>()
        val firstStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        var stalledCancelled = false
        val began = System.nanoTime()
        val result = EndpointProbeRunner.collectCandidateProbes(
            listOf(hysteriaCandidate("stalled"), hysteriaCandidate("healthy"), hysteriaCandidate("excluded")),
            deadlineMillis = 500L,
            staggerMillis = 50L,
        ) { candidate ->
            started += candidate.code
            if (candidate.code == "stalled") {
                firstStarted.complete(Unit)
                try { awaitCancellation() } finally { stalledCancelled = true }
            } else {
                assertEquals(true, firstStarted.isCompleted)
                org.junit.Assert.assertTrue((System.nanoTime() - began) / 1_000_000 >= 40L)
                EndpointProbeOutcome(candidate.code, false, null, 20L, null, 1, 1, true, false)
            }
        }
        assertEquals(listOf("stalled", "healthy"), started)
        assertEquals(listOf("healthy"), result.map { it.endpointCode })
        assertEquals(true, stalledCancelled)
        try {
            EndpointProbeRunner.collectCandidateProbes(listOf(hysteriaCandidate("cancelled")), 500L, 0L) {
                throw kotlinx.coroutines.CancellationException("session changed")
            }
            org.junit.Assert.fail("Context cancellation must not become a completed or failed candidate")
        } catch (_: kotlinx.coroutines.CancellationException) { }
    }

    @Test
    fun nativeProbeCancellationKeepsWorkerSlotsUntilCallsActuallyReturn() = runBlocking {
        val started = java.util.concurrent.CountDownLatch(2)
        val release = java.util.concurrent.CountDownLatch(1)
        val exited = java.util.concurrent.CountDownLatch(2)
        val cancelled = java.util.concurrent.atomic.AtomicInteger()
        val queuedStarted = java.util.concurrent.CountDownLatch(1)
        var delivered = 0
        val workers = (1..2).map {
            launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                EndpointProbeRunner.awaitNativeProbe(
                    measure = {
                        started.countDown()
                        try {
                            check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                            20L
                        } finally {
                            exited.countDown()
                        }
                    },
                    cancel = { cancelled.incrementAndGet() },
                )
                delivered++
            }
        }
        try {
            org.junit.Assert.assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS))
            workers.forEach { it.cancel() }
            assertEquals(2, cancelled.get())
            val queued = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                EndpointProbeRunner.awaitNativeProbe(
                    measure = { queuedStarted.countDown(); 30L },
                    cancel = { cancelled.incrementAndGet() },
                )
                delivered++
            }
            assertFalse(queuedStarted.await(100, java.util.concurrent.TimeUnit.MILLISECONDS))
            queued.cancel()
            assertEquals(3, cancelled.get())
            release.countDown()
            org.junit.Assert.assertTrue(exited.await(5, java.util.concurrent.TimeUnit.SECONDS))
            kotlinx.coroutines.withTimeout(5_000) {
                workers.forEach { it.join() }
                queued.join()
                assertEquals(40L, EndpointProbeRunner.awaitNativeProbe({ 40L }, {}))
            }
            assertEquals(1L, queuedStarted.count)
            assertEquals(0, delivered)
        } finally {
            release.countDown()
            workers.forEach { it.cancel() }
        }
    }

    @Test
    fun candidateProbeRejectsNativeResultsAfterContextInvalidation() = runBlocking {
        val context = Fixture(this).service
        val repository = SettingsRepository(context)
        val candidate = hysteriaCandidate("probe").copy(path = null)
        val session = BackendVpnSession(
            canConnect = true, profileCode = "auto", locationCode = "lv1", locationName = "Latvia",
            endpointCode = candidate.code, entryHost = candidate.entryHost, entryPort = candidate.entryPort,
            serverName = candidate.serverName, proxyType = candidate.proxyType, transport = candidate.transport,
            transportMode = candidate.transportMode, security = candidate.security, fingerprint = null,
            requestHost = null, path = null, alpn = null, allowInsecure = false, enableMux = false,
            randomUserAgent = false, publicKey = null, shortId = null, vpnUsername = "test",
            vpnSecret = "test-secret", flow = null, planCode = null, endpointCandidates = listOf(candidate),
        )
        for (change in listOf("cancel", "generation", "network", "logout", "native-cancel", "api-down", "valid")) {
            val settings = repository.updateSettings {
                it.copy(isAuthenticated = true, backendAccessToken = "probe-token-$change",
                    advancedSettings = it.advancedSettings.copy(endpointSelectionMode = EndpointSelectionMode.AUTO,
                        anonymousLogsEnabled = true, connectionLogsEnabled = true))
            }
            var generation = 1L
            var network = "network-a"
            var uploads = 0
            val before = repository.loadEndpointHealth(EndpointRankingPolicy.NetworkKind.WIFI)
            lateinit var job: kotlinx.coroutines.Job
            val runner = EndpointProbeRunner(
                context = context,
                repository = repository,
                endpointHealthReporter = com.noki.vpn.data.EndpointHealthEventReporter(
                    store = repository, upload = { _, _ -> uploads++ }, loadSettings = repository::load),
                measureTcpDelay = { host, _, _ ->
                    if (change == "api-down" && host == com.noki.vpn.data.NokiBackendConfig.backendProbeHost) null else 10
                },
                measureNativeDelay = { _, _ ->
                    when (change) {
                        "cancel" -> job.cancel()
                        "generation" -> generation++
                        "network" -> network = "network-b"
                        "logout" -> repository.clearAuthAndStageRefreshToken()
                        "native-cancel" -> throw kotlinx.coroutines.CancellationException("native cancelled")
                    }
                    20L
                },
            )
            job = kotlinx.coroutines.CoroutineScope(coroutineContext).launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                runner.probeAutoCandidates(session, settings,
                    isCurrent = { generation == 1L && network == "network-a" },
                    networkKind = EndpointRankingPolicy.NetworkKind.WIFI)
            }
            job.start()
            kotlinx.coroutines.withTimeout(5_000) { job.join() }
            val healthy = change == "valid" || change == "api-down"
            assertEquals(change, !healthy, job.isCancelled)
            if (healthy) {
                assertEquals(1, uploads)
                assertEquals((before["probe"]?.successCount ?: 0) + 1, repository.loadEndpointHealth(EndpointRankingPolicy.NetworkKind.WIFI)["probe"]?.successCount)
            } else {
                assertEquals(change, before, repository.loadEndpointHealth(EndpointRankingPolicy.NetworkKind.WIFI))
                assertEquals(change, 0, uploads)
                assertEquals(emptyList<com.noki.vpn.data.EndpointHealthEvent>(), repository.loadEndpointHealthEventQueue())
            }
        }
    }

    @Test
    fun geositeUpdateMustPreserveYoutubeAndEverySavedSelector() {
        val context = Fixture(kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)).service
        val repository = SettingsRepository(context)
        GeositeAsset.ensureBundledFallback(context)
        val original = GeositeAsset.file(context).readBytes()
        val update = GeositeAssetTest.release("changed.example")
        val version = GeositeAsset.decodeRelease(update.inputStream()).version
        for (youtube in listOf(true, false)) {
            val domains = if (youtube) emptyList() else listOf("geosite:category-ru@only_old_data")
            repository.updateSettings { current ->
                current.copy(
                    // Free accounts cannot keep the YouTube setting across a repository load.
                    userProfile = current.userProfile.copy(selectedPlanTier = "plus"),
                    advancedSettings = current.advancedSettings.copy(
                        youtubeNoAdsEnabled = youtube, alwaysOnDomains = domains,
                    ),
                )
            }
            val saved = repository.load().advancedSettings
            assertEquals(youtube, saved.youtubeNoAdsEnabled)
            assertEquals(domains, saved.alwaysOnDomains)
            val failure = org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                GeositeAsset.installForSavedRules(context, update, version)
            }
            assertEquals(if (youtube) "geosite_tag_unknown" else "geosite_selector_empty", failure.message)
            org.junit.Assert.assertArrayEquals(original, GeositeAsset.file(context).readBytes())
        }
    }

    @Test
    fun coreAssetRefreshReplacesEqualLengthDataAndPreservesOldFileOnFailure() {
        val context = Fixture(kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)).service
        val asset = context.assets.open("geodata.zip").use { it.readBytes() }
        val target = GeositeAsset.file(context)
        target.writeBytes(ByteArray(asset.size))
        GeositeAsset.ensureBundledFallback(context)
        org.junit.Assert.assertArrayEquals(asset, target.readBytes())
        val updated = GeositeAssetTest.release("added.example")
        GeositeAsset.install(context, updated)
        GeositeAsset.ensureBundledFallback(context)
        org.junit.Assert.assertArrayEquals(updated, target.readBytes())
        try {
            GeositeAsset.install(context, byteArrayOf(0x0a, 0x7f))
            org.junit.Assert.fail("Malformed geosite must fail")
        } catch (_: IllegalArgumentException) {
            org.junit.Assert.assertArrayEquals(updated, target.readBytes())
        }
    }

    @Test
    fun diagnosticQueuesAreClearedOnOptOutAndLocalLogsOnlyOnLogout() = runBlocking {
        val repository = SettingsRepository(Fixture(this).service)
        for (logout in listOf(false, true)) {
            val settings = repository.updateSettings {
                it.copy(isAuthenticated = true, backendAccessToken = "token",
                    advancedSettings = it.advancedSettings.copy(connectionLogsEnabled = true, anonymousLogsEnabled = true))
            }
            repository.recordAppLog("test", message = "local-only")
            repository.enqueueVpnIncident(com.noki.vpn.data.VpnIncidentReport(
                id = "incident", reason = "timeout", countryCode = "lv", locationCode = "lv1",
                recoveryAttempts = 1, outcome = "failed", occurredAt = "2026-09-19T00:00:00Z",
            ), settings)
            repository.saveEndpointHealthEventQueue(listOf(com.noki.vpn.data.EndpointHealthEvent(
                "endpoint", EndpointRankingPolicy.NetworkKind.WIFI,
                com.noki.vpn.data.EndpointHealthEventType.CONNECT_FAIL, false, false,
                com.noki.vpn.data.EndpointScoreBucket.BAD,
            )))
            if (logout) repository.clearAuthAndStageRefreshToken() else repository.updateSettings {
                it.copy(advancedSettings = it.advancedSettings.copy(anonymousLogsEnabled = false))
            }
            assertEquals(emptyList<com.noki.vpn.data.EndpointHealthEvent>(), repository.loadEndpointHealthEventQueue())
            assertEquals(emptyList<com.noki.vpn.data.VpnIncidentReport>(), repository.loadPendingVpnIncidents())
            assertEquals(!logout, repository.exportAppLogs().contains("local-only"))
        }
    }

    @Test
    fun accountChangeClearsCachedNokiNvEvenIfPreviousLogoutOnlyClearedUuid() {
        val repository = SettingsRepository(Robolectric.buildService(AppVpnService::class.java).get())
        val first = repository.updateSettings {
            it.copy(isAuthenticated = true, backendAccessToken = "first",
                advancedSettings = it.advancedSettings.copy(ruRelayEnabled = false),
                profile = it.profile.copy(endpointCode = "nv", host = "nv.example", proxyType = "nokinv",
                    transport = "nokinv", transportMode = "quic", security = "tls", serverName = "nv.example",
                    nokinvToken = "A".repeat(43), nokinvCredentialGeneration = 3),
                endpointOptions = listOf(com.noki.vpn.data.VpnEndpointOption(code = "nv")))
        }
        assertTrue(RuntimeProfilePolicy.isCachedProfileUsable(first))
        repository.clearAuthAndStageRefreshToken()
        val cleared = repository.load()
        assertEquals("", cleared.profile.nokinvToken)
        assertTrue(cleared.endpointOptions.isEmpty())

        repository.updateSettings { cleared.copy(profile = first.profile, endpointOptions = first.endpointOptions) }
        assertFalse(RuntimeProfilePolicy.isCachedProfileUsable(RuntimeProfilePolicy.normalize(repository.load())))
        repository.replaceAuthAndStagePreviousRefreshToken(com.noki.vpn.data.BackendAuthTokens("second"))
        assertFalse(RuntimeProfilePolicy.isCachedProfileUsable(repository.load()))
    }

    @Test
    fun blockedRecoveryReplacesTunnelOnlyWhenApplicationRulesDiffer() = runBlocking {
        for (changed in listOf(false, true)) {
            val fixture = Fixture(this, probeFallback = true, workingEndpoint = null)
            fixture.enableKillSwitch()
            fixture.saveSettings(fixture.savedSettings().copy(filterMode = com.noki.vpn.data.AppFilterMode.ALL_APPS))
            fixture.startPrepared(EndpointSelectionMode.MANUAL, freshRecovery = true)
            assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
            val retained = object : TunHandle {
                override val fd = 9
                override val routingRules = AppVpnRoutingRules.Ready(disallowedPackages =
                    setOf(fixture.service.packageName) + if (changed) setOf("old.exclusion") else emptySet())
                var closed = false
                override fun close() { closed = true }
            }
            fixture.orchestrator.replaceTunnel(retained)
            fixture.workingEndpoint = "tcp1"
            fixture.invoke("reconnectFailedClosedVpn", false)
            fixture.orchestrator.activeTransitionJob()!!.join()
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
            assertEquals(changed, retained.closed)
            assertEquals(changed, fixture.orchestrator.currentTunnel() !== retained)
            fixture.stop(1)
            fixture.orchestrator.activeTransitionJob()!!.join()
        }
    }

    @Test
    fun killSwitchRetainsTunnelAcrossFailuresAndRestartUntilExplicitStop() = runBlocking {
        val fixture = Fixture(this)
        fixture.enableKillSwitch()
        fixture.useOfflinePreparation()
        val tunnel = fixture.orchestrator.currentTunnel()
        fixture.prepareFailure(java.io.IOException("network lost"))
        assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
        assertEquals(tunnel, fixture.orchestrator.currentTunnel())
        assertFalse(shadowOf(fixture.service).isStoppedBySelf)

        fixture.prepareFailure(IllegalStateException("auth_required"))
        assertEquals(tunnel, fixture.orchestrator.currentTunnel())
        fixture.invoke("restartVpn", VpnPreparationStrategy.FreshOnly)
        fixture.orchestrator.activeTransitionJob()!!.join()
        assertEquals(tunnel, fixture.orchestrator.currentTunnel())
        assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())

        fixture.stop(1)
        fixture.orchestrator.activeTransitionJob()!!.join()
        assertNull(fixture.orchestrator.currentTunnel())
        assertEquals(VpnConnectionState.DISCONNECTED, fixture.orchestrator.currentState())
    }

    @Test
    fun killSwitchKeepsFailedStartupAndInvalidatedReadinessBlocked() = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = null)
        fixture.enableKillSwitch()
        fixture.startPrepared()
        assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
        org.junit.Assert.assertNotNull(fixture.orchestrator.currentTunnel())
        fixture.stop(1)
        fixture.orchestrator.activeTransitionJob()!!.join()

        fixture.onProbe = { fixture.orchestrator.invalidate() }
        fixture.startPrepared()
        org.junit.Assert.assertNotNull(fixture.orchestrator.currentTunnel())
        fixture.stop(2)
        fixture.orchestrator.activeTransitionJob()!!.join()
    }

    @Test
    fun connectedLatencyIsReplayedOnStateQueriesAndClearedOnStop() = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1")
        fixture.startPrepared()
        val publish = AppVpnService::class.java.getDeclaredMethod("broadcastState",
            VpnConnectionState::class.java, String::class.java, String::class.java, Int::class.javaObjectType)
            .apply { isAccessible = true }
        publish.invoke(fixture.service, VpnConnectionState.CONNECTED, "", "lv1", 30)
        assertEquals(30, AppVpnService.liveRuntimeState().latencyMs)
        fixture.invoke("broadcastCurrentState")
        val query = shadowOf(fixture.service).broadcastIntents.last {
            it.action == AppVpnService.ACTION_STATE_CHANGED
        }
        assertEquals(30, query.getIntExtra(AppVpnService.EXTRA_LATENCY_MS, 0))

        fixture.set("connectedAtMillis", checkNotNull(AppVpnService.liveRuntimeState().connectedAtMillis) + 1L)
        fixture.invoke("broadcastCurrentState")
        assertNull(AppVpnService.liveRuntimeState().latencyMs)
        publish.invoke(fixture.service, VpnConnectionState.CONNECTED, "", "lv1", 87)

        fixture.stop(1)
        fixture.orchestrator.activeTransitionJob()!!.join()
        assertNull(AppVpnService.liveRuntimeState().latencyMs)
        val stopped = shadowOf(fixture.service).broadcastIntents.last {
            it.action == AppVpnService.ACTION_STATE_CHANGED
        }
        assertEquals(0, stopped.getIntExtra(AppVpnService.EXTRA_LATENCY_MS, 0))
    }

    @Test
    fun nativeCarrierFollowsTheExistingTickAndClearsOnResetAndStopWithoutLosingGamingLabel() = runBlocking {
        val fixture = Fixture(this)
        fixture.set("connectedAtMillis", 1234L)
        val profile = com.noki.vpn.data.VlessProfile(endpointCode = "nv", proxyType = "nokinv", transport = "nokinv")
        fun label(gaming: Boolean = false): String {
            val live = AppVpnService.liveRuntimeState()
            return com.noki.vpn.ui.protocolCardLabel(com.noki.vpn.AppUiState(
                profile = profile, connectionState = live.state, nokiNvCarrier = live.nokiNvCarrier,
                advancedSettings = com.noki.vpn.data.AdvancedSettings(gamingModeEnabled = gaming),
                personalizationSettings = com.noki.vpn.data.PersonalizationSettings(language = com.noki.vpn.data.AppLanguage.RU),
            ), autoEndpointSelection = true)
        }
        for (carrier in listOf("quic")) {
            fixture.runtimeCarrier = carrier
            fixture.invoke("updateActiveNotification")
            assertEquals(carrier, AppVpnService.liveRuntimeState().nokiNvCarrier)
            val broadcast = shadowOf(fixture.service).broadcastIntents.last {
                it.action == AppVpnService.ACTION_STATE_CHANGED
            }
            assertEquals(carrier, broadcast.getStringExtra(AppVpnService.EXTRA_NOKINV_CARRIER))
            assertEquals("NokiNV", label())
            assertEquals("NokiNV / gaming", label(gaming = true))
        }
        fixture.runtimeCarrier = ""
        fixture.invoke("updateActiveNotification")
        assertEquals("", AppVpnService.liveRuntimeState().nokiNvCarrier)
        assertEquals("NokiNV", label())
        fixture.runtimeCarrier = "quic"
        fixture.invoke("updateActiveNotification")
        fixture.stop(1)
        fixture.orchestrator.activeTransitionJob()!!.join()
        assertEquals("", AppVpnService.liveRuntimeState().nokiNvCarrier)
        assertEquals("Auto (NokiNV)", label())
        val stopped = shadowOf(fixture.service).broadcastIntents.last {
            it.action == AppVpnService.ACTION_STATE_CHANGED
        }
        assertEquals("", stopped.getStringExtra(AppVpnService.EXTRA_NOKINV_CARRIER))
    }

    @Test
    fun startupReadinessPassesAllTargetsInOneNativeDeadline() = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = null)
        fixture.runtimeRunning = true
        fixture.startedEndpoints += "tcp1"
        fixture.onProbe = {
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(1_800L))
            fixture.workingEndpoint = "tcp1"
        }
        val start = android.os.SystemClock.elapsedRealtime()
        assertEquals(30L, fixture.measureReadiness(fastStartup = true))
        assertEquals(listOf(3_000L), fixture.probeTimeouts)
        assertEquals(listOf(VpnProbePlanPolicy.connectedTargets(false).map { it.url }), fixture.readinessCandidates)
        assertEquals(listOf(false), fixture.watchdogProbes)
        org.junit.Assert.assertTrue(android.os.SystemClock.elapsedRealtime() - start <= VpnProbePlanPolicy.STARTUP_TOTAL_TIMEOUT_MILLIS)
    }

    @Test
    fun healthyExplicitServerCachedStartDoesNotScheduleASelectionRefresh(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1")
        val node = "11111111-1111-4111-8111-111111111111"
        fixture.startPrepared(EndpointSelectionMode.MANUAL, nodeId = node)
        fixture.saveSettings(fixture.savedSettings().let { it.copy(userProfile = it.userProfile.copy(
            serverSelectionMode = com.noki.vpn.data.ServerSelectionMode.SERVER, selectedNodeId = node)) })
        val requests = java.util.concurrent.atomic.AtomicInteger()
        fixture.useOfflinePreparation(onPrepare = { requests.incrementAndGet() })
        fixture.stop(1)
        fixture.orchestrator.activeTransitionJob()?.join()
        fixture.startAccount(VpnPreparationStrategy.CachedFirst)
        fixture.orchestrator.activeTransitionJob()?.join()
        assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
        val owner = fixture.orchestrator.snapshot().owner
        val starts = fixture.startedEndpoints.size
        val stops = fixture.runtimeStops
        try {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
            yield()
            fixture.orchestrator.activeTransitionJob()?.join()
            assertEquals("A healthy cached session must not create a fresh VPN session", 0, requests.get())
            assertEquals(owner, fixture.orchestrator.snapshot().owner)
            assertEquals(starts, fixture.startedEndpoints.size)
            assertEquals(stops, fixture.runtimeStops)
        } finally {
            fixture.stop(1)
            fixture.orchestrator.activeTransitionJob()?.join()
        }
    }

    @Test
    fun watchdogUsesLivenessWithoutReplacingHealthyRuntime(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1")
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        val settings = checkNotNull(fixture.orchestrator.currentSettings())
        val owner = checkNotNull(fixture.orchestrator.snapshot().owner)
        val tunnel = fixture.orchestrator.currentTunnel()
        val starts = fixture.startedEndpoints.size
        val stops = fixture.runtimeStops
        val watchdog = VpnWatchdogController(
            HandlerDelayedTaskScheduler(android.os.Handler(Looper.getMainLooper())),
            { 0L }, fixture::launchWatchdogProbe, { false })
        fixture.set("watchdogController", watchdog)
        watchdog.start(ConnectedWatchdogPolicy.Owner(owner.generationId,
            System.identityHashCode(tunnel), owner.coreId), settings, initialVpnEvidence = false)
        fixture.watchdogProbes.clear()
        try {
            watchdog.forceProbe()
            kotlinx.coroutines.withTimeout(5_000) { while (!watchdog.hasFreshVpnEvidence()) yield() }
            assertEquals(listOf(true), fixture.watchdogProbes)
            assertEquals(4_000L, fixture.probeTimeouts.last())
            assertEquals(VpnProbePlanPolicy.connectedTargets(false).map { it.url }, fixture.readinessCandidates.last())
            assertEquals(starts, fixture.startedEndpoints.size)
            assertEquals(stops, fixture.runtimeStops)
            org.junit.Assert.assertSame(tunnel, fixture.orchestrator.currentTunnel())
        } finally {
            watchdog.stop(null)
            fixture.stop(1)
            fixture.orchestrator.activeTransitionJob()?.join()
        }
    }

    @Test
    fun requestedLatencyWithoutDirectLocationPublishesFreshSamplesAndCoalescesConcurrentRefreshes() = runBlocking {
        val fixture = Fixture(this)
        val repository = SettingsRepository(fixture.service)
        val settings = repository.load().let {
            it.copy(userProfile = it.userProfile.copy(selectedServerCode = ""),
                advancedSettings = it.advancedSettings.copy(ruRelayEnabled = true))
        }
        var measured = 40
        var probes = 0
        val samples = mutableListOf<Int>()
        val coordinator = VpnStatsCoordinator(
            repository = repository,
            scope = this,
            scheduler = object : DelayedTaskScheduler {
                override fun schedule(owner: Any, delayMillis: Long, task: () -> Unit) = Unit
                override fun cancel(owner: Any) = Unit
            },
            measureConnectedLatencyMs = { probes++; yield(); measured },
            onLatencySample = { _, latency -> samples += latency },
        )
        coordinator.start(settings, RuntimeOwner(1L, 1L), checkNotNull(fixture.orchestrator.currentTunnel()))
        coordinator.recordInitialLatency(settings, RuntimeOwner(1L, 1L), 25L)
        assertEquals(listOf(25), samples)
        coordinator.refreshLatency()
        coordinator.refreshLatency()
        repeat(3) { yield() }
        assertEquals(listOf(25, 40), samples)
        assertEquals(1, probes)
        measured = 75
        coordinator.refreshLatency()
        repeat(3) { yield() }
        assertEquals(listOf(25, 40, 75), samples)
        coordinator.refreshLatency()
        coordinator.reset()
        repeat(3) { yield() }
        assertEquals(listOf(25, 40, 75), samples)
    }

    @Test
    fun watchdogWaitsForStatsReadinessWithoutCountingNativeContentionAsFailure(): Unit = runBlocking {
        val workers = kotlinx.coroutines.SupervisorJob()
        val scope = CoroutineScope(workers + kotlinx.coroutines.Dispatchers.IO)
        val fixture = Fixture(scope, probeFallback = true, workingEndpoint = "tcp1")
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared()
        val settings = checkNotNull(fixture.orchestrator.currentSettings())
        val runtimeOwner = checkNotNull(fixture.orchestrator.snapshot().owner)
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val samples = Collections.synchronizedList(mutableListOf<Int>())
        val stats = VpnStatsCoordinator(SettingsRepository(fixture.service), scope,
            HandlerDelayedTaskScheduler(android.os.Handler(Looper.getMainLooper())),
            { fixture.measureReadiness()?.toInt() }, { _, latency -> samples += latency })
        val watchdog = VpnWatchdogController(
            HandlerDelayedTaskScheduler(android.os.Handler(Looper.getMainLooper())),
            android.os.SystemClock::elapsedRealtime, fixture::launchWatchdogProbe, { false })
        fixture.set("watchdogController", watchdog)
        fixture.onProbe = {
            if (entered.count > 0L) {
                entered.countDown()
                check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
            }
        }
        try {
            stats.start(settings, runtimeOwner, checkNotNull(fixture.orchestrator.currentTunnel()))
            stats.refreshLatency()
            org.junit.Assert.assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            watchdog.start(ConnectedWatchdogPolicy.Owner(runtimeOwner.generationId,
                System.identityHashCode(fixture.orchestrator.currentTunnel()), runtimeOwner.coreId),
                settings, initialVpnEvidence = false)
            watchdog.forceProbe()
            fixture.busyProbeObserved.await(1, java.util.concurrent.TimeUnit.SECONDS)
            release.countDown()
            kotlinx.coroutines.withTimeout(5_000) { workers.children.toList().forEach { it.join() } }
            assertEquals(listOf(30), samples)
            org.junit.Assert.assertTrue("watchdog must observe the healthy VPN after the stats probe", watchdog.hasFreshVpnEvidence())
            assertEquals(0, fixture.busyProbes.get())
            assertEquals(listOf("tcp1"), fixture.startedEndpoints)
        } finally {
            release.countDown()
            stats.reset()
            watchdog.stop(null)
            workers.cancel()
        }
    }

    @Test
    fun cancelledReadinessWaiterDoesNotCancelStatsOrConsumeTheRebindBudget(): Unit = runBlocking {
        val workers = kotlinx.coroutines.SupervisorJob()
        val scope = CoroutineScope(workers + kotlinx.coroutines.Dispatchers.IO)
        val fixture = Fixture(scope)
        fixture.useRuSession(ruSession())
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        fixture.onProbe = {
            if (entered.count > 0L) {
                entered.countDown()
                check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
            }
        }
        val active = scope.async { fixture.measureReadiness() }
        try {
            org.junit.Assert.assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val queued = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { fixture.measureReadiness() }
            queued.cancel()
            queued.join()
            org.junit.Assert.assertTrue("the cancelled waiter must still have been waiting for the probe owner", queued.isCancelled)
            assertEquals(0, fixture.probeCancels.get())
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated)
            fixture.busyProbeObserved.await(1, java.util.concurrent.TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(11))
            release.countDown()
            assertEquals(30L, active.await())
            kotlinx.coroutines.withTimeout(5_000) { workers.children.toList().forEach { it.join() } }
            org.junit.Assert.assertNotNull("queued rebind must receive a fresh readiness budget", fixture.orchestrator.currentUnderlay())
            assertEquals(0, fixture.busyProbes.get())
            assertEquals(0, fixture.probeCancels.get())
            assertEquals(1, fixture.runtimeRebinds)
        } finally {
            release.countDown()
            fixture.invoke("cancelDelayedVpnCallbacks")
            workers.cancel()
        }
    }

    @Test
    fun directNetworkHandoverKeepsTunnelCoreOwnerAndTimerWithoutPreparingAgain(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1")
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        fixture.useOfflinePreparation(java.io.IOException("API must not be used")) { error("unexpected API preparation") }
        val tunnel = fixture.orchestrator.currentTunnel()
        val owner = fixture.orchestrator.snapshot().owner
        val generation = fixture.orchestrator.currentGenerationId()
        val starts = fixture.startedEndpoints.size
        val stops = fixture.runtimeStops
        fixture.orchestrator.updateUnderlay(UnderlyingNetworkSnapshot(
            EndpointRankingPolicy.NetworkKind.CELLULAR, "previous-cellular", true, "previous"))
        fixture.observeNetwork(UnderlyingNetworkAvailability.Validated)
        yield()
        assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
        assertEquals(tunnel, fixture.orchestrator.currentTunnel())
        assertEquals(owner, fixture.orchestrator.snapshot().owner)
        assertEquals(generation, fixture.orchestrator.currentGenerationId())
        assertEquals(starts, fixture.startedEndpoints.size)
        assertEquals(stops, fixture.runtimeStops)
        assertEquals(1, fixture.runtimeRebinds)
        org.junit.Assert.assertNotNull(fixture.orchestrator.currentUnderlay())
        fixture.observeNetwork(UnderlyingNetworkAvailability.Validated)
        yield()
        assertEquals(1, fixture.runtimeRebinds)
        fixture.stop(1)
        fixture.orchestrator.activeTransitionJob()?.join()
    }

    @Test
    fun healthyConnectionDoesNotNeedAnUnlockOrAScreenProbe(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        fixture.watchdogProbes.clear()
        try {
            fixture.invoke("handleScreenStateChanged", false)
            fixture.invoke("handleScreenStateChanged", true)
            fixture.awaitWakeProbe()
            assertTrue(fixture.watchdogProbes.isEmpty())
            assertEquals(0, fixture.runtimeWakes)
            assertEquals(0, fixture.runtimeRebinds)
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun lockedPhoneChecksAnUnvalidatedButWorkingNetworkWithoutClosingSockets(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        val before = fixture.orchestrator.snapshot()
        val keyguard = checkNotNull(fixture.service.getSystemService(android.app.KeyguardManager::class.java))
        shadowOf(keyguard).setIsDeviceLocked(true)
        fixture.watchdogProbes.clear()
        try {
            fixture.invoke("handleScreenStateChanged", false)
            fixture.observeNetwork(UnderlyingNetworkAvailability.Unvalidated)
            fixture.onProbe = { assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState()) }
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
            kotlinx.coroutines.withTimeout(5_000L) { while (fixture.watchdogProbes.isEmpty()) yield() }
            fixture.orchestrator.withLifecycleLock { }
            assertEquals(listOf(true), fixture.watchdogProbes)
            assertEquals(0, fixture.runtimeRebinds)
            assertEquals(before.owner, fixture.orchestrator.snapshot().owner)
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun watchdogRevokesFailedVpnProofWhileAndroidStillReportsUnvalidated(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        val before = fixture.orchestrator.snapshot()
        val main = shadowOf(Looper.getMainLooper())
        fixture.watchdogProbes.clear()
        try {
            fixture.invoke("handleScreenStateChanged", false)
            fixture.observeNetwork(UnderlyingNetworkAvailability.Unvalidated)
            main.idleFor(java.time.Duration.ofSeconds(2))
            kotlinx.coroutines.withTimeout(5_000L) { while (fixture.watchdogProbes.isEmpty()) yield() }
            fixture.orchestrator.withLifecycleLock { }
            fixture.workingEndpoint = null
            main.idleFor(java.time.Duration.ofSeconds(60))
            fixture.awaitWakeProbe()
            main.idleFor(java.time.Duration.ofSeconds(2))
            fixture.awaitWakeProbe()
            assertEquals(VpnConnectionState.CONNECTING, fixture.orchestrator.currentState())
            assertEquals(before.owner, fixture.orchestrator.snapshot().owner)
            fixture.workingEndpoint = "tcp1"
            main.idle()
            kotlinx.coroutines.withTimeout(5_000L) {
                while (fixture.orchestrator.currentState() != VpnConnectionState.CONNECTED) yield()
            }
            assertEquals(before.owner, fixture.orchestrator.snapshot().owner)
            assertEquals(0, fixture.runtimeRebinds)
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun overdueCheckRunsOnceInDeepSleepAndReleasesCpuAfterConfirmation(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        val power = shadowOf(checkNotNull(fixture.service.getSystemService(android.os.PowerManager::class.java)))
        val alarms = vpnAlarms(fixture)
        val main = shadowOf(Looper.getMainLooper())
        power.turnScreenOn(true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        val before = fixture.orchestrator.snapshot()
        fixture.watchdogProbes.clear()
        try {
            assertTrue(alarms.scheduledAlarms.isEmpty())
            power.turnScreenOn(false)
            repeat(2) { fixture.invoke("handleScreenStateChanged", false) }
            val alarm = requireSingleAlarm(alarms)
            assertEquals(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, alarm.getType())
            assertTrue(alarm.isAllowWhileIdle())
            assertEquals(0L, alarm.getIntervalMs())
            val wait = alarm.getTriggerAtMs() - android.os.SystemClock.elapsedRealtime()
            assertTrue(wait in 299_000L..300_000L)
            val uptime = android.os.SystemClock.uptimeMillis()
            org.robolectric.shadows.ShadowSystemClock.simulateDeepSleep(java.time.Duration.ofMinutes(6))
            assertEquals(uptime, android.os.SystemClock.uptimeMillis())
            assertTrue(fixture.watchdogProbes.isEmpty())
            fixture.workingEndpoint = null
            alarms.fireAlarm(alarm)
            main.idle()
            fixture.awaitWakeProbe()
            assertEquals(listOf(true), fixture.watchdogProbes)
            val lock = checkNotNull(org.robolectric.shadows.ShadowPowerManager.getLatestWakeLock())
            assertTrue(lock.isHeld)
            assertTrue(requireSingleAlarm(alarms) !== alarm)
            fixture.workingEndpoint = "tcp1"
            main.idleFor(java.time.Duration.ofSeconds(2))
            fixture.awaitWakeProbe()
            assertFalse(lock.isHeld)
            power.turnScreenOn(true)
            fixture.invoke("handleScreenStateChanged", true)
            fixture.awaitWakeProbe()
            assertTrue(alarms.scheduledAlarms.isEmpty())
            assertEquals(listOf(true, true), fixture.watchdogProbes)
            assertEquals(before.owner, fixture.orchestrator.snapshot().owner)
            assertEquals(0, fixture.runtimeRebinds)
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun sleepingTunnelSamplesTheRestoredNetworkEvenIfTheCallbackWasMissed(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        val power = shadowOf(checkNotNull(fixture.service.getSystemService(android.os.PowerManager::class.java)))
        val alarms = vpnAlarms(fixture)
        val main = shadowOf(Looper.getMainLooper())
        power.turnScreenOn(true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        val original = fixture.orchestrator.currentTunnel()
        try {
            power.turnScreenOn(false)
            fixture.invoke("handleScreenStateChanged", false)
            fixture.observeNetwork(UnderlyingNetworkAvailability.None)
            main.idleFor(java.time.Duration.ofSeconds(3))
            yield()
            fixture.orchestrator.withLifecycleLock {}
            assertEquals(VpnConnectionState.CONNECTING, fixture.orchestrator.currentState())
            val alarm = requireSingleAlarm(alarms)
            fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated, networkId = 102)
            org.robolectric.shadows.ShadowSystemClock.simulateDeepSleep(java.time.Duration.ofMinutes(6))
            alarms.fireAlarm(alarm)
            main.idle()
            kotlinx.coroutines.withTimeout(5_000L) {
                while (fixture.orchestrator.currentState() != VpnConnectionState.CONNECTED) yield()
            }
            assertEquals(1, fixture.runtimeRebinds)
            assertEquals(original, fixture.orchestrator.currentTunnel())
            assertEquals("102", fixture.orchestrator.currentUnderlay()?.network?.toString())
        } finally {
            power.turnScreenOn(true)
            fixture.stop(1)
            fixture.orchestrator.activeTransitionJob()?.join()
        }
    }

    @Test
    fun wakingTheScreenOnlyCancelsTheWatchdogAndKeepsRuRenewal(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        val alarms = vpnAlarms(fixture)
        val power = shadowOf(checkNotNull(fixture.service.getSystemService(android.os.PowerManager::class.java)))
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        try {
            fixture.useRuSession(ruSession(System.currentTimeMillis() + 7_200_000L))
            val owner = checkNotNull(fixture.orchestrator.snapshot().owner)
            fixture.invoke("scheduleEntryRouteExpiry", owner, fixture.savedSettings())
            val renewal = requireSingleAlarm(alarms)
            power.turnScreenOn(false)
            fixture.invoke("handleScreenStateChanged", false)
            assertEquals(2, alarms.scheduledAlarms.size)
            val watchdog = alarms.scheduledAlarms.single { it !== renewal }
            assertTrue(watchdog.getTriggerAtMs() < renewal.getTriggerAtMs())
            power.turnScreenOn(true)
            fixture.invoke("handleScreenStateChanged", true)
            assertTrue(requireSingleAlarm(alarms) === renewal)
            assertEquals(0, fixture.runtimeRebinds)
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
        assertTrue(alarms.scheduledAlarms.isEmpty())
    }

    @Test
    fun replacingAndStoppingLockedRuntimeCancelItsWatchdogAlarm(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        val alarms = vpnAlarms(fixture)
        shadowOf(checkNotNull(fixture.service.getSystemService(android.os.PowerManager::class.java))).turnScreenOn(false)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        try {
            val old = requireSingleAlarm(alarms)
            assertTrue(fixture.replaceConnected())
            assertTrue(requireSingleAlarm(alarms) !== old)
            @Suppress("DEPRECATION")
            assertTrue(shadowOf(old.operation).isCanceled)
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
        assertTrue(alarms.scheduledAlarms.isEmpty())
    }

    @Test
    fun lockedSettingsKeepTheEncryptedHealthQueueIntactUntilItCanBeRead(): Unit = runBlocking {
        val fixture = Fixture(this)
        val repository = SettingsRepository(fixture.service)
        val settings = repository.updateSettings {
            it.copy(isAuthenticated = true, backendAccessToken = "first-account",
                advancedSettings = it.advancedSettings.copy(ruRelayEnabled = false, anonymousLogsEnabled = true))
        }
        val preferences = fixture.service.getSharedPreferences(
            com.noki.vpn.data.SETTINGS_PREFERENCES_NAME, android.content.Context.MODE_PRIVATE)
        val key = "endpoint_health_events_json_encrypted_v1"
        val queued = EndpointHealthEvent("queued", EndpointRankingPolicy.NetworkKind.WIFI,
            EndpointHealthEventType.ACTIVE_PROBE_SUCCESS, true, false, EndpointScoreBucket.GOOD)
        repository.saveEndpointHealthEventQueue(listOf(queued))
        val saved = checkNotNull(preferences.getString(key, null))
        preferences.edit().putString(key, "unreadable").apply()
        val uploads = mutableListOf<String>()
        val reporter = EndpointHealthEventReporter(repository, upload = { token, _ -> uploads += token },
            loadSettings = repository::load)
        reporter.recordEvent(settings, queued.copy(endpointCode = "new"))
        reporter.flush(settings)
        assertTrue(uploads.isEmpty())
        assertEquals("unreadable", preferences.getString(key, null))
        org.junit.Assert.assertThrows(SettingsUnavailableException::class.java) {
            repository.saveEndpointHealthEventQueue(emptyList())
        }
        assertEquals("unreadable", preferences.getString(key, null))
        preferences.edit().putString(key, saved).apply()
        assertEquals(listOf(queued), repository.loadEndpointHealthEventQueue())
        val next = repository.updateSettings {
            it.copy(backendAccessToken = "second-account", userProfile = it.userProfile.copy(backendUserId = "second"))
        }
        reporter.flush(next)
        reporter.recordEvent(settings, queued)
        assertTrue(uploads.isEmpty())
        assertTrue(repository.loadEndpointHealthEventQueue().isEmpty())
    }

    @Test
    fun lockedSettingsBeforeWatchdogProbePreserveRuntimeAndResumeOnTimer(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        val owner = fixture.orchestrator.snapshot().owner
        val main = shadowOf(Looper.getMainLooper())
        fixture.watchdogProbes.clear()
        try {
            fixture.invoke("handleScreenStateChanged", true)
            fixture.settingsUnavailable = true
            main.idleFor(java.time.Duration.ofSeconds(25))
            assertTrue(fixture.watchdogProbes.isEmpty())
            assertEquals("settings_unavailable", AppVpnService.liveRuntimeState().reason)
            assertEquals(owner, fixture.orchestrator.snapshot().owner)
            fixture.settingsUnavailable = false
            main.idleFor(java.time.Duration.ofSeconds(20))
            fixture.awaitWakeProbe()
            assertEquals(listOf(true), fixture.watchdogProbes.toList())
            assertEquals(owner, fixture.orchestrator.snapshot().owner)
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
            assertNull(AppVpnService.liveRuntimeState().reason)
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun lockedSettingsDuringProbeDiscardItsFailureAndAllowFreshEvidence(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        val owner = fixture.orchestrator.snapshot().owner
        val main = shadowOf(Looper.getMainLooper())
        fixture.watchdogProbes.clear()
        try {
            fixture.invoke("handleScreenStateChanged", true)
            fixture.workingEndpoint = null
            fixture.onProbe = { fixture.settingsUnavailable = true }
            main.idleFor(java.time.Duration.ofSeconds(20))
            fixture.awaitWakeProbe()
            assertEquals("settings_unavailable", AppVpnService.liveRuntimeState().reason)
            fixture.onProbe = {}
            fixture.settingsUnavailable = false
            fixture.workingEndpoint = "tcp1"
            main.idleFor(java.time.Duration.ofSeconds(2))
            fixture.awaitWakeProbe()
            assertEquals(listOf(true, true), fixture.watchdogProbes.toList())
            assertEquals(owner, fixture.orchestrator.snapshot().owner)
            assertEquals(listOf("tcp1"), fixture.startedEndpoints)
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun interactiveWatchdogRecoversFromProbeExceptionAndConfirmsAgainstAllTargets(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        val before = fixture.orchestrator.snapshot()
        fixture.readinessCandidates.clear()
        val main = shadowOf(Looper.getMainLooper())
        try {
            fixture.invoke("handleScreenStateChanged", true)
            fixture.onProbe = { throw java.io.IOException("probe interrupted") }
            main.idleFor(java.time.Duration.ofSeconds(20))
            fixture.awaitWakeProbe()
            assertEquals(1, fixture.readinessCandidates.single().size)
            fixture.onProbe = {}
            main.idleFor(java.time.Duration.ofSeconds(2))
            fixture.awaitWakeProbe()
            assertEquals(2, fixture.readinessCandidates.size)
            assertEquals(VpnProbePlanPolicy.connectedTargets(false).map { it.url }, fixture.readinessCandidates.last())
            assertEquals(before.owner, fixture.orchestrator.snapshot().owner)
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun backgroundWatchdogConfirmsAStalledPathWithoutUnlock(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        val before = fixture.orchestrator.snapshot()
        shadowOf(checkNotNull(fixture.service.getSystemService(android.app.KeyguardManager::class.java))).setIsDeviceLocked(true)
        fixture.watchdogProbes.clear()
        try {
            fixture.invoke("handleScreenStateChanged", false)
            fixture.workingEndpoint = null
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(60))
            fixture.awaitWakeProbe()
            assertEquals(listOf(true), fixture.watchdogProbes)
            fixture.workingEndpoint = "tcp1"
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
            fixture.awaitWakeProbe()
            assertEquals(listOf(true, true), fixture.watchdogProbes)
            assertEquals(0, fixture.runtimeRebinds)
            assertEquals(before.owner, fixture.orchestrator.snapshot().owner)
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun backgroundWatchdogNoticesANetworkChangeEvenWithoutACallback(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        val before = fixture.orchestrator.snapshot()
        try {
            fixture.invoke("handleScreenStateChanged", false)
            fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated, networkId = 102)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(60))
            yield()
            fixture.orchestrator.withLifecycleLock { }
            fixture.awaitWakeProbe()
            assertEquals(1, fixture.runtimeRebinds)
            assertEquals("102", fixture.orchestrator.currentUnderlay()?.network?.toString())
            assertEquals(before.owner, fixture.orchestrator.snapshot().owner)
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun idleExitChecksTheSameRuntimeWhileLockedWithoutRestartingOrChangingSelection(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        val before = fixture.orchestrator.snapshot()
        val tunnel = fixture.orchestrator.currentTunnel()
        val starts = fixture.startedEndpoints.toList()
        val stops = fixture.runtimeStops
        try {
            fixture.invoke("handleScreenStateChanged", false)
            shadowOf(checkNotNull(fixture.service.getSystemService(android.app.KeyguardManager::class.java))).setIsDeviceLocked(true)
            fixture.invoke("resumeAfterDeviceIdle")
            fixture.awaitWakeProbe()
            assertEquals(1, fixture.runtimeWakes)
            assertEquals(0, fixture.runtimeRebinds)
            assertEquals(starts, fixture.startedEndpoints)
            assertEquals(stops, fixture.runtimeStops)
            assertEquals(before.owner, fixture.orchestrator.snapshot().owner)
            assertEquals(before.activeSettings, fixture.orchestrator.currentSettings())
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            assertEquals(true, fixture.watchdogProbes.last())
            assertEquals(VpnProbePlanPolicy.WATCHDOG_TOTAL_TIMEOUT_MILLIS, fixture.probeTimeouts.last())
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun unansweredAppTrafficAfterHandoverOnlyRequestsAnExtraProbe(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        val tunnel = fixture.orchestrator.currentTunnel()
        try {
            listOf(0, 1, -1).forEachIndexed { index, response ->
                fixture.tunResponse = response
                fixture.watchdogProbes.clear()
                fixture.observeNetwork(UnderlyingNetworkAvailability.Validated, networkId = 102 + index)
                kotlinx.coroutines.withTimeout(5_000L) { while (fixture.runtimeRebinds <= index) yield() }
                fixture.orchestrator.withLifecycleLock {}
                fixture.awaitWakeProbe()
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(6))
                yield()
                fixture.orchestrator.withLifecycleLock {}
                fixture.awaitWakeProbe()
                assertEquals(index + 1, fixture.tunSamples)
                assertEquals(if (response < 0) 2 else 1, fixture.watchdogProbes.count { it })
                assertEquals(tunnel, fixture.orchestrator.currentTunnel())
                assertEquals(1, fixture.startedEndpoints.size)
            }
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun networkHandoverChecksTheTunnelWithTheScreenLocked(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        val keyguard = checkNotNull(fixture.service.getSystemService(android.app.KeyguardManager::class.java))
        shadowOf(keyguard).setIsDeviceLocked(true)
        val tunnel = fixture.orchestrator.currentTunnel()
        fixture.watchdogProbes.clear()
        try {
            fixture.invoke("handleScreenStateChanged", false)
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated, networkId = 102)
            kotlinx.coroutines.withTimeout(5_000L) { while (fixture.runtimeRebinds == 0) yield() }
            fixture.orchestrator.withLifecycleLock { }
            fixture.awaitWakeProbe()
            assertEquals(listOf(true), fixture.watchdogProbes)
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            assertEquals(1, fixture.startedEndpoints.size)
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun failedWakeConfirmsAfterTwoSecondsAndRecoversTheSelectedServer(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        val selectedNode = "11111111-1111-4111-8111-111111111111"
        fixture.startPrepared(EndpointSelectionMode.MANUAL, nodeId = selectedNode)
        fixture.useOfflinePreparation(BackendException("selected server unavailable", 403))
        val settings = fixture.savedSettings().let { it.copy(userProfile = it.userProfile.copy(
            serverSelectionMode = com.noki.vpn.data.ServerSelectionMode.SERVER, selectedNodeId = selectedNode,
        )) }
        fixture.saveSettings(settings)
        val before = fixture.orchestrator.snapshot()
        fixture.invoke("startConnectedWatchdog", settings, checkNotNull(before.owner))
        val starts = fixture.startedEndpoints.toList()
        val stops = fixture.runtimeStops
        fixture.watchdogProbes.clear()
        fixture.workingEndpoint = null
        try {
            fixture.invoke("resumeAfterDeviceIdle")
            fixture.awaitWakeProbe()
            assertEquals(listOf(true), fixture.watchdogProbes)
            assertEquals(0, fixture.runtimeRebinds)
            assertEquals(starts, fixture.startedEndpoints)
            assertEquals(stops, fixture.runtimeStops)
            assertEquals(before.owner, fixture.orchestrator.snapshot().owner)
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())

            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(1_999))
            yield()
            assertEquals(1, fixture.watchdogProbes.size)
            assertEquals(stops, fixture.runtimeStops)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(1))
            fixture.awaitWakeProbe()
            assertEquals("confirmation must bypass the ordinary interval", 2, fixture.watchdogProbes.count { it })
            fixture.orchestrator.withLifecycleLock { }
            fixture.orchestrator.activeTransitionJob()?.join()
            assertEquals(listOf(selectedNode), fixture.preparationSettings.map { it.userProfile.selectedNodeId })
            assertTrue(fixture.preparationSettings.all {
                it.userProfile.serverSelectionMode == com.noki.vpn.data.ServerSelectionMode.SERVER
            })
            assertEquals(starts + "tcp1", fixture.startedEndpoints)
            assertEquals(selectedNode, fixture.savedSettings().userProfile.selectedNodeId)
            assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun staleWakeProbeCannotApplyEvidenceAfterGenerationChanges(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        fixture.onProbe = { fixture.orchestrator.invalidate() }
        val watchdog = AppVpnService::class.java.getDeclaredField("watchdogController")
            .apply { isAccessible = true }.get(fixture.service) as VpnWatchdogController
        watchdog.resetNetworkEvidence()
        try {
            fixture.invoke("resumeAfterDeviceIdle")
            fixture.awaitWakeProbe()
            assertFalse(watchdog.hasFreshVpnEvidence())
            assertEquals(0, fixture.runtimeRebinds)
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun wakeRecoveryUsesSavedSelectionInsteadOfTheOldRuntimeSelection(): Unit = runBlocking {
        for (changeProfile in listOf(false, true)) {
            val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
            fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
            fixture.useOfflinePreparation(BackendException("replacement unavailable", 403))
            fixture.startPrepared(EndpointSelectionMode.MANUAL)
            val starts = fixture.startedEndpoints.toList()
            val stops = fixture.runtimeStops
            val generation = fixture.orchestrator.currentGenerationId()
            val savedSelection = "22222222-2222-4222-8222-222222222222"
            fixture.watchdogProbes.clear()
            fixture.workingEndpoint = null
            try {
                val runtime = fixture.orchestrator.currentSettings()
                val previous = fixture.savedSettings()
                fixture.saveSettings(if (changeProfile) previous.copy(
                    profile = previous.profile.copy(host = "replacement.example"),
                ) else previous.copy(userProfile = previous.userProfile.copy(
                    serverSelectionMode = com.noki.vpn.data.ServerSelectionMode.SERVER,
                    selectedNodeId = savedSelection,
                )))
                fixture.orchestrator.updateSettings(runtime)
                fixture.invoke("resumeAfterDeviceIdle")
                fixture.awaitWakeProbe()
                assertEquals(listOf(true), fixture.watchdogProbes)
                assertEquals(stops, fixture.runtimeStops)
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
                fixture.awaitWakeProbe()
                fixture.orchestrator.activeTransitionJob()?.join()
                assertEquals(2, fixture.watchdogProbes.size)
                assertTrue(fixture.orchestrator.currentGenerationId() > generation)
                assertEquals(starts, fixture.startedEndpoints)
                val attemptedSettings = fixture.preparationSettings.single()
                if (changeProfile) assertEquals("replacement.example", attemptedSettings.profile.host)
                else assertEquals(savedSelection, attemptedSettings.userProfile.selectedNodeId)
                assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
            } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
        }
    }

    @Test
    fun authTokenRotationDoesNotDisableWakeHealthChecks(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        val runtime = fixture.savedSettings().let { it.copy(
            isAuthenticated = true, backendAccessToken = "access-before", backendRefreshToken = "refresh-before",
            backendDeviceId = "same-device", userProfile = it.userProfile.copy(backendUserId = "same-account"),
        ) }
        fixture.saveSettings(runtime)
        fixture.invoke("startConnectedWatchdog", runtime, checkNotNull(fixture.orchestrator.snapshot().owner))
        fixture.saveSettings(runtime.copy(backendAccessToken = "access-after", backendRefreshToken = "refresh-after"))
        fixture.orchestrator.updateSettings(runtime)
        fixture.watchdogProbes.clear()
        val starts = fixture.startedEndpoints.toList()
        try {
            fixture.invoke("resumeAfterDeviceIdle")
            fixture.awaitWakeProbe()
            assertEquals(listOf(true), fixture.watchdogProbes)
            assertEquals(starts, fixture.startedEndpoints)
            assertEquals(0, fixture.runtimeRebinds)
            assertEquals("access-after", fixture.savedSettings().backendAccessToken)
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun wakeWithUnavailableTunEstablishesANewTunnelEvenWhenNativeOutboundWorks(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.enableKillSwitch()
        fixture.startPrepared(EndpointSelectionMode.MANUAL, freshRecovery = true)
        val oldTunnel = checkNotNull(fixture.orchestrator.currentTunnel())
        fixture.unavailableTunnel = oldTunnel
        fixture.watchdogProbes.clear()
        try {
            fixture.invoke("resumeAfterDeviceIdle")
            fixture.awaitWakeProbe()
            assertTrue(fixture.watchdogProbes.isEmpty())
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
            kotlinx.coroutines.withTimeout(5_000L) {
                while (fixture.orchestrator.currentTunnel() === oldTunnel ||
                    fixture.orchestrator.currentState() != VpnConnectionState.CONNECTED) yield()
            }
            assertEquals(2, fixture.tunnelsCreated)
            assertEquals(listOf("tcp1", "tcp1"), fixture.startedEndpoints)
            assertEquals(1, fixture.preparationSettings.size)
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun stopDuringWakeConfirmationCannotStartRecovery(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        val starts = fixture.startedEndpoints.toList()
        fixture.workingEndpoint = null
        fixture.invoke("resumeAfterDeviceIdle")
        fixture.awaitWakeProbe()
        fixture.onProbe = { fixture.stop(1) }
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
        fixture.awaitWakeProbe()
        fixture.orchestrator.activeTransitionJob()?.join()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(5))
        yield()
        assertEquals(starts, fixture.startedEndpoints)
        assertTrue(fixture.preparationSettings.isEmpty())
        assertEquals(VpnConnectionState.DISCONNECTED, fixture.orchestrator.currentState())
        assertNull(fixture.orchestrator.currentTunnel())
    }

    @Test
    fun unlockWithoutScreenTransitionDoesNotTriggerVpnWork() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val power = context.getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager
        shadowOf(power).setIsInteractive(false)
        val events = mutableListOf<Boolean>()
        val monitor = VpnScreenStateMonitor(context, onScreenStateChanged = events::add)
        monitor.start()
        try {
            context.sendBroadcast(android.content.Intent(android.content.Intent.ACTION_USER_PRESENT))
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(events.isEmpty())
            context.sendBroadcast(android.content.Intent(android.content.Intent.ACTION_SCREEN_ON))
            context.sendBroadcast(android.content.Intent(android.content.Intent.ACTION_USER_PRESENT))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(true), events)
            context.sendBroadcast(android.content.Intent(android.content.Intent.ACTION_SCREEN_OFF))
            shadowOf(Looper.getMainLooper()).idle()
            shadowOf(power).setIsInteractive(true)
            context.sendBroadcast(android.content.Intent(android.os.PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED))
            context.sendBroadcast(android.content.Intent(android.content.Intent.ACTION_USER_PRESENT))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(true, false, true), events)
        } finally { monitor.stop() }
    }

    @Test
    fun networkLostDuringWatchdogProbeBeforeCallbackCannotStartRecovery(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1")
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        fixture.useOfflinePreparation(java.io.IOException("network lost"))
        val settings = checkNotNull(fixture.orchestrator.currentSettings())
        val runtimeOwner = checkNotNull(fixture.orchestrator.snapshot().owner)
        val generation = fixture.orchestrator.currentGenerationId()
        val stops = fixture.runtimeStops
        val watchdog = VpnWatchdogController(
            HandlerDelayedTaskScheduler(android.os.Handler(Looper.getMainLooper())),
            { 0L }, fixture::launchWatchdogProbe, { false })
        fixture.set("watchdogController", watchdog)
        watchdog.start(ConnectedWatchdogPolicy.Owner(generation,
            System.identityHashCode(fixture.orchestrator.currentTunnel()), runtimeOwner.coreId),
            settings, initialVpnEvidence = false)
        fixture.workingEndpoint = null
        try {
            watchdog.forceProbe()
            yield()
            fixture.onProbe = { fixture.setNetworkAvailability(UnderlyingNetworkAvailability.None) }
            watchdog.forceProbe()
            yield()
            assertEquals("underlay loss must not start endpoint recovery before the debounced callback",
                generation, fixture.orchestrator.currentGenerationId())
            assertEquals(stops, fixture.runtimeStops)
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
        } finally {
            watchdog.stop(null)
            fixture.stop(1)
            fixture.orchestrator.activeTransitionJob()?.join()
        }
    }

    @Test
    fun interruptedRebindRestoresTheOriginalNetworkWithoutItsLossCallback(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        val before = fixture.orchestrator.snapshot()
        val bound = mutableListOf<String>()
        try {
            fixture.onRebind = { network ->
                bound += network.network.toString()
                if (bound.size == 1) {
                    fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated, networkId = 101)
                    fixture.runtimeRebindSucceeds = false
                } else fixture.runtimeRebindSucceeds = true
            }
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated, networkId = 102)
            yield()
            shadowOf(Looper.getMainLooper()).idle()
            yield()
            fixture.orchestrator.withLifecycleLock { }
            assertEquals(listOf("102", "101"), bound)
            assertEquals(before.owner, fixture.orchestrator.snapshot().owner)
            assertEquals(before.underlay?.signature, fixture.orchestrator.currentUnderlay()?.signature)
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun directFailedSocketRebindRetriesWithoutReplacingTheRuntime(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1")
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        val tunnel = fixture.orchestrator.currentTunnel()
        val starts = fixture.startedEndpoints.size
        val stops = fixture.runtimeStops
        fixture.orchestrator.updateUnderlay(null)
        fixture.runtimeRebindSucceeds = false
        try {
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated)
            yield()
            assertEquals(1, fixture.runtimeRebinds)
            assertNull(fixture.orchestrator.currentUnderlay())
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
            fixture.runtimeRebindSucceeds = true
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
            yield()
            assertEquals(2, fixture.runtimeRebinds)
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            assertEquals(starts, fixture.startedEndpoints.size)
            assertEquals(stops, fixture.runtimeStops)
            fixture.orchestrator.withLifecycleLock {}
            org.junit.Assert.assertNotNull(fixture.orchestrator.currentUnderlay())
        } finally {
            fixture.invoke("cancelDelayedVpnCallbacks")
        }
    }

    @Test
    fun transientPreparationFailuresKeepRecoveryAliveAndBackOff() = runBlocking {
        val fixture = Fixture(this)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.useOfflinePreparation()
        fixture.orchestrator.updateState(VpnConnectionState.CONNECTING)
        fixture.prepareFailure(java.io.IOException("network lost"))
        repeat(3) { attempt ->
            if (attempt > 0) {
                shadowOf(Looper.getMainLooper()).idleFor(
                    java.time.Duration.ofMillis(ConnectedWatchdogPolicy.transientRetryDelayMillis(attempt - 1, jitterFraction = 1.0)),
                )
                fixture.orchestrator.activeTransitionJob()!!.join()
            }

            assertFalse("network loss must not stop automatic recovery", shadowOf(fixture.service).isStoppedBySelf)
            assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
            assertNull("failed VPN must release ordinary internet", fixture.orchestrator.currentTunnel())
            assertEquals(attempt + 1, fixture.recoveryAttempt())
            fixture.invoke("broadcastCurrentState")
            assertFalse("QUERY_STATE must preserve the retry", shadowOf(fixture.service).isStoppedBySelf)
            assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
        }
        fixture.stop(1)
        fixture.orchestrator.activeTransitionJob()!!.join()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMinutes(6))
        assertEquals(0, fixture.recoveryAttempt())
        assertEquals(VpnConnectionState.DISCONNECTED, fixture.orchestrator.currentState())
    }

    @Test
    fun offlineRecoveryFindsValidationEvenWithoutAnInitialNetworkCallback(): Unit = runBlocking {
        val fixture = Fixture(this)
        fixture.useOfflinePreparation()
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.None)
        fixture.orchestrator.updateState(VpnConnectionState.CONNECTING)
        fixture.prepareFailure(java.io.IOException("offline"))
        try {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(20))
            assertNotNull(fixture.pendingNetworkRecovery())
            val attempts = fixture.recoveryAttempt()
            fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(16))
            checkNotNull(fixture.orchestrator.activeTransitionJob()).join()
            assertEquals(attempts + 1, fixture.recoveryAttempt())
            assertNull(fixture.pendingNetworkRecovery())
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun lockedRecoveryTimerRetainsKillSwitchUntilAFreshNetworkEvent(): Unit = runBlocking {
        val fixture = Fixture(this)
        fixture.useOfflinePreparation()
        fixture.enableKillSwitch()
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.orchestrator.updateState(VpnConnectionState.CONNECTING)
        fixture.prepareFailure(java.io.IOException("offline"))
        val tunnel = checkNotNull(fixture.orchestrator.currentTunnel())
        fixture.settingsUnavailable = true
        try {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(ConnectedWatchdogPolicy.RECOVERY_WINDOW_MS))
            assertTrue(fixture.preparationSettings.isEmpty())
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            assertTrue(AppVpnService.liveRuntimeState().blockingTunnel)
            assertEquals("settings_unavailable", AppVpnService.liveRuntimeState().reason)
            fixture.settingsUnavailable = false
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated, networkId = 102)
            val retry = checkNotNull(fixture.orchestrator.activeTransitionJob())
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated, networkId = 102)
            assertEquals(retry, fixture.orchestrator.activeTransitionJob())
            retry.join()
            assertEquals(1, fixture.preparationSettings.size)
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun earlyReturnOfInternetWithKillSwitchStartsOneRecoveryBeforeBackoffExpires(): Unit = runBlocking {
        val fixture = Fixture(this)
        fixture.useOfflinePreparation()
        fixture.enableKillSwitch()
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.None)
        fixture.orchestrator.updateState(VpnConnectionState.CONNECTING)
        fixture.prepareFailure(java.io.IOException("offline"))
        val tunnel = checkNotNull(fixture.orchestrator.currentTunnel())
        try {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(5))
            fixture.observeNetwork(UnderlyingNetworkAvailability.Unvalidated, networkId = 102)
            assertNull(fixture.orchestrator.activeTransitionJob())
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated, networkId = 102)
            val retry = checkNotNull(fixture.orchestrator.activeTransitionJob())
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated, networkId = 102)
            assertEquals(retry, fixture.orchestrator.activeTransitionJob())
            retry.join()
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated, networkId = 102)
            assertNull(fixture.orchestrator.activeTransitionJob())
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun offlineRecoveryWaitsForValidationThenResumesOnlyOnce() = runBlocking {
        for (killSwitch in listOf(false, true)) {
            val fixture = Fixture(this)
            fixture.useOfflinePreparation()
            if (killSwitch) fixture.enableKillSwitch()
            fixture.setNetworkAvailability(UnderlyingNetworkAvailability.None)
            fixture.orchestrator.updateState(VpnConnectionState.CONNECTING)
            fixture.prepareFailure(java.io.IOException("offline"))
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofHours(1))
            val attempt = fixture.recoveryAttempt()
            assertNull(fixture.orchestrator.activeTransitionJob())
            org.junit.Assert.assertNotNull(fixture.pendingNetworkRecovery())
            assertEquals(killSwitch, fixture.orchestrator.currentTunnel() != null)
            assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
            fixture.observeNetwork(UnderlyingNetworkAvailability.Unvalidated)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofHours(1))
            assertEquals(attempt, fixture.recoveryAttempt())
            assertNull(fixture.orchestrator.activeTransitionJob())
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated)
            val recoveryJob = checkNotNull(fixture.orchestrator.activeTransitionJob())
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated)
            assertEquals(recoveryJob, fixture.orchestrator.activeTransitionJob())
            recoveryJob.join()
            assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
            assertNull(fixture.pendingNetworkRecovery())
            fixture.stop(1)
            fixture.orchestrator.activeTransitionJob()!!.join()
        }
    }

    @Test
    fun stoppedOrSupersededOfflineRecoveryCannotRestartOnNetworkReturn() = runBlocking {
        for (invalidation in listOf("stop", "generation", "logout")) {
            val fixture = Fixture(this)
            fixture.useOfflinePreparation()
            fixture.setNetworkAvailability(UnderlyingNetworkAvailability.None)
            fixture.orchestrator.updateState(VpnConnectionState.CONNECTING)
            fixture.prepareFailure(java.io.IOException("offline"))
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMinutes(6))
            org.junit.Assert.assertNotNull(fixture.pendingNetworkRecovery())
            when (invalidation) {
                "stop" -> {
                    fixture.stop(1)
                    fixture.orchestrator.activeTransitionJob()!!.join()
                }
                "generation" -> fixture.orchestrator.beginTransition()
                "logout" -> fixture.clearStoredAuth()
            }
            val attempts = fixture.recoveryAttempt()
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMinutes(6))
            assertNull(invalidation, fixture.orchestrator.activeTransitionJob())
            assertNull(invalidation, fixture.pendingNetworkRecovery())
            assertEquals(invalidation, attempts, fixture.recoveryAttempt())
        }
    }

    @Test
    fun permanentPreparationFailureStopsRecovery() = runBlocking {
        val fixture = Fixture(this)
        fixture.set("transientRecoveryAttempt", 2)
        fixture.prepareFailure(IllegalStateException("auth_required"))

        org.junit.Assert.assertTrue(shadowOf(fixture.service).isStoppedBySelf)
        assertEquals(0, fixture.recoveryAttempt())
        assertNull(fixture.orchestrator.currentTunnel())
    }

    @Test
    fun permanentPreparationFailureKeepsKillSwitchWithoutRetry() = runBlocking {
        for (destructive in listOf(false, true)) {
            val fixture = Fixture(this)
            fixture.useOfflinePreparation()
            fixture.enableKillSwitch()
            fixture.orchestrator.updateState(VpnConnectionState.FAILED)
            val tunnel = fixture.orchestrator.currentTunnel()
            fixture.prepareFailure(IllegalStateException("auth_required"), destructive)
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofHours(1))
            assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            assertNull(fixture.orchestrator.activeTransitionJob())
            assertNull(fixture.pendingNetworkRecovery())
            assertEquals(0, fixture.recoveryAttempt())
            fixture.stop(1)
            fixture.orchestrator.activeTransitionJob()!!.join()
        }
    }

    @Test
    fun lateQuotaRefusalCannotTearDownASupersedingConnection(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1")
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        val tunnel = checkNotNull(fixture.orchestrator.currentTunnel())
        var superseded = false
        try {
            fixture.useOfflinePreparation(BackendException("traffic_limit", 403)) {
                fixture.orchestrator.invalidate()
                superseded = true
            }
            fixture.invoke("refreshConnectedVpn", true)
            fixture.orchestrator.activeTransitionJob()?.join()
            assertTrue(superseded)
            assertTrue(fixture.runtimeRunning)
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            assertEquals(0, fixture.recoveryAttempt())
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun quotaRefusalOnRefreshStopsTransportButTransientTrafficErrorsDoNot(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.enableKillSwitch()
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        val tunnel = checkNotNull(fixture.orchestrator.currentTunnel())
        val initialStarts = fixture.startedEndpoints.size
        try {
            fixture.useOfflinePreparation(BackendException("traffic unavailable", 503))
            fixture.invoke("refreshConnectedVpn", true)
            fixture.orchestrator.activeTransitionJob()?.join()
            assertTrue(fixture.runtimeRunning)
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
            fixture.useOfflinePreparation(BackendException("traffic_limit", 403))
            fixture.invoke("refreshConnectedVpn", true)
            fixture.orchestrator.activeTransitionJob()?.join()
            assertFalse(fixture.runtimeRunning)
            assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
            assertEquals("traffic_limit", AppVpnService.liveRuntimeState().reason)
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            assertEquals(initialStarts, fixture.startedEndpoints.size)
            assertEquals(0, fixture.recoveryAttempt())
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun nonDestructiveRefreshFailureKeepsConnectedTunnel() = runBlocking {
        val fixture = Fixture(this)
        val tunnel = fixture.orchestrator.currentTunnel()
        fixture.prepareFailure(java.io.IOException("network lost"), destructive = false)

        assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
        assertEquals(tunnel, fixture.orchestrator.currentTunnel())
        assertEquals(0, fixture.recoveryAttempt())
    }

    @Test
    fun requiredClientUpdateEndsConnectedRefreshWithoutLoggingOut() = runBlocking {
        for (killSwitch in listOf(false, true)) {
            val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1")
            fixture.startPrepared()
            fixture.useOfflinePreparation(BackendException("client_update_required", 426))
            fixture.saveSettings(fixture.savedSettings().let {
                it.copy(isAuthenticated = true, backendAccessToken = "access", backendRefreshToken = "refresh",
                    advancedSettings = it.advancedSettings.copy(killSwitchEnabled = killSwitch))
            })
            val tunnel = fixture.orchestrator.currentTunnel()
            val starts = fixture.startedEndpoints.size

            fixture.invoke("refreshConnectedVpn", true)
            fixture.orchestrator.activeTransitionJob()!!.join()

            assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
            assertEquals(false, fixture.runtimeRunning)
            assertEquals(if (killSwitch) tunnel else null, fixture.orchestrator.currentTunnel())
            assertEquals(starts, fixture.startedEndpoints.size)
            assertEquals(0, fixture.recoveryAttempt())
            assertEquals(true, fixture.savedSettings().isAuthenticated)
            assertEquals("access", fixture.savedSettings().backendAccessToken)
            assertEquals("refresh", fixture.savedSettings().backendRefreshToken)
            assertEquals("client_update_required", shadowOf(fixture.service).broadcastIntents.last {
                it.action == AppVpnService.ACTION_STATE_CHANGED
            }.getStringExtra(AppVpnService.EXTRA_REASON))
        }
    }

    @Test
    fun requiredClientUpdateStopsRecoveryAtTheFirstRejectedPreparation() = runBlocking {
        for ((killSwitch, useCachedProfile) in listOf(false to true, true to true, false to false, true to false)) {
            val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1")
            fixture.startPrepared()
            var prepares = 0
            var startsAtRejection = -1
            fixture.useOfflinePreparation(BackendException("client_update_required", 426)) {
                prepares++
                startsAtRejection = fixture.startedEndpoints.size
            }
            fixture.saveSettings(fixture.savedSettings().let {
                it.copy(isAuthenticated = true, backendAccessToken = "access", backendRefreshToken = "refresh",
                    advancedSettings = it.advancedSettings.copy(killSwitchEnabled = killSwitch))
            })
            val settings = checkNotNull(fixture.orchestrator.currentSettings())
            if (!useCachedProfile) {
                fixture.saveSettings(fixture.savedSettings().let { it.copy(profile = it.profile.copy(uuid = "")) })
                fixture.orchestrator.updateSettings(settings)
            }
            assertEquals(useCachedProfile, RuntimeProfilePolicy.isCachedProfileUsable(fixture.savedSettings()))
            val tunnel = fixture.orchestrator.currentTunnel()
            fixture.workingEndpoint = null

            fixture.invoke("recoverConnectedVpn", settings)
            fixture.orchestrator.activeTransitionJob()!!.join()

            assertEquals(1, prepares)
            assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
            assertEquals(false, fixture.runtimeRunning)
            assertEquals(if (killSwitch) tunnel else null, fixture.orchestrator.currentTunnel())
            assertEquals(startsAtRejection, fixture.startedEndpoints.size)
            assertEquals(0, fixture.recoveryAttempt())
            assertEquals(true, fixture.savedSettings().isAuthenticated)
            assertEquals("access", fixture.savedSettings().backendAccessToken)
            assertEquals("refresh", fixture.savedSettings().backendRefreshToken)
            assertEquals("client_update_required", shadowOf(fixture.service).broadcastIntents.last {
                it.action == AppVpnService.ACTION_STATE_CHANGED
            }.getStringExtra(AppVpnService.EXTRA_REASON))
        }
    }

    @Test
    fun requiredClientUpdateStopsNextNodeFallbackWithoutReplacingItsReason() {
        // All uploads from one fixture must finish before the next fixture
        // opens the same settings and endpoint-health queue.
        for (killSwitch in listOf(false, true)) runBlocking {
            val fixture = Fixture(this, probeFallback = true, workingEndpoint = null)
            var prepares = 0
            var startsAtRejection = -1
            fixture.useOfflinePreparation(BackendException("client_update_required", 426)) {
                prepares++
                startsAtRejection = fixture.startedEndpoints.size
            }
            fixture.saveSettings(fixture.savedSettings().let {
                it.copy(isAuthenticated = true, backendAccessToken = "access", backendRefreshToken = "refresh",
                    advancedSettings = it.advancedSettings.copy(killSwitchEnabled = killSwitch))
            })

            fixture.startPrepared(nodeId = "failed-node")
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofHours(1))

            assertEquals(1, prepares)
            assertEquals(5, startsAtRejection)
            assertEquals(startsAtRejection, fixture.startedEndpoints.size)
            kotlinx.coroutines.withTimeout(3_000) { fixture.firstHealthUpload.await() }
            assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
            assertEquals(false, fixture.runtimeRunning)
            assertEquals(killSwitch, fixture.orchestrator.currentTunnel() != null)
            assertNull(fixture.orchestrator.activeTransitionJob())
            assertNull(fixture.pendingNetworkRecovery())
            assertEquals(0, fixture.recoveryAttempt())
            assertEquals(true, fixture.savedSettings().isAuthenticated)
            assertEquals("access", fixture.savedSettings().backendAccessToken)
            assertEquals("refresh", fixture.savedSettings().backendRefreshToken)
            assertEquals("client_update_required", shadowOf(fixture.service).broadcastIntents.last {
                it.action == AppVpnService.ACTION_STATE_CHANGED
            }.getStringExtra(AppVpnService.EXTRA_REASON))
        }
    }

    @Test
    fun requiredClientUpdateKeepsRuKillSwitchWithoutSchedulingRetry() = runBlocking {
        val fixture = Fixture(this)
        fixture.useRuSession(ruSession())
        fixture.enableKillSwitch()
        val tunnel = fixture.orchestrator.currentTunnel()

        AppVpnService::class.java.getDeclaredMethod(
            "failStart", SettingsRepository::class.java, String::class.java, Throwable::class.java,
            String::class.java, String::class.java, Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }.invoke(
            fixture.service, SettingsRepository(fixture.service), "client_update_required",
            BackendException("client_update_required", 426), "vpn", null, true,
        )

        assertEquals(false, AppVpnService::class.java.getDeclaredField("lockdownRecoveryActive")
            .apply { isAccessible = true }.getBoolean(fixture.service))
        fixture.observeNetwork(UnderlyingNetworkAvailability.Validated)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofHours(1))
        assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
        assertEquals(tunnel, fixture.orchestrator.currentTunnel())
        assertEquals(false, fixture.runtimeRunning)
        assertNull(fixture.ruSession())
        assertNull(fixture.orchestrator.activeTransitionJob())
        assertNull(fixture.pendingNetworkRecovery())
        assertEquals(0, fixture.recoveryAttempt())
        assertEquals(true, fixture.savedSettings().isAuthenticated)
        assertEquals("lease-access", fixture.savedSettings().backendAccessToken)
        assertEquals("client_update_required", shadowOf(fixture.service).broadcastIntents.last {
            it.action == AppVpnService.ACTION_STATE_CHANGED
        }.getStringExtra(AppVpnService.EXTRA_REASON))
    }

    @Test
    fun failedRuntimeCandidatesReachHysteriaWithinOneStart() = runBlocking {
        val fixture = Fixture(this, probeFallback = true)
        fixture.startPrepared()

        assertEquals(listOf("tcp1", "hy2"), fixture.startedEndpoints)
        assertEquals("hy2", fixture.startedEndpoints.last())
        assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
        assertEquals("hy2", fixture.orchestrator.currentSettings()?.profile?.endpointCode)
        assertEquals("hy2", fixture.savedSettings().profile.endpointCode)
        assertEquals(1, fixture.tunnelsCreated)
        assertTrue(fixture.probeTimeouts.isNotEmpty())
        assertTrue(fixture.probeTimeouts.all { it == VpnProbePlanPolicy.STARTUP_TOTAL_TIMEOUT_MILLIS })
    }

    @Test
    fun losingValidatedUnderlayKeepsTunnelUntilNetworkReturnsOrUserStops() = runBlocking {
        for (killSwitch in listOf(false, true)) {
            val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1")
            if (killSwitch) fixture.enableKillSwitch()
            fixture.startPrepared(EndpointSelectionMode.MANUAL)
            val tunnel = fixture.orchestrator.currentTunnel()
            val owner = fixture.orchestrator.snapshot().owner
            val stops = fixture.runtimeStops
            val lastUnderlay = fixture.orchestrator.currentUnderlay()
            fixture.observeNetwork(UnderlyingNetworkAvailability.None)
            yield()
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            assertEquals(owner, fixture.orchestrator.snapshot().owner)
            assertEquals(stops, fixture.runtimeStops)
            assertEquals(lastUnderlay, fixture.orchestrator.currentUnderlay())
            assertFalse(shadowOf(fixture.service).isStoppedBySelf)
            fixture.observeNetwork(UnderlyingNetworkAvailability.Unvalidated)
            yield()
            assertEquals(0, fixture.runtimeRebinds)
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated)
            yield()
            assertEquals(1, fixture.runtimeRebinds)
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            fixture.stop(1)
            fixture.orchestrator.activeTransitionJob()!!.join()
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated)
            assertEquals(VpnConnectionState.DISCONNECTED, fixture.orchestrator.currentState())
        }
    }

    @Test
    fun shortValidationLossChecksStaleSocketsEvenWithoutNetworkIdChange(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        val tunnel = checkNotNull(fixture.orchestrator.currentTunnel())
        val owner = fixture.orchestrator.snapshot().owner
        fixture.watchdogProbes.clear()
        try {
            fixture.workingEndpoint = null
            fixture.onProbe = {
                if (fixture.watchdogProbes.size == 1) throw java.io.IOException("stale network socket")
                if (fixture.runtimeRebinds > 0) fixture.workingEndpoint = "tcp1"
            }
            fixture.observeNetwork(UnderlyingNetworkAvailability.Unvalidated)
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated)
            kotlinx.coroutines.withTimeout(5_000L) { while (fixture.watchdogProbes.isEmpty()) yield() }
            fixture.orchestrator.withLifecycleLock { }
            assertEquals(0, fixture.runtimeRebinds)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
            kotlinx.coroutines.withTimeout(5_000L) { while (fixture.watchdogProbes.size < 3) yield() }
            fixture.orchestrator.withLifecycleLock { }
            assertEquals(1, fixture.runtimeRebinds)
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            assertEquals(owner, fixture.orchestrator.snapshot().owner)
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun delayedRebindSurvivesRenewalOfTheSameRuTransport() = runBlocking {
        val fixture = Fixture(this)
        fixture.useRuSession(ruSession(System.currentTimeMillis() + 60_000L))
        val tunnel = fixture.orchestrator.currentTunnel()
        try {
            fixture.runtimeRebindSucceeds = false
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated)
            yield()
            assertEquals(1, fixture.runtimeRebinds)
            fixture.useRuSession(ruSession(System.currentTimeMillis() + 120_000L))
            fixture.runtimeRebindSucceeds = true
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
            yield()
            assertEquals(2, fixture.runtimeRebinds)
            assertEquals(0, fixture.runtimeStops)
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
        } finally { fixture.invoke("cancelDelayedVpnCallbacks") }
    }

    @Test
    fun prolongedNetworkLossWaitsWithoutReleasingTunnelAndRecoversAfterValidation(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.enableKillSwitch()
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        val tunnel = checkNotNull(fixture.orchestrator.currentTunnel())
        val starts = fixture.startedEndpoints.toList()
        try {
            fixture.observeNetwork(UnderlyingNetworkAvailability.None)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1))
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
            fixture.observeNetwork(UnderlyingNetworkAvailability.None)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
            yield()
            assertEquals(VpnConnectionState.CONNECTING, fixture.orchestrator.currentState())
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            assertEquals(0, fixture.runtimeRebinds)

            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated)
            kotlinx.coroutines.withTimeout(5_000L) {
                while (fixture.orchestrator.currentState() != VpnConnectionState.CONNECTED) yield()
            }
            assertEquals(1, fixture.runtimeRebinds)
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            assertEquals(starts, fixture.startedEndpoints)
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun newUnvalidatedPathDuringFailedProbeRetryGetsItsOwnCheck(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        val before = fixture.orchestrator.snapshot()
        fixture.watchdogProbes.clear()
        try {
            fixture.workingEndpoint = null
            fixture.observeNetwork(UnderlyingNetworkAvailability.Unvalidated)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
            kotlinx.coroutines.withTimeout(5_000L) { while (fixture.watchdogProbes.isEmpty()) yield() }
            fixture.orchestrator.withLifecycleLock { }
            assertEquals(0, fixture.runtimeRebinds)
            fixture.workingEndpoint = "tcp1"
            fixture.observeNetwork(UnderlyingNetworkAvailability.Unvalidated, networkId = 102)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
            kotlinx.coroutines.withTimeout(5_000L) {
                while (fixture.orchestrator.currentUnderlay()?.network?.toString() != "102") yield()
            }
            fixture.orchestrator.withLifecycleLock { }
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
            assertEquals(before.owner, fixture.orchestrator.snapshot().owner)
            assertEquals(1, fixture.runtimeRebinds)
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun stableUnvalidatedUnderlayRecoversAfterItsOwnVpnProbe(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        val tunnel = fixture.orchestrator.currentTunnel()
        fixture.watchdogProbes.clear()
        try {
            fixture.setNetworkAvailability(UnderlyingNetworkAvailability.None)
            fixture.refreshNetworkMonitor()
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
            yield()
            assertEquals(0, fixture.runtimeRebinds)
            fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Unvalidated, networkId = 102)
            fixture.workingEndpoint = null
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(3))
            kotlinx.coroutines.withTimeout(5_000L) {
                while (fixture.watchdogProbes.isEmpty()) yield()
            }
            fixture.orchestrator.withLifecycleLock { }
            assertEquals(1, fixture.runtimeRebinds)
            assertEquals(VpnConnectionState.CONNECTING, fixture.orchestrator.currentState())
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())

            fixture.workingEndpoint = "tcp1"
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
            assertEquals(1, fixture.runtimeRebinds)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(4))
            kotlinx.coroutines.withTimeout(5_000L) {
                while (fixture.orchestrator.currentState() != VpnConnectionState.CONNECTED) yield()
            }
            assertEquals(2, fixture.runtimeRebinds)
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            assertEquals(listOf(true, true), fixture.watchdogProbes)
            assertEquals("102", fixture.orchestrator.currentUnderlay()?.network?.toString())
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun queuedObservationFromPreviousMonitorCannotInvalidateTheLivePath(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        try {
            fixture.setNetworkAvailability(UnderlyingNetworkAvailability.None)
            Thread { fixture.refreshNetworkMonitor() }.apply { start(); join() }
            fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
            fixture.invoke("startNetworkChangeMonitor", EndpointRankingPolicy.NetworkKind.WIFI)
            fixture.refreshNetworkMonitor()
            shadowOf(Looper.getMainLooper()).idle()
            yield()
            fixture.refreshNetworkMonitor()
            yield()
            fixture.orchestrator.withLifecycleLock {}
            assertEquals(0, fixture.runtimeRebinds)
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun repeatedNetworkEventsCannotPostponeSocketHandover(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL, freshRecovery = true)
        fixture.runtimeRebindSucceeds = false
        try {
            for (event in 1..12) {
                fixture.observeNetwork(UnderlyingNetworkAvailability.Validated, networkId = 102)
                yield()
                fixture.orchestrator.withLifecycleLock {}
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500))
                yield()
                if (fixture.orchestrator.activeTransitionJob() != null || fixture.startedEndpoints.size > 1) break
            }
            fixture.orchestrator.activeTransitionJob()?.join()
            assertEquals(3, fixture.runtimeRebinds)
            assertEquals(listOf("tcp1", "tcp1"), fixture.startedEndpoints)
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun exhaustedHandoverHonorsKillSwitchAndCanRetryWithoutAndroidValidation(): Unit = runBlocking {
        for (killSwitch in listOf(false, true)) {
            val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
            val saved = fixture.savedSettings()
            fixture.saveSettings(saved.copy(advancedSettings = saved.advancedSettings.copy(
                endpointSelectionMode = EndpointSelectionMode.MANUAL, manualEndpointCode = "tcp1",
                protocol = com.noki.vpn.data.VpnProtocol.REALITY,
            )))
            if (killSwitch) fixture.enableKillSwitch()
            fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
            fixture.startPrepared(EndpointSelectionMode.MANUAL, freshRecovery = true)
            val original = checkNotNull(fixture.orchestrator.currentTunnel())
            try {
                fixture.workingEndpoint = null
                fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Unvalidated, 102)
                fixture.invoke("reconnectAfterUnderlayFailure", false)
                fixture.orchestrator.activeTransitionJob()?.join()
                assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
                assertEquals(killSwitch, fixture.orchestrator.currentTunnel() === original)
                assertEquals(killSwitch, AppVpnService.liveRuntimeState().blockingTunnel)
                assertEquals(1, fixture.recoveryAttempt())
                val count = fixture.preparationSettings.size
                repeat(8) { fixture.refreshNetworkMonitor() }
                assertEquals(count, fixture.preparationSettings.size)
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(16))
                fixture.orchestrator.activeTransitionJob()?.join()
                assertEquals(count + 1, fixture.preparationSettings.size)
                assertEquals(2, fixture.recoveryAttempt())
                assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
                fixture.workingEndpoint = "tcp1"
                repeat(8) { fixture.refreshNetworkMonitor() }
                assertEquals(count + 1, fixture.preparationSettings.size)
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(31))
                fixture.orchestrator.activeTransitionJob()?.join()
                assertEquals(count + 2, fixture.preparationSettings.size)
                assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
                assertEquals(killSwitch, fixture.orchestrator.currentTunnel() === original)
                assertEquals("102", fixture.orchestrator.currentUnderlay()?.network?.toString())
                assertEquals(EndpointSelectionMode.MANUAL, fixture.orchestrator.currentSettings()?.advancedSettings?.endpointSelectionMode)
                assertEquals(com.noki.vpn.data.VpnProtocol.REALITY, fixture.savedSettings().advancedSettings.protocol)
                assertNull(fixture.networkSource.currentSnapshot())
                assertEquals(0, fixture.recoveryAttempt())
                val owner = checkNotNull(fixture.orchestrator.snapshot().owner)
                repeat(8) { fixture.refreshNetworkMonitor() }
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMinutes(2))
                fixture.awaitWakeProbe()
                fixture.orchestrator.activeTransitionJob()?.join()
                assertEquals(count + 2, fixture.preparationSettings.size)
                assertEquals(owner, fixture.orchestrator.snapshot().owner)
            } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
        }
    }

    @Test
    fun unvalidatedHandoverCannotRetryAConfirmedTrafficLimit(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL, freshRecovery = true)
        try {
            fixture.useOfflinePreparation(BackendException("traffic_limit", 400))
            fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Unvalidated, 102)
            fixture.workingEndpoint = null
            fixture.invoke("reconnectAfterUnderlayFailure", false)
            fixture.orchestrator.activeTransitionJob()?.join()
            assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
            assertEquals("traffic_limit", shadowOf(fixture.service).broadcastIntents.last {
                it.action == AppVpnService.ACTION_STATE_CHANGED
            }.getStringExtra(AppVpnService.EXTRA_REASON))
            assertEquals(0, fixture.recoveryAttempt())
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated, 102)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMinutes(12))
            fixture.orchestrator.activeTransitionJob()?.join()
            assertEquals(1, fixture.preparationSettings.size)
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun invalidCaptureIsNeverPublishedAsProtection(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1")
        fixture.enableKillSwitch()
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL, freshRecovery = true)
        try {
            fixture.unavailableTunnel = checkNotNull(fixture.orchestrator.currentTunnel())
            fixture.publishState(VpnConnectionState.FAILED)
            assertFalse(AppVpnService.liveRuntimeState().tunPresent)
            assertFalse(AppVpnService.liveRuntimeState().blockingTunnel)
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun exhaustedWatchdogCannotReopenTheSamePathOnTheShortApiTimer(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL, freshRecovery = true)
        try {
            val initialStops = fixture.runtimeStops
            fixture.useOfflinePreparation()
            fixture.workingEndpoint = null
            val main = shadowOf(Looper.getMainLooper())
            repeat(ConnectedWatchdogPolicy.MAX_RECOVERIES_IN_WINDOW + 1) {
                fixture.invoke("resumeAfterDeviceIdle")
                fixture.awaitWakeProbe()
                main.idleFor(java.time.Duration.ofMillis(ConnectedWatchdogPolicy.FAILURE_RETRY_MS))
                fixture.awaitWakeProbe()
                fixture.orchestrator.withLifecycleLock {}
                fixture.orchestrator.activeTransitionJob()?.join()
            }
            assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
            assertNull(fixture.orchestrator.currentTunnel())
            assertEquals(initialStops + 1, fixture.runtimeStops)
            val attempts = fixture.preparationSettings.size
            assertEquals(ConnectedWatchdogPolicy.MAX_RECOVERIES_IN_WINDOW, attempts)
            repeat(8) { fixture.refreshNetworkMonitor() }
            main.idleFor(java.time.Duration.ofMinutes(3))
            yield()
            fixture.orchestrator.activeTransitionJob()?.join()
            assertEquals(attempts, fixture.preparationSettings.size)
            main.idleFor(java.time.Duration.ofMinutes(7))
            fixture.orchestrator.activeTransitionJob()?.join()
            assertEquals(attempts + 1, fixture.preparationSettings.size)
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun healthyProbeRetiresPendingControlPlaneRetry(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL, freshRecovery = true)
        try {
            val stops = fixture.runtimeStops
            fixture.useOfflinePreparation()
            fixture.invoke("recoverConnectedVpn", checkNotNull(fixture.orchestrator.currentSettings()))
            fixture.orchestrator.activeTransitionJob()?.join()
            assertEquals(1, fixture.recoveryAttempt())
            val attempts = fixture.preparationSettings.size
            fixture.invoke("requestReboundHealthCheck")
            fixture.awaitWakeProbe()
            assertEquals(0, fixture.recoveryAttempt())
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(16))
            yield()
            fixture.orchestrator.activeTransitionJob()?.join()
            assertEquals(attempts, fixture.preparationSettings.size)
            assertEquals(stops, fixture.runtimeStops)
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun validationRegainCommitsOnlyAppliedMetadataAndRetriesFailedDns(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL, freshRecovery = true)
        try {
            val current = checkNotNull(fixture.orchestrator.currentUnderlay())
            val stale = current.copy(dnsSignature = "previous DNS", linkSignature = "previous route",
                vpnShouldBeMetered = !current.vpnShouldBeMetered)
            fixture.orchestrator.updateUnderlay(stale)
            fixture.dnsAccepted = false
            fixture.observeNetwork(UnderlyingNetworkAvailability.Unvalidated)
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated)
            kotlinx.coroutines.withTimeout(5_000L) { while (fixture.dnsRefreshes == 0) yield() }
            fixture.orchestrator.withLifecycleLock {}
            assertEquals(stale, fixture.orchestrator.currentUnderlay())
            assertEquals(1, fixture.metadataRefreshes)
            fixture.dnsAccepted = true
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(1_100))
            yield()
            fixture.orchestrator.withLifecycleLock {}
            assertEquals(current.signature, fixture.orchestrator.currentUnderlay()?.signature)
            assertEquals(current.dnsSignature, fixture.orchestrator.currentUnderlay()?.dnsSignature)
            assertTrue(fixture.dnsRefreshes >= 2)
            assertEquals(0, fixture.runtimeRebinds)
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun directHandoverDoesNotWaitForANestedRetry() = kotlinx.coroutines.test.runTest {
        val fixture = Fixture(this)
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        fixture.entryRouteProbe = VpnReadinessProbe(measure = {
            entered.countDown()
            release.await(5, java.util.concurrent.TimeUnit.SECONDS)
            VpnProbeResult(null)
        }, cancel = { release.countDown() })
        val result = async { fixture.checkWarmEntryRoute() }
        try {
            testScheduler.runCurrent()
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            testScheduler.advanceTimeBy(2_700L)
            testScheduler.runCurrent()
            assertTrue(result.isCompleted)
            assertEquals(VpnCoreIssue.PROXY_TCP_TIMEOUT, result.await().issue)
            assertEquals(0L, release.count)
            assertEquals(listOf(false), fixture.entryRouteEnrollments)
        } finally { release.countDown(); result.cancel() }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun warmRouteCanAcknowledgeAfterOneLostAck() = kotlinx.coroutines.test.runTest {
        val fixture = Fixture(this)
        fixture.useRuSession(ruSession(System.currentTimeMillis() + 120_000L))
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        fixture.entryRouteProbe = VpnReadinessProbe(measure = {
            entered.countDown()
            check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
            VpnProbeResult(6_900L)
        }, cancel = { release.countDown() })
        val result = async { fixture.checkWarmEntryRoute() }
        try {
            testScheduler.runCurrent()
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            testScheduler.advanceTimeBy(6_900L)
            testScheduler.runCurrent()
            assertFalse(result.isCompleted)
            release.countDown()
            val wallDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            while (!result.isCompleted && System.nanoTime() < wallDeadline) {
                testScheduler.runCurrent()
                Thread.yield()
            }
            assertTrue(result.isCompleted)
            assertEquals(6_900L, result.await().delayMs)
            assertEquals(listOf(false), fixture.entryRouteEnrollments)
        } finally { release.countDown(); result.cancel() }
    }

    @Test
    fun unvalidatedHandoverExhaustsSocketRetriesAndRestartsOnTheSameTunnel(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL, freshRecovery = true)
        val tunnel = fixture.orchestrator.currentTunnel()
        fixture.runtimeRebindSucceeds = false
        try {
            fixture.observeNetwork(UnderlyingNetworkAvailability.None)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(3))
            yield()
            fixture.observeNetwork(UnderlyingNetworkAvailability.Unvalidated, networkId = 102)
            for (attempt in 1..3) {
                kotlinx.coroutines.withTimeout(5_000L) { while (fixture.runtimeRebinds < attempt) yield() }
                fixture.orchestrator.withLifecycleLock { }
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(6))
            }
            fixture.orchestrator.activeTransitionJob()?.join()
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            assertEquals(listOf("tcp1", "tcp1"), fixture.startedEndpoints)
            assertEquals("102", fixture.orchestrator.currentUnderlay()?.network?.toString())
            assertNull(fixture.networkSource.currentSnapshot())
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun timedOutDirectHandoverRefreshesSelectionBeforeRestartingTheSameCore(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL, freshRecovery = true)
        val tunnel = fixture.orchestrator.currentTunnel()
        try {
            fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated, 102)
            fixture.invoke("reconnectAfterUnderlayFailure", true)
            fixture.orchestrator.activeTransitionJob()?.join()
            assertEquals(1, fixture.preparationSettings.size)
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            assertEquals(listOf("tcp1", "tcp1"), fixture.startedEndpoints)
            assertEquals("102", fixture.orchestrator.currentUnderlay()?.network?.toString())
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun failedSocketHandoverRestartsTheCoreOnTheSameTunnel(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL, freshRecovery = true)
        val before = fixture.orchestrator.snapshot()
        val tunnel = fixture.orchestrator.currentTunnel()
        val sessions = SettingsRepository(fixture.service).loadDailyStats().sumOf { it.sessions }
        fixture.runtimeRebindSucceeds = false
        try {
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated, networkId = 102)
            for (attempt in 1..3) {
                kotlinx.coroutines.withTimeout(5_000L) { while (fixture.runtimeRebinds < attempt) yield() }
                fixture.orchestrator.withLifecycleLock { }
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
            }
            fixture.orchestrator.activeTransitionJob()?.join()
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            assertEquals(listOf("tcp1", "tcp1"), fixture.startedEndpoints)
            assertEquals(sessions, SettingsRepository(fixture.service).loadDailyStats().sumOf { it.sessions })
            assertEquals(before.activeSettings?.profile, fixture.orchestrator.currentSettings()?.profile)
            assertEquals("102", fixture.orchestrator.currentUnderlay()?.network?.toString())
            assertTrue(fixture.preparationSettings.isEmpty())
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun busyMeasurementOnUnblockCannotConsumeTheSocketFailureBudget(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        val slot = AppVpnService::class.java.getDeclaredField("readinessMutex")
            .apply { isAccessible = true }.get(fixture.service) as kotlinx.coroutines.sync.Mutex
        val source = fixture.networkSource
        val network = checkNotNull(source.currentSnapshot()?.network)
        val main = shadowOf(Looper.getMainLooper())
        fixture.watchdogProbes.clear()
        try {
            slot.lock()
            try {
                source.trackNetwork(network)
                assertTrue(source.updateBlockedStatus(network, true))
                fixture.refreshNetworkMonitor()
                assertTrue(source.updateBlockedStatus(network, false))
                fixture.refreshNetworkMonitor()
                repeat(3) {
                    main.idleFor(java.time.Duration.ofSeconds(2))
                    yield()
                    fixture.orchestrator.withLifecycleLock {}
                }
                assertTrue(fixture.watchdogProbes.isEmpty())
                assertEquals(0, fixture.runtimeRebinds)
            } finally { slot.unlock() }
            // A new statistics sample must let the scheduled path check run first.
            assertNull(fixture.measureReadiness())
            assertTrue(fixture.watchdogProbes.isEmpty())
            main.idleFor(java.time.Duration.ofSeconds(2))
            kotlinx.coroutines.withTimeout(5_000L) { while (fixture.watchdogProbes.isEmpty()) yield() }
            fixture.orchestrator.withLifecycleLock {}
            assertEquals(listOf(true), fixture.watchdogProbes)
            assertEquals(0, fixture.runtimeRebinds)
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun transientFailureOnNetworkUnblockDoesNotTearDownLiveSockets(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        val source = fixture.networkSource
        val network = checkNotNull(source.currentSnapshot()?.network)
        fixture.watchdogProbes.clear()
        try {
            fixture.invoke("handleScreenStateChanged", false)
            source.trackNetwork(network)
            assertTrue(source.updateBlockedStatus(network, true))
            fixture.refreshNetworkMonitor()
            fixture.workingEndpoint = null
            assertTrue(source.updateBlockedStatus(network, false))
            fixture.refreshNetworkMonitor()
            kotlinx.coroutines.withTimeout(5_000L) { while (fixture.watchdogProbes.isEmpty()) yield() }
            fixture.orchestrator.withLifecycleLock { }
            assertEquals(0, fixture.runtimeRebinds)
            assertEquals(listOf(true), fixture.watchdogProbes)
            fixture.workingEndpoint = "tcp1"
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
            kotlinx.coroutines.withTimeout(5_000L) { while (fixture.watchdogProbes.size < 2) yield() }
            fixture.orchestrator.withLifecycleLock { }
            assertEquals(0, fixture.runtimeRebinds)
            assertEquals(listOf(true, true), fixture.watchdogProbes)
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun alwaysVpnSavedOfflineMustReplaceOldDirectRulesBeforeReportingConnected(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        val rule = "domain:protected.example"
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.saveSettings(fixture.savedSettings().let {
            it.copy(advancedSettings = it.advancedSettings.copy(bypassDomains = listOf(rule)))
        })
        fixture.startPrepared(EndpointSelectionMode.MANUAL, freshRecovery = true)
        val tunnel = checkNotNull(fixture.orchestrator.currentTunnel())
        val old = checkNotNull(fixture.orchestrator.currentSettings())
        try {
            fixture.setNetworkAvailability(UnderlyingNetworkAvailability.None)
            fixture.invoke("waitForUnderlay")
            fixture.saveDesiredSettings(old.copy(advancedSettings = old.advancedSettings.copy(
                alwaysOnDomains = listOf(rule), bypassDomains = emptyList(),
            )))
            fixture.invoke("applyRuntimeSettings")
            yield()
            assertFalse(fixture.runtimeRunning)
            assertEquals(VpnConnectionState.CONNECTING, AppVpnService.liveRuntimeState().state)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(600))
            yield()
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated)
            yield()
            assertEquals(VpnConnectionState.CONNECTING, AppVpnService.liveRuntimeState().state)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(600))
            fixture.orchestrator.activeTransitionJob()?.join()
            assertEquals(VpnConnectionState.CONNECTED, AppVpnService.liveRuntimeState().state)
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            assertEquals(0, fixture.runtimeRebinds)
            assertEquals(2, fixture.startedConfigs.size)
            val applied = checkNotNull(fixture.orchestrator.currentSettings()).advancedSettings
            assertEquals(listOf(rule), applied.alwaysOnDomains)
            assertTrue(applied.bypassDomains.isEmpty())
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun losingTheNetworkAfterAcceptingNewRulesMustNotRestoreDirect(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        val rule = "domain:protected.example"
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.saveSettings(fixture.savedSettings().let {
            it.copy(advancedSettings = it.advancedSettings.copy(bypassDomains = listOf(rule)))
        })
        fixture.startPrepared(EndpointSelectionMode.MANUAL, freshRecovery = true)
        try {
            fixture.saveDesiredSettings(fixture.savedSettings().let {
                it.copy(advancedSettings = it.advancedSettings.copy(alwaysOnDomains = listOf(rule), bypassDomains = emptyList()))
            })
            fixture.workingEndpoint = null
            fixture.invoke("applyRuntimeSettings")
            fixture.orchestrator.activeTransitionJob()?.join()
            val saved = SettingsRepository(fixture.service).load().advancedSettings
            assertEquals(listOf(rule), saved.alwaysOnDomains)
            assertTrue(saved.bypassDomains.isEmpty())
            assertEquals(2, fixture.startedConfigs.size)
            assertFalse(fixture.runtimeRunning)
            assertFalse(AppVpnService.liveRuntimeState().state == VpnConnectionState.CONNECTED)
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun domainEditAtActivationCannotPublishTheStaleRuntime(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        val desired = listOf("domain:protected.example")
        fixture.onConnected = { _, candidate ->
            fixture.onConnected = { _, _ -> }
            fixture.saveDesiredSettings(candidate.copy(advancedSettings = candidate.advancedSettings.copy(alwaysOnDomains = desired)))
        }
        try {
            fixture.startPrepared(EndpointSelectionMode.MANUAL, freshRecovery = true)
            assertFalse(fixture.runtimeRunning)
            assertEquals(VpnConnectionState.CONNECTING, AppVpnService.liveRuntimeState().state)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(600))
            fixture.orchestrator.activeTransitionJob()?.join()
            assertEquals(VpnConnectionState.CONNECTED, AppVpnService.liveRuntimeState().state)
            assertEquals(desired, fixture.orchestrator.currentSettings()?.advancedSettings?.alwaysOnDomains)
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun unblockedNetworkVerifiesTheExistingTunnelWhileLocked(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        val keyguard = checkNotNull(fixture.service.getSystemService(android.app.KeyguardManager::class.java))
        shadowOf(keyguard).setIsDeviceLocked(true)
        val source = fixture.networkSource
        val network = checkNotNull(source.currentSnapshot()?.network)
        val tunnel = checkNotNull(fixture.orchestrator.currentTunnel())
        fixture.watchdogProbes.clear()
        try {
            fixture.invoke("handleScreenStateChanged", false)
            source.trackNetwork(network)
            assertTrue(source.updateBlockedStatus(network, true))
            assertEquals(UnderlyingNetworkAvailability.Blocked, source.currentObservation().availability)
            fixture.refreshNetworkMonitor()
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(35))
            kotlinx.coroutines.withTimeout(5_000L) {
                while (fixture.orchestrator.currentState() != VpnConnectionState.CONNECTING) yield()
            }
            assertTrue(fixture.watchdogProbes.isEmpty())
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())

            assertTrue(source.updateBlockedStatus(network, false))
            fixture.refreshNetworkMonitor()
            kotlinx.coroutines.withTimeout(5_000L) {
                while (fixture.orchestrator.currentState() != VpnConnectionState.CONNECTED) yield()
            }
            assertEquals(listOf(true), fixture.watchdogProbes)
            assertEquals(0, fixture.runtimeRebinds)
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun healthyReplacementReportsConnectingUntilReadinessIsProven() = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1")
        fixture.startPrepared()
        var observed = false
        fixture.onProbe = {
            observed = true
            assertEquals(VpnConnectionState.CONNECTING, fixture.orchestrator.currentState())
        }
        org.junit.Assert.assertTrue(fixture.replaceConnected())
        org.junit.Assert.assertTrue(observed)
        assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
        assertEquals(true, fixture.runtimeRunning)
        fixture.stop(1)
        fixture.orchestrator.activeTransitionJob()!!.join()
    }

    @Test
    fun cancelledInitialReadinessStopsRuntimeAndKeepsOnlyPolicyOwnedTunnel() = runBlocking {
        for (killSwitch in listOf(false, true)) {
            val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1")
            if (killSwitch) fixture.enableKillSwitch()
            lateinit var transition: kotlinx.coroutines.Job
            fixture.onProbe = { transition.cancel() }
            transition = launch(start = kotlinx.coroutines.CoroutineStart.LAZY) { fixture.startPrepared() }
            transition.start()
            transition.join()
            assertEquals(true, transition.isCancelled)
            assertEquals(false, fixture.runtimeRunning)
            assertEquals(killSwitch, fixture.orchestrator.currentTunnel() != null)
            assertNull(fixture.orchestrator.snapshot().owner)
            // A superseding transition may be a no-op; it must not be needed for cleanup.
            fixture.orchestrator.launchTransition(this, VpnConnectionOperation.CONNECTION,
                onError = { _, error -> throw error }) { }.join()
            assertEquals(false, fixture.runtimeRunning)
            fixture.stop(1)
            fixture.orchestrator.activeTransitionJob()!!.join()
        }
    }

    @Test
    fun cancelledReplacementReadinessStopsCandidateWithoutClosingExistingTunnel() = runBlocking {
        for (rollback in listOf(false, true)) {
            val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1")
            fixture.startPrepared()
            // This rollback belongs to the unchanged selection; the fixture's fake
            // SettingsStore and real SettingsRepository must start from that same intent.
            SettingsRepository(fixture.service).updateSettings { checkNotNull(fixture.orchestrator.currentSettings()) }
            val tunnel = fixture.orchestrator.currentTunnel()
            lateinit var transition: kotlinx.coroutines.Job
            if (rollback) fixture.workingEndpoint = null
            fixture.onProbe = {
                if (!rollback || fixture.startedEndpoints.size == 3) transition.cancel()
            }
            transition = launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                fixture.replaceConnected(rollbackOnFailure = rollback)
            }
            transition.start()
            transition.join()
            assertEquals("rollback=$rollback; starts=${fixture.startedEndpoints}; stale=" +
                VpnSettingsTransactionPolicy.candidateBecameStale(checkNotNull(fixture.orchestrator.currentSettings()),
                    SettingsRepository(fixture.service).load()), true, transition.isCancelled)
            assertEquals(false, fixture.runtimeRunning)
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            assertNull(fixture.orchestrator.snapshot().owner)
            fixture.orchestrator.launchTransition(this, VpnConnectionOperation.CONNECTION,
                onError = { _, error -> throw error }) { }.join()
            assertEquals(false, fixture.runtimeRunning)
            fixture.stop(1)
            fixture.orchestrator.activeTransitionJob()!!.join()
        }
    }

    @Test
    fun serviceDestroyCancelsYoutubeAdmissionBeforeDeferredCoreCleanup() = runBlocking {
        val fixture = Fixture(this)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val remote = YoutubeConnection(fixture.service, scope, SettingsRepository(fixture.service),
            { error("unexpected admission") }, {})
        val admission = scope.launch { awaitCancellation() }
        YoutubeConnection::class.java.getDeclaredField("job").apply { isAccessible = true }.set(remote, admission)
        fixture.set("youtubeConnection\$delegate", lazyOf(remote))
        fixture.set("destroyCleanupScope", scope)
        fixture.orchestrator.lifecycleMutex.lock()
        try {
            fixture.service.onDestroy()
            assertTrue(admission.isCancelled)
            assertNotNull("core cleanup is still waiting for its lifecycle lock", fixture.orchestrator.currentTunnel())
        } finally {
            fixture.orchestrator.lifecycleMutex.unlock()
            scope.coroutineContext[Job]!!.children.forEach { it.join() }
            scope.cancel()
        }
    }

    @Test
    fun youtubeExpiryAndRuntimeFailureKeepThePrimaryAndExistingTunnelWhileBlockingOnlyYoutube() = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1")
        // Park native admission. This test supplies the grant and runs its real expiry on demand.
        val tasks = ArrayDeque<Runnable>()
        val dispatcher = java.util.concurrent.Executor { tasks.addLast(it) }.asCoroutineDispatcher()
        val scope = CoroutineScope(Job(coroutineContext[Job]) + dispatcher)
        var now = 0L
        val remote = YoutubeConnection(fixture.service, scope, SettingsRepository(fixture.service),
            { error("unexpected admission") }, { fixture.invoke("scheduleYoutubeRoutingUpdate", 0) },
            nowMillis = { now })
        fixture.set("youtubeConnection\$delegate", lazyOf(remote))
        val defaults = DefaultStoredSettingsFactory.create()
        fixture.saveSettings(defaults.copy(isAuthenticated = true, backendDeviceId = "device", backendDeviceKey = "key",
            userProfile = defaults.userProfile.copy(selectedPlanTier = "plus"),
            advancedSettings = defaults.advancedSettings.copy(ruRelayEnabled = false, youtubeNoAdsEnabled = true)))
        try {
            fixture.startPrepared()
            val admission = tasks.single()
            val tunnel = checkNotNull(fixture.orchestrator.currentTunnel())
            val settings = checkNotNull(fixture.orchestrator.currentSettings())
            val initial = fixture.startedConfigs.single()
            assertNull(VpnConfigFactory.embeddedYoutubeEndpoint(initial.toString()))
            val rules = initial.getJSONObject("route").getJSONArray("rules")
            assertEquals(2, (0 until rules.length()).count { rules.getJSONObject(it).optString("outbound") == "youtube-ru" })
            val publish = YoutubeConnection::class.java.getDeclaredMethod("publish", Long::class.javaPrimitiveType,
                YoutubeConnectionConfig::class.java, Long::class.javaPrimitiveType).apply { isAccessible = true }
            val owner = YoutubeConnection::class.java.getDeclaredField("sequence").apply { isAccessible = true }.getLong(remote)
            val grant = com.noki.vpn.data.BackendYoutubeAccessJsonParser.parse(com.noki.vpn.data.youtubeAccessFixture())
            val endpoint = YoutubeConnection.runtimeConfig(grant, checkNotNull(grant.publicKeyId), ByteArray(32) { 8 })
            fun issueGrant() {
                publish.invoke(remote, owner, endpoint, now + 60_000L)
                assertTrue(remote.configFor(settings) === endpoint)
            }
            fun expireGrant() {
                assertEquals(2, tasks.size)
                assertTrue(tasks.first() === admission)
                now += 60_000L
                tasks.removeLast().run()
                assertNull(remote.configFor(settings))
            }
            val starts = fixture.startedConfigs.size
            val stops = fixture.runtimeStops
            issueGrant()
            fixture.applyYoutubeUpdate(schedule = false)
            assertEquals(listOf(true), fixture.youtubeEndpointUpdates)
            assertEquals(VpnConfigFactory.youtubeEndpointConfig(endpoint), fixture.appliedYoutubeEndpoint)
            expireGrant()
            fixture.applyYoutubeUpdate(schedule = false)
            assertEquals(listOf(true, false), fixture.youtubeEndpointUpdates)
            assertNull(fixture.appliedYoutubeEndpoint)
            issueGrant()
            fixture.rejectYoutubeUpdates = true
            fixture.applyYoutubeUpdate(schedule = false)
            assertNotNull(remote.configFor(settings))
            assertNull(fixture.appliedYoutubeEndpoint)
            assertEquals(listOf(true, false, true), fixture.youtubeEndpointUpdates)
            fixture.rejectYoutubeUpdates = false
            fixture.applyYoutubeUpdate(schedule = false)
            assertEquals(listOf(true, false, true, true), fixture.youtubeEndpointUpdates)
            assertEquals(VpnConfigFactory.youtubeEndpointConfig(endpoint), fixture.appliedYoutubeEndpoint)

            // Exhaust the short retry burst. A missing endpoint must recover without a new grant or network event.
            fixture.rejectYoutubeUpdates = true
            fixture.applyYoutubeUpdate()
            repeat(2) { fixture.applyYoutubeUpdate(schedule = false) }
            assertEquals(listOf(true, true, true, false), fixture.youtubeEndpointUpdates.takeLast(4))
            assertNull(fixture.appliedYoutubeEndpoint)
            val afterClear = fixture.youtubeEndpointUpdates.size
            fixture.rejectYoutubeUpdates = false
            repeat(3) { fixture.applyYoutubeUpdate(schedule = false) }
            assertEquals(afterClear, fixture.youtubeEndpointUpdates.size)
            fixture.applyYoutubeUpdate(schedule = false)
            assertEquals(afterClear + 1, fixture.youtubeEndpointUpdates.size)
            assertTrue(fixture.youtubeEndpointUpdates.last())
            val config = checkNotNull(remote.configFor(settings))
            suspend fun probe(): Boolean? = suspendCoroutineUninterceptedOrReturn { continuation ->
                AppVpnService::class.java.declaredMethods.single { it.name == "probeYoutubeConnection" }
                    .apply { isAccessible = true }.invoke(fixture.service, config, false, continuation)
            }
            fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Unvalidated)
            assertNull(probe())
            fixture.set("confirmedUnvalidatedUnderlay", checkNotNull(fixture.networkSource.currentObservation().candidate).signature)
            assertEquals(true, probe())
            fixture.rejectYoutubeUpdates = true
            assertNull(probe())
            val afterFailedProbe = fixture.youtubeEndpointUpdates.size
            fixture.rejectYoutubeUpdates = false
            fixture.applyYoutubeUpdate(schedule = false)
            assertEquals(afterFailedProbe + 1, fixture.youtubeEndpointUpdates.size)
            assertTrue(fixture.youtubeEndpointUpdates.last())
            fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Unvalidated, networkId = 102)
            assertNull(probe())
            // Expiry during backoff must supersede the delayed retry.
            fixture.rejectYoutubeUpdates = true
            fixture.applyYoutubeUpdate()
            repeat(2) { fixture.applyYoutubeUpdate(schedule = false) }
            val beforeExpiry = fixture.youtubeEndpointUpdates.size
            expireGrant()
            fixture.rejectYoutubeUpdates = false
            fixture.applyYoutubeUpdate(schedule = false)
            assertEquals(beforeExpiry + 1, fixture.youtubeEndpointUpdates.size)
            assertFalse(fixture.youtubeEndpointUpdates.last())
            repeat(3) { fixture.applyYoutubeUpdate(schedule = false) }
            assertEquals(beforeExpiry + 1, fixture.youtubeEndpointUpdates.size)
            assertNull(fixture.appliedYoutubeEndpoint)
            assertEquals(starts, fixture.startedConfigs.size)
            assertEquals(stops, fixture.runtimeStops)
            assertEquals(settings.profile, fixture.orchestrator.currentSettings()!!.profile)
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            assertEquals(1, fixture.tunnelsCreated)
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
            assertTrue(fixture.runtimeRunning)
        } finally {
            remote.stop()
            scope.cancel()
            while (tasks.isNotEmpty()) tasks.removeFirst().run()
        }
    }

    @Test
    fun cancelledFailedClosedReadinessStopsRuntimeAndRetainsBlockedTunnel() = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1")
        fixture.enableKillSwitch()
        val tunnel = fixture.orchestrator.currentTunnel()
        lateinit var transition: kotlinx.coroutines.Job
        fixture.onProbe = { transition.cancel() }
        transition = launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            fixture.startPrepared(failedClosed = true)
        }
        transition.start()
        transition.join()
        assertEquals(true, transition.isCancelled)
        assertEquals(false, fixture.runtimeRunning)
        assertEquals(tunnel, fixture.orchestrator.currentTunnel())
        assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
        assertNull(fixture.orchestrator.snapshot().owner)
        fixture.stop(1)
        fixture.orchestrator.activeTransitionJob()!!.join()
    }

    @Test
    fun revokedAdmissionDuringReplacementCannotBecomeConnected() = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1")
        fixture.startPrepared()
        val tunnel = fixture.orchestrator.currentTunnel()
        var admitted = true
        fixture.onProbe = { admitted = false }
        assertFalse(fixture.replaceConnected { admitted })
        assertEquals(VpnConnectionState.CONNECTING, fixture.orchestrator.currentState())
        assertNull(fixture.orchestrator.snapshot().owner)
        assertEquals(tunnel, fixture.orchestrator.currentTunnel())
        fixture.stop(1)
        fixture.orchestrator.activeTransitionJob()!!.join()
    }

    @Test
    fun failedReplacementThenBackendTimeoutReportsFailureAndKeepsRetry() = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1")
        fixture.startPrepared()
        fixture.workingEndpoint = null
        assertFalse(fixture.replaceConnected())
        assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.useOfflinePreparation()
        fixture.prepareFailure(java.io.IOException("backend timeout"), destructive = false)
        fixture.invoke("broadcastCurrentState")
        assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
        assertFalse(shadowOf(fixture.service).isStoppedBySelf)
        assertEquals(1, fixture.recoveryAttempt())
        assertNull(fixture.orchestrator.currentTunnel())
        shadowOf(Looper.getMainLooper()).idleFor(
            java.time.Duration.ofMillis(ConnectedWatchdogPolicy.transientRetryDelayMillis(0, jitterFraction = 1.0)),
        )
        fixture.orchestrator.activeTransitionJob()!!.join()
        assertEquals(2, fixture.recoveryAttempt())
        fixture.stop(1)
        fixture.orchestrator.activeTransitionJob()!!.join()
    }

    @Test
    fun sameTunnelReplacementPreservesTimerAndSessionWhileNewTunnelCountsAgain(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        val repository = SettingsRepository(fixture.service)
        fun sessions() = repository.loadDailyStats().sumOf { it.sessions }
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        val firstTunnel = checkNotNull(fixture.orchestrator.currentTunnel())
        val initialSessions = sessions()
        try {
            fixture.set("connectedAtMillis", 1234L)
            assertTrue(fixture.replaceConnected())
            assertEquals(firstTunnel, fixture.orchestrator.currentTunnel())
            assertEquals(1234L, AppVpnService.liveRuntimeState().connectedAtMillis)
            assertEquals(initialSessions, sessions())
            fixture.stop(1)
            fixture.orchestrator.activeTransitionJob()?.join()
            fixture.startPrepared(EndpointSelectionMode.MANUAL)
            val secondTunnel = checkNotNull(fixture.orchestrator.currentTunnel())
            assertTrue(firstTunnel !== secondTunnel)
            assertEquals(firstTunnel.fd, secondTunnel.fd)
            assertEquals(initialSessions + 1, sessions())
        } finally { fixture.stop(2); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun failedReplacementRetainsTunnelForNextHealthyCandidate() = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1")
        fixture.startPrepared()
        val tunnel = fixture.orchestrator.currentTunnel()
        fixture.workingEndpoint = null
        assertFalse(fixture.replaceConnected())
        assertEquals(tunnel, fixture.orchestrator.currentTunnel())
        fixture.workingEndpoint = "tcp1"
        org.junit.Assert.assertTrue(fixture.replaceConnected())
        assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
        assertEquals(tunnel, fixture.orchestrator.currentTunnel())
        fixture.stop(1)
        fixture.orchestrator.activeTransitionJob()!!.join()
    }

    @Test
    fun failedAutoStartExhaustsCandidatesOnceBeforeReportingFailure() = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = null)
        fixture.startPrepared()

        assertEquals(setOf("tcp1", "tcp2", "tcp3", "tcp4", "hy2"), fixture.startedEndpoints.toSet())
        assertEquals(5, fixture.startedEndpoints.size)
        assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
        assertNull(fixture.orchestrator.currentTunnel())
        assertFalse(fixture.savedSettings().profile.endpointCode == "hy2")
    }

    @Test
    fun manualStartDoesNotSwitchToAnotherEngineAfterRuntimeFailure() = runBlocking {
        val fixture = Fixture(this, probeFallback = true)
        fixture.startPrepared(mode = EndpointSelectionMode.MANUAL)

        assertEquals(listOf("tcp1"), fixture.startedEndpoints)
        assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
    }

    @Test
    fun legacyManualCodeAllowsOnlyOtherPortsOfTheOriginalGroup() = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "hy2")
        val saved = fixture.savedSettings()
        fixture.saveSettings(saved.copy(advancedSettings = saved.advancedSettings.copy(
            endpointSelectionMode = EndpointSelectionMode.MANUAL,
            manualEndpointCode = "tcp1",
        )))
        fixture.startPrepared(mode = EndpointSelectionMode.MANUAL)

        assertEquals(setOf("tcp1", "tcp2", "tcp3", "tcp4"), fixture.startedEndpoints.toSet())
        assertEquals(4, fixture.startedEndpoints.size)
        assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
    }

    @Test
    fun freshNodeCannotOverrideManualTransport() = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "hy2")
        val saved = fixture.savedSettings()
        fixture.saveSettings(saved.copy(advancedSettings = saved.advancedSettings.copy(
            endpointSelectionMode = EndpointSelectionMode.MANUAL,
            manualEndpointGroupKey = "reality|xhttp|stream-up",
        )))
        fixture.startPrepared(mode = EndpointSelectionMode.MANUAL, nodeId = "node-a", freshRecovery = true) { first ->
            val hy2 = first.session.endpointCandidates.single { it.code == "hy2" }.copy(nodeId = "node-b")
            val session = first.session.copy(endpointCandidates = listOf(hy2))
            val profile = EndpointSelector.profileFromCandidate(session, hy2)
            first.copy(session = session,
                settings = first.settings.copy(profile = profile, endpointOptions = EndpointSelector.optionsFromSession(session)),
                selection = first.selection.copy(profile = profile, endpointCode = profile.endpointCode))
        }

        assertEquals(1, fixture.preparationSettings.size)
        assertFalse("hy2" in fixture.startedEndpoints)
        assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
    }

    @Test
    fun staleCatalogDoesNotRestartAnExcludedNode() = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = null)
        fixture.startPrepared(nodeId = "node-a", freshRecovery = true) { first ->
            check(fixture.preparationSettings.size == 1) { "Repeated lookup for the same failed node" }
            first
        }

        assertEquals(1, fixture.preparationSettings.size)
        assertEquals(5, fixture.startedEndpoints.size)
        assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
    }

    @Test
    fun transportFallbackOnSecondNodeKeepsItsLocationAndEndpointOptions() = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "b2")
        fixture.startPrepared(nodeId = "node-a", freshRecovery = true) { first ->
            val candidates = listOf("b1", "b2").map { code ->
                tcpCandidate(code).copy(nodeId = "node-b", locationCode = "de2", locationName = "Germany", path = null)
            }
            val session = first.session.copy(locationCode = "de2", endpointCandidates = candidates)
            val profile = EndpointSelector.profileFromCandidate(session, candidates.first())
            first.copy(session = session,
                settings = first.settings.copy(profile = profile, endpointOptions = EndpointSelector.optionsFromSession(session),
                    userProfile = first.settings.userProfile.copy(selectedServerCode = "de2", actualCountryCode = "DE")),
                selection = first.selection.copy(profile = profile, endpointCode = profile.endpointCode))
        }
        assertEquals(listOf("b1", "b2"), fixture.startedEndpoints.takeLast(2))
        assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
        val saved = fixture.savedSettings()
        assertEquals("b2", saved.profile.endpointCode)
        assertEquals("de2", saved.userProfile.selectedServerCode)
        assertEquals("DE", saved.userProfile.actualCountryCode)
        assertEquals("node-b", saved.endpointOptions.single { it.code == "b2" }.nodeId)
        assertTrue(RuntimeProfilePolicy.isCachedProfileUsable(saved))
    }

    @Test
    fun successfulFirstCandidateDoesNotStartFallbacks() = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1")
        fixture.startPrepared()

        assertEquals(listOf("tcp1"), fixture.startedEndpoints)
        assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
    }

    @Test
    fun invalidatedStartDoesNotTryAnotherCandidate() = runBlocking {
        val fixture = Fixture(this, probeFallback = true)
        fixture.onProbe = { fixture.orchestrator.invalidate() }
        fixture.startPrepared()

        assertEquals(listOf("tcp1"), fixture.startedEndpoints)
        assertNull(fixture.orchestrator.currentTunnel())
        assertNull(fixture.orchestrator.currentSettings())
    }

    @Test
    fun ruSelectionChangedDuringCoreReadinessCannotBecomeConnected() = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1")
        fixture.onProbe = { fixture.enableRuAfterPrepare() }

        fixture.startPrepared()

        assertEquals(listOf("tcp1"), fixture.startedEndpoints)
        assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
        assertEquals(true, fixture.savedSettings().advancedSettings.ruRelayEnabled)
    }

    @Before
    fun provideInMemoryAndroidKeyStore() {
        Security.addProvider(object : Provider("NokiVpnCommandTest", 1.0, "Test-only Android keystore") {
            init {
                put("KeyStore.AndroidKeyStore", InMemoryAndroidKeyStore::class.java.name)
            }
        })
    }

    @Test
    fun connectedBackgroundRefreshesExpiringAuthWhenFcmSkipsNotificationRequests() = runBlocking {
        val fixture = Fixture(this)
        val repository = SettingsRepository(fixture.service)
        val encoder = java.util.Base64.getUrlEncoder().withoutPadding()
        val payload = encoder.encodeToString(
            "{\"exp\":${System.currentTimeMillis() / 1_000L + 120L}}".toByteArray(),
        )
        repository.updateSettings {
            it.copy(isAuthenticated = true, backendAccessToken = "header.$payload.signature",
                backendRefreshToken = "refresh-before", backendDeviceId = "device-1",
                userProfile = it.userProfile.copy(backendUserId = "user-1"))
        }
        repository.saveLastRegisteredFcmTokenHash("push-hash", "device-1")
        assertTrue(repository.isFcmPushRegistered())
        val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
        val requestIds = java.util.concurrent.CopyOnWriteArrayList<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            requests += chain.request().url.encodedPath
            val requestBody = okio.Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
            requestIds += JSONObject(requestBody).getString("request_id")
            val failed = requests.size == 1
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(if (failed) 503 else 200).message("test")
                .body((if (failed) """{"detail":"temporarily_unavailable"}"""
                    else """{"access_token":"access-after","refresh_token":"refresh-after","expires_in":3600}""")
                    .toResponseBody("application/json".toMediaType())).build()
        }.build()
        fixture.set("backendApi", BackendApiClient(client, "https://api.example"))
        val backgroundJob = SupervisorJob()
        fixture.set("backgroundScope", CoroutineScope(coroutineContext + backgroundJob))
        try {
            fixture.invoke("pollAppNotifications")
            backgroundJob.children.toList().forEach { it.join() }

            assertTrue(repository.load().isAuthenticated)
            assertEquals("refresh-before", repository.load().backendRefreshToken)
            val pendingId = repository.load().backendRefreshRequestId
            assertNotNull(pendingId)
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
            assertEquals(0, fixture.runtimeStops)

            fixture.invoke("pollAppNotifications")
            backgroundJob.children.toList().forEach { it.join() }

            assertEquals(listOf("/v1/auth/refresh", "/v1/auth/refresh"), requests)
            assertEquals(listOf(pendingId, pendingId), requestIds)
            assertEquals("access-after", repository.load().backendAccessToken)
            assertEquals("refresh-after", repository.load().backendRefreshToken)
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
            assertEquals(0, fixture.runtimeStops)
        } finally {
            backgroundJob.cancel()
        }
    }

    @After
    fun removeInMemoryAndroidKeyStore() {
        Security.removeProvider("NokiVpnCommandTest")
    }

    @Test
    fun startAfterTunnelReleaseKeepsServiceAliveUntilStopCleanupCompletes() = runBlocking {
        val fixture = Fixture(this)
        val stop = fixture.orchestrator.launchTransition(
            scope = this,
            operation = VpnConnectionOperation.STOP,
            onError = { _, error -> throw error },
        ) { awaitCancellation() }
        fixture.orchestrator.withLifecycleLock {
            fixture.orchestrator.releaseResourcesWhileOwned(VpnConnectionState.DISCONNECTED)
        }
        try {
            fixture.startAccount()

            assertFalse("queued START still needs this service", shadowOf(fixture.service).isStoppedBySelf)
            assertEquals(VpnServiceStartCommandPolicy.StartOptions(VpnPreparationStrategy.FreshOnly), fixture.pendingStart())
        } finally {
            stop.cancel()
        }
    }

    @Test
    fun accountStartWhileConnectedStopIsCleaningUpIsRetained() = runBlocking {
        val fixture = Fixture(this)
        val stop = fixture.orchestrator.launchTransition(
            scope = this,
            operation = VpnConnectionOperation.STOP,
            onError = { _, error -> throw error },
        ) { awaitCancellation() }
        try {
            fixture.startAccount()

            assertEquals(
                VpnServiceStartCommandPolicy.StartOptions(VpnPreparationStrategy.FreshOnly),
                fixture.pendingStart(),
            )
        } finally {
            stop.cancel()
        }
    }

    @Test
    fun temporaryStartWhileConnectedStopIsCleaningUpIsRetained() = runBlocking {
        val fixture = Fixture(this)
        val stop = fixture.orchestrator.launchTransition(
            scope = this,
            operation = VpnConnectionOperation.STOP,
            onError = { _, error -> throw error },
        ) { awaitCancellation() }
        try {
            fixture.invoke("startTemporaryVpn")

            assertEquals(
                VpnServiceStartCommandPolicy.StartOptions(VpnPreparationStrategy.FreshOnly, VpnRuntimeMode.AUTH_TEMP),
                fixture.pendingStart(),
            )
        } finally {
            stop.cancel()
        }
    }

    @Test
    fun postedStopCompletionCannotRestoreStartCancelledByNewerStop() = runBlocking {
        val fixture = Fixture(this)
        fixture.stop(1)
        // The START was already admitted while cleanup was in progress. Keep this
        // regression independent of the separate connected-start admission bug.
        fixture.set("pendingStartOptions", VpnServiceStartCommandPolicy.StartOptions(VpnPreparationStrategy.FreshOnly))
        fixture.orchestrator.activeTransitionJob()!!.join()

        fixture.orchestrator.lifecycleMutex.lock()
        try {
            fixture.stop(2)
            val newerStop = fixture.orchestrator.activeTransitionJob()!!
            yield()
            fixture.orchestrator.updateState(VpnConnectionState.CONNECTING)

            shadowOf(Looper.getMainLooper()).idle()

            assertNull("the newest STOP must not acquire the older queued START", fixture.pendingStart())
            assertEquals(newerStop, fixture.orchestrator.activeTransitionJob())
        } finally {
            fixture.orchestrator.lifecycleMutex.unlock()
            fixture.orchestrator.activeTransitionJob()?.join()
        }
    }

    private class Fixture(
        scope: CoroutineScope,
        private val probeFallback: Boolean = false,
        var workingEndpoint: String? = "hy2",
        private val realSidecars: Boolean = false,
    ) {
        val service = Robolectric.buildService(AppVpnService::class.java).get()
        val firstHealthUpload = kotlinx.coroutines.CompletableDeferred<Unit>()
        val networkSource = AndroidUnderlyingNetworkSource(service)
        val startedEndpoints = mutableListOf<String>()
        val startedConfigs = mutableListOf<JSONObject>()
        val probeTimeouts = java.util.concurrent.CopyOnWriteArrayList<Long>()
        val readinessCandidates = java.util.concurrent.CopyOnWriteArrayList<List<String>>()
        val watchdogProbes = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        val preparationSettings = java.util.concurrent.CopyOnWriteArrayList<StoredSettings>()
        var runtimeRunning = false
        var runtimeCarrier = ""
        var runtimeStops = 0
        var tunResponse = 0
        var tunSamples = 0
        var runtimeRebinds = 0
        var runtimeWakes = 0
        var runtimeRebindSucceeds = true
        var metadataRefreshes = 0
        var dnsRefreshes = 0
        var dnsAccepted = true
        var onRebind: (UnderlyingNetworkSnapshot) -> Unit = {}
        var rejectYoutubeUpdates = false
        val youtubeEndpointUpdates = mutableListOf<Boolean>()
        var appliedYoutubeEndpoint: String? = null
        var tunnelsCreated = 0
        var unavailableTunnel: TunHandle? = null
        var ruBackendCalls = 0
        var networkRegistrationsClosed = 0
        var onProbe: () -> Unit = {}
        var entryRouteProbe = VpnReadinessProbe(measure = { VpnProbeResult(10) }, cancel = {})
        val entryRouteEnrollments = mutableListOf<Boolean>()
        var onConnected: (RuntimeOwner, StoredSettings) -> Unit = { _, _ -> }
        val busyProbes = java.util.concurrent.atomic.AtomicInteger()
        val probeCancels = java.util.concurrent.atomic.AtomicInteger()
        val busyProbeObserved = java.util.concurrent.CountDownLatch(3)
        private val probeActive = java.util.concurrent.atomic.AtomicBoolean()
        @Volatile var settingsUnavailable = false
        private val store = object : AtomicStoredSettingsStore {
            private var value = DefaultStoredSettingsFactory.create().let {
                it.copy(advancedSettings = it.advancedSettings.copy(ruRelayEnabled = false))
            }
            override fun load(): StoredSettings {
                if (settingsUnavailable) throw SettingsUnavailableException(SettingsUnavailableException.Reason.UNAVAILABLE)
                return value
            }
            override fun <R> updateAndReturn(transform: (StoredSettings) -> Pair<StoredSettings, R>): R {
                val (updated, result) = transform(load())
                value = updated
                return result
            }
        }
        private val scheduler = HandlerDelayedTaskScheduler(android.os.Handler(Looper.getMainLooper()))
        private val preparer = VpnConnectionPreparer(
            store = store,
            currentNetworkKind = { EndpointRankingPolicy.NetworkKind.OTHER },
            resolveStart = { _, _, _, _ -> error("unexpected backend call") },
            refreshAccessToken = { error("unexpected token refresh") },
        )
        val orchestrator = VpnConnectionOrchestrator(
            core = object : VpnCoreRuntime {
                override fun nokiNvCarrier(): String = runtimeCarrier
                override fun start(config: String, tunFd: Int, routingRules: AppVpnRoutingRules.Ready?): Boolean {
                    check(probeFallback)
                    val parsed = JSONObject(config)
                    startedConfigs += parsed
                    val outbound = parsed.getJSONArray("outbounds").getJSONObject(0)
                    startedEndpoints += if (outbound.getString("type") == "hysteria2") "hy2"
                        else outbound.getString("server").substringBefore('.')
                    runtimeRunning = true
                    return runtimeRunning
                }
                override fun stop() { runtimeStops++; runtimeRunning = false }
                override fun wake() { runtimeWakes++ }
                override fun refreshNetworkMetadata(underlay: UnderlyingNetworkSnapshot): Boolean {
                    metadataRefreshes++
                    return true
                }
                override fun invalidateDns(): Boolean {
                    dnsRefreshes++
                    return dnsAccepted
                }
                override fun rebindNetwork(underlay: UnderlyingNetworkSnapshot?): Boolean {
                    runtimeRebinds++
                    onRebind(checkNotNull(underlay))
                    return runtimeRebindSucceeds
                }
                override fun updateYoutubeEndpoint(config: String, force: Boolean): Boolean {
                    youtubeEndpointUpdates += config.isNotEmpty()
                    if (config.isNotEmpty() && rejectYoutubeUpdates) return false
                    appliedYoutubeEndpoint = config.ifEmpty { null }
                    return true
                }
                override fun tunResponseState(windowMillis: Long): Int {
                    tunSamples++
                    return tunResponse
                }
                override fun prepareYoutubeProbe(quic: Boolean) = VpnReadinessProbe({ VpnProbeResult(10) }, {})
                override fun prepareEntryRoute(exitNodeId: String, generation: Long, enrollment: Boolean): VpnReadinessProbe {
                    entryRouteEnrollments += enrollment
                    return entryRouteProbe
                }
                override fun cancelMeasureDelay() { probeCancels.incrementAndGet() }
                override fun prepareReadinessCandidates(targetUrls: List<String>, timeoutMillis: Long, watchdog: Boolean): VpnReadinessProbe {
                    readinessCandidates += targetUrls
                    watchdogProbes += watchdog
                    val completed = java.util.concurrent.atomic.AtomicBoolean()
                    val cancelled = java.util.concurrent.atomic.AtomicBoolean()
                    return VpnReadinessProbe(
                        measure = {
                            if (cancelled.get()) VpnProbeResult(null) else try {
                                measureDelay(targetUrls.first(), timeoutMillis)
                            } finally { completed.set(true) }
                        },
                        cancel = {
                            if (!completed.get() && cancelled.compareAndSet(false, true)) probeCancels.incrementAndGet()
                        },
                    )
                }
                override fun measureDelay(targetUrl: String, timeoutMillis: Long): VpnProbeResult {
                    probeTimeouts += timeoutMillis
                    if (!probeActive.compareAndSet(false, true)) {
                        busyProbes.incrementAndGet()
                        busyProbeObserved.countDown()
                        return VpnProbeResult(null)
                    }
                    try {
                        onProbe()
                        val endpoint = if (ruSession() != null) "ru" else startedEndpoints.lastOrNull()
                        return VpnProbeResult(delayMs = if (runtimeRunning && endpoint != null &&
                            endpoint == workingEndpoint) 30L else null)
                    } finally { probeActive.set(false) }
                }
            },
            tunFactory = object : TunInterfaceFactory {
                override fun establish(settings: StoredSettings, underlay: UnderlyingNetworkSnapshot?): TunHandle {
                    check(probeFallback)
                    tunnelsCreated++
                    return object : TunHandle {
                        override val fd = 7
                        override fun isAvailable() = this !== unavailableTunnel
                        override fun close() = Unit
                    }
                }
            },
            sidecars = OwnedVpnConnectedSidecars(
                onStart = { owner, settings ->
                    onConnected(owner, settings)
                    if (realSidecars) invoke("startConnectedSidecars", owner, settings)
                },
                onStop = { owner ->
                    if (realSidecars && owner != null) invoke("stopConnectedSidecars", owner)
                },
            ),
        )

        init {
            GeositeAsset.ensureBundledFallback(service)
            SettingsRepository(service).updateSettings {
                it.copy(advancedSettings = it.advancedSettings.copy(ruRelayEnabled = false))
            }
            // Do not run onCreate: Android/native adapters are the external
            // boundary; lifecycle arbitration and command handling remain real.
            set("backendApi", BackendApiClient(OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                if (request.url.encodedPath != "/v1/app/endpoint-health-events")
                    throw java.io.IOException("No test response for ${request.url.encodedPath}")
                firstHealthUpload.complete(Unit)
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body("{}".toResponseBody("application/json".toMediaType())).build()
            }.build(), "https://api.example"))
            set("connectionOrchestrator", orchestrator)
            set("connectionPreparer", preparer)
            set("backgroundScope", scope)
            set("delayedTaskScheduler", scheduler)
            set("screenStateMonitor", VpnScreenStateMonitor(service, onScreenStateChanged = {}))
            set("watchdogController", VpnWatchdogController(
                scheduler = scheduler,
                nowMillis = android.os.SystemClock::elapsedRealtime,
                launchProbe = ::launchWatchdogProbe,
                isLockdown = { false },
                evidenceFreshMillis = 1L,
                onOverdueProbe = { late ->
                    AppVpnService::class.java.getDeclaredMethod("holdOverdueProbe", Long::class.javaPrimitiveType)
                        .apply { isAccessible = true }.invoke(service, late) as? CancelableTask
                },
            ))
            set("warmupController", VpnWarmupController<BackendVpnSession>(scheduler, 1L))
            set("statsCoordinator", VpnStatsCoordinator(SettingsRepository(service), scope, scheduler, { null }, { _, _ -> }))
            set("underlyingNetworkSource", networkSource)
            set("notificationFactory", VpnNotificationFactory(service, 1001))
            if (realSidecars) {
                set("connectedAtMillis", System.currentTimeMillis())
                set("notificationController", VpnNotificationController(
                    scheduler, 3_600_000L, 3_600_000L, {}, { null },
                ))
                set("endpointHealthController", VpnEndpointHealthController(
                    scheduler, 3_600_000L, { _, _ -> null },
                ))
            }
            set("settingsStore", store)
            set("networkMonitor", VpnNetworkMonitor(
                source = networkSource::currentObservation,
                scheduler = scheduler,
                debounceMillis = 1L,
                register = { AutoCloseable {} },
            ))
            orchestrator.updateState(VpnConnectionState.CONNECTED)
            orchestrator.replaceTunnel(object : TunHandle {
                override val fd = 7
                override fun close() = Unit
            })
        }

        fun startAccount(strategy: VpnPreparationStrategy = VpnPreparationStrategy.FreshOnly) = invoke("startVpn", strategy)

        fun enableRuStartup() {
            val settings = SettingsRepository(service).updateSettings { current -> current.copy(
                isAuthenticated = true, backendAccessToken = "test-access", backendDeviceId = "test-device",
                backendDeviceKey = "dev_" + "1".repeat(64),
                advancedSettings = current.advancedSettings.copy(ruRelayEnabled = true),
            ) }
            store.updateSettings { settings }
            set("backendApi", BackendApiClient(OkHttpClient.Builder().addInterceptor {
                ruBackendCalls++
                throw java.io.IOException("unexpected test RU request")
            }.build(), "https://api.example"))
        }

        fun selectRuForNextStart(enabled: Boolean) {
            val selected = SettingsRepository(service).updateSettings { current -> current.copy(
                advancedSettings = current.advancedSettings.copy(ruRelayEnabled = enabled),
            ) }
            store.updateSettings { selected }
        }

        fun recordNetworkRegistrations(onRegister: () -> Unit = {}): MutableList<() -> Unit> {
            val callbacks = mutableListOf<() -> Unit>()
            set("networkMonitor", VpnNetworkMonitor(
                source = networkSource::currentObservation,
                scheduler = scheduler, debounceMillis = 1L,
                register = { callback ->
                    callbacks += { callback(null) }
                    onRegister()
                    AutoCloseable { networkRegistrationsClosed++ }
                },
            ))
            return callbacks
        }

        fun refreshNetworkMonitor() {
            (AppVpnService::class.java.getDeclaredField("networkMonitor").apply { isAccessible = true }
                .get(service) as VpnNetworkMonitor).refresh()
        }

        fun publishState(state: VpnConnectionState) {
            AppVpnService::class.java.getDeclaredMethod("broadcastState", VpnConnectionState::class.java,
                String::class.java, String::class.java, Int::class.javaObjectType)
                .apply { isAccessible = true }.invoke(service, state, null, null, null)
        }

        fun releaseResources() {
            AppVpnService::class.java.getDeclaredMethod("releaseVpnResources", SettingsRepository::class.java,
                VpnConnectionState::class.java, Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
                String::class.java).apply { isAccessible = true }
                .invoke(service, SettingsRepository(service), VpnConnectionState.DISCONNECTED, false, true, "test_old_destroy")
        }

        fun setFreeTrafficLimit(freeLocationsOnly: Boolean = false) {
            store.updateSettings {
                it.copy(isAuthenticated = true, userProfile = it.userProfile.copy(
                    backendUserId = "owner", selectedPlanTier = "free", subscriptionStatus = "limited",
                    freeLocationsOnly = freeLocationsOnly, trialTrafficRemainingGb = 0.0,
                ))
            }
        }

        fun enableKillSwitch() {
            store.updateSettings { it.copy(advancedSettings = it.advancedSettings.copy(killSwitchEnabled = true)) }
            SettingsRepository(service).updateSettings {
                it.copy(advancedSettings = it.advancedSettings.copy(killSwitchEnabled = true))
            }
        }

        fun useOfflinePreparation(
            error: Throwable = java.io.IOException("network lost"),
            onPrepare: () -> Unit = {},
        ) {
            store.updateSettings {
                it.copy(isAuthenticated = true, backendAccessToken = "test-token")
            }
            set("connectionPreparer", VpnConnectionPreparer(
                store = store,
                currentNetworkKind = { EndpointRankingPolicy.NetworkKind.OTHER },
                resolveStart = { _, settings, _, _ ->
                    preparationSettings += settings
                    onPrepare()
                    VpnStartCoordinator.StartDecision.Failure(error)
                },
                refreshAccessToken = { error("unexpected token refresh") },
                retryCount = 0,
            ))
        }

        fun useTemporaryPreparation() {
            val client = OkHttpClient.Builder().addInterceptor { error("unexpected temporary API call") }.build()
            set("temporaryVpnCoordinator", TemporaryVpnSessionCoordinator(
                store = SettingsRepository(service),
                api = BackendApiClient(client, "https://api.example"),
                publicKeyProvider = { "test-public-key" },
                deviceKeyProvider = { "test-device-key" },
                deviceNameProvider = { "test-device" },
                platformProvider = { "android" },
                challengeSigner = { "test-signature" },
                profileSelector = { error("unexpected temporary profile") },
            ))
        }

        fun useRuSession(session: BackendRuWireGuardSession.Ready, entryCredential: com.noki.vpn.data.RuEntryCredential? = null) {
            val settings = SettingsRepository(service).updateSettings {
                it.copy(isAuthenticated = true, backendAccessToken = "lease-access",
                    backendDeviceId = "66666666-6666-4666-8666-666666666666", backendDeviceKey = "dev_" + "1".repeat(64),
                    userProfile = it.userProfile.copy(backendUserId = "account"),
                    advancedSettings = it.advancedSettings.copy(ruRelayEnabled = true))
            }
            store.updateSettings { settings }
            orchestrator.updateSettings(settings)
            val credential = entryCredential ?: com.noki.vpn.data.RuEntryCredential(session.identity.relayNodeId,
                session.wireguard, "10.240.0.1", session.identity.leaseExpiresAtEpochMillis ?: Long.MAX_VALUE,
                session.identity.publicKeyId, 1L)
            val activeRoute = AppVpnService::class.java.declaredClasses.single { it.simpleName == "ActiveRuRoute" }
                .declaredConstructors.single().apply { isAccessible = true }
                .newInstance(credential, session.identity.exitNodeId, false)
            set("ruRoute", activeRoute)
            runtimeRunning = true
            workingEndpoint = "ru"
        }

        fun ruSession(): Any? = AppVpnService::class.java.getDeclaredField("ruRoute")
            .apply { isAccessible = true }.get(service)

        fun prepareRuDeviceKey() {
            com.noki.vpn.data.WireGuardKeyStore(
                file = java.io.File(service.noBackupFilesDir, "ru-wireguard-device-key-v1.bin"),
                wrappingKey = { SecretKeySpec(ByteArray(32) { 1 }, "AES") },
                deleteWrappingKey = {},
                generate = {
                    com.noki.vpn.data.WireGuardKeyPair(ByteArray(32) { if (it == 31) 64 else 8 }, ByteArray(32) { 3 })
                },
            ).getOrCreate()
        }

        fun respondToRuRenewal(vararg statuses: Int) {
            set("backendApi", BackendApiClient(OkHttpClient.Builder().addInterceptor { chain ->
                val status = statuses[ruBackendCalls.coerceAtMost(statuses.lastIndex)]
                ruBackendCalls++
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(status).message("Test failure")
                    .body("""{"detail":"subscription_expired"}""".toResponseBody("application/json".toMediaType()))
                    .build()
            }.build(), "https://api.example"))
        }

        suspend fun checkRuStatus() = suspendCoroutineUninterceptedOrReturn<Unit> { continuation ->
            val method = AppVpnService::class.java.declaredMethods.single { it.name == "checkEntryRouteAuthorization" }
                .apply { isAccessible = true }
            val result = method.invoke(service, false, continuation)
            if (result === COROUTINE_SUSPENDED) COROUTINE_SUSPENDED else Unit
        }

        fun prepareFailure(error: Throwable, destructive: Boolean = true) {
            AppVpnService::class.java.getDeclaredMethod(
                "handlePrepareFailure", SettingsRepository::class.java, String::class.java,
                Throwable::class.java, Boolean::class.javaPrimitiveType,
            ).apply { isAccessible = true }.invoke(
                service, SettingsRepository(service), "profile_prepare_error", error, destructive,
            )
        }

        fun recoveryAttempt(): Int = AppVpnService::class.java.getDeclaredField("transientRecoveryAttempt")
            .apply { isAccessible = true }.getInt(service)

        fun pendingNetworkRecovery(): Any? = AppVpnService::class.java.getDeclaredField("pendingNetworkRecovery")
            .apply { isAccessible = true }.get(service)

        fun clearStoredAuth() {
            store.updateSettings { it.copy(isAuthenticated = false, backendAccessToken = null, backendRefreshToken = null) }
        }

        fun setNetworkAvailability(availability: UnderlyingNetworkAvailability, networkId: Int = 101) {
            val manager = service.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            val shadow = shadowOf(manager)
            shadow.clearAllNetworks()
            if (availability == UnderlyingNetworkAvailability.None) return
            val network = org.robolectric.shadows.ShadowNetwork.newInstance(networkId)
            val info = org.robolectric.shadows.ShadowNetworkInfo.newInstance(
                android.net.NetworkInfo.DetailedState.CONNECTED, android.net.ConnectivityManager.TYPE_WIFI,
                0, true, true,
            )
            val capabilities = org.robolectric.shadows.ShadowNetworkCapabilities.newInstance()
            shadowOf(capabilities).apply {
                addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI)
                addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
                if (availability == UnderlyingNetworkAvailability.Validated) {
                    addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                }
            }
            shadow.addNetwork(network, info)
            shadow.setNetworkCapabilities(network, capabilities)
        }

        fun observeNetwork(availability: UnderlyingNetworkAvailability, networkId: Int = 101) {
            setNetworkAvailability(availability, networkId)
            invoke("handleUnderlyingNetworkObservation", networkSource.currentObservation())
        }

        fun savedSettings(): StoredSettings = store.load()

        suspend fun checkWarmEntryRoute(): VpnProbeResult = suspendCoroutineUninterceptedOrReturn { continuation ->
            AppVpnService::class.java.declaredMethods.single { it.name == "checkReboundRouteInSlot" }.apply { isAccessible = true }
                .invoke(service, SettingsRepository(service), "11111111-1111-4111-8111-111111111111", continuation)
        }

        suspend fun selectEntryRoute(exit: String, enrollment: Boolean, deadline: Long): Long? = suspendCoroutineUninterceptedOrReturn { continuation ->
            AppVpnService::class.java.declaredMethods.single { it.name == "selectEntryRoute" }.apply { isAccessible = true }
                .invoke(service, SettingsRepository(service), exit, enrollment, deadline, continuation)
        }

        suspend fun awaitWakeProbe() {
            val inFlight = AppVpnService::class.java.getDeclaredField("wakeProbeInFlight")
                .apply { isAccessible = true }.get(service) as java.util.concurrent.atomic.AtomicBoolean
            val watchdog = AppVpnService::class.java.getDeclaredField("watchdogController")
                .apply { isAccessible = true }.get(service) as VpnWatchdogController
            val probe = VpnWatchdogController::class.java.getDeclaredField("activeProbe").apply { isAccessible = true }
            kotlinx.coroutines.withTimeout(5_000L) { while (inFlight.get() || probe.get(watchdog) != null) yield() }
        }

        fun saveDesiredSettings(settings: StoredSettings) {
            store.updateSettings { settings }
            SettingsRepository(service).updateSettings { settings }
        }

        fun saveSettings(settings: StoredSettings) {
            saveDesiredSettings(settings)
            orchestrator.updateSettings(settings)
        }

        suspend fun measureReadiness(fastStartup: Boolean = false): Long? = suspendCoroutineUninterceptedOrReturn { continuation ->
            try {
                AppVpnService::class.java.declaredMethods.single { it.name == "measureRuntimeReadiness" }
                    .apply { isAccessible = true }.invoke(service, false, fastStartup, false,
                        VpnProbePlanPolicy.connectedTargets(false), continuation)
            } catch (error: java.lang.reflect.InvocationTargetException) { throw error.targetException }
        }

        fun launchWatchdogProbe(owner: ConnectedWatchdogPolicy.Owner, settings: StoredSettings,
            targets: List<VpnProbePlanPolicy.ProbeTarget>): CancelableTask? =
            AppVpnService::class.java.getDeclaredMethod("launchWatchdogProbe",
                ConnectedWatchdogPolicy.Owner::class.java, StoredSettings::class.java, List::class.java)
                .apply { isAccessible = true }.invoke(service, owner, settings, targets) as? CancelableTask

        suspend fun finishConnectedSettings(settings: StoredSettings) = orchestrator.withLifecycleLock {
            suspendCoroutineUninterceptedOrReturn<Unit> { continuation ->
                val result = AppVpnService::class.java.declaredMethods.single { it.name == "finishTunnelConnected" }
                    .apply { isAccessible = true }.invoke(service, SettingsRepository(service), settings, settings,
                        orchestrator.currentGenerationId(), 30L, false,
                        ConnectedActivationKind.EXISTING_TUN, VpnRuntimeMode.ACCOUNT,
                        orchestrator.currentUnderlay(), continuation)
                if (result === COROUTINE_SUSPENDED) COROUTINE_SUSPENDED else Unit
            }
        }

        fun enableRuAfterPrepare() {
            store.updateSettings { current -> current.copy(
                advancedSettings = current.advancedSettings.copy(ruRelayEnabled = true),
                ruRelaySelectionRevision = current.ruRelaySelectionRevision + 1L,
            ) }
        }

        suspend fun applyYoutubeUpdate(schedule: Boolean = true) {
            if (schedule) invoke("scheduleYoutubeRoutingUpdate", 0)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500))
            kotlinx.coroutines.yield()
        }

        suspend fun replaceConnected(rollbackOnFailure: Boolean = false,
                                     canActivate: () -> Boolean = { true }): Boolean = suspendCoroutineUninterceptedOrReturn { continuation ->
            val settings = checkNotNull(orchestrator.currentSettings())
            try {
                AppVpnService::class.java.declaredMethods.single { it.name == "replaceCoreOnExistingTunnel" }
                    .apply { isAccessible = true }.invoke(
                        service, SettingsRepository(service), settings, settings, settings,
                        EndpointRankingPolicy.NetworkKind.CELLULAR, orchestrator.currentTunnel(),
                         orchestrator.beginTransition(), null, false, rollbackOnFailure, null, canActivate, false, continuation,
                    )
            } catch (error: java.lang.reflect.InvocationTargetException) {
                throw error.targetException
            }
        }

        suspend fun startPrepared(
            mode: EndpointSelectionMode = EndpointSelectionMode.AUTO,
            failedClosed: Boolean = false,
            nodeId: String? = null,
            freshRecovery: Boolean = false,
            recoveryResult: (VpnStartCoordinator.Result) -> VpnStartCoordinator.Result = { it },
        ) {
            val candidates = (1..4).map { tcpCandidate("tcp$it").copy(
                transport = "xhttp", transportMode = "stream-up", path = "/noki", flow = null, nodeId = nodeId,
            ) } +
                hysteriaCandidate("hy2").copy(path = null, nodeId = nodeId)
            val session = BackendVpnSession(
                canConnect = true, profileCode = "auto", locationCode = "lv1", locationName = "Latvia",
                endpointCode = "tcp1", entryHost = "tcp1.example.com", entryPort = 443,
                serverName = "www.lu.lv", proxyType = "vless", transport = "xhttp", transportMode = "stream-up",
                security = "reality", fingerprint = "chrome", requestHost = null, path = "/noki", alpn = null,
                allowInsecure = false, enableMux = false, randomUserAgent = false,
                publicKey = "public", shortId = "short", vpnUsername = "test",
                vpnSecret = "e912e725-2dc7-4b44-85d2-7fbc31a48b5e", flow = null,
                planCode = null, endpointCandidates = candidates,
            )
            if (freshRecovery) store.updateSettings { it.copy(isAuthenticated = true, backendAccessToken = "test-access") }
            val baseline = store.load()
            val profile = EndpointSelector.profileFromCandidate(session, candidates.first())
                .copy(ipv6CapabilityCheckedAtMillis = System.currentTimeMillis())
            val settings = baseline.copy(
                profile = profile,
                userProfile = baseline.userProfile.copy(selectedServerCode = "lv1"),
                endpointOptions = EndpointSelector.optionsFromSession(session),
                advancedSettings = baseline.advancedSettings.copy(endpointSelectionMode = mode),
            )
            val prepared = PreparedVpnSession(
                baseline, settings, EndpointRankingPolicy.NetworkKind.CELLULAR,
                VpnStartCoordinator.Result(
                    settings, session,
                    BackendDevice(id = "device", deviceKey = "key", deviceName = "Phone",
                        platform = "android", accessRole = "owner", isActive = true, lastSeenAt = null),
                    EndpointSelector.EndpointSelectionResult(profile, profile.endpointCode, ""), emptyList(),
                ),
            )
            if (freshRecovery) set("connectionPreparer", VpnConnectionPreparer(
                store = store,
                currentNetworkKind = { prepared.selectedNetworkKind },
                resolveStart = { _, latest, allowCachedFallback, _ ->
                    check(!allowCachedFallback)
                    preparationSettings += latest
                    VpnStartCoordinator.StartDecision.FreshSession(recoveryResult(checkNotNull(prepared.pendingWarmupSession)))
                },
                refreshAccessToken = { error("unexpected token refresh") },
            ))
            if (!failedClosed) orchestrator.replaceTunnel(null)
            orchestrator.updateState(if (failedClosed) VpnConnectionState.FAILED else VpnConnectionState.CONNECTING)
            val generation = orchestrator.beginTransition()
            suspendCoroutineUninterceptedOrReturn<Unit> { continuation ->
                val method = AppVpnService::class.java.declaredMethods.single {
                    it.name == if (failedClosed) "startCoreOnFailedClosedTunnel" else "startTunnel"
                }.apply { isAccessible = true }
                val result = try {
                    if (failedClosed) method.invoke(service, SettingsRepository(service), settings, baseline,
                        orchestrator.currentTunnel(), generation, prepared, continuation)
                    else method.invoke(service, SettingsRepository(service), settings, baseline,
                        prepared, generation, VpnRuntimeMode.ACCOUNT, true, continuation)
                } catch (error: java.lang.reflect.InvocationTargetException) {
                    throw error.targetException
                }
                if (result === COROUTINE_SUSPENDED) COROUTINE_SUSPENDED else Unit
            }
        }
        fun stop(startId: Int) = invoke("stopVpn", startId, false, true)

        fun pendingStart(): Any? = AppVpnService::class.java.getDeclaredField("pendingStartOptions")
            .apply { isAccessible = true }.get(service)

        fun set(name: String, value: Any) {
            AppVpnService::class.java.getDeclaredField(name).apply { isAccessible = true }.set(service, value)
        }

        fun invoke(name: String, vararg args: Any) {
            val types = args.map { when (it) { is Boolean -> Boolean::class.javaPrimitiveType; is Int -> Int::class.javaPrimitiveType; else -> it.javaClass } }
            AppVpnService::class.java.getDeclaredMethod(name, *types.toTypedArray())
                .apply { isAccessible = true }.invoke(service, *args)
        }
    }

    // AndroidKeyStore is unavailable on the host JVM. Keep SettingsRepository
    // and AES/GCM real; replace only the platform key storage boundary.
    class InMemoryAndroidKeyStore : KeyStoreSpi() {
        private val key = SecretKeySpec(ByteArray(32) { 1 }, "AES")
        override fun engineGetEntry(alias: String?, protection: KeyStore.ProtectionParameter?) = KeyStore.SecretKeyEntry(key)
        override fun engineGetKey(alias: String?, password: CharArray?): Key = key
        override fun engineLoad(stream: InputStream?, password: CharArray?) = Unit
        override fun engineContainsAlias(alias: String?) = alias == "noki_settings_aes"
        override fun engineAliases() = Collections.enumeration(listOf("noki_settings_aes"))
        override fun engineSize() = 1
        override fun engineIsKeyEntry(alias: String?) = engineContainsAlias(alias)
        override fun engineIsCertificateEntry(alias: String?) = false
        override fun engineGetCertificate(alias: String?): Certificate? = null
        override fun engineGetCertificateChain(alias: String?): Array<Certificate>? = null
        override fun engineGetCertificateAlias(certificate: Certificate?): String? = null
        override fun engineGetCreationDate(alias: String?) = Date(0)
        override fun engineSetKeyEntry(alias: String?, key: Key?, password: CharArray?, chain: Array<Certificate>?) = error("not needed")
        override fun engineSetKeyEntry(alias: String?, key: ByteArray?, chain: Array<Certificate>?) = error("not needed")
        override fun engineSetCertificateEntry(alias: String?, certificate: Certificate?) = error("not needed")
        override fun engineDeleteEntry(alias: String?) = error("not needed")
        override fun engineStore(stream: OutputStream?, password: CharArray?) = error("not needed")
    }
}
