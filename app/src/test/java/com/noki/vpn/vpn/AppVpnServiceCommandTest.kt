package com.noki.vpn.vpn

import android.os.Looper
import android.util.AtomicFile
import com.noki.vpn.data.BackendApiClient
import com.noki.vpn.data.BackendException
import com.noki.vpn.data.SettingsRepository
import com.noki.vpn.data.TemporaryVpnLeaseStore
import com.noki.vpn.data.EndpointSelectionMode
import com.noki.vpn.data.RuntimeProfilePolicy
import com.noki.vpn.data.EndpointRankingPolicy
import com.noki.vpn.data.VpnConnectionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.json.JSONObject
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
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf

internal class AppVpnServiceCommandTest : AppVpnServiceTestFixture() {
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

        old.runtimeSettings.restoreDomains(SettingsRepository(old.service), previous, candidate)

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
        assertEquals(true, fixture.recovery.isParked)
        fixture.settingsUnavailable = true
        try {
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated)
            assertEquals("settings_unavailable", AppVpnService.liveRuntimeState().reason)
            assertEquals(0, fixture.ruBackendCalls)
            assertTrue(fixture.startedEndpoints.isEmpty())
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
        fixture.settingsUnavailable = false
        fixture.observeNetwork(UnderlyingNetworkAvailability.Validated)
        assertEquals(false, fixture.recovery.isParked)
        assertEquals(VpnConnectionState.DISCONNECTED, fixture.orchestrator.currentState())
        assertEquals(0, fixture.ruBackendCalls)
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
            service.onStartCommand(VpnServiceCommands.queryStateIntent(service), 0, 1)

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
    fun temporaryStopCompletesWhenTheRevokeStoreIsUnavailable(): Unit = runBlocking {
        val fixture = Fixture(this)
        fixture.set("currentRuntimeMode", VpnRuntimeMode.AUTH_TEMP)
        fixture.useTemporaryPreparation(object : TemporaryVpnLeaseStore by SettingsRepository(fixture.service) {
            override fun loadTemporaryVpnPendingRevoke(): Nothing = error("store unavailable")
        })

        fixture.invoke("stopVpn", 1, true, true)
        fixture.orchestrator.activeTransitionJob()!!.join()
        shadowOf(Looper.getMainLooper()).idle()

        assertNull(fixture.orchestrator.currentTunnel())
        assertEquals(VpnConnectionState.DISCONNECTED, fixture.orchestrator.currentState())
        assertTrue(shadowOf(fixture.service).isStoppedBySelf)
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
    fun freeTrafficCutoffStopsTheCoreAndRetainsOnlyProtectedTunnels(): Unit = runBlocking {
        for (killSwitch in listOf(false, true)) {
            val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
            fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
            if (killSwitch) fixture.enableKillSwitch()
            fixture.startPrepared(EndpointSelectionMode.MANUAL)
            val tunnel = checkNotNull(fixture.orchestrator.currentTunnel())
            try {
                fixture.setFreeTrafficLimit()
                fixture.service.onStartCommand(VpnServiceCommands.trafficLimitIntent(fixture.service, "owner"), 0, 1)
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
            fixture.service.onStartCommand(VpnServiceCommands.trafficLimitIntent(fixture.service, "previous"), 0, 1)
            fixture.orchestrator.activeTransitionJob()?.join()
            assertTrue(fixture.runtimeRunning)
            fixture.setFreeTrafficLimit(freeLocationsOnly = true)
            assertTrue(RuntimeProfilePolicy.isCachedProfileUsable(fixture.savedSettings()))
            fixture.service.onStartCommand(VpnServiceCommands.trafficLimitIntent(fixture.service, "owner"), 0, 2)
            fixture.orchestrator.activeTransitionJob()?.join()
            assertTrue(fixture.runtimeRunning)
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
        } finally { fixture.stop(3); fixture.orchestrator.activeTransitionJob()?.join() }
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
}
