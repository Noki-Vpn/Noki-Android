package com.noki.vpn.data

import com.noki.vpn.AndroidUpdateStateLoader
import com.noki.vpn.AppUiState
import com.noki.vpn.BackendSyncCoordinator
import com.noki.vpn.BackendSyncRequest
import com.noki.vpn.ProfileAvatarLoader
import com.noki.vpn.vpn.RuWireGuardConnectionCoordinator
import com.noki.vpn.vpn.PreparedRuWireGuardConnection
import com.noki.vpn.vpn.RuWireGuardStart
import com.noki.vpn.vpn.UnderlyingNetworkSnapshot
import com.noki.vpn.vpn.VpnCoreIssue
import com.noki.vpn.vpn.VpnProbeResult
import com.noki.vpn.vpn.getOrRegisterRuWireGuardKeyId
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import com.noki.vpn.vpn.awaitRuWireGuardReady

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [28])
class RuWireGuardContractTest {
    private fun currentDevice(settings: StoredSettings) = BackendDevice(
        settings.backendDeviceId, settings.backendDeviceKey, "Phone", platform = "android",
        accessRole = settings.backendDeviceAccessRole, isActive = true, lastSeenAt = null)

    private fun sharedCatalog(entry: String, exit: String) = RuRelayCatalog(null,
        listOf(RuRelayCatalogEntry(entry, "Entry", "RU", true, null, pairReady = true,
            wireguardEndpoint = "203.0.113.5:51820", exitRttMs = mapOf(exit to 12))),
        foreignNodes = listOf(RuForeignNode(exit, "Exit", "NL")))

    @Test fun bootstrapDiscoveryIsSingleUseAndNeverOverridesAnExclusionOrPinnedRequest() = runBlocking {
        withCachedEntry { context, repository, settings, exit, entry ->
            val requests = mutableListOf<String?>()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                requests += request.url.queryParameter("exit_node_id")
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(403).message("Forbidden")
                    .body("""{"detail":"denied"}""".toResponseBody("application/json".toMediaType())).build()
            }.build()
            val coordinator = RuWireGuardConnectionCoordinator(context, repository, BackendApiClient(client, "https://api.example"))
            var network = "wifi"
            var switchNetwork = false
            val sync = BackendSyncCoordinator(
                bootstrapLoader = BackendBootstrapLoader { _, _, _ -> BootstrapPayload(
                    user = BackendUser("account", "user", "user@example.com", null, true, false),
                    subscription = BackendSubscription("active", "free", null, 1.0, 5.0),
                    plans = emptyList(), locations = emptyList(), devices = listOf(currentDevice(settings)), paymentsReady = false) },
                androidUpdateLoader = AndroidUpdateStateLoader { _, state, _ -> state },
                profileAvatarLoader = ProfileAvatarLoader { _, _, cached -> cached },
                ruCatalogLoader = { _, _, _ ->
                    if (switchNetwork) network = "cell"
                    sharedCatalog(entry, exit)
                },
                networkSignature = { network },
            )
            suspend fun refresh(): StoredSettings {
                val state = AppUiState(isAuthenticated = true, advancedSettings = settings.advancedSettings,
                    userProfile = settings.userProfile)
                val result = sync.syncState(BackendSyncRequest("access", state, settings.backendDeviceId,
                    settings.backendDeviceKey, settings.backendDeviceAccessRole, emptyMap()))
                return settings.copy(userProfile = result.patch.userProfile.copy(serverSelectionMode = ServerSelectionMode.AUTO))
            }
            val auto = refresh()
            val hit = coordinator.prepare(auto, underlaySignature = network)
            hit.privateKey.fill(0)
            assertEquals(exit, hit.exitNodes.single().id)
            assertTrue(requests.isEmpty())
            suspend fun mustFetch(start: StoredSettings, skip: Boolean = false) {
                val failed = runCatching { coordinator.prepare(start,
                    excludedPairs = if (skip) setOf(entry to exit) else emptySet(), underlaySignature = network) }
                failed.getOrNull()?.privateKey?.fill(0)
                assertEquals(403, (failed.exceptionOrNull() as? BackendException)?.statusCode)
            }
            mustFetch(auto)
            mustFetch(refresh(), skip = true)
            mustFetch(refresh().copy(userProfile = auto.userProfile.copy(serverSelectionMode = ServerSelectionMode.SERVER,
                selectedNodeId = exit)))
            mustFetch(refresh().copy(userProfile = auto.userProfile.copy(serverSelectionMode = ServerSelectionMode.COUNTRY,
                selectedCountryCode = "FI")))
            switchNetwork = true
            mustFetch(refresh())
            assertEquals(listOf(null, null, exit, null, null), requests)
        }
    }

    @Test fun discoveryExpiresAndCannotCrossIdentityNetworkRightsOrStop() = runBlocking {
        withCachedEntry { _, repository, settings, exit, entry ->
            val catalog = sharedCatalog(entry, exit)
            fun remember(request: Long = RecentRuRelayCatalog.invalidate(), value: RuRelayCatalog = catalog) =
                RecentRuRelayCatalog.remember(request, 100L, "wifi", "access", currentDevice(settings), settings.userProfile, value)
            fun take(candidate: StoredSettings = settings, network: String = "wifi", now: Long = 101L) =
                RecentRuRelayCatalog.take(candidate, network, now)?.catalog
            remember()
            assertEquals(catalog, take(now = 15_099L))
            assertEquals(null, take())
            remember()
            assertEquals(null, take(now = 15_100L))
            remember()
            assertEquals(null, take(now = 99L))
            remember()
            assertEquals(null, take(network = "cell"))
            for (candidate in listOf(
                settings.copy(isAuthenticated = false), settings.copy(backendAccessToken = "rotated"),
                settings.copy(backendDeviceId = "other"), settings.copy(backendDeviceKey = "dev_" + "b".repeat(64)),
                settings.copy(backendDeviceAccessRole = "invited"),
                settings.copy(advancedSettings = settings.advancedSettings.copy(ruRelayEnabled = false)),
                settings.copy(userProfile = settings.userProfile.copy(backendUserId = "other")),
                settings.copy(userProfile = settings.userProfile.copy(selectedPlanTier = "new")),
                settings.copy(userProfile = settings.userProfile.copy(sharedFreeOnly = true)),
            )) {
                remember()
                assertEquals(null, take(candidate))
            }
            remember(value = catalog.copy(exitNodeId = exit))
            assertEquals(null, take())
            remember(value = catalog.copy(relays = emptyList()))
            assertEquals(null, take())
            val beforeStop = RecentRuRelayCatalog.invalidate()
            repository.setVpnRunRequested(false)
            remember(beforeStop)
            assertEquals(null, take())
            remember()
            repository.updateSettings { it.copy(advancedSettings = it.advancedSettings.copy(ruRelayEnabled = false)) }
            repository.updateSettings { settings }
            assertEquals(null, take())
        }
    }

    private fun expiredRuApi(onRequest: (String) -> Unit): BackendApiClient {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            onRequest(path)
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            if (path == "/v1/auth/refresh") {
                response.code(200).message("OK")
                    .body("""{"access_token":"rotated"}""".toResponseBody("application/json".toMediaType()))
            } else {
                response.code(401).message("Expired")
                    .body("""{"detail":"expired"}""".toResponseBody("application/json".toMediaType()))
            }
            response.build()
        }.build()
        return BackendApiClient(client, "https://api.example")
    }

    @Test fun ruStartUsesACurrentTokenAndCatalogOnlyOnTheOriginalNetwork() = runBlocking {
        withCachedEntry { context, repository, _, exit, entry ->
            val initial = repository.updateSettings { it.copy(backendRefreshToken = "refresh") }
            val network = "cell-401"
            RecentRuRelayCatalog.invalidate()
            val paths = mutableListOf<String>()
            val api = expiredRuApi { path ->
                paths += path
                if (path == "/v1/vpn/ru-relays") {
                    val rotated = repository.updateSettings { it.copy(backendAccessToken = "rotated") }
                    RecentRuRelayCatalog.remember(RecentRuRelayCatalog.invalidate(),
                        android.os.SystemClock.elapsedRealtime(), network, "rotated", currentDevice(rotated),
                        rotated.userProfile, sharedCatalog(entry, exit))
                }
            }
            val result = RuWireGuardConnectionCoordinator(context, repository, api).prepare(initial, underlaySignature = network)
            try {
                assertEquals(listOf("/v1/vpn/ru-relays"), paths)
                assertEquals("rotated", result.baseline.backendAccessToken)
                assertEquals(entry, result.credential.relayNodeId)
            } finally {
                result.privateKey.fill(0)
            }
        }
    }

    @Test fun lateRuStart401CannotRefreshForAnotherDevice() = runBlocking {
        withCachedEntry { context, repository, _, _, _ ->
            val initial = repository.updateSettings { it.copy(backendRefreshToken = "refresh") }
            val paths = mutableListOf<String>()
            val api = expiredRuApi { path ->
                paths += path
                repository.updateSettings { it.copy(backendDeviceId = "44444444-4444-4444-8444-444444444444") }
            }
            val coordinator = RuWireGuardConnectionCoordinator(context, repository, api)
            val failure = runCatching { coordinator.prepare(initial) }.exceptionOrNull()
            assertEquals("selection_changed", failure?.message)
            assertEquals(listOf("/v1/vpn/ru-relays"), paths)
        }
    }

    @Test fun stoppedLeaseDoesNotRetryItsChallengeWhenRefreshCompletes() = runBlocking {
        withCachedEntry { context, repository, _, _, _ ->
            val initial = repository.updateSettings { it.copy(backendRefreshToken = "refresh") }
            val credential = RuWireGuardSessionJsonParser.parseEntryCredential(checkNotNull(repository.ruEntryForStop()))
            val paths = mutableListOf<String>()
            var current = true
            val api = expiredRuApi { path ->
                paths += path
                if (path == "/v1/auth/refresh") current = false
            }
            val coordinator = RuWireGuardConnectionCoordinator(context, repository, api, stillCurrent = { current })
            val failure = runCatching { coordinator.renew(initial, credential) }.exceptionOrNull()
            assertEquals("selection_changed", failure?.message)
            assertEquals(listOf("/v1/devices/challenge", "/v1/auth/refresh"), paths)
        }
    }

    @Test fun changingRelayDoesNotResetAttemptCountOrDeadline() = runBlocking {
        withCachedEntry { _, repository, settings, _, _ ->
            val lease = RuWireGuardSessionJsonParser.parseEntryCredential(checkNotNull(repository.ruEntryForStop()))
            val network = UnderlyingNetworkSnapshot(EndpointRankingPolicy.NetworkKind.WIFI, "wifi", false, "")
            val start = RuWireGuardStart(network, settings)
            val deadlines = mutableListOf<Long>()
            val probes = mutableListOf<String>()
            fun reject(credential: RuEntryCredential, vararg exits: String) {
                val prepared = PreparedRuWireGuardConnection(settings, credential, ByteArray(32),
                    exits.map { RuForeignNode(it, "Exit", "NL") })
                val ready = start.confirm(prepared, settings, System::currentTimeMillis, {}) { exit, _, deadline, _ ->
                    probes += exit
                    deadlines += deadline
                    VpnProbeResult(null, VpnCoreIssue.ENTRY_ROUTE_EXIT_REJECTED)
                }
                assertEquals(null, ready)
            }
            reject(lease, "first", "second")
            assertTrue(start.canRetry())
            reject(lease.copy(relayNodeId = "backup"), "third", "fourth")
            assertFalse(start.canRetry())
            assertEquals(listOf("first", "second", "third"), probes)
            assertEquals(1, deadlines.distinct().size)
        }
    }

    @Test fun reserveDoesNotOpenASecondSessionAndStillRequiresAdmissionOnFailover() = runBlocking {
        withCachedEntry { context, repository, original, exit, primary ->
            val network = "cell-reserve"
            val backup = "44444444-4444-4444-8444-444444444444"
            val settings = original.copy(userProfile = original.userProfile.copy(
                serverSelectionMode = ServerSelectionMode.COUNTRY, selectedCountryCode = "NL"))
            val catalog = sharedCatalog(primary, exit)
            val alternate = catalog.relays.single().copy(id = backup, wireguardEndpoint = "203.0.113.6:51820")
            val both = catalog.copy(relays = catalog.relays + alternate)
            fun load(value: RuRelayCatalog) = RecentRuRelayCatalog.remember(RecentRuRelayCatalog.invalidate(),
                android.os.SystemClock.elapsedRealtime(), network, "access", currentDevice(settings), settings.userProfile, value)
            val cached = checkNotNull(repository.ruEntryForStop())
            val key = cached.getString("public_key")
            val paths = mutableListOf<String>()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                val path = request.url.encodedPath
                paths += path
                val body = when (path) {
                    "/v1/devices/challenge" -> JSONObject().put("device_id", settings.backendDeviceId)
                        .put("nonce", "nonce-1234567890123456")
                    "/v1/vpn/wireguard-keys" -> JSONObject().put("id", cached.getString("public_key_id")).put("public_key", key)
                    "/v1/vpn/ru-entry" -> {
                        val sent = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
                        assertEquals(backup, sent.getString("relay_node_id"))
                        assertEquals(exit, request.header("X-Noki-Exit-Node"))
                        assertEquals("1", request.header("X-Noki-Wait-For-Peer"))
                        JSONObject(cached.toString()).put("relay_node_id", backup).also {
                            it.getJSONObject("wireguard").put("endpoint", alternate.wireguardEndpoint)
                        }
                    }
                    else -> error("unexpected request: $path")
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(body.toString().toResponseBody("application/json".toMediaType())).build()
            }.build()
            val coordinator = RuWireGuardConnectionCoordinator(context, repository,
                BackendApiClient(client, "https://api.example", challengeSigner = { "signature" }),
                ClientLatencySampler(tcpConnect = { _, _, _ -> 10 }), { "signature" }, { 0.0 })
            suspend fun prepare(value: RuRelayCatalog) = run {
                load(value)
                coordinator.prepare(settings, underlaySignature = network).also { it.privateKey.fill(0) }
            }
            assertEquals(null, prepare(catalog).standby)
            assertEquals(null, prepare(catalog.copy(relays = catalog.relays + alternate.copy(selectionWeight = 0))).standby)
            assertEquals(null, prepare(catalog.copy(relays = catalog.relays + alternate.copy(pairReady = false))).standby)
            val first = prepare(both)
            assertEquals(primary, first.credential.relayNodeId)
            val reserve = checkNotNull(first.standby)
            assertEquals(listOf(backup), reserve.catalog.relays.map { it.id })
            assertFalse(reserve.matches(settings, "wifi", reserve.startedAt))
            assertFalse(reserve.matches(settings, network, reserve.startedAt + 15_000))
            assertFalse(reserve.matches(settings.copy(backendAccessToken = "other"), network, reserve.startedAt))
            assertTrue(paths.isEmpty())
            val second = coordinator.prepare(settings, setOf(primary to exit), setOf(primary), network, reserve)
            second.privateKey.fill(0)
            assertEquals(backup, second.credential.relayNodeId)
            assertEquals(exit, second.exitNodes.single().id)
            assertEquals(null, second.standby)
            assertEquals(1, paths.count { it == "/v1/vpn/ru-entry" })
            assertFalse(paths.contains("/v1/vpn/ru-relays"))
            val now = android.os.SystemClock.elapsedRealtime()
            RuWireGuardConnectionCoordinator.recordFallback(network, primary, now)
            assertEquals(backup, prepare(both).credential.relayNodeId)
            assertEquals(primary, RuWireGuardConnectionCoordinator.deprioritizedRelay(network, now + 119_999))
            assertEquals(null, RuWireGuardConnectionCoordinator.deprioritizedRelay(network, now + 120_000))
            assertEquals(null, RuWireGuardConnectionCoordinator.deprioritizedRelay("wifi", now))
        }
    }

    @Test fun explicitPreparationAndSimultaneousStartRegisterOnePublicKeyWithoutAdmission() = runBlocking {
        withCachedEntry { context, repository, settings, _, _ ->
            val cached = checkNotNull(repository.ruEntryForStop())
            val publicKey = cached.getString("public_key")
            val device = settings.backendDeviceId
            val requests = mutableListOf<String>()
            val first = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                requests += request.url.encodedPath
                val body = when (request.url.encodedPath) {
                    "/v1/devices/challenge" -> {
                        first.complete(Unit)
                        release.await(10, TimeUnit.SECONDS)
                        JSONObject().put("device_id", device).put("nonce", "warmup")
                    }
                    "/v1/vpn/wireguard-keys" -> {
                        val payload = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
                        assertEquals(publicKey, payload.getString("public_key"))
                        assertEquals("signed-warmup", payload.getString("device_signature"))
                        JSONObject().put("id", cached.getString("public_key_id")).put("public_key", publicKey)
                    }
                    else -> throw java.io.IOException("Unexpected request")
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(body.toString().toResponseBody("application/json".toMediaType())).build()
            }.build()
            val api = BackendApiClient(client, "https://api.example", challengeSigner = { "signed-$it" })
            val coordinator = RuWireGuardConnectionCoordinator(context, repository, api)
            coordinator.prepareKeyOnEnable(settings.copy(advancedSettings = settings.advancedSettings.copy(ruRelayEnabled = false))) {
                error("DIRECT must not prepare RU keys")
            }
            coordinator.prepareKeyOnEnable(settings.copy(backendAccessToken = "stale")) { "wifi" }
            coordinator.prepareKeyOnEnable(settings) { "none" }
            assertTrue(requests.isEmpty())
            val warmup = async { coordinator.prepareKeyOnEnable(settings) { "wifi" } }
            val start = try {
                withTimeout(5_000) { first.await() }
                async(start = CoroutineStart.UNDISPATCHED) {
                    api.getOrRegisterRuWireGuardKeyId(repository, "access", "account", device, settings.backendDeviceKey, publicKey)
                }
            } finally { release.countDown() }
            warmup.await()
            assertEquals(cached.getString("public_key_id"), start.await())
            coordinator.prepareKeyOnEnable(settings) { "wifi" }
            assertEquals(listOf("/v1/devices/challenge", "/v1/vpn/wireguard-keys"), requests)
            assertEquals(cached.toString(), repository.ruEntryForStop()?.toString())
        }
    }

    @Test fun networkChangeDuringChallengeDoesNotRegisterOrPersistAKey() = runBlocking {
        withCachedEntry { context, repository, settings, _, _ ->
            val network = java.util.concurrent.atomic.AtomicReference("wifi")
            val requests = mutableListOf<String>()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                requests += chain.request().url.encodedPath
                network.set("cell")
                val response = JSONObject().put("device_id", settings.backendDeviceId).put("nonce", "obsolete")
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(response.toString().toResponseBody("application/json".toMediaType())).build()
            }.build()
            val api = BackendApiClient(client, "https://api.example", challengeSigner = { error("obsolete proof") })
            val failure = runCatching {
                RuWireGuardConnectionCoordinator(context, repository, api).prepareKeyOnEnable(settings, network::get)
            }.exceptionOrNull()
            assertEquals("selection_changed", failure?.message)
            assertEquals(listOf("/v1/devices/challenge"), requests)
            val publicKey = checkNotNull(repository.ruEntryForStop()).getString("public_key")
            assertEquals(null, repository.readRuWireGuardKeyId("account", settings.backendDeviceId, publicKey))
        }
    }

    @Test fun cancelledRuPreparationReleasesTheChallengeAndDirectRemainsIndependent() = runBlocking {
        withCachedEntry { context, repository, settings, _, _ ->
            val challenge = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                challenge.complete(Unit)
                release.await(10, TimeUnit.SECONDS)
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(503).message("Unavailable").body("{}".toResponseBody("application/json".toMediaType())).build()
            }.build()
            val api = BackendApiClient(client, "https://api.example")
            val coordinator = RuWireGuardConnectionCoordinator(context, repository, api)
            val warming = async { coordinator.prepareKeyOnEnable(settings) { "wifi" } }
            try {
                withTimeout(5_000) { challenge.await() }
                withTimeout(2_000) {
                    warming.cancelAndJoin()
                    assertEquals("direct", DeviceIdentity.withChallengeTransaction { "direct" })
                }
            } finally { release.countDown() }
            val failure = runCatching { coordinator.prepareKeyOnEnable(settings) { "wifi" } }.exceptionOrNull()
            assertEquals(503, (failure as? BackendException)?.statusCode)
            val publicKey = checkNotNull(repository.ruEntryForStop()).getString("public_key")
            assertEquals(null, repository.readRuWireGuardKeyId("account", settings.backendDeviceId, publicKey))
            withTimeout(2_000) { DeviceIdentity.withChallengeTransaction { Unit } }
        }
    }

    @Test fun legacyCachedEntryEnrollsBeforeItsFirstDisconnectAndOldApiStillConnects() = runBlocking {
        for (newApi in listOf(true, false)) withCachedEntry(legacy = true) { context, repository, settings, exit, entry ->
            val cached = checkNotNull(repository.ruEntryForStop())
            var enrollments = 0
            val requestedExits = mutableListOf<String?>()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                val response = when (request.url.encodedPath) {
                    "/v1/vpn/ru-relays" -> {
                        val requestedExit = request.url.queryParameter("exit_node_id")
                        requestedExits += requestedExit
                        val relays = org.json.JSONArray()
                        if (newApi || requestedExit != null) relays.put(JSONObject()
                            .put("id", entry).put("name", "Entry").put("country_code", "RU")
                            .put("available", true).put("pair_ready", true).put("wireguard_endpoint", "203.0.113.5:51820"))
                        JSONObject().put("route_version", 1).put("entry_node_id", JSONObject.NULL)
                            .put("exit_node_id", requestedExit ?: JSONObject.NULL)
                            .put("foreign_nodes", org.json.JSONArray().put(JSONObject().put("id", exit).put("name", "Exit").put("country_code", "NL")))
                            .put("relays", relays)
                    }
                    "/v1/devices/challenge" -> JSONObject().put("device_id", settings.backendDeviceId).put("nonce", "nonce-1234567890123456")
                    "/v1/vpn/wireguard-keys" -> JSONObject().put("id", "55555555-5555-4555-8555-555555555555").put("public_key", cached.getString("public_key"))
                    "/v1/vpn/ru-entry" -> JSONObject(cached.toString()).also {
                        enrollments++
                        assertEquals(exit, request.header("X-Noki-Exit-Node"))
                        if (newApi) it.put("public_key_id", "55555555-5555-4555-8555-555555555555").put("lease_generation", 2)
                    }
                    else -> error("unexpected route")
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(response.toString().toResponseBody("application/json".toMediaType())).build()
            }.build()
            val prepared = com.noki.vpn.vpn.RuWireGuardConnectionCoordinator(context, repository,
                BackendApiClient(client, "https://api.example", challengeSigner = { "signature" }), challengeSigner = { "signature" }).prepare(settings)
            prepared.privateKey.fill(0)
            assertEquals(if (newApi) listOf(null) else listOf(null, exit), requestedExits)
            assertEquals(1, enrollments)
            repository.stageRuEntryReleaseAfterStop(repository.ruEntryForStop())
            assertEquals(if (newApi) 1 else 0, repository.loadPendingRuEntryReleases().size)
            assertEquals(null, repository.ruEntryForStop())
        }
    }

    @Test fun rejectedCachedKeyIsRegisteredOnceAndReusedAfterDisconnect() = runBlocking {
        withCachedEntry { context, repository, settings, exit, entry ->
            val cached = checkNotNull(repository.ruEntryForStop())
            val publicKey = cached.getString("public_key")
            val keyId = cached.getString("public_key_id")
            val staleId = "77777777-7777-4777-8777-777777777777"
            val device = settings.backendDeviceId
            repository.stageRuEntryReleaseAfterStop(cached)
            repository.saveRuWireGuardKeyId("account", device, publicKey, staleId)
            assertEquals(null, repository.readRuWireGuardKeyId("other", device, publicKey))
            assertEquals(null, repository.readRuWireGuardKeyId("account", "other", publicKey))
            assertEquals(null, repository.readRuWireGuardKeyId("account", device, "other"))

            var registrations = 0
            var challenges = 0
            val enrolledKeys = mutableListOf<String>()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                var status = 200
                val response = when (request.url.encodedPath) {
                    "/v1/vpn/ru-relays" -> JSONObject().put("route_version", 1).put("entry_node_id", JSONObject.NULL)
                        .put("exit_node_id", JSONObject.NULL)
                        .put("relays", org.json.JSONArray().put(JSONObject().put("id", entry).put("name", "Entry")
                            .put("country_code", "RU").put("available", true).put("pair_ready", true)))
                        .put("foreign_nodes", org.json.JSONArray().put(JSONObject().put("id", exit)
                            .put("name", "Exit").put("country_code", "NL")))
                    "/v1/devices/challenge" -> {
                        challenges++
                        JSONObject().put("device_id", device).put("nonce", "nonce-1234567890123456")
                    }
                    "/v1/vpn/wireguard-keys" -> {
                        registrations++
                        JSONObject().put("id", keyId).put("public_key", publicKey)
                    }
                    "/v1/vpn/ru-entry" -> {
                        assertEquals("1", request.header("X-Noki-Wait-For-Peer"))
                        assertEquals(exit, request.header("X-Noki-Exit-Node"))
                        val payload = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
                        assertFalse(payload.has("exit_node_id"))
                        val usedKey = payload.getString("public_key_id")
                        enrolledKeys += usedKey
                        if (usedKey == staleId) {
                            status = 403
                            JSONObject().put("detail", "ru_entry_key_unavailable")
                        } else JSONObject(cached.toString()).put("lease_generation", enrolledKeys.size)
                    }
                    else -> error("unexpected route")
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("OK")
                    .body(response.toString().toResponseBody("application/json".toMediaType())).build()
            }.build()
            repeat(2) {
                val prepared = com.noki.vpn.vpn.RuWireGuardConnectionCoordinator(context, SettingsRepository(context),
                    BackendApiClient(client, "https://api.example", challengeSigner = { "signature" }),
                    challengeSigner = { "signature" }).prepare(settings)
                prepared.privateKey.fill(0)
                assertTrue(prepared.enrolled)
                repository.stageRuEntryReleaseAfterStop(repository.ruEntryForStop())
            }
            assertEquals(listOf(staleId, keyId, keyId), enrolledKeys)
            assertEquals(1, registrations)
            assertEquals(4, challenges)
            assertEquals(keyId, repository.readRuWireGuardKeyId("account", device, publicKey))
        }
    }

    @Test fun stoppedEntryClearsCacheKeepsTheKeyAndLateCompletionPreservesNewerAndOtherRelayReleases() = runBlocking {
        withCachedEntry { context, repository, settings, exit, _ ->
            val pair = WireGuardKeyStore.android(context).getOrCreate()
            val publicKey = pair.publicKeyBase64().also { pair.privateKey.fill(0) }
            val original = RuWireGuardSessionJsonParser.parseEntryCredential(checkNotNull(repository.ruEntryForStop()))
            val old = checkNotNull(repository.ruEntryForStop())
            repository.stageRuEntryReleaseAfterStop(old)
            assertEquals(null, repository.readRuEntry("account", settings.backendDeviceId, publicKey))
            val newer = original.copy(leaseGeneration = 2)
            repository.saveRuEntry("account", settings.backendDeviceId, publicKey, newer, listOf(RuForeignNode(exit, "Exit", "NL")))
            repository.stageRuEntryReleaseAfterStop(repository.ruEntryForStop())
            repository.clearPendingRuEntryRelease(old)
            assertEquals(2L, repository.loadPendingRuEntryReleases().single().getLong("lease_generation"))
            val another = original.copy(relayNodeId = "44444444-4444-4444-8444-444444444444")
            repository.saveRuEntry("account", settings.backendDeviceId, publicKey, another, emptyList())
            repository.stageRuEntryReleaseAfterStop(repository.ruEntryForStop())
            assertEquals(2, repository.loadPendingRuEntryReleases().size)
            val stable = WireGuardKeyStore.android(context).getOrCreate()
            assertEquals(publicKey, stable.publicKeyBase64())
            stable.privateKey.fill(0)
        }
    }

    @Test fun replacingTheCachedRelayJournalsTheOldLeaseBeforeStop() = runBlocking {
        withCachedEntry { context, repository, settings, _, entry ->
            val cached = checkNotNull(repository.ruEntryForStop())
            val key = cached.getString("public_key")
            val old = RuWireGuardSessionJsonParser.parseEntryCredential(cached)
            val next = old.copy(relayNodeId = "44444444-4444-4444-8444-444444444444")
            repository.saveRuEntry("account", settings.backendDeviceId, key, old, emptyList())
            assertTrue(repository.loadPendingRuEntryReleases().isEmpty())
            repository.saveRuEntry("account", settings.backendDeviceId, key, next, emptyList())
            val restored = SettingsRepository(context)
            assertEquals(entry, restored.loadPendingRuEntryReleases().single().getString("relay_node_id"))
            assertEquals(next.relayNodeId, restored.ruEntryForStop()!!.getString("relay_node_id"))
            restored.stageRuEntryReleaseAfterStop(restored.ruEntryForStop())
            assertEquals(setOf(entry, next.relayNodeId),
                restored.loadPendingRuEntryReleases().map { it.getString("relay_node_id") }.toSet())
        }
    }

    @Test fun renewalBindsTheExactLeaseAndAcceptsBothServerVersions() = runBlocking {
        withCachedEntry { context, repository, settings, _, _ ->
            val cached = checkNotNull(repository.ruEntryForStop())
            val old = RuWireGuardSessionJsonParser.parseEntryCredential(cached)
            for (generation in listOf(1L, 2L)) {
                val client = OkHttpClient.Builder().addInterceptor { chain ->
                    val request = chain.request()
                    val json = when (request.url.encodedPath) {
                        "/v1/devices/challenge" -> JSONObject().put("device_id", settings.backendDeviceId).put("nonce", "nonce-1234567890123456")
                        "/v1/vpn/ru-entry" -> {
                            assertEquals("10.240.1.2:1", request.header("X-Noki-Renew-Lease"))
                            assertEquals(null, request.header("X-Noki-Exit-Node"))
                            JSONObject(cached.toString()).put("lease_generation", generation)
                        }
                        else -> error("unexpected route")
                    }
                    Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body(json.toString().toResponseBody("application/json".toMediaType())).build()
                }.build()
                val coordinator = com.noki.vpn.vpn.RuWireGuardConnectionCoordinator(context, repository,
                    BackendApiClient(client, "https://api.example"), challengeSigner = { "signature" })
                assertEquals(generation, coordinator.renew(settings, old).leaseGeneration)
            }
        }
    }

    @Test fun enrollmentOmitsInvalidExitHintsWithoutChangingDeviceProofOrAccess() = runBlocking {
        withCachedEntry { _, repository, settings, _, entry ->
            val cached = checkNotNull(repository.ruEntryForStop())
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                assertEquals("/v1/vpn/ru-entry", request.url.encodedPath)
                assertEquals(null, request.header("X-Noki-Exit-Node"))
                assertEquals(null, request.header("X-Noki-Renew-Lease"))
                assertEquals("1", request.header("X-Noki-Wait-For-Peer"))
                val payload = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
                assertEquals(setOf("device_id", "device_key", "device_nonce", "device_signature",
                    "public_key_id", "relay_node_id"), payload.keys().asSequence().toSet())
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(cached.toString().toResponseBody("application/json".toMediaType())).build()
            }.build()
            val api = BackendApiClient(client, "https://api.example")
            for (hint in listOf(null, "", "1-1-1-1-1", entry)) {
                val credential = api.enrollRuEntry("access", settings.backendDeviceId, settings.backendDeviceKey,
                    "nonce", "signature", cached.getString("public_key_id"), entry, exitNodeId = hint)
                assertEquals(entry, credential.relayNodeId)
            }
        }
    }

    @Test fun ambiguousReleaseRemainsQueuedUntilTheStoppedGenerationIsConfirmedInactive() = runBlocking {
        withCachedEntry { _, repository, settings, _, _ ->
            repository.stageRuEntryReleaseAfterStop(repository.ruEntryForStop())
            var inactive = false
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                val json = when (request.url.encodedPath) {
                    "/v1/devices/challenge" -> JSONObject().put("device_id", settings.backendDeviceId).put("nonce", "nonce-1234567890123456")
                    "/v1/vpn/ru-entry/release" -> {
                        assertEquals("1", request.header("X-Noki-Confirm-Inactive"))
                        JSONObject().put("released", false).also { if (inactive) it.put("inactive", true) }
                    }
                    else -> error("unexpected route")
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(json.toString().toResponseBody("application/json".toMediaType())).build()
            }.build()
            val api = BackendApiClient(client, "https://api.example")
            assertFalse(com.noki.vpn.vpn.retryPendingRuEntryReleases(repository, api) { "signature" })
            assertEquals(1, repository.loadPendingRuEntryReleases().size)
            inactive = true
            assertTrue(com.noki.vpn.vpn.retryPendingRuEntryReleases(repository, api) { "signature" })
            assertTrue(repository.loadPendingRuEntryReleases().isEmpty())
        }
    }

    @Test fun releaseSendsTheAddressGenerationAndDeviceProofAndRejectsAnAmbiguousAck() = runBlocking {
        withCachedEntry { _, repository, settings, _, _ ->
            val credential = RuWireGuardSessionJsonParser.parseEntryCredential(checkNotNull(repository.ruEntryForStop()))
            var sent: JSONObject? = null
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                assertEquals("/v1/vpn/ru-entry/release", chain.request().url.encodedPath)
                sent = JSONObject(Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8())
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body("{\"released\":false}".toResponseBody("application/json".toMediaType())).build()
            }.build()
            assertFalse(BackendApiClient(client, "https://api.example").releaseRuEntry("access", settings.backendDeviceId,
                settings.backendDeviceKey, "nonce", "signature", credential))
            assertEquals("10.240.1.2", sent!!.getString("client_address"))
            assertEquals(1L, sent!!.getLong("lease_generation"))
            assertEquals(credential.publicKeyId, sent!!.getString("public_key_id"))
            assertEquals(setOf("device_id", "device_key", "device_nonce", "device_signature", "relay_node_id", "public_key_id", "client_address", "lease_generation"),
                sent!!.keys().asSequence().toSet())
        }
    }

    @Test fun catalogFailureCannotRestoreAnEntryThatExpiredDuringTheRequest() = runBlocking {
        withCachedEntry { context, repository, settings, _, _ ->
            val credential = RuWireGuardSessionJsonParser.parseEntryCredential(checkNotNull(repository.ruEntryForStop()))
            val now = java.util.concurrent.atomic.AtomicLong(credential.expiresAtEpochMillis - 500)
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                assertEquals("/v1/vpn/ru-relays", chain.request().url.encodedPath)
                now.set(credential.expiresAtEpochMillis)
                throw java.io.IOException("offline")
            }.build()
            val coordinator = com.noki.vpn.vpn.RuWireGuardConnectionCoordinator(context, repository,
                BackendApiClient(client, "https://api.example"), nowMillis = now::get)
            val result = runCatching { coordinator.prepare(settings) }
            result.getOrNull()?.privateKey?.fill(0)
            assertTrue(result.exceptionOrNull() is java.io.IOException)
        }
    }

    @Test fun manualExitUsesScopedCatalogAndOnlyReusesLiveLeaseOnTransientFailure() = runBlocking {
        withCachedEntry { context, repository, settings, exit, entry ->
            val manual = settings.copy(userProfile = settings.userProfile.copy(
                serverSelectionMode = ServerSelectionMode.SERVER, selectedNodeId = exit,
            ))
            var status = 503
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                assertEquals("/v1/vpn/ru-relays", request.url.encodedPath)
                assertEquals(exit, request.url.queryParameter("exit_node_id"))
                val reason = if (status == 503) "ru_catalog_incomplete" else "Exit node unavailable"
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message(reason)
                    .body(JSONObject().put("detail", reason).toString().toResponseBody("application/json".toMediaType())).build()
            }.build()
            val coordinator = com.noki.vpn.vpn.RuWireGuardConnectionCoordinator(context, repository,
                BackendApiClient(client, "https://api.example"))
            val fallback = coordinator.prepare(manual)
            fallback.privateKey.fill(0)
            assertEquals(entry, fallback.credential.relayNodeId)
            assertEquals(listOf(exit), fallback.exitNodes.map { it.id })
            status = 404
            assertTrue(runCatching { coordinator.prepare(manual) }.exceptionOrNull() is PinnedServerUnavailableException)
        }
    }

    @Test fun cachedIngressRequiresTheSameAuthoritativeWireGuardEndpointAndAnUnexpiredLease() = runBlocking {
        for ((advertised, expiresDuringRequest) in listOf(
            "203.0.113.5:51820" to false, "203.0.113.5:51820" to true, "203.0.113.9:51820" to false, null to false,
        )) withCachedEntry { context, repository, settings, exit, entry ->
            val pair = WireGuardKeyStore.android(context).getOrCreate()
            val publicKey = pair.publicKeyBase64().also { pair.privateKey.fill(0) }
            val cached = checkNotNull(repository.readRuEntry("account", settings.backendDeviceId, publicKey))
            val expiry = Instant.parse(cached.getString("expires_at"))
            val now = java.util.concurrent.atomic.AtomicLong(expiry.toEpochMilli() - 500)
            var enrollments = 0
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                if (expiresDuringRequest) now.set(expiry.toEpochMilli())
                val response = when (request.url.encodedPath) {
                    "/v1/vpn/ru-relays" -> JSONObject().put("route_version", 1).put("entry_node_id", JSONObject.NULL)
                        .put("exit_node_id", request.url.queryParameter("exit_node_id") ?: JSONObject.NULL)
                        .put("foreign_nodes", org.json.JSONArray().put(JSONObject().put("id", exit).put("name", "Exit").put("country_code", "NL")))
                        .put("relays", org.json.JSONArray().put(JSONObject().put("id", entry).put("name", "Entry").put("country_code", "RU")
                            .put("available", true).put("pair_ready", true).put("wireguard_endpoint", advertised ?: JSONObject.NULL)))
                    "/v1/devices/challenge" -> JSONObject().put("device_id", settings.backendDeviceId).put("nonce", "nonce-1234567890123456")
                    "/v1/vpn/wireguard-keys" -> JSONObject().put("id", "55555555-5555-4555-8555-555555555555").put("public_key", publicKey)
                    "/v1/vpn/ru-entry" -> JSONObject(cached.toString()).also {
                        enrollments++
                        it.put("expires_at", expiry.plusSeconds(120).toString())
                        it.getJSONObject("wireguard").put("endpoint", advertised ?: "203.0.113.9:51820")
                    }
                    else -> error("unexpected route")
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(response.toString().toResponseBody("application/json".toMediaType())).build()
            }.build()
            val prepared = com.noki.vpn.vpn.RuWireGuardConnectionCoordinator(context, repository,
                BackendApiClient(client, "https://api.example", challengeSigner = { "signature" }),
                challengeSigner = { "signature" }, nowMillis = now::get).prepare(settings)
            try {
                assertEquals(if (advertised == "203.0.113.5:51820" && !expiresDuringRequest) 0 else 1, enrollments)
                assertTrue(prepared.credential.expiresAtEpochMillis > now.get())
                assertEquals(advertised ?: "203.0.113.9:51820", prepared.credential.wireguard.endpoint)
            } finally { prepared.privateKey.fill(0) }
        }
    }
    @Test fun persistedEntryNeverBypassesFreshAutoEligibilityOnANewStart() = runBlocking {
        withCachedEntry { context, repository, settings, _, _ ->
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body("""{"route_version":1,"entry_node_id":null,"exit_node_id":null,"relays":[],"foreign_nodes":[]}"""
                        .toResponseBody("application/json".toMediaType())).build()
            }.build()
            val result = runCatching { com.noki.vpn.vpn.RuWireGuardConnectionCoordinator(context, repository,
                BackendApiClient(client, "https://api.example")).prepare(settings) }
            result.getOrNull()?.privateKey?.fill(0)
            assertTrue("A valid lease must not skip fresh allowed-node selection", result.isFailure)
        }
    }

    @Test fun freshAutoCanReplaceAPersistedIngressAndOnly503TriesTheRemainingPair() = runBlocking {
        for (entryStatus in listOf(200, 503, 403, 429)) withCachedEntry { context, repository, settings, exit, entry ->
            val fresh = "44444444-4444-4444-8444-444444444444"
            val otherExit = "66666666-6666-4666-8666-666666666666"
            val thirdExit = "77777777-7777-4777-8777-777777777777"
            val requests = mutableListOf<okhttp3.Request>()
            val attempts = mutableListOf<String>()
            val publicKey = WireGuardKeyStore.android(context).getOrCreate().let { pair ->
                pair.publicKeyBase64().also { pair.privateKey.fill(0) }
            }
            val cached = checkNotNull(repository.readRuEntry("account", settings.backendDeviceId, publicKey))
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                requests += request
                val payload = when (request.url.encodedPath) {
                    "/v1/vpn/ru-relays" -> JSONObject().put("route_version", 1).put("entry_node_id", JSONObject.NULL)
                        .put("exit_node_id", request.url.queryParameter("exit_node_id") ?: JSONObject.NULL)
                        .put("foreign_nodes", org.json.JSONArray()
                            .put(JSONObject().put("id", exit).put("name", "US").put("country_code", "US")
                                .put("selection_weight", 1000).put("metrics_at", java.time.Instant.now().toString())
                                .put("probe_host", "exit-us.example").put("probe_port", 443))
                            .put(JSONObject().put("id", otherExit).put("name", "LV")
                                .put("country_code", "LV").put("probe_host", "exit-lv.example").put("probe_port", 443))
                            .put(JSONObject().put("id", thirdExit).put("name", "DE").put("country_code", "DE")))
                        .put("relays", org.json.JSONArray().put(JSONObject().put("id", fresh).put("name", "Fresh").put("country_code", "RU")
                            .put("available", true).put("pair_ready", true).put("probe_host", "fresh.example").put("probe_port", 25001)
                            .put("exit_rtt_ms", JSONObject().put(exit, 155).put(otherExit, 22)))
                            .put(JSONObject().put("id", entry).put("name", "Cached").put("country_code", "RU").put("available", true)
                                .put("pair_ready", true).put("probe_host", "old.example").put("probe_port", 25002)
                                .put("wireguard_endpoint", "203.0.113.5:51820")))
                    "/v1/devices/challenge" -> JSONObject().put("device_id", settings.backendDeviceId).put("nonce", "nonce-1234567890123456")
                    "/v1/vpn/wireguard-keys" -> JSONObject().put("id", "55555555-5555-4555-8555-555555555555").put("public_key", publicKey)
                    "/v1/vpn/ru-entry" -> {
                        val relay = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8()).getString("relay_node_id")
                        attempts += relay
                        JSONObject(cached.toString()).put("relay_node_id", relay)
                    }
                    else -> error("unexpected route")
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(if (request.url.encodedPath == "/v1/vpn/ru-entry") entryStatus else 200).message("OK")
                    .body(payload.toString().toResponseBody("application/json".toMediaType())).build()
            }.build()
            val measuredHosts = java.util.concurrent.CopyOnWriteArrayList<String>()
            val sampler = ClientLatencySampler(tcpConnect = { host, _, _ -> measuredHosts += host; if (host == "fresh.example") 20 else 150 }, tcpAttempts = 1)
            var draw = 0.0
            val coordinator = com.noki.vpn.vpn.RuWireGuardConnectionCoordinator(context, repository,
                BackendApiClient(client, "https://api.example", challengeSigner = { "signature" }), sampler, { "signature" }, { draw })
            val result = runCatching { coordinator.prepare(settings) }
            assertEquals(listOf(fresh), attempts)
            assertEquals(otherExit, requests.single { it.url.encodedPath == "/v1/vpn/ru-entry" }.header("X-Noki-Exit-Node"))
            assertTrue(requests.filterNot { it.url.encodedPath == "/v1/vpn/ru-entry" }.all { it.header("X-Noki-Exit-Node") == null })
            assertEquals(setOf("fresh.example", "old.example"), measuredHosts.toSet())
            assertEquals(listOf(null), requests.filter { it.url.encodedPath == "/v1/vpn/ru-relays" }
                .map { it.url.queryParameter("exit_node_id") })
            if (entryStatus in listOf(200, 503)) {
                val prepared = result.getOrThrow()
                assertEquals(if (entryStatus == 200) fresh else entry, prepared.credential.relayNodeId)
                // The high-weight US exit cannot beat Latvia via Fresh. An old relay
                // without timings keeps the weight draw. Manual selection below still wins.
                assertEquals(if (entryStatus == 200) listOf(otherExit, exit) else listOf(exit, otherExit, thirdExit),
                    prepared.exitNodes.map { it.id })
                assertEquals(entryStatus == 200, prepared.enrolled)
                prepared.privateKey.fill(0)
            } else assertEquals(entryStatus, (result.exceptionOrNull() as BackendException).statusCode)
            if (entryStatus == 200) {
                val manual = settings.copy(userProfile = settings.userProfile.copy(
                    serverSelectionMode = ServerSelectionMode.SERVER, selectedNodeId = exit,
                ))
                val retried = coordinator.prepare(manual, excludedRelays = setOf(fresh))
                retried.privateKey.fill(0)
                assertEquals(listOf(fresh, entry), attempts)
                assertEquals(exit, requests.last { it.url.encodedPath == "/v1/vpn/ru-entry" }.header("X-Noki-Exit-Node"))
                assertEquals(entry, retried.credential.relayNodeId)
                assertEquals(listOf(exit), retried.exitNodes.map { it.id })
                // A new ranking puts the untried exit first. Spend the last pair on the other relay.
                draw = 0.99999
                val finalPair = coordinator.prepare(settings, excludedPairs = setOf(fresh to exit, fresh to otherExit))
                finalPair.privateKey.fill(0)
                assertEquals(entry, finalPair.credential.relayNodeId)
                assertEquals(listOf(thirdExit), finalPair.exitNodes.map { it.id })
                val changed = coordinator.prepare(settings, excludedRelays = setOf(entry), excludedPairs = setOf(fresh to otherExit))
                changed.privateKey.fill(0)
                assertFalse(changed.exitNodes.first().id == otherExit)
                assertEquals(changed.exitNodes.first().id,
                    requests.last { it.url.encodedPath == "/v1/vpn/ru-entry" }.header("X-Noki-Exit-Node"))
                val absent = manual.copy(userProfile = manual.userProfile.copy(
                    selectedNodeId = "88888888-8888-4888-8888-888888888888",
                ))
                val beforeMissing = attempts.toList()
                val missing = runCatching { coordinator.prepare(absent) }.exceptionOrNull()
                assertTrue(missing is PinnedServerUnavailableException)
                assertTrue(!BackendRetryPolicy.isTransient(checkNotNull(missing)))
                assertEquals(beforeMissing, attempts)
            }
        }
    }

    private suspend fun withCachedEntry(legacy: Boolean = false, action: suspend (android.content.Context, SettingsRepository, StoredSettings, String, String) -> Unit) {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val provider = object : java.security.Provider("RuSelectionTest", 1.0, "Test-only Android keystore") {
            init { put("KeyStore.AndroidKeyStore", com.noki.vpn.vpn.AppVpnServiceTestFixture.InMemoryAndroidKeyStore::class.java.name) }
        }
        java.security.Security.addProvider(provider)
        try {
            val pair = WireGuardKeyStore(
                java.io.File(context.noBackupFilesDir, "ru-wireguard-device-key-v1.bin"),
                { javax.crypto.spec.SecretKeySpec(ByteArray(32) { 1 }, "AES") }, {},
                { WireGuardKeyPair(ByteArray(32) { 8 }.apply { this[31] = 72 }, ByteArray(32) { 7 }) },
            ).getOrCreate()
            val device = "11111111-1111-4111-8111-111111111111"
            val exit = "22222222-2222-4222-8222-222222222222"
            val entry = "33333333-3333-4333-8333-333333333333"
            val settings = DefaultStoredSettingsFactory.create().let { base -> base.copy(
                isAuthenticated = true, backendAccessToken = "access", backendDeviceId = device, backendDeviceKey = "dev_" + "a".repeat(64),
                userProfile = base.userProfile.copy(backendUserId = "account", serverSelectionMode = ServerSelectionMode.AUTO),
                advancedSettings = base.advancedSettings.copy(ruRelayEnabled = true)) }
            val repository = SettingsRepository(context)
            context.getSharedPreferences(SETTINGS_PREFERENCES_NAME, android.content.Context.MODE_PRIVATE).edit().clear().commit()
            repository.updateSettings { settings }
            repository.saveRuEntry("account", device, pair.publicKeyBase64(), RuEntryCredential(entry,
                BackendRuWireGuardConfig("203.0.113.5:51820", java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 9 }),
                    "10.240.1.2/32", listOf("10.240.1.1"), 1280, listOf("0.0.0.0/0")), "10.240.1.1", System.currentTimeMillis() + 120_000,
                if (legacy) null else "55555555-5555-4555-8555-555555555555", if (legacy) null else 1),
                listOf(RuForeignNode(exit, "Exit", "NL")))
            val reloadedPair = WireGuardKeyStore.android(context).getOrCreate()
            assertEquals(pair.publicKeyBase64(), reloadedPair.publicKeyBase64())
            val cached = checkNotNull(repository.readRuEntry("account", device, reloadedPair.publicKeyBase64()))
            assertEquals(entry, RuWireGuardSessionJsonParser.parseEntryCredential(cached).relayNodeId)
            reloadedPair.privateKey.fill(0)
            pair.privateKey.fill(0)
            action(context, repository, settings, exit, entry)
        } finally { java.security.Security.removeProvider("RuSelectionTest") }
    }

    private fun youtubeCascade(): JSONObject = JSONObject()
        .put("host", "cascade.example.test").put("port", 443)
        .put("uuid", "11111111-1111-4111-8111-111111111111").put("server_name", "cdn.example.test")
        .put("public_key", java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 7 }))
        .put("short_id", "0123456789abcdef")

    @Test
    fun ruRoutesIgnoreObsoleteYouTubeCredentials() {
        val root = fixture()
        val now = Instant.parse(root.getString("frozen_now"))
        val cascade = youtubeCascade()
        for (entryId in listOf(null, "88888888-8888-4888-8888-888888888888")) {
            val expected = expectation(root).copy(entryNodeId = entryId)
            val payload = JSONObject(root.getJSONObject("ready").toString())
                .put("entry_node_id", entryId ?: JSONObject.NULL).put("youtube_cascade", cascade)
            val ready = RuWireGuardSessionJsonParser.parse(payload, expected, now) as BackendRuWireGuardSession.Ready
            payload.put("youtube_cascade", JSONObject(cascade.toString()).apply { remove("uuid") })
            assertEquals(ready, RuWireGuardSessionJsonParser.parse(payload, expected, now))
        }
        val pending = JSONObject(root.getJSONObject("pending").toString()).put("youtube_cascade", cascade)
        assertTrue(RuWireGuardSessionJsonParser.parse(pending, expectation(root), now) is BackendRuWireGuardSession.Pending)
        pending.put("youtube_cascade", JSONObject.NULL)
        assertTrue(RuWireGuardSessionJsonParser.parse(pending, expectation(root), now) is BackendRuWireGuardSession.Pending)
    }

    @Test
    fun persistentStatusAndExplicitRevokeTargetTheSameSession() = runBlocking {
        val root = fixture()
        val payload = root.getJSONObject("ready").put("youtube_cascade", youtubeCascade())
        val current = RuWireGuardSessionJsonParser.parse(payload, expectation(root),
            Instant.parse(root.getString("frozen_now"))) as BackendRuWireGuardSession.Ready
        val requests = mutableListOf<okhttp3.Request>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            requests += chain.request()
            val body = if (chain.request().method == "DELETE") "{}" else payload.toString()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val deviceId = root.getJSONObject("request").getString("device_id")
        val api = BackendApiClient(client, "https://api.example")
        assertEquals(current, api.pollRuWireGuardSession("access", deviceId, "proof", current.identity))
        assertEquals(current, api.activateRuWireGuardSession("access", deviceId, "proof", current.identity))
        api.revokeRuWireGuardSession(current.identity.sessionId, checkNotNull(current.identity.revokeToken))
        assertEquals(listOf("GET", "POST", "DELETE"), requests.map { it.method })
        requests.forEach {
            assertTrue(it.url.encodedPath.startsWith("/v1/vpn/sessions/${current.identity.sessionId}"))
        }
        val get = requests[0]
        assertEquals(deviceId, get.url.queryParameter("device_id"))
        assertEquals("Bearer access", get.header("Authorization"))
        assertEquals(deviceId, get.header("X-Device-Id"))
        assertEquals("proof", get.header("X-Device-Key"))
        val activate = requests[1]
        assertEquals("/v1/vpn/sessions/${current.identity.sessionId}/activate", activate.url.encodedPath)
        assertEquals(deviceId, activate.url.queryParameter("device_id"))
        assertEquals("Bearer access", activate.header("Authorization"))
        assertEquals(deviceId, activate.header("X-Device-Id"))
        assertEquals("proof", activate.header("X-Device-Key"))
        val delete = requests[2]
        assertEquals("/v1/vpn/sessions/${current.identity.sessionId}", delete.url.encodedPath)
        assertEquals(null, delete.url.query)
        assertEquals(null, delete.header("Authorization"))
        assertEquals(null, delete.header("X-Device-Id"))
        assertEquals(null, delete.header("X-Device-Key"))
        assertEquals(current.identity.revokeToken, delete.header("X-Ru-Revoke-Token"))
    }

    @Test
    fun keyEnrollmentSendsOnlyPublicKeyAndDeviceProof() = runBlocking {
        val keyId = "11111111-1111-4111-8111-111111111111"
        val deviceId = "22222222-2222-4222-8222-222222222222"
        val publicKey = java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 7 })
        var observedRequest: okhttp3.Request? = null
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            observedRequest = chain.request()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK")
                .body("""{"id":"$keyId","public_key":"$publicKey"}"""
                    .toResponseBody("application/json".toMediaType())).build()
        }.build()
        val result = BackendApiClient(client, "https://api.example").registerRuWireGuardKey(
            token = "access", deviceId = deviceId, deviceKey = "proof",
            deviceNonce = "nonce-1234567890123456", deviceSignature = "signature".repeat(8),
            publicKey = publicKey,
        )
        assertEquals(keyId, result.id)
        assertEquals(publicKey, result.publicKey)
        val request = observedRequest!!
        assertEquals("/v1/vpn/wireguard-keys", request.url.encodedPath)
        assertEquals("Bearer access", request.header("Authorization"))
        assertEquals(deviceId, request.header("X-Device-Id"))
        val payload = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
        assertEquals(publicKey, payload.getString("public_key"))
        assertFalse(payload.has("private_key"))
        assertEquals(setOf("device_id", "device_key", "device_nonce", "device_signature", "public_key"),
            payload.keys().asSequence().toSet())
    }
    private fun fixture(): JSONObject = contractFixture("ru_wireguard_session_v2.json")

    private fun expectation(root: JSONObject): RuWireGuardSessionExpectation {
        val request = root.getJSONObject("request")
        return RuWireGuardSessionExpectation(
            requestId = request.getString("request_id"),
            publicKeyId = request.getString("public_key_id"),
            exitNodeId = request.getString("exit_node_id"),
            relaySelection = RuRelaySelection.Node(request.getJSONObject("relay_selection").getString("node_id")),
        )
    }

    @Test
    fun sharedReadyAndPendingResponsesKeepManualRoute() {
        val root = fixture()
        val now = Instant.parse(root.getString("frozen_now"))
        val expected = expectation(root)
        val ready = RuWireGuardSessionJsonParser.parse(root.getJSONObject("ready"), expected, now)
        val pending = RuWireGuardSessionJsonParser.parse(root.getJSONObject("pending"), expected, now)
        assertTrue(ready is BackendRuWireGuardSession.Ready)
        assertTrue(pending is BackendRuWireGuardSession.Pending)
        assertEquals(null, ready.identity.leaseExpiresAtEpochMillis)
        assertTrue(requireNotNull(pending.identity.leaseExpiresAtEpochMillis) > now.toEpochMilli())
        assertEquals("10.87.0.2/32", (ready as BackendRuWireGuardSession.Ready).wireguard.address)
        assertEquals(expected.exitNodeId, ready.identity.exitNodeId)
        assertEquals(1, ready.identity.routeVersion)
        assertEquals(4, ready.identity.routeGeneration)
        assertEquals(1, ready.identity.generation)
    }

    @Test
    fun explicitForeignEntryIsBoundToTheRequestAndNeverAcceptedAsAShorterOrOverlappingRoute() {
        val root = fixture()
        val entryId = "88888888-8888-4888-8888-888888888888"
        val expected = expectation(root).copy(entryNodeId = entryId)
        val payload = root.getJSONObject("ready").put("entry_node_id", entryId)
        val now = Instant.parse(root.getString("frozen_now"))
        assertEquals(entryId, RuWireGuardSessionJsonParser.parse(payload, expected, now).identity.entryNodeId)
        val request = RuWireGuardSessionRequest(
            deviceId = root.getJSONObject("request").getString("device_id"),
            deviceKey = "proof", deviceNonce = "nonce", deviceSignature = "signature",
            requestId = expected.requestId, publicKeyId = expected.publicKeyId,
            exitNodeId = expected.exitNodeId, entryNodeId = entryId, relaySelection = expected.relaySelection,
        )
        assertEquals(entryId, request.toBackendJson().getString("entry_node_id"))
        assertThrows(IllegalArgumentException::class.java) {
            RuWireGuardSessionJsonParser.parse(JSONObject(payload.toString()).put("entry_node_id", JSONObject.NULL), expected, now)
        }
        for (overlap in listOf(expected.exitNodeId, payload.getString("relay_node_id"))) {
            assertThrows(IllegalArgumentException::class.java) {
                RuWireGuardSessionJsonParser.parse(JSONObject(payload.toString()).put("entry_node_id", overlap),
                    expected.copy(entryNodeId = overlap), now)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            request.copy(entryNodeId = expected.exitNodeId).toBackendJson()
        }
    }

    @Test
    fun autoRequestCarriesNoManualNodeAndResponseKeepsChosenRelay() {
        val root = fixture()
        val now = Instant.parse(root.getString("frozen_now"))
        val expected = expectation(root).copy(relaySelection = RuRelaySelection.Auto)
        val payload = JSONObject(root.getJSONObject("ready").toString())
        payload.put("relay_selection", RuRelaySelection.Auto.toBackendJson())
        val result = RuWireGuardSessionJsonParser.parse(payload, expected, now)
        assertEquals(root.getJSONObject("ready").getString("relay_node_id"), result.identity.relayNodeId)
        assertFalse(RuRelaySelection.Auto.toBackendJson().has("node_id"))
        assertEquals(result.identity.relayNodeId,
            RuRelaySelection.Node(result.identity.relayNodeId).toBackendJson().getString("node_id"))
    }

    @Test
    fun requestMappingSendsOnlyTheRuRouteAndSelectedExit() {
        val root = fixture()
        val expected = expectation(root)
        val auto = RuWireGuardSessionRequest(
            deviceId = root.getJSONObject("request").getString("device_id"),
            deviceKey = "device-key", deviceNonce = "nonce-1234567890123456", deviceSignature = "signature",
            requestId = expected.requestId, publicKeyId = expected.publicKeyId,
            exitNodeId = expected.exitNodeId, relaySelection = RuRelaySelection.Auto,
            relayRttSamples = listOf(RuRelayRttSample(
                root.getJSONObject("ready").getString("relay_node_id"), 24)),
        ).toBackendJson()
        assertEquals("ru_wg_nebula", auto.getString("route_mode"))
        assertEquals(listOf("wireguard_native_v1", "wireguard_persistent_v2", "wireguard_routes_v1"),
            (0 until auto.getJSONArray("capabilities").length()).map { auto.getJSONArray("capabilities").getString(it) })
        assertEquals(1, auto.getInt("route_version"))
        assertTrue(auto.has("entry_node_id") && auto.isNull("entry_node_id"))
        assertEquals("auto", auto.getString("profile_code"))
        assertEquals(expected.exitNodeId, auto.getString("exit_node_id"))
        assertEquals("auto", auto.getJSONObject("relay_selection").getString("kind"))
        assertFalse(auto.getJSONObject("relay_selection").has("node_id"))
        assertEquals(24, auto.getJSONArray("relay_rtt_samples").getJSONObject(0).getInt("rtt_ms"))
        assertFalse(auto.has("node_id"))
        assertFalse(auto.has("multihop"))
        val manual = RuWireGuardSessionRequest(
            deviceId = root.getJSONObject("request").getString("device_id"),
            deviceKey = null, deviceNonce = "nonce-1234567890123456", deviceSignature = "signature",
            requestId = expected.requestId, publicKeyId = expected.publicKeyId,
            exitNodeId = expected.exitNodeId, relaySelection = expected.relaySelection,
        ).toBackendJson()
        assertEquals((expected.relaySelection as RuRelaySelection.Node).nodeId,
            manual.getJSONObject("relay_selection").getString("node_id"))
    }

    @Test
    fun expiredUnknownEngineWrongKeyAndWrongRelayFailClosed() {
        val root = fixture()
        val now = Instant.parse(root.getString("frozen_now"))
        val expected = expectation(root)
        val mutations = listOf<Pair<String, String>>(
            "lease_expires_at" to "2026-09-25T11:59:59Z",
            "engine" to "xray",
            "public_key_id" to "77777777-7777-4777-8777-777777777777",
            "relay_node_id" to "77777777-7777-4777-8777-777777777777",
            "exit_node_id" to "77777777-7777-4777-8777-777777777777",
        )
        for ((key, value) in mutations) {
            val payload = JSONObject(root.getJSONObject("ready").toString()).put(key, value)
            assertThrows(key, IllegalArgumentException::class.java) {
                RuWireGuardSessionJsonParser.parse(payload, expected, now)
            }
        }
        val missingConfig = JSONObject(root.getJSONObject("ready").toString())
        missingConfig.remove("wireguard")
        assertThrows(IllegalArgumentException::class.java) {
            RuWireGuardSessionJsonParser.parse(missingConfig, expected, now)
        }
        val badKey = JSONObject(root.getJSONObject("ready").toString())
        badKey.getJSONObject("wireguard").put("server_public_key", "bad")
        assertThrows(IllegalArgumentException::class.java) {
            RuWireGuardSessionJsonParser.parse(badKey, expected, now)
        }
        val expiredReservation = JSONObject(root.getJSONObject("pending").toString())
            .put("lease_expires_at", now.minusSeconds(1).toString())
        assertThrows(IllegalArgumentException::class.java) {
            RuWireGuardSessionJsonParser.parse(expiredReservation, expected, now)
        }
        val legacyReady = JSONObject(root.getJSONObject("ready").toString()).put("contract_version", 1)
        assertThrows(IllegalArgumentException::class.java) {
            RuWireGuardSessionJsonParser.parse(legacyReady, expected, now)
        }
        val missingRevokeToken = JSONObject(root.getJSONObject("ready").toString()).apply { remove("revoke_token") }
        assertThrows(IllegalArgumentException::class.java) {
            RuWireGuardSessionJsonParser.parse(missingRevokeToken, expected, now)
        }
        val missingPendingToken = JSONObject(root.getJSONObject("pending").toString()).apply { remove("revoke_token") }
        assertThrows(IllegalArgumentException::class.java) {
            RuWireGuardSessionJsonParser.parse(missingPendingToken, expected, now)
        }
    }

    @Test
    fun missingOrUnsupportedRouteIdentityFailsClosed() {
        val root = fixture()
        val now = Instant.parse(root.getString("frozen_now"))
        for (field in listOf("route_version", "route_id", "route_generation", "entry_node_id")) {
            val payload = JSONObject(root.getJSONObject("ready").toString()).apply { remove(field) }
            assertThrows(field, IllegalArgumentException::class.java) {
                RuWireGuardSessionJsonParser.parse(payload, expectation(root), now)
            }
        }
        for ((field, value) in listOf("route_version" to 2, "route_version" to "1",
                "route_generation" to 0, "route_generation" to "4", "generation" to true,
                "route_id" to "7-7-7-7-7")) {
            val payload = JSONObject(root.getJSONObject("ready").toString()).put(field, value)
            assertThrows(field, IllegalArgumentException::class.java) {
                RuWireGuardSessionJsonParser.parse(payload, expectation(root), now)
            }
        }
    }

    @Test
    fun pollAndActivateRejectChangedRouteWhileSessionGenerationIsUnchanged() = runBlocking {
        val root = fixture()
        val payload = root.getJSONObject("ready")
        val current = RuWireGuardSessionJsonParser.parse(payload, expectation(root),
            Instant.parse(root.getString("frozen_now")))
        for ((field, value) in listOf("route_id" to "88888888-8888-4888-8888-888888888888",
                "route_generation" to 5, "entry_node_id" to "99999999-9999-4999-8999-999999999999")) {
            val changed = JSONObject(payload.toString()).put(field, value)
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(changed.toString().toResponseBody("application/json".toMediaType())).build()
            }.build()
            val api = BackendApiClient(client, "https://api.example")
            val device = root.getJSONObject("request").getString("device_id")
            assertThrows(field, IllegalArgumentException::class.java) { runBlocking {
                api.pollRuWireGuardSession("access", device, "proof", current.identity)
            } }
            assertThrows(field, IllegalArgumentException::class.java) { runBlocking {
                api.activateRuWireGuardSession("access", device, "proof", current.identity)
            } }
        }
    }

    @Test
    fun readyWaitRejectsChangedSessionEvenWhenGenerationMatches() = runBlocking {
        val root = fixture()
        val now = Instant.parse(root.getString("frozen_now"))
        val initial = RuWireGuardSessionJsonParser.parse(root.getJSONObject("pending"), expectation(root), now)
        val changed = RuWireGuardSessionJsonParser.parse(JSONObject(root.getJSONObject("ready").toString())
            .put("session_id", "88888888-8888-4888-8888-888888888888"), expectation(root), now)
        assertThrows(IllegalStateException::class.java) { runBlocking {
            awaitRuWireGuardReady(initial, poll = { changed }, pause = {})
        } }
        Unit
    }

    @Test
    fun persistentRecoveryPendingCanHaveNoDeadlineAndNeverProvidesConfig() {
        val root = fixture()
        val payload = JSONObject(root.getJSONObject("pending").toString()).put("lease_expires_at", JSONObject.NULL)
        val result = RuWireGuardSessionJsonParser.parse(payload, expectation(root),
            Instant.parse(root.getString("frozen_now")))
        assertTrue(result is BackendRuWireGuardSession.Pending)
        assertEquals(null, result.identity.leaseExpiresAtEpochMillis)
        payload.put("wireguard", root.getJSONObject("ready").getJSONObject("wireguard"))
        assertThrows(IllegalArgumentException::class.java) {
            RuWireGuardSessionJsonParser.parse(payload, expectation(root), Instant.parse(root.getString("frozen_now")))
        }
    }
}
