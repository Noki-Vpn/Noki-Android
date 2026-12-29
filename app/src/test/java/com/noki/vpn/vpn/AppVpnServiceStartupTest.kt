package com.noki.vpn.vpn

import android.os.Looper
import com.noki.vpn.data.BackendVpnSession
import com.noki.vpn.data.EndpointSelector
import com.noki.vpn.data.SettingsRepository
import com.noki.vpn.data.EndpointSelectionMode
import com.noki.vpn.data.hysteriaCandidate
import com.noki.vpn.data.tcpCandidate
import com.noki.vpn.data.DefaultStoredSettingsFactory
import com.noki.vpn.data.RuntimeProfilePolicy
import com.noki.vpn.data.EndpointRankingPolicy
import com.noki.vpn.data.VpnConnectionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf

internal class AppVpnServiceStartupTest : AppVpnServiceTestFixture() {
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
            { error("unexpected admission") }, { fixture.youtubeEndpoint.schedule() },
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
            suspend fun probe(): Boolean? = fixture.youtubeEndpoint.probe(config, quic = false)
            fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Unvalidated)
            assertNull(probe())
            fixture.orchestrator.updateUnderlay(checkNotNull(fixture.networkSource.currentObservation().candidate))
            fixture.handover.onActivated()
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
}
