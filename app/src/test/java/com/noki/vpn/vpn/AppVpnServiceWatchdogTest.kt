package com.noki.vpn.vpn

import android.os.Looper
import com.noki.vpn.data.BackendException
import com.noki.vpn.data.EndpointHealthEvent
import com.noki.vpn.data.EndpointHealthEventReporter
import com.noki.vpn.data.EndpointHealthEventType
import com.noki.vpn.data.EndpointScoreBucket
import com.noki.vpn.data.SettingsRepository
import com.noki.vpn.data.SettingsUnavailableException
import com.noki.vpn.data.EndpointSelectionMode
import com.noki.vpn.data.EndpointSelector
import com.noki.vpn.data.ServerSelectionMode
import com.noki.vpn.data.VpnSessionSelection
import com.noki.vpn.data.EndpointRankingPolicy
import com.noki.vpn.data.VpnConnectionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.coroutines.launch
import java.util.Collections
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf

internal class AppVpnServiceWatchdogTest : AppVpnServiceTestFixture() {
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
            fixture.awaitHandover()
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
            fixture.awaitHandover()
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
            fixture.awaitHandover()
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
            fixture.entryLease.schedule(owner, fixture.savedSettings())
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
            fixture.awaitHandover()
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
    fun watchdogCannotReportRecoveryAfterSelectionChangesDuringReadiness(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1")
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        val baseline = fixture.savedSettings()
        fixture.saveSettings(baseline.copy(advancedSettings = baseline.advancedSettings.copy(
            connectionLogsEnabled = true, anonymousLogsEnabled = true)))
        fixture.startPrepared(EndpointSelectionMode.MANUAL, freshRecovery = true,
            onResolve = { cached, _ -> assertTrue(cached) })
        val active = checkNotNull(fixture.orchestrator.currentSettings())
        fixture.saveSettings(active)
        fixture.onProbe = { fixture.enableRuAfterPrepare() }
        try {
            fixture.invoke("recoverConnectedVpn", active)
            fixture.orchestrator.activeTransitionJob()?.join()
            assertEquals(2, fixture.startedEndpoints.size)
            assertTrue(fixture.savedSettings().advancedSettings.ruRelayEnabled)
            assertFalse(fixture.runtimeRunning)
            assertFalse(fixture.orchestrator.currentState() == VpnConnectionState.CONNECTED)
            val repository = SettingsRepository(fixture.service)
            val messages = repository.loadAppLogs().map { it.message }
            assertTrue("The recovery attempt must have been logged", "watchdog_recovery_attempt" in messages)
            assertFalse("watchdog_cached_success" in messages)
            assertFalse("watchdog_recovery_success" in messages)
            assertFalse(repository.loadPendingVpnIncidents().any { it.outcome == "recovered" })
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun watchdogExcludesTheOriginalNodeAndFailedFirstReplacementFromAlternatives(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1")
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        val baseline = fixture.savedSettings()
        fixture.saveSettings(baseline.copy(userProfile = baseline.userProfile.copy(serverSelectionMode = ServerSelectionMode.AUTO)))
        val requests = mutableListOf<VpnSessionSelection>()
        fixture.startPrepared(EndpointSelectionMode.MANUAL, nodeId = "node-a", freshRecovery = true,
            onResolve = { _, selection -> requests += selection }) { first ->
            // The first replacement B fails. The allowed same-location retry returns A again.
            val node = when (requests.size) {
                1 -> "node-b"
                2 -> "node-a"
                else -> "node-c"
            }
            fixture.workingEndpoint = if (node == "node-c") "tcp1" else null
            val session = first.session.copy(endpointCandidates = first.session.endpointCandidates.map { it.copy(nodeId = node) })
            first.copy(session = session, settings = first.settings.copy(endpointOptions = EndpointSelector.optionsFromSession(session)))
        }
        try {
            val active = checkNotNull(fixture.orchestrator.currentSettings())
            fixture.saveSettings(active)
            fixture.invoke("recoverConnectedVpn", active)
            fixture.orchestrator.activeTransitionJob()?.join()
            assertEquals(3, requests.size)
            assertEquals("lv1", requests[1].locationCode)
            assertEquals(setOf("node-a", "node-b"), requests[2].excludedNodeIds)
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
            assertEquals("node-c", fixture.savedSettings().endpointOptions.first { it.code == "tcp1" }.nodeId)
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
            fixture.awaitHandover()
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
}
