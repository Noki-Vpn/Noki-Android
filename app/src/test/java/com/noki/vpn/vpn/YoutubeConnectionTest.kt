package com.noki.vpn.vpn

import com.noki.vpn.data.*
import java.security.Provider
import java.security.Security
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class YoutubeConnectionTest {
    @Test fun promotedEndpointRevokesOldGrantsAndRecreatesAtMostTwicePerStart() = runBlocking {
        val creates = AtomicInteger()
        val renewals = AtomicInteger()
        val now = AtomicLong(System.currentTimeMillis())
        val fixture = Fixture(
            nowMillis = now::get,
            // Move each 90 s lease past its 60 s renewal point, well before expiry.
            probe = { _, _ -> now.addAndGet(61_000L); true },
            responseCode = { if (it.url.encodedPath.endsWith("/renew")) 409 else 200 },
        ) { request ->
            if (request.url.encodedPath.endsWith("/renew")) {
                renewals.incrementAndGet()
                JSONObject().put("detail", "youtube_wireguard_identity_changed")
            } else {
                val number = creates.incrementAndGet()
                youtubeAccessFixture(expiresAt = now.get() + 90_000L).put("grant_id",
                    "00000000-0000-4000-8000-${number.toString().padStart(12, '0')}")
            }
        }
        try {
            fixture.connection.start(settings())
            waitUntil { renewals.get() >= 3 && fixture.changes.get() >= 6 }
            now.addAndGet(90_000L)
            fixture.connection.resumeIfDue()
            yield()
            assertEquals(3, renewals.get())
            assertEquals(3, creates.get())
            assertNull(fixture.connection.configFor(settings()))
            val requests = fixture.requests.toList()
            assertEquals(2, requests.count { it.method == "DELETE" })
            val admissions = requests.filter { it.url.encodedPath == "/v1/vpn/youtube-access" }
            assertEquals(3, admissions.map { request -> JSONObject(okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8()).getString("request_id") }.toSet().size)
            for (index in 1..2) {
                val revoke = requests.indexOfFirst { it.method == "DELETE" && it.url.encodedPath.endsWith(index.toString().padStart(12, '0')) }
                assertTrue(revoke in 0 until requests.indexOf(admissions[index]))
            }
        } finally { fixture.close() }
    }
    private fun interruptedEndpointRevoke(deletes: AtomicInteger): Fixture {
        val start = System.currentTimeMillis()
        val now = AtomicLong(start)
        return Fixture(
            nowMillis = now::get,
            probe = { _, _ -> now.set(start + 61_000L); true },
            responseCode = { request ->
                when {
                    request.url.encodedPath.endsWith("/renew") -> 409
                    request.method == "DELETE" -> if (deletes.incrementAndGet() == 1) 503 else 404
                    else -> 200
                }
            },
        ) { request ->
            when {
                request.url.encodedPath.endsWith("/renew") ->
                    JSONObject().put("detail", "youtube_wireguard_identity_changed")
                now.get() == start -> youtubeAccessFixture(expiresAt = start + 90_000L)
                else -> youtubeAccessFixture(expiresAt = now.get() + 90_000L)
                    .put("grant_id", "77223344-2211-4411-8111-111111111111")
            }
        }
    }

    @Test fun endpointChangeRetriesTheSameRevokeBeforeRecreatingOnRebound() = runBlocking {
        val deletes = AtomicInteger()
        val fixture = interruptedEndpointRevoke(deletes)
        try {
            fixture.connection.start(settings())
            waitUntil { deletes.get() == 1 }
            assertNull(fixture.connection.configFor(settings()))
            fixture.connection.onNetworkRebound()
            waitUntil { fixture.connection.configFor(settings()) != null }
            val requests = fixture.requests.toList()
            val revokes = requests.filter { it.method == "DELETE" }
            assertEquals(2, revokes.size)
            assertEquals(revokes.first().url, revokes.last().url)
            assertEquals(revokes.first().header("X-Youtube-Revoke-Token"), revokes.last().header("X-Youtube-Revoke-Token"))
            val creates = requests.filter { it.url.encodedPath == "/v1/vpn/youtube-access" }
            assertEquals(2, creates.size)
            assertTrue(requests.indexOf(revokes.last()) < requests.indexOf(creates.last()))
        } finally { fixture.close() }
    }

    @Test fun stopDuringEndpointRevokeOnlyCleansUpTheOldGrant() = runBlocking {
        val deletes = AtomicInteger()
        val fixture = interruptedEndpointRevoke(deletes)
        try {
            fixture.connection.start(settings())
            waitUntil { deletes.get() == 1 }
            fixture.connection.stop()
            fixture.connection.onNetworkRebound()
            withTimeout(5_000) { fixture.scope.coroutineContext.job.children.toList().joinAll() }
            assertEquals(2, deletes.get())
            assertEquals(1, fixture.requests.count { it.url.encodedPath == "/v1/vpn/youtube-access" })
            assertNull(fixture.connection.configFor(settings()))
        } finally { fixture.close() }
    }

    @Test fun newGrantDiscoversAllowedNodesOnceAndRenewKeepsItsSelection() = runBlocking {
        val renewals = AtomicInteger()
        val node = "55555555-5555-4555-8555-555555555555"
        val invalid = "66666666-6666-4666-8666-666666666666"
        val catalog = JSONObject().put("nodes", org.json.JSONArray().put(JSONObject()
            .put("id", node).put("name", "YT").put("country_code", "NL").put("selection_weight", 35)
            .put("probe_ip", "203.0.113.8").put("probe_port", JSONObject.NULL)).put(JSONObject()
            .put("id", invalid).put("name", "YT2").put("country_code", "DE")))
        val fixture = Fixture(nodes = catalog, measure = { nodes ->
            assertEquals(listOf(node, invalid), nodes.map { it.id })
            assertNull(nodes.first().probePort)
            assertEquals("203.0.113.8", nodes.first().probeIp)
            mapOf(node to 24, invalid to 3001, "not-authorized" to 5)
        }) { request ->
            if (request.url.encodedPath.endsWith("/renew")) renewals.incrementAndGet()
            youtubeAccessFixture(expiresAt = System.currentTimeMillis() + if (renewals.get() == 0) 900 else 120_000)
        }
        try {
            fixture.connection.start(settings())
            waitUntil { fixture.connection.configFor(settings()) != null }
            waitUntil { renewals.get() > 0 }
            val discovery = fixture.requests.filter { it.url.encodedPath == "/v1/vpn/youtube-nodes" }
            assertEquals("Only a new grant performs selection discovery", 1, discovery.size)
            assertEquals(settings().backendDeviceId, discovery.single().url.queryParameter("device_id"))
            assertEquals("device-key", discovery.single().header("X-Device-Key"))
            assertNull(discovery.single().header("X-Youtube-Transport"))
            val create = fixture.requests.single { it.url.encodedPath == "/v1/vpn/youtube-access" }
            val samples = JSONObject(okio.Buffer().also { create.body!!.writeTo(it) }.readUtf8()).getJSONArray("node_rtt_samples")
            assertEquals(1, samples.length())
            assertEquals(node, samples.getJSONObject(0).getString("node_id"))
            assertEquals(24, samples.getJSONObject(0).getInt("rtt_ms"))
            fixture.requests.filter { it.url.encodedPath.endsWith("/renew") }.forEach { request ->
                assertEquals("2", request.header("X-Noki-Youtube-Health"))
                assertFalse(JSONObject(okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8()).has("node_rtt_samples"))
            }
        } finally { fixture.close() }
    }

    @Test fun oldServerWithoutDiscoveryStillCreatesTheExistingWireGuardAdmission() = runBlocking {
        val fixture = Fixture(catalogStatus = 404) { youtubeAccessFixture() }
        try {
            fixture.connection.start(settings())
            waitUntil { fixture.connection.configFor(settings()) != null }
            assertEquals(1, fixture.requests.count { it.url.encodedPath == "/v1/vpn/youtube-nodes" })
            val create = fixture.requests.single { it.url.encodedPath == "/v1/vpn/youtube-access" }
            assertFalse(JSONObject(okio.Buffer().also { create.body!!.writeTo(it) }.readUtf8()).has("node_rtt_samples"))
        } finally { fixture.close() }
    }

    @Test fun admissionPreparesDuringMainStartupAndProbesOnceTheRuntimeIsReady() = runBlocking {
        val probes = AtomicInteger()
        val fixture = Fixture(probe = { _, _ -> probes.incrementAndGet(); true }) {
            youtubeAccessFixture().put("node_id", "55555555-5555-4555-8555-555555555555")
        }
        try {
            fixture.connection.start(settings(), runtimeReady = false)
            waitUntil { fixture.connection.configFor(settings()) != null }
            assertEquals(0, probes.get())
            fixture.connection.start(settings())
            waitUntil { probes.get() == 1 }
            assertEquals(1, fixture.requests.count { it.url.encodedPath == "/v1/vpn/youtube-access" })
        } finally { fixture.close() }
    }

    private fun settings(): StoredSettings = DefaultStoredSettingsFactory.create(sdkInt = 35, isFreshInstall = false).let {
        it.copy(isAuthenticated = true, backendAccessToken = "access", backendDeviceId = "11111111-1111-4111-8111-111111111111",
            backendDeviceKey = "device-key", userProfile = it.userProfile.copy(backendUserId = "account", selectedPlanTier = "plus"),
            advancedSettings = it.advancedSettings.copy(youtubeNoAdsEnabled = true))
    }

    @Before fun installKeyStore() {
        Security.addProvider(object : Provider("YoutubeAdmissionTest", 1.0, "Test-only Android keystore") {
            init { put("KeyStore.AndroidKeyStore", AppVpnServiceTestFixture.InMemoryAndroidKeyStore::class.java.name) }
        })
        WireGuardKeyStore(
            java.io.File(RuntimeEnvironment.getApplication().noBackupFilesDir, "ru-wireguard-device-key-v1.bin"),
            { javax.crypto.spec.SecretKeySpec(ByteArray(32) { 1 }, "AES") }, {},
            { WireGuardKeyPair(ByteArray(32) { 8 }.apply { this[31] = 72 }, ByteArray(32) { 7 }) },
        ).getOrCreate().privateKey.fill(0)
    }
    @After fun removeKeyStore() { Security.removeProvider("YoutubeAdmissionTest") }

    @Test fun availabilityPreservesTheExistingPaidAccountAndToggleContract() {
        val current = settings()
        val target = YoutubeConnection.targetFor(current)
        assertNotNull(target)
        assertNull(YoutubeConnection.targetFor(current.copy(isAuthenticated = false)))
        assertNull(YoutubeConnection.targetFor(current.copy(backendDeviceId = "")))
        assertNull(YoutubeConnection.targetFor(current.copy(advancedSettings = current.advancedSettings.copy(youtubeNoAdsEnabled = false))))
        assertNull(YoutubeConnection.targetFor(current.copy(userProfile = current.userProfile.copy(selectedPlanTier = "free"))))
        for ((kind, transport) in listOf("nokinv" to "nokinv", "naive" to "naive", "hysteria" to "hysteria",
                "vless" to "tcp", "vless" to "xhttp")) {
            assertEquals(target, YoutubeConnection.targetFor(current.copy(
                profile = current.profile.copy(proxyType = kind, transport = transport, endpointCode = "other", uuid = "rotated"),
                advancedSettings = current.advancedSettings.copy(ruRelayEnabled = true, multiHop = MultiHopSettings(enabled = true)))))
        }
        assertNotEquals(target, YoutubeConnection.targetFor(current.copy(backendDeviceKey = "new-key")))
    }


    @Test fun readyUsesTheSharedRegisteredWireGuardKeyAndIdenticalRenewDoesNotRepublish() = runBlocking {
        val renewals = AtomicInteger()
        val fixture = Fixture { request ->
            if (request.url.encodedPath.endsWith("/renew")) renewals.incrementAndGet()
            youtubeAccessFixture(expiresAt = System.currentTimeMillis() + if (renewals.get() == 0) 900 else 120_000)
        }
        try {
            fixture.connection.start(settings())
            waitUntil { fixture.connection.configFor(settings()) != null }
            val config = fixture.connection.configFor(settings())!!
            assertEquals("203.0.113.5:51820", config.wireguard.endpoint)
            assertTrue(config.privateKey.any { it != 0.toByte() })
            val registration = fixture.requests.single { it.url.encodedPath == "/v1/vpn/wireguard-keys" }
            val registered = JSONObject(okio.Buffer().also { registration.body!!.writeTo(it) }.readUtf8())
            assertEquals(java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 7 }), registered.getString("public_key"))
            assertFalse(registered.has("private_key"))
            assertEquals("signature", registered.getString("device_signature"))
            val admitted = JSONObject(okio.Buffer().also {
                fixture.requests.single { it.url.encodedPath == "/v1/vpn/youtube-access" }.body!!.writeTo(it)
            }.readUtf8())
            assertNotEquals(registered.getString("device_nonce"), admitted.getString("device_nonce"))
            assertEquals("33333333-3333-4333-8333-333333333333", admitted.getString("public_key_id"))
            waitUntil { renewals.get() > 0 }
            delay(50)
            assertEquals(config, fixture.connection.configFor(settings()))
            assertEquals(1, fixture.changes.get())
            fixture.connection.start(settings().copy(profile = settings().profile.copy(endpointCode = "other", transport = "xhttp")))
            assertEquals(1, fixture.requests.count { it.url.encodedPath == "/v1/vpn/youtube-access" })
            fixture.connection.stop()
            waitUntil { fixture.requests.any { it.method == "DELETE" } }
            assertNull(fixture.connection.configFor(settings()))
            assertTrue(config.privateKey.all { it == 0.toByte() })
        } finally { fixture.close() }
    }

    @Test fun cachedDeviceKeySkipsRegistrationAndStillUsesAFreshChallenge() = runBlocking {
        val fixture = Fixture { youtubeAccessFixture() }
        try {
            val current = settings()
            val publicKey = java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 7 })
            fixture.repository.saveRuWireGuardKeyId(current.userProfile.backendUserId, current.backendDeviceId,
                publicKey, "33333333-3333-4333-8333-333333333333")
            fixture.connection.start(current, runtimeReady = false)
            waitUntil { fixture.connection.configFor(current) != null }
            assertEquals(0, fixture.requests.count { it.url.encodedPath.endsWith("/wireguard-keys") })
            assertEquals(1, fixture.requests.count { it.url.encodedPath.endsWith("/challenge") })
        } finally { fixture.close() }
    }

    @Test fun rejectedCachedKeyIsRegisteredOnceBeforeRetryingAdmission() = runBlocking {
        val rejected = AtomicInteger()
        val fixture = Fixture(responseCode = { request ->
            if (request.url.encodedPath.endsWith("/youtube-access") && rejected.getAndIncrement() == 0) 403 else 200
        }) {
            if (rejected.get() == 0) JSONObject().put("detail", "youtube_wireguard_key_unavailable")
            else youtubeAccessFixture()
        }
        try {
            val current = settings()
            val publicKey = java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 7 })
            fixture.repository.saveRuWireGuardKeyId(current.userProfile.backendUserId, current.backendDeviceId,
                publicKey, "88888888-8888-4888-8888-888888888888")
            fixture.connection.start(current)
            waitUntil { fixture.connection.configFor(current) != null }
            assertEquals(1, fixture.requests.count { it.url.encodedPath.endsWith("/wireguard-keys") })
            assertEquals(2, rejected.get())
            assertEquals("33333333-3333-4333-8333-333333333333",
                fixture.repository.readRuWireGuardKeyId(current.userProfile.backendUserId, current.backendDeviceId, publicKey))
        } finally { fixture.close() }
    }

    @Test fun startupPollsBackOffToTheExistingSteadyInterval() {
        assertEquals(listOf(350L, 750L, 1_250L, 2_000L, 2_000L),
            (0..4).map { YoutubeConnection.pendingPollDelayMillis(it) })
    }

    @Test fun transientRenewFailureExpiresOnlyTheYoutubeConfiguration() = runBlocking {
        val creates = AtomicInteger()
        val fixture = Fixture { request ->
            if (request.url.encodedPath.endsWith("/renew") || creates.incrementAndGet() > 1)
                throw java.io.IOException("offline")
            youtubeAccessFixture(expiresAt = System.currentTimeMillis() + 450)
        }
        try {
            fixture.connection.start(settings())
            waitUntil { fixture.connection.configFor(settings()) != null }
            waitUntil { fixture.changes.get() == 2 }
            waitUntil { creates.get() >= 2 }
            assertNull(fixture.connection.configFor(settings()))
        } finally { fixture.close() }
    }

    @Test fun transientRenewFailureGetsFreshAdmissionWhenTheNetworkIsBackAtExpiry() = runBlocking {
        val creates = AtomicInteger()
        val fixture = Fixture { request ->
            if (request.url.encodedPath.endsWith("/renew")) throw java.io.IOException("offline")
            if (creates.incrementAndGet() == 1) youtubeAccessFixture(expiresAt = System.currentTimeMillis() + 450)
            else youtubeAccessFixture().put("grant_id", "99223344-2211-4411-8111-111111111111")
        }
        try {
            fixture.connection.start(settings())
            waitUntil { fixture.connection.configFor(settings()) != null }
            waitUntil { fixture.changes.get() == 3 }
            assertNotNull(fixture.connection.configFor(settings()))
            assertEquals(2, creates.get())
            assertTrue(fixture.requests.any { it.url.encodedPath.endsWith("/renew") })
        } finally { fixture.close() }
    }

    @Test fun pendingPolicyRefreshAcceptsOnlyTheNextGenerationOnTheSameGrant() = runBlocking {
        val fixture = Fixture { request ->
            if (request.method == "GET") youtubeAccessFixture().put("generation", 2)
            else youtubeAccessFixture("pending").put("generation", 1)
        }
        try {
            fixture.connection.start(settings())
            waitUntil { fixture.connection.configFor(settings()) != null }
            assertEquals(1, fixture.changes.get())
        } finally { fixture.close() }
    }

    @Test fun pendingAdmissionRetriesLostReplacementResponseBeforePollingAgain() = runBlocking {
        val firstNode = "88223344-2211-4411-8111-111111111111"
        val nextNode = "99223344-2211-4411-8111-111111111111"
        val nextGrant = "77223344-2211-4411-8111-111111111111"
        val creates = AtomicInteger()
        val fixture = Fixture { request ->
            if (request.method == "GET") {
                org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(13))
            } else if (creates.incrementAndGet() == 2) throw java.io.IOException("replacement response lost")
            if (creates.get() == 1) youtubeAccessFixture("pending", System.currentTimeMillis() + 600_000)
                .put("node_id", firstNode)
            else youtubeAccessFixture(if (request.method == "GET") "ready" else "pending")
                .put("node_id", nextNode).put("grant_id", nextGrant)
        }
        try {
            fixture.connection.start(settings())
            waitUntil { creates.get() == 2 }
            assertNull(fixture.connection.configFor(settings()))
            fixture.connection.onNetworkRebound()
            waitUntil { fixture.connection.configFor(settings()) != null }
            val admissions = fixture.requests.filter { it.url.encodedPath == "/v1/vpn/youtube-access" }
            assertEquals(3, admissions.size)
            val bodies = admissions.map { request -> JSONObject(okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8()) }
            assertEquals(firstNode, bodies.last().getJSONArray("avoid_node_ids").getString(0))
            assertNotEquals(bodies[0].getString("request_id"), bodies[1].getString("request_id"))
            assertEquals(bodies[1].getString("request_id"), bodies[2].getString("request_id"))
            assertEquals(2, fixture.requests.count { it.method == "GET" && it.url.encodedPath.contains("/youtube-access/") })
            assertEquals(1, fixture.changes.get())
        } finally { fixture.close() }
    }

    @Test fun pendingAdmissionCanReturnToRecoveredNodeAfterExhaustingAlternatives() = runBlocking {
        val firstNode = "88223344-2211-4411-8111-111111111111"
        val secondNode = "99223344-2211-4411-8111-111111111111"
        val creates = AtomicInteger()
        val fixture = Fixture(responseCode = {
            if (creates.get() == 3 && it.url.encodedPath == "/v1/vpn/youtube-access") 409 else 200
        }) { request ->
            if (request.method == "GET") {
                org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(61))
            } else if (creates.incrementAndGet() == 3) {
                return@Fixture JSONObject().put("detail", "youtube_no_alternative")
            }
            val attempt = creates.get()
            youtubeAccessFixture(if (attempt >= 4) "ready" else "pending", System.currentTimeMillis() + 600_000)
                .put("node_id", if (attempt in 2..3) secondNode else firstNode)
                .put("grant_id", "77223344-2211-4411-8111-11111111111" + (if (attempt == 3) 2 else attempt))
        }
        try {
            fixture.connection.start(settings())
            withTimeout(12_000) { while (fixture.connection.configFor(settings()) == null) delay(10) }
            val last = fixture.requests.last { it.url.encodedPath == "/v1/vpn/youtube-access" }
            val avoided = JSONObject(okio.Buffer().also { last.body!!.writeTo(it) }.readUtf8()).getJSONArray("avoid_node_ids")
            assertEquals(1, avoided.length())
            assertEquals(secondNode, avoided.getString(0))
        } finally { fixture.close() }
    }

    @Test fun pendingRenewalKeepsPollingTheSameGrantWhenThereIsNoAlternative() = runBlocking {
        val node = "88223344-2211-4411-8111-111111111111"
        val creates = AtomicInteger()
        val polls = AtomicInteger()
        val fixture = Fixture(responseCode = {
            if (creates.get() > 1 && it.url.encodedPath == "/v1/vpn/youtube-access") 409 else 200
        }) { request ->
            when {
                request.url.encodedPath == "/v1/vpn/youtube-access" && creates.incrementAndGet() > 1 ->
                    JSONObject().put("detail", "youtube_no_alternative")
                request.method == "GET" -> {
                    org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(13))
                    youtubeAccessFixture(if (polls.incrementAndGet() < 3) "pending" else "ready")
                        .put("generation", 2).put("node_id", node)
                }
                request.url.encodedPath.endsWith("/renew") ->
                    youtubeAccessFixture("pending").put("generation", 2).put("node_id", node)
                else -> youtubeAccessFixture(expiresAt = System.currentTimeMillis() + 900).put("node_id", node)
            }
        }
        try {
            fixture.connection.start(settings())
            waitUntil { fixture.connection.configFor(settings()) != null }
            waitUntil { creates.get() == 2 }
            waitUntil { polls.get() == 3 && fixture.connection.configFor(settings()) != null }
            assertEquals(2, creates.get())
            assertFalse(fixture.requests.any { it.method == "DELETE" })
        } finally { fixture.close() }
    }

    @Test fun staleRenewalRequestsFreshAdmission() = checkClosedRenewal(false, "youtube_generation_stale")

    @Test fun expiredRenewalReceivesNewAccessWithoutProbingTheOnlyNode() = checkClosedRenewal(afterExpiry = true)

    @Test fun earlyServerClosureReplacesTheLeaseWithoutRestartingVpn() = checkClosedRenewal(afterExpiry = false)

    private fun checkClosedRenewal(afterExpiry: Boolean, reason: String = "youtube_grant_closed") = runBlocking {
        val creates = AtomicInteger()
        val firstExpiry = java.util.concurrent.atomic.AtomicLong()
        val catalog = JSONObject().put("nodes", org.json.JSONArray().put(JSONObject()
            .put("id", "88223344-2211-4411-8111-111111111111").put("name", "YT").put("country_code", "RU")))
        val fixture = Fixture(nodes = catalog, measure = { error("Single-node admission must not probe") },
            responseCode = { if (it.url.encodedPath.endsWith("/renew")) 409 else 200 }) { request ->
            if (request.url.encodedPath.endsWith("/renew")) {
                if (afterExpiry) Thread.sleep((firstExpiry.get() - System.currentTimeMillis()).coerceAtLeast(0) + 10)
                JSONObject().put("detail", reason)
            } else if (creates.incrementAndGet() == 1) {
                val expiresAt = System.currentTimeMillis() + 1_200
                firstExpiry.set(expiresAt)
                youtubeAccessFixture(expiresAt = expiresAt)
            } else youtubeAccessFixture().put("grant_id", "99223344-2211-4411-8111-111111111111")
        }
        try {
            fixture.connection.start(settings())
            waitUntil { creates.get() == 2 && fixture.changes.get() == 3 && fixture.connection.configFor(settings()) != null }
            assertTrue(fixture.requests.any { it.url.encodedPath.endsWith("/renew") })
            val requests = fixture.requests.filter { it.url.encodedPath == "/v1/vpn/youtube-access" }.map { request ->
                JSONObject(okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8())
            }
            assertEquals(2, requests.map { it.getString("request_id") }.toSet().size)
            assertTrue(requests.none { it.has("node_rtt_samples") })
        } finally { fixture.close() }
    }

    @Test fun reboundRechecksAndRepairsOnlyTheFailedPeerWhenThereIsNoAlternative() = runBlocking {
        val probes = AtomicInteger()
        val repairs = AtomicInteger()
        val creates = AtomicInteger()
        val fixture = Fixture(probe = { _, _ -> probes.incrementAndGet() == 1 }, repair = { repairs.incrementAndGet() },
            responseCode = { if (creates.get() > 1 && it.url.encodedPath == "/v1/vpn/youtube-access") 409 else 200 }) { request ->
            if (request.url.encodedPath == "/v1/vpn/youtube-access" && creates.incrementAndGet() > 1)
                JSONObject().put("detail", "youtube_no_alternative")
            else youtubeAccessFixture().put("node_id", "88223344-2211-4411-8111-111111111111")
        }
        try {
            fixture.connection.start(settings())
            waitUntil { probes.get() == 1 }
            val initial = fixture.connection.configFor(settings())
            fixture.connection.resumeIfDue()
            fixture.connection.onNetworkRebound()
            waitUntil { repairs.get() == 1 }
            assertEquals(3, probes.get())
            assertEquals(2, creates.get())
            assertEquals(1, fixture.changes.get())
            assertTrue(initial === fixture.connection.configFor(settings()))
        } finally { fixture.close() }
    }

    @Test fun readyPeerRecoversLostReplacementByRequestIdBeforeReusingOldGrant() = runBlocking {
        val creates = AtomicInteger()
        val repairs = AtomicInteger()
        val probes = AtomicInteger()
        val firstNode = "88223344-2211-4411-8111-111111111111"
        val nextNode = "99223344-2211-4411-8111-111111111111"
        val nextGrant = "77223344-2211-4411-8111-111111111111"
        val fixture = Fixture(probe = { _, _ -> probes.incrementAndGet() > 2 }, repair = { repairs.incrementAndGet() }) { request ->
            if (request.url.encodedPath == "/v1/vpn/youtube-access" && creates.incrementAndGet() == 2)
                throw java.io.IOException("replacement response lost")
            if (creates.get() == 1) youtubeAccessFixture().put("node_id", firstNode)
            else youtubeAccessFixture().put("node_id", nextNode).put("grant_id", nextGrant)
        }
        try {
            fixture.connection.start(settings())
            waitUntil { probes.get() == 3 }
            val posts = fixture.requests.filter { it.url.encodedPath == "/v1/vpn/youtube-access" }
            val bodies = posts.map { request -> JSONObject(okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8()) }
            assertEquals(3, bodies.size)
            assertEquals(bodies[1].getString("request_id"), bodies[2].getString("request_id"))
            assertEquals(firstNode, bodies[2].getJSONArray("avoid_node_ids").getString(0))
            assertEquals(0, repairs.get())
            assertNotNull(fixture.connection.configFor(settings()))
        } finally { fixture.close() }
    }

    @Test fun transientSelectionErrorDoesNotLeaveThePeerStuckUntilRenewal() = runBlocking {
        val creates = AtomicInteger()
        val repairs = AtomicInteger()
        val fixture = Fixture(probe = { _, _ -> false }, repair = { repairs.incrementAndGet() },
            responseCode = { if (creates.get() > 1 && it.url.encodedPath == "/v1/vpn/youtube-access") 503 else 200 }) { request ->
            if (request.url.encodedPath == "/v1/vpn/youtube-access" && creates.incrementAndGet() > 1)
                JSONObject().put("detail", "service_unavailable")
            else youtubeAccessFixture().put("node_id", "88223344-2211-4411-8111-111111111111")
        }
        try {
            fixture.connection.start(settings())
            waitUntil { repairs.get() == 1 }
            assertNotNull(fixture.connection.configFor(settings()))
            assertEquals(1, fixture.changes.get())
        } finally { fixture.close() }
    }

    @Test fun stoppingOfflineQueuesAnIndependentRevokeUntilNetworkReturns() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(context)
        val manager = androidx.work.WorkManager.getInstance(context)
        val fixture = Fixture(responseCode = { if (it.method == "DELETE") 503 else 200 }) {
            youtubeAccessFixture(expiresAt = System.currentTimeMillis() + 600_000)
        }
        try {
            fixture.connection.start(settings())
            waitUntil { fixture.connection.configFor(settings()) != null }
            fixture.connection.stop()
            waitUntil {
                manager.getWorkInfosByTag(PendingYoutubeRevokeWorker::class.java.name).get().any {
                    it.state == androidx.work.WorkInfo.State.ENQUEUED &&
                        it.constraints.requiredNetworkType == androidx.work.NetworkType.CONNECTED
                }
            }
            assertEquals(1, fixture.requests.count { it.method == "DELETE" })
            assertNull(fixture.connection.configFor(settings()))
        } finally { fixture.close() }
    }

    @Test fun stalledQuicRepairsOnlyTheKnownPeerBeforeRenewalEvenIfTcpWorks() = runBlocking {
        val id = "88223344-2211-4411-8111-111111111111"
        val catalog = JSONObject().put("nodes", org.json.JSONArray().put(JSONObject()
            .put("id", id).put("name", "YT").put("country_code", "RU")))
        val stalled = AtomicInteger()
        val probes = CopyOnWriteArrayList<Boolean>()
        val repairs = AtomicInteger()
        val creates = AtomicInteger()
        val fixture = Fixture(nodes = catalog, stalled = stalled::get,
            probe = { _, quic -> probes += quic; !quic }, repair = { repairs.incrementAndGet() },
            responseCode = { if (creates.get() > 1 && it.url.encodedPath == "/v1/vpn/youtube-access") 409 else 200 }) {
            if (creates.incrementAndGet() > 1) JSONObject().put("detail", "youtube_no_alternative")
            else youtubeAccessFixture(expiresAt = System.currentTimeMillis() + 600_000).put("node_id", id)
        }
        try {
            fixture.connection.start(settings())
            waitUntil { probes.isNotEmpty() }
            stalled.set(2)
            waitUntil { repairs.get() == 1 }
            assertEquals(listOf(false, true, true), probes.toList())
            val admissions = fixture.requests.filter { it.url.encodedPath == "/v1/vpn/youtube-access" }
            assertEquals(2, admissions.size)
            admissions.forEach { assertEquals("2", it.header("X-Noki-Youtube-Health")) }
            assertEquals(1, fixture.changes.get())
        } finally { fixture.close() }
    }

    @Test fun successfulControlProbeDoesNotHideAnOutstandingTcpStallOrRestartThePeer() = runBlocking {
        val repairs = AtomicInteger()
        val fixture = Fixture(stalled = { 1 }, probe = { _, quic -> !quic }, logs = true,
            repair = { repairs.incrementAndGet() }) { youtubeAccessFixture() }
        try {
            fixture.connection.start(settings())
            waitUntil { fixture.repository.loadAppLogs().any { it.message == "youtube_tcp_stalled_probe_ok" } }
            assertEquals(0, repairs.get())
            assertEquals(1, fixture.requests.count { it.url.encodedPath == "/v1/vpn/youtube-access" })
        } finally { fixture.close() }
    }

    @Test fun mediaClosedWhileProbingDoesNotReopenTheWholeChannel() = runBlocking {
        val stalled = AtomicInteger(1)
        val repairs = AtomicInteger()
        val fixture = Fixture(stalled = { stalled.getAndSet(0) }, logs = true,
            probe = { _, _ -> stalled.set(4); false }, repair = { repairs.incrementAndGet() }) { youtubeAccessFixture() }
        try {
            fixture.connection.start(settings())
            waitUntil { fixture.repository.loadAppLogs().any { it.message == "youtube_media_no_first_reply_closed" } }
            assertEquals(0, repairs.get())
            assertEquals(1, fixture.requests.count { it.url.encodedPath == "/v1/vpn/youtube-access" })
        } finally { fixture.close() }
    }

    @Test fun responseDuringSuccessfulControlProbeDoesNotReportAStall() = runBlocking {
        val stalled = AtomicInteger(1)
        val sampled = CompletableDeferred<Unit>()
        val fixture = Fixture(logs = true, stalled = { stalled.get().also { if (it == 0) sampled.complete(Unit) } },
            probe = { _, _ -> stalled.set(0); true }) { youtubeAccessFixture() }
        try {
            fixture.connection.start(settings())
            withTimeout(5_000) { sampled.await() }
            assertFalse(fixture.repository.loadAppLogs().any { it.message == "youtube_tcp_stalled_probe_ok" })
        } finally { fixture.close() }
    }

    @Test fun successfulRetryDistinguishesAStalledUdpFlowFromADeadPeer() = runBlocking {
        val attempts = AtomicInteger()
        val repairs = AtomicInteger()
        val fixture = Fixture(logs = true, stalled = { 2 }, probe = { _, quic ->
            assertTrue(quic)
            attempts.incrementAndGet() > 1
        }, repair = { repairs.incrementAndGet() }) { youtubeAccessFixture() }
        try {
            fixture.connection.start(settings())
            waitUntil { fixture.repository.loadAppLogs().any { it.message == "youtube_udp_stalled_probe_ok" } }
            assertEquals(2, attempts.get())
            assertEquals(0, repairs.get())
        } finally { fixture.close() }
    }

    @Test fun recoveryDuringVerificationCancelsRepairOnLegacyServer() = runBlocking {
        val stalled = AtomicInteger(1)
        val probes = AtomicInteger()
        val repairs = AtomicInteger()
        val fixture = Fixture(stalled = stalled::get, probe = { _, quic ->
            assertFalse(quic)
            if (probes.incrementAndGet() == 2) stalled.set(0)
            false
        }, repair = { repairs.incrementAndGet() }) { youtubeAccessFixture().apply { remove("node_id") } }
        try {
            fixture.connection.start(settings())
            waitUntil { probes.get() == 2 }
            delay(100)
            assertEquals(0, repairs.get())
            assertEquals(1, fixture.changes.get())
        } finally { fixture.close() }
    }

    @Test fun handoverInvalidatesAnInFlightFailureAndChecksTheNewNetwork() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val attempts = AtomicInteger()
        val repairs = AtomicInteger()
        val fixture = Fixture(probe = { _, _ ->
            when (attempts.incrementAndGet()) {
                1 -> false
                2 -> { started.complete(Unit); finish.await(); false }
                else -> true
            }
        }, repair = { repairs.incrementAndGet() }) {
            youtubeAccessFixture().apply { remove("node_id") }
        }
        try {
            fixture.connection.start(settings())
            withTimeout(5_000) { started.await() }
            fixture.connection.onNetworkRebound()
            finish.complete(Unit)
            waitUntil { attempts.get() == 3 }
            assertEquals(0, repairs.get())
            assertEquals(1, fixture.requests.count { it.url.encodedPath == "/v1/vpn/youtube-access" })
        } finally { fixture.close() }
    }

    @Test fun initialCreateSurvivingFullCoreReplacementMustPollOnTheCurrentPath() = runBlocking {
        val creates = AtomicInteger()
        val createEntered = CountDownLatch(1)
        val returnCreate = CountDownLatch(1)
        val pollEntered = CountDownLatch(1)
        val returnPoll = CountDownLatch(1)
        val fixture = Fixture { request ->
            when (request.method) {
                "POST" -> {
                    creates.incrementAndGet()
                    createEntered.countDown()
                    check(returnCreate.await(5, TimeUnit.SECONDS))
                }
                "GET" -> {
                    pollEntered.countDown()
                    check(returnPoll.await(5, TimeUnit.SECONDS))
                }
            }
            youtubeAccessFixture()
        }
        try {
            fixture.connection.observeUnderlay("wifi", 0)
            fixture.connection.start(settings(), runtimeReady = false)
            assertTrue(createEntered.await(5, TimeUnit.SECONDS))
            fixture.connection.observeUnderlay("mobile", 0)
            fixture.connection.start(settings())
            returnCreate.countDown()
            assertTrue(pollEntered.await(5, TimeUnit.SECONDS))
            assertNull(fixture.connection.configFor(settings()))
            fixture.connection.observeUnderlay("mobile", 0)
            returnPoll.countDown()
            waitUntil { fixture.connection.configFor(settings()) != null }
            assertEquals(1, creates.get())
            assertEquals(1, fixture.requests.count { it.method == "GET" && it.url.encodedPath.contains("/youtube-access/") })
        } finally {
            returnCreate.countDown()
            returnPoll.countDown()
            fixture.close()
        }
    }

    @Test fun lostInitialResponseReplaysTheRequestAndReconcilesItAfterLossOfTheSameNetwork() = runBlocking {
        val creates = AtomicInteger()
        val fixture = Fixture { request ->
            if (request.method == "POST" && creates.incrementAndGet() == 1) throw java.io.IOException("create response lost")
            youtubeAccessFixture()
        }
        try {
            fixture.connection.observeUnderlay("mobile", 0)
            fixture.connection.start(settings())
            waitUntil { creates.get() == 1 }
            fixture.connection.observeUnderlay(null, 1)
            fixture.connection.observeUnderlay("mobile", 1)
            waitUntil { fixture.connection.configFor(settings()) != null }
            val attempts = fixture.requests.filter { it.url.encodedPath == "/v1/vpn/youtube-access" }
            assertEquals(2, attempts.size)
            val bodies = attempts.map { request -> JSONObject(okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8()) }
            assertEquals(bodies[0].getString("request_id"), bodies[1].getString("request_id"))
            assertEquals(1, fixture.requests.count { it.url.encodedPath == "/v1/vpn/youtube-nodes" })
            assertEquals(1, fixture.requests.count { it.method == "GET" && it.url.encodedPath.contains("/youtube-access/") })
        } finally { fixture.close() }
    }

    @Test fun committedReplacementFromOldNetworkIsPolledBeforePublishingOnNewNetwork() = runBlocking {
        val firstNode = "88223344-2211-4411-8111-111111111111"
        val nextNode = "99223344-2211-4411-8111-111111111111"
        val nextGrant = "77223344-2211-4411-8111-111111111111"
        val creates = AtomicInteger()
        val probes = AtomicInteger()
        val replacementEntered = CountDownLatch(1)
        val returnReplacement = CountDownLatch(1)
        val pollEntered = CountDownLatch(1)
        val returnPoll = CountDownLatch(1)
        val fixture = Fixture(probe = { _, _ -> probes.incrementAndGet() > 2 }) { request ->
            if (request.url.encodedPath == "/v1/vpn/youtube-access") {
                if (creates.incrementAndGet() == 1) youtubeAccessFixture().put("node_id", firstNode)
                else {
                    replacementEntered.countDown()
                    check(returnReplacement.await(5, TimeUnit.SECONDS))
                    youtubeAccessFixture().put("node_id", nextNode).put("grant_id", nextGrant)
                }
            } else {
                if (request.method == "GET") {
                    pollEntered.countDown()
                    check(returnPoll.await(5, TimeUnit.SECONDS))
                }
                youtubeAccessFixture().put("node_id", nextNode).put("grant_id", nextGrant)
            }
        }
        try {
            fixture.connection.start(settings())
            assertTrue(replacementEntered.await(5, TimeUnit.SECONDS))
            fixture.connection.onNetworkRebound()
            returnReplacement.countDown()
            assertTrue(pollEntered.await(5, TimeUnit.SECONDS))
            assertNull(fixture.connection.configFor(settings()))
            returnPoll.countDown()
            waitUntil { fixture.connection.configFor(settings()) != null && probes.get() > 2 }
            assertEquals(2, creates.get())
            assertTrue(fixture.requests.any { it.method == "GET" && it.url.encodedPath.endsWith(nextGrant) })
        } finally {
            returnReplacement.countDown()
            returnPoll.countDown()
            fixture.close()
        }
    }

    @Test fun failedChannelCanSelectANodeMissingFromTheSingleNodeStartupCatalog() = runBlocking {
        val firstNode = "88223344-2211-4411-8111-111111111111"
        val nextNode = "99223344-2211-4411-8111-111111111111"
        val nextGrant = "77223344-2211-4411-8111-111111111111"
        val attempts = AtomicInteger()
        val creates = AtomicInteger()
        val catalog = JSONObject().put("nodes", org.json.JSONArray().put(JSONObject()
            .put("id", firstNode).put("name", "YT").put("country_code", "RU")))
        val fixture = Fixture(nodes = catalog, probe = { _, _ -> attempts.incrementAndGet() > 2 }) { request ->
            if (request.url.encodedPath == "/v1/vpn/youtube-access") {
                if (creates.incrementAndGet() == 1) youtubeAccessFixture().put("node_id", firstNode)
                else youtubeAccessFixture("pending").put("node_id", nextNode).put("grant_id", nextGrant)
            } else youtubeAccessFixture().put("node_id", nextNode).put("grant_id", nextGrant)
        }
        try {
            fixture.connection.start(settings())
            waitUntil { attempts.get() == 3 && fixture.connection.configFor(settings()) != null }
            val requests = fixture.requests.filter { it.url.encodedPath == "/v1/vpn/youtube-access" }
            assertEquals(2, requests.size)
            val replacement = JSONObject(okio.Buffer().also { requests.last().body!!.writeTo(it) }.readUtf8())
            assertEquals(firstNode, replacement.getJSONArray("avoid_node_ids").getString(0))
        } finally { fixture.close() }
    }

    @Test fun expiredCoroutineWaitingForTheMonitorCannotClearARenewedLease() = runBlocking {
        val worker = java.util.concurrent.atomic.AtomicReference<Thread>()
        val dispatcher = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
            Thread(task, "youtube-expiry-race").apply { isDaemon = true; worker.set(this) }
        }.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val context = RuntimeEnvironment.getApplication()
        val changes = AtomicInteger()
        val connection = YoutubeConnection(context, scope, SettingsRepository(context),
            { error("unexpected admission") }, { changes.incrementAndGet() })
        val grant = BackendYoutubeAccessJsonParser.parse(youtubeAccessFixture())
        val config = YoutubeConnection.runtimeConfig(grant, checkNotNull(grant.publicKeyId), ByteArray(32) { 8 })
        val publish = YoutubeConnection::class.java.getDeclaredMethod("publish", Long::class.javaPrimitiveType,
            YoutubeConnectionConfig::class.java, Long::class.javaPrimitiveType).apply { isAccessible = true }
        val expiry = YoutubeConnection::class.java.getDeclaredField("expiry").apply { isAccessible = true }
        YoutubeConnection::class.java.getDeclaredField("target").apply { isAccessible = true }
            .set(connection, YoutubeConnection.targetFor(settings()))
        try {
            val oldExpiry = synchronized(connection) {
                publish.invoke(connection, 0L, config, System.currentTimeMillis() + 100)
                val previous = expiry.get(connection) as Job
                val timeout = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (worker.get()?.state != Thread.State.BLOCKED && System.nanoTime() < timeout) Thread.sleep(1)
                assertEquals("expiry must have left delay and be waiting for the connection monitor",
                    Thread.State.BLOCKED, worker.get()?.state)
                publish.invoke(connection, 0L, config, grant.expiresAtEpochMillis)
                previous
            }
            withTimeout(5_000) { oldExpiry.join() }
            assertEquals(config, connection.configFor(settings()))
            assertEquals(1, changes.get())
        } finally { connection.stop(); scope.cancel(); dispatcher.close() }
    }

    @Test fun renewCannotReplaceTheRegisteredWireGuardKeyIdentity() = runBlocking {
        val fixture = Fixture { request -> youtubeAccessFixture(expiresAt = System.currentTimeMillis() + 900).apply {
            if (request.url.encodedPath.endsWith("/renew")) put("public_key_id", "44444444-4444-4444-8444-444444444444")
        } }
        try {
            fixture.connection.start(settings())
            waitUntil { fixture.connection.configFor(settings()) != null }
            waitUntil { fixture.changes.get() == 2 }
            assertNull(fixture.connection.configFor(settings()))
        } finally { fixture.close() }
    }

    @Test fun readyForAnotherRegisteredKeyIsNeverPublished() = runBlocking {
        val fixture = Fixture { youtubeAccessFixture().put("public_key_id", "44444444-4444-4444-8444-444444444444") }
        try {
            fixture.connection.start(settings())
            waitUntil { fixture.requests.any { it.url.encodedPath == "/v1/vpn/youtube-access" } }
            delay(50)
            assertNull(fixture.connection.configFor(settings()))
            assertEquals(0, fixture.changes.get())
        } finally { fixture.close() }
    }

    @Test fun pendingPollAndBlockedAdmissionNeverPublishAnUnreadyProfile() = runBlocking {
        val fixture = Fixture { request -> youtubeAccessFixture(if (request.method == "GET") "blocked" else "pending") }
        try {
            fixture.connection.start(settings())
            waitUntil { fixture.requests.any { it.method == "GET" && it.url.encodedPath.startsWith("/v1/vpn/youtube-access/") } }
            assertNull(fixture.connection.configFor(settings()))
            assertEquals(0, fixture.changes.get())
            fixture.connection.stop()
            waitUntil { fixture.requests.any { it.method == "DELETE" } }
        } finally { fixture.close() }
    }

    @Test fun blockedGrantReauthorizesAfterExpiryButNotOnNetworkRebound() = runBlocking {
        val creates = AtomicInteger()
        val blocked = AtomicInteger()
        val fixture = Fixture { request ->
            if (request.url.encodedPath == "/v1/vpn/youtube-access") {
                if (creates.incrementAndGet() == 1) youtubeAccessFixture("pending")
                else youtubeAccessFixture().put("grant_id", "77223344-2211-4411-8111-111111111111")
            } else {
                blocked.incrementAndGet()
                youtubeAccessFixture("blocked", System.currentTimeMillis() + 700)
            }
        }
        try {
            fixture.connection.start(settings())
            waitUntil { blocked.get() == 1 }
            fixture.connection.onNetworkRebound()
            delay(100)
            assertEquals(1, creates.get())
            assertNull(fixture.connection.configFor(settings()))
            waitUntil { creates.get() == 2 && fixture.connection.configFor(settings()) != null }
            assertEquals(2, creates.get())
        } finally { fixture.close() }
    }

    @Test fun lateCreateResponseCannotResurrectACancelledAdmission() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val fixture = Fixture {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            youtubeAccessFixture()
        }
        try {
            fixture.connection.start(settings())
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            fixture.connection.stop()
            release.countDown()
            delay(100)
            assertNull(fixture.connection.configFor(settings()))
            assertEquals(0, fixture.changes.get())
        } finally { release.countDown(); fixture.close() }
    }

    @Test fun renewalAndRetryTimingAreBoundedByTheGrantTtl() {
        assertEquals(80_000L, YoutubeConnection.renewDelayMillis(120_000, 0))
        assertEquals(300_000L, YoutubeConnection.renewDelayMillis(600_000, 0))
        assertEquals(1L, YoutubeConnection.renewDelayMillis(1, 2))
        assertEquals(listOf(2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L),
            (0..5).map(YoutubeConnection::transientRetryDelayMillis))
        val blocked = BackendYoutubeAccessJsonParser.parse(youtubeAccessFixture("blocked", 0))
        assertTrue(YoutubeConnection.needsFreshAdmission(blocked, 1))
        assertFalse(YoutubeConnection.needsFreshAdmission(blocked.copy(expiresAtEpochMillis = 2), 1))
    }

    @Test fun equivalentWireGuardMaterialDoesNotRepublishBecauseTheKeyArrayWasReloaded() {
        val grant = BackendYoutubeAccessJsonParser.parse(youtubeAccessFixture())
        val first = YoutubeConnection.runtimeConfig(grant, checkNotNull(grant.publicKeyId), ByteArray(32) { 8 })
        val renewed = YoutubeConnection.runtimeConfig(grant.copy(generation = 2), checkNotNull(grant.publicKeyId), ByteArray(32) { 8 })
        assertTrue(YoutubeConnection.sameConfiguration(first, renewed))
        assertFalse(YoutubeConnection.sameConfiguration(first, null))
        assertFalse(YoutubeConnection.sameConfiguration(first, renewed.copy(wireguard = renewed.wireguard.copy(mtu = 1400))))
        assertThrows(IllegalArgumentException::class.java) {
            YoutubeConnection.runtimeConfig(grant, "44444444-4444-4444-8444-444444444444", first.privateKey)
        }
    }

    @Test fun challengeTransactionUnlocksAfterFailureAndCancellation() = runBlocking {
        assertTrue(runCatching { DeviceIdentity.withChallengeTransaction { error("consume failed") } }.isFailure)
        val entered = CompletableDeferred<Unit>()
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) {
            DeviceIdentity.withChallengeTransaction { entered.complete(Unit); awaitCancellation() }
        }
        entered.await()
        cancelled.cancelAndJoin()
        assertEquals("released", withTimeout(1_000) { DeviceIdentity.withChallengeTransaction { "released" } })
    }

    private suspend fun waitUntil(predicate: () -> Boolean) = withTimeout(5_000) {
        while (!predicate()) delay(5)
    }

    private inner class Fixture(
        nodes: JSONObject = JSONObject().put("nodes", org.json.JSONArray()),
        catalogStatus: Int = 200,
        measure: suspend (List<VpnServer>) -> Map<String, Int> = { emptyMap() },
        responseCode: (Request) -> Int = { 200 },
        probe: suspend (YoutubeConnectionConfig, Boolean) -> Boolean? = { _, _ -> null },
        stalled: () -> Int = { 0 },
        repair: suspend (YoutubeConnectionConfig) -> Unit = {},
        logs: Boolean = false,
        nowMillis: () -> Long = System::currentTimeMillis,
        response: (Request) -> JSONObject,
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val requests = CopyOnWriteArrayList<Request>()
        val changes = AtomicInteger()
        private val nonces = AtomicInteger()
        private val context = RuntimeEnvironment.getApplication()
        val repository = SettingsRepository(context).also { repo -> repo.updateSettings {
            val initial = settings()
            if (logs) initial.copy(advancedSettings = initial.advancedSettings.copy(connectionLogsEnabled = true)) else initial
        } }
        private val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            val payload = when {
                request.url.encodedPath == "/v1/vpn/youtube-nodes" -> nodes
                request.url.encodedPath == "/v1/devices/challenge" -> JSONObject().put("device_id", settings().backendDeviceId)
                    .put("nonce", "nonce-${nonces.incrementAndGet()}")
                request.url.encodedPath == "/v1/vpn/wireguard-keys" -> JSONObject()
                    .put("id", "33333333-3333-4333-8333-333333333333")
                    .put("public_key", JSONObject(okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8()).getString("public_key"))
                request.method == "DELETE" -> JSONObject()
                else -> response(request)
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(if (request.url.encodedPath == "/v1/vpn/youtube-nodes") catalogStatus else responseCode(request)).message("OK")
                .body(payload.toString().toResponseBody("application/json".toMediaType())).build()
        }.build()
        val connection = YoutubeConnection(context, scope, repository,
            { BackendApiClient(client, "https://api.example", challengeSigner = { "signature" }) }, { changes.incrementAndGet() },
            measure, probe, repair, stalled, nowMillis)
        fun close() { connection.stop(); scope.cancel() }
    }
}
