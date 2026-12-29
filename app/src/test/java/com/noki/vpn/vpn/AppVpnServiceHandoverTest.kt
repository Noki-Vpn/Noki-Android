package com.noki.vpn.vpn

import android.os.Looper
import com.noki.vpn.data.BackendException
import com.noki.vpn.data.SettingsRepository
import com.noki.vpn.data.EndpointSelectionMode
import com.noki.vpn.data.EndpointRankingPolicy
import com.noki.vpn.data.VpnConnectionState
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf

internal class AppVpnServiceHandoverTest : AppVpnServiceTestFixture() {
    @Test
    fun logoutBeforeHandoverDoesNotReuseThePreviousAccount(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1")
        fixture.startPrepared(EndpointSelectionMode.MANUAL, freshRecovery = true)
        fixture.clearStoredAuth()
        fixture.observeNetwork(UnderlyingNetworkAvailability.Validated, networkId = 102, cellular = true)
        fixture.awaitHandover()
        assertFalse(fixture.runtimeRunning)
        assertEquals(0, fixture.runtimeRebinds)
        assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
    }

    @Test
    fun directNetworkHandoverKeepsTunnelCoreOwnerAndTimerWithoutPreparingAgain(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1")
        fixture.startPrepared(EndpointSelectionMode.MANUAL, freshRecovery = true)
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
                fixture.awaitHandover()
                fixture.awaitWakeProbe()
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(6))
                yield()
                fixture.awaitHandover()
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
            fixture.awaitHandover()
            fixture.awaitWakeProbe()
            assertEquals(listOf(true), fixture.watchdogProbes)
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            assertEquals(1, fixture.startedEndpoints.size)
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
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
            fixture.awaitHandover()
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
            fixture.awaitHandover()
            org.junit.Assert.assertNotNull(fixture.orchestrator.currentUnderlay())
        } finally {
            fixture.invoke("cancelDelayedVpnCallbacks")
        }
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
            fixture.awaitHandover()
            assertEquals(0, fixture.runtimeRebinds)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
            kotlinx.coroutines.withTimeout(5_000L) { while (fixture.watchdogProbes.size < 3) yield() }
            fixture.awaitHandover()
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
            fixture.awaitHandover()
            assertEquals(0, fixture.runtimeRebinds)
            fixture.workingEndpoint = "tcp1"
            fixture.observeNetwork(UnderlyingNetworkAvailability.Unvalidated, networkId = 102)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
            kotlinx.coroutines.withTimeout(5_000L) {
                while (fixture.orchestrator.currentUnderlay()?.network?.toString() != "102") yield()
            }
            fixture.awaitHandover()
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
            assertEquals(before.owner, fixture.orchestrator.snapshot().owner)
            assertEquals(1, fixture.runtimeRebinds)
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    private suspend fun Fixture.loseNetwork() {
        observeNetwork(UnderlyingNetworkAvailability.None)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(3))
        yield()
        orchestrator.withLifecycleLock {}
        assertEquals(VpnConnectionState.CONNECTING, orchestrator.currentState())
    }

    @Test
    fun recoveryRetriesOnlyTheProbeAfterBindingCellularSockets(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL, freshRecovery = true)
        val tunnel = fixture.orchestrator.currentTunnel()
        try {
            fixture.loseNetwork()
            fixture.watchdogProbes.clear()
            fixture.workingEndpoint = null
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated, 102, cellular = true)
            for (attempt in 1..3) {
                kotlinx.coroutines.withTimeout(5_000L) { while (fixture.watchdogProbes.size < attempt) yield() }
                fixture.awaitHandover()
                if (attempt < 3) {
                    assertEquals(VpnConnectionState.CONNECTING, fixture.orchestrator.currentState())
                    if (attempt == 2) fixture.workingEndpoint = "tcp1"
                    shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(1100))
                }
            }
            assertEquals(1, fixture.runtimeRebinds)
            assertEquals(listOf(true, true, true), fixture.watchdogProbes)
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            assertEquals(listOf("tcp1"), fixture.startedEndpoints)
            assertEquals("102", fixture.orchestrator.currentUnderlay()?.network?.toString())
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun returningWifiDoesNotSuppressCellularChecksWhileBothAreValidated(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated, cellular = true)
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        val main = shadowOf(Looper.getMainLooper())
        try {
            fixture.watchdogProbes.clear()
            fixture.addNetwork(UnderlyingNetworkAvailability.Validated, 102)
            assertEquals("102", fixture.networkSource.currentSnapshot()?.network?.toString())
            // The platform has announced Wi-Fi, but the monitor has not delivered its snapshot yet.
            fixture.handover.requestHealthCheck()
            fixture.awaitWakeProbe()
            assertEquals(listOf(true), fixture.watchdogProbes)
            fixture.watchdogProbes.clear()
            fixture.refreshNetworkMonitor()
            main.idleFor(java.time.Duration.ofSeconds(1))
            fixture.handover.requestHealthCheck()
            fixture.awaitWakeProbe()
            assertEquals("101", fixture.orchestrator.currentUnderlay()?.network?.toString())
            assertEquals(0, fixture.runtimeRebinds)
            assertEquals(listOf(true), fixture.watchdogProbes)
            fixture.refreshNetworkMonitor()
            main.idleFor(java.time.Duration.ofSeconds(4))
            fixture.awaitHandover()
            assertEquals("102", fixture.orchestrator.currentUnderlay()?.network?.toString())
            assertEquals(1, fixture.runtimeRebinds)
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun replacementUnvalidatedNetworkDoesNotInheritTheOldProbeDelay(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        try {
            fixture.loseNetwork()
            fixture.workingEndpoint = null
            fixture.watchdogProbes.clear()
            fixture.observeNetwork(UnderlyingNetworkAvailability.Unvalidated, 102)
            kotlinx.coroutines.withTimeout(5_000L) { while (fixture.watchdogProbes.isEmpty()) yield() }
            fixture.awaitHandover()
            fixture.observeNetwork(UnderlyingNetworkAvailability.Unvalidated, 102)
            yield()
            assertEquals(1, fixture.runtimeRebinds)
            fixture.workingEndpoint = "tcp1"
            fixture.observeNetwork(UnderlyingNetworkAvailability.Unvalidated, 103, cellular = true)
            fixture.awaitHandover()
            assertEquals(2, fixture.runtimeRebinds)
            assertEquals("103", fixture.orchestrator.currentUnderlay()?.network?.toString())
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun repeatedNetworkLossCancelsPendingRecoveryAck() = withPendingRecoveryAck { _, cancelled, _ ->
        observeNetwork(UnderlyingNetworkAvailability.None)
        kotlinx.coroutines.withTimeout(1_500L) { cancelled.await() }
        awaitHandover()
        assertEquals(VpnConnectionState.CONNECTING, orchestrator.currentState())
    }

    @Test
    fun stopCancelsPendingRecoveryAck() = withPendingRecoveryAck { _, cancelled, _ ->
        stop(1)
        kotlinx.coroutines.withTimeout(1_500L) { cancelled.await() }
        orchestrator.activeTransitionJob()?.join()
        assertEquals(VpnConnectionState.DISCONNECTED, orchestrator.currentState())
    }

    @Test
    fun lateLossOfPreviousWifiDoesNotCancelCellularAck() = withPendingRecoveryAck { release, cancelled, loseWifi ->
        loseWifi()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(2))
        yield()
        assertFalse(cancelled.isCompleted)
        release()
        awaitHandover()
        assertEquals(VpnConnectionState.CONNECTED, orchestrator.currentState())
        assertEquals("102", orchestrator.currentUnderlay()?.network?.toString())
        assertEquals(1, entryRouteEnrollments.size)
    }

    @Test
    fun linkChangesDuringCellularAckAreAppliedWithoutRebinding() = withPendingRecoveryAck { release, _, _ ->
        val before = checkNotNull(networkSource.currentSnapshot())
        val links = android.net.LinkProperties().apply {
            val address = android.net.LinkAddress::class.java
                .getDeclaredConstructor(java.net.InetAddress::class.java, Int::class.javaPrimitiveType)
                .newInstance(java.net.InetAddress.getByName("192.0.2.11"), 24)
            javaClass.getDeclaredMethod("addLinkAddress", android.net.LinkAddress::class.java).invoke(this, address)
            javaClass.getDeclaredMethod("addDnsServer", java.net.InetAddress::class.java)
                .invoke(this, java.net.InetAddress.getByName("192.0.2.53"))
        }
        shadowOf(checkNotNull(service.getSystemService(android.net.ConnectivityManager::class.java)))
            .setLinkProperties(checkNotNull(before.network), links)
        val changed = checkNotNull(networkSource.currentSnapshot())
        assertEquals(before.signature, changed.signature)
        assertFalse(before.dnsSignature == changed.dnsSignature)
        assertFalse(before.linkSignature == changed.linkSignature)
        refreshNetworkMonitor()
        release()
        awaitHandover()
        shadowOf(Looper.getMainLooper()).idle()
        yield()
        orchestrator.withLifecycleLock {}
        assertEquals(VpnConnectionState.CONNECTED, orchestrator.currentState())
        assertEquals(changed.linkSignature, orchestrator.currentUnderlay()?.linkSignature)
        assertEquals(changed.dnsSignature, orchestrator.currentUnderlay()?.dnsSignature)
        assertEquals(1, metadataRefreshes)
        assertEquals(1, dnsRefreshes)
    }

    private fun withPendingRecoveryAck(
        verify: suspend Fixture.(release: () -> Unit, cancelled: kotlinx.coroutines.Deferred<Unit>, loseWifi: () -> Unit) -> Unit,
    ): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        val onLost = fixture.recordNetworkRegistrations(lost = checkNotNull(fixture.networkSource.currentSnapshot()?.network))
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        fixture.useRuSession(ruSession(System.currentTimeMillis() + 3_600_000L))
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val cancelled = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        fixture.entryRouteProbe = VpnReadinessProbe(measure = {
            entered.complete(Unit)
            check(release.await(6, java.util.concurrent.TimeUnit.SECONDS))
            VpnProbeResult(10)
        }, cancel = { cancelled.complete(Unit); release.countDown() })
        try {
            fixture.loseNetwork()
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated, 102, cellular = true)
            kotlinx.coroutines.withTimeout(5_000L) { entered.await() }
            fixture.verify(release::countDown, cancelled, onLost.last())
            assertEquals(1, fixture.runtimeRebinds)
        } finally {
            release.countDown()
            if (fixture.orchestrator.currentState() != VpnConnectionState.DISCONNECTED) fixture.stop(1)
            fixture.orchestrator.activeTransitionJob()?.join()
        }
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
            fixture.awaitHandover()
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
            assertEquals(1, fixture.runtimeRebinds)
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
            fixture.awaitHandover()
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
                fixture.awaitHandover()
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
            fixture.awaitHandover()
            assertEquals(stale, fixture.orchestrator.currentUnderlay())
            assertEquals(1, fixture.metadataRefreshes)
            fixture.dnsAccepted = true
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(1_100))
            fixture.awaitHandover()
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
                fixture.awaitHandover()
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
                fixture.awaitHandover()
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
        val source = fixture.networkSource
        val network = checkNotNull(source.currentSnapshot()?.network)
        val main = shadowOf(Looper.getMainLooper())
        fixture.watchdogProbes.clear()
        try {
            fixture.probes.withSlot {
                source.trackNetwork(network)
                assertTrue(source.updateBlockedStatus(network, true))
                fixture.refreshNetworkMonitor()
                assertTrue(source.updateBlockedStatus(network, false))
                fixture.refreshNetworkMonitor()
                repeat(3) {
                    main.idleFor(java.time.Duration.ofSeconds(2))
                    yield()
                    fixture.awaitHandover()
                }
                assertTrue(fixture.watchdogProbes.isEmpty())
                assertEquals(0, fixture.runtimeRebinds)
            }
            // A new statistics sample must let the scheduled path check run first.
            assertNull(fixture.measureReadiness())
            assertTrue(fixture.watchdogProbes.isEmpty())
            main.idleFor(java.time.Duration.ofSeconds(2))
            kotlinx.coroutines.withTimeout(5_000L) { while (fixture.watchdogProbes.isEmpty()) yield() }
            fixture.awaitHandover()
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
            fixture.awaitHandover()
            assertEquals(0, fixture.runtimeRebinds)
            assertEquals(listOf(true), fixture.watchdogProbes)
            fixture.workingEndpoint = "tcp1"
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
            kotlinx.coroutines.withTimeout(5_000L) { while (fixture.watchdogProbes.size < 2) yield() }
            fixture.awaitHandover()
            assertEquals(0, fixture.runtimeRebinds)
            assertEquals(listOf(true, true), fixture.watchdogProbes)
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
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
}
