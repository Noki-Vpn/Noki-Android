package com.noki.vpn.data

import com.noki.vpn.BuildConfig
import com.noki.vpn.DevicePairingLink
import com.noki.vpn.InviteCodeFormatter
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BackendTransportTest {
    @Test
    fun `connection catalog requests only locations with current device identity`() = runBlocking {
        var requests = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            requests++
            val request = chain.request()
            assertEquals("/v1/locations", request.url.encodedPath)
            assertEquals("GET", request.method)
            assertEquals("Bearer access", request.header("Authorization"))
            assertEquals("device", request.header("X-Device-Id"))
            assertEquals("proof", request.header("X-Device-Key"))
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""[{"id":"location","code":"lv","name":"Latvia","entry_host":"lv.example",
                    "country_code":"LV","is_online":true,"servers":[{"id":"node","name":"Latvia 1",
                    "country_code":"LV","location_code":"lv","host":"lv.example","probe_port":8443,"is_online":true}]}]"""
                    .toResponseBody("application/json".toMediaType())).build()
        }.build()
        val locations = BackendApiClient(client, "https://api.example").serverLocations("access", "device", "proof")
        assertEquals("lv", locations.single().code)
        assertEquals("node", locations.single().servers.single().id)
        assertEquals(1, requests)
    }

    @Test
    fun `device traffic pools travel independently of account access rights`() = runBlocking {
        val requests = mutableListOf<Request>()
        val deviceJson = """{"id":"device","device_key":"key","device_name":"Phone","platform":"android",
            "access_role":"owner","is_active":true,"traffic_pool":"shared","name":"Laptop"}"""
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val sent = chain.request()
            requests += sent
            val response = if (sent.url.encodedPath == "/v1/devices/device/traffic-pool") "[$deviceJson]" else deviceJson
            Response.Builder().request(sent).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(response.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val api = BackendApiClient(client, "https://api.example")

        val native = api.setDeviceTrafficPool("access", "device", "shared", "current", "proof").single()
        assertEquals("shared", native.trafficPool)
        assertEquals("owner", native.accessRole)
        assertEquals("shared", api.setIncyDeviceTrafficPool("access", "device", "shared").trafficPool)

        assertEquals(listOf("PATCH", "PATCH"), requests.map { it.method })
        assertEquals(listOf("/v1/devices/device/traffic-pool", "/v1/incy/devices/device/traffic-pool"),
            requests.map { it.url.encodedPath })
        for (sent in requests) {
            val payload = Buffer().also { sent.body!!.writeTo(it) }.readUtf8().let(::JSONObject)
            assertEquals("shared", payload.getString("traffic_pool"))
            assertFalse(payload.has("access_role"))
            assertEquals("Bearer access", sent.header("Authorization"))
        }
        assertEquals("current", requests.first().header("X-Device-Id"))
        assertEquals("proof", requests.first().header("X-Device-Key"))
    }

    @Test
    fun `device creation omits traffic pool and accepts server assigned primary or shared`() = runBlocking {
        for (assignedPool in listOf("primary", "shared")) {
            val requests = mutableListOf<Request>()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val sent = chain.request()
                requests += sent
                val response = if (sent.url.encodedPath == "/v1/devices/invites") {
                    """{"invite_code":"ABC123","expires_at":"2026-10-19T12:00:00Z"}"""
                } else {
                    """{"id":"device","name":"Laptop","traffic_pool":"$assignedPool",
                        "import_link":"incy://crypt1/test"}"""
                }
                Response.Builder().request(sent).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(response.toResponseBody("application/json".toMediaType())).build()
            }.build()
            val api = BackendApiClient(client, "https://api.example")

            assertEquals("ABC123", api.createDeviceInvite("access", "current", "proof").inviteCode)
            assertEquals(assignedPool, api.createIncyDevice("access", "Laptop").device.trafficPool)

            assertEquals(listOf("/v1/devices/invites", "/v1/incy/devices"), requests.map { it.url.encodedPath })
            requests.forEach { sent ->
                assertEquals("POST", sent.method)
                assertEquals("Bearer access", sent.header("Authorization"))
                val payload = Buffer().also { sent.body!!.writeTo(it) }.readUtf8().let(::JSONObject)
                assertFalse(payload.has("traffic_pool"))
                val expectedKeys = if (sent.url.encodedPath == "/v1/incy/devices") setOf("name") else emptySet()
                assertEquals(expectedKeys, payload.keys().asSequence().toSet())
            }
            assertEquals("current", requests.first().header("X-Device-Id"))
            assertEquals("proof", requests.first().header("X-Device-Key"))
        }
    }

    @Test
    fun `pairing links contain only a public id and do not accept invitation codes`() {
        val id = "eaf171ea-5680-4fec-9578-726543abcdef"
        val link = DevicePairingLink.payload(id)
        assertEquals("https://noki.ykino.tech/pair#$id", link)
        assertEquals(id, DevicePairingLink.parse(link))
        assertEquals(id, DevicePairingLink.parse("noki://pair/$id"))
        listOf(id, "ABCDE-12345", "noki://invite/ABCDE-12345", "https://noki.ykino.tech.example/pair#$id",
            "http://noki.ykino.tech/pair#$id", "https://noki.ykino.tech/pair?id=$id", "noki://pair/invalid",
            "$link?secret=value", "$link#anything", "$link/", "$link\n").forEach {
            assertEquals(null, DevicePairingLink.parse(it))
        }
        assertEquals("ABCDE-12345", InviteCodeFormatter.format("abcde 12345"))
        assertThrows(IllegalArgumentException::class.java) { DevicePairingLink.payload("$id?anything") }
    }

    @Test
    fun `foreground campaigns acknowledge a delivery and reopen the saved answer without a new claim`() = runBlocking {
        val id = "40d6e2ae-99f5-4db4-bbf8-9bfba6a87c76"
        val claim = "d7045c95-bbac-449c-b090-903aa38d8bd8"
        val poll = JSONObject("""{"kind":"poll","title":"Test","message":"","options":["No","Yes"],
            "active":true,"bonus_days":0,"rewarded":false}""").put("id", id)
        val api = BackendApiClient(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = request.body?.let { b -> JSONObject(Buffer().also { b.writeTo(it) }.readUtf8()) }
            assertEquals("Bearer owner", request.header("Authorization"))
            val response = when (request.url.encodedPath) {
                "/v1/app/campaigns/next" -> {
                    assertEquals("phone", request.header("X-Device-Id"))
                    assertEquals("proof", request.header("X-Device-Key"))
                    JSONObject(poll.toString()).put("claim_id", claim).toString()
                }
                "/v1/app/campaigns/$id/shown" -> {
                    assertEquals(claim, body!!.getString("claim_id"))
                    """{"shown":true}"""
                }
                "/v1/app/campaigns/$id/vote" -> {
                    assertEquals(1, body!!.getInt("answer"))
                    """{"answer":1}"""
                }
                "/v1/app/campaigns/$id" -> {
                    assertEquals("GET", request.method)
                    poll.put("answer", 1).toString()
                }
                else -> error("Unexpected endpoint")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(response.toResponseBody("application/json".toMediaType())).build()
        }.build(), "https://api.example")
        val item = requireNotNull(api.nextCampaign("owner", "phone", "proof"))
        assertEquals("campaign:$id", item.historyId)
        assertEquals(listOf("No", "Yes"), item.options)
        api.confirmCampaign("owner", item.id, requireNotNull(item.claimId))
        assertEquals(1, api.voteCampaign("owner", item.id, 1))
        val reopened = api.openCampaign("owner", id)
        assertEquals(null, reopened.claimId)
        assertEquals(1, reopened.answer)
    }

    @Test
    fun `pairing uses owner proof only for review and approval and a private secret only for polling`() = runBlocking {
        val id = "cfea6c9e-6ccf-4121-be98-acf0ea535f96"
        val session = """{"access_token":"guest","device":{"id":"tv","device_key":"new-key",
            "device_name":"TV","platform":"android","access_role":"invited","is_active":true}}"""
        val sent = mutableListOf<Request>()
        var status = """{"status":"pending"}"""
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            sent += request
            val response = when (request.url.encodedPath) {
                "/v1/devices/pairing/start" -> """{"pairing_id":"$id","secret":"local-only","expires_at":"2030-01-02T03:04:05Z"}"""
                "/v1/devices/pairing/preview", "/v1/devices/pairing/approve" ->
                    """{"device_name":" TV\u202e ","platform":"android","supports_full_access":true,"expires_at":"2030-01-02T03:04:05Z"}"""
                "/v1/devices/pairing/poll" -> status
                "/v1/devices/invites/accept" -> session
                else -> error("Unexpected endpoint")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(response.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val api = BackendApiClient(client, "https://api.example")
        val pairing = api.startDevicePairing("local-key", null, "TV", "public-key", emptyList())
        assertEquals(id, pairing.id)
        assertFalse(DevicePairingLink.payload(pairing.id).contains(pairing.secret))
        assertEquals(null, api.pollDevicePairing(pairing))
        val preview = api.previewDevicePairing(id, "owner", "phone", "proof")
        assertEquals("TV", preview.deviceName)
        assertTrue(preview.supportsFullAccess)
        assertFalse(sent.any { it.url.encodedPath.endsWith("/approve") })
        api.approveDevicePairing(id, "owner", "phone", "proof", grantFullAccess = preview.supportsFullAccess)
        status = """{"status":"approved","session":$session}"""
        assertEquals("guest", api.pollDevicePairing(pairing)?.tokens?.accessToken)
        status = status.replace("invited", "owner")
        assertEquals("owner", api.pollDevicePairing(pairing)?.device?.accessRole)
        status = status.replace("owner", "unknown")
        assertTrue(runCatching { api.pollDevicePairing(pairing) }.exceptionOrNull() is IllegalArgumentException)
        status = """{"status":"expired"}"""
        val expired = runCatching { api.pollDevicePairing(pairing) }.exceptionOrNull() as BackendException
        assertEquals(410, expired.statusCode)
        assertEquals("invited", api.acceptDeviceInvite("ABCDE-12345", "local-key", null, "TV",
            "public-key", emptyList()).device.accessRole)
        for (request in sent) {
            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8().let(::JSONObject)
            val endpoint = request.url.pathSegments.last()
            assertEquals("POST", request.method)
            assertFalse(body.has("traffic_pool"))
            val owner = endpoint == "preview" || endpoint == "approve"
            assertEquals(if (owner) "Bearer owner" else null, request.header("Authorization"))
            assertEquals(if (owner) "phone" else null, request.header("X-Device-Id"))
            assertEquals(if (owner) "proof" else null, request.header("X-Device-Key"))
            assertEquals(endpoint == "poll", body.has("secret"))
            assertEquals(endpoint == "accept", body.has("invite_code"))
            assertEquals(endpoint == "start", body.optBoolean("supports_full_access"))
            assertEquals(endpoint == "approve", body.optBoolean("grant_full_access"))
            when (endpoint) {
                "start", "accept" -> {
                    assertEquals("local-key", body.getString("device_key"))
                    assertEquals("android", body.getString("platform"))
                    assertEquals("public-key", body.getString("public_key"))
                    assertEquals("rsa-sha256", body.getString("key_algorithm"))
                    if (endpoint == "accept") assertEquals("ABCDE-12345", body.getString("invite_code"))
                }
                "poll" -> {
                    assertEquals(id, body.getString("pairing_id"))
                    assertEquals("local-only", body.getString("secret"))
                }
                else -> {
                    assertEquals(id, body.getString("pairing_id"))
                    assertEquals(if (owner && endpoint == "approve") 2 else 1, body.length())
                }
            }
        }
    }

    @Test
    fun `account password codes use private purpose verify and change with device proof`() = runBlocking {
        val requests = mutableListOf<Request>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            requests += chain.request()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"cooldown_seconds":42,"verified":true,"user":{"id":"user-1","username":"owner",
                    "email":"owner@example.com","is_active":true,"is_admin":false,"has_password":true}}"""
                    .toResponseBody("application/json".toMediaType())).build()
        }.build()
        val api = BackendApiClient(client, "https://api.example")

        assertEquals(42, api.sendAccountEmailCode(
            token = "access", email = "owner@example.com", currentDeviceId = "device", currentDeviceKey = "proof",
            currentEmail = null, currentVerificationCode = null, purpose = "account_password_change",
        ))
        api.verifyAccountPasswordCode("access", "owner@example.com", "123456", "device", "proof")
        val changed = api.changeAccountPassword("access", null, "new-password", "device", "proof", "123456")
        assertTrue(changed.user.hasPassword)

        assertEquals(listOf("/v1/app/security/email-code", "/v1/app/security/password/verify-code",
            "/v1/app/security/password"), requests.map { it.url.encodedPath })
        requests.forEach { sent ->
            assertEquals("POST", sent.method)
            assertEquals("Bearer access", sent.header("Authorization"))
            assertEquals("device", sent.header("X-Device-Id"))
            assertEquals("proof", sent.header("X-Device-Key"))
        }
        val send = Buffer().also { requests[0].body!!.writeTo(it) }.readUtf8().let(::JSONObject)
        assertEquals(setOf("email", "purpose"), send.keys().asSequence().toSet())
        assertEquals("owner@example.com", send.getString("email"))
        assertEquals("account_password_change", send.getString("purpose"))
        val verify = Buffer().also { requests[1].body!!.writeTo(it) }.readUtf8().let(::JSONObject)
        assertEquals(setOf("email", "verification_code"), verify.keys().asSequence().toSet())
        assertEquals("owner@example.com", verify.getString("email"))
        assertEquals("123456", verify.getString("verification_code"))
        val change = Buffer().also { requests[2].body!!.writeTo(it) }.readUtf8().let(::JSONObject)
        assertEquals(setOf("new_password", "verification_code"), change.keys().asSequence().toSet())
        assertEquals("new-password", change.getString("new_password"))
        assertEquals("123456", change.getString("verification_code"))
    }

    @Test
    fun `anonymous password recovery keeps its public purpose and routes`() = runBlocking {
        val requests = mutableListOf<Request>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            requests += chain.request()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("{}".toResponseBody("application/json".toMediaType())).build()
        }.build()
        val api = BackendApiClient(client, "https://api.example")

        api.sendPasswordRecoveryCode("owner@example.com")
        api.verifyPasswordRecoveryCode("owner@example.com", "123456")
        api.resetPassword("owner@example.com", "123456", "new-password")

        assertEquals(listOf("/v1/auth/email-code/send", "/v1/auth/email-code/verify",
            "/v1/auth/password-recovery/reset"), requests.map { it.url.encodedPath })
        requests.forEach { assertEquals(null, it.header("Authorization")) }
        requests.take(2).forEach { sent ->
            val body = Buffer().also { sent.body!!.writeTo(it) }.readUtf8().let(::JSONObject)
            assertEquals("password_recovery", body.getString("purpose"))
        }
    }

    @Test
    fun `current email change codes use authenticated security send and verification routes`() = runBlocking {
        val requests = mutableListOf<Request>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            requests += chain.request()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"cooldown_seconds":42,"verified":true}""".toResponseBody("application/json".toMediaType())).build()
        }.build()
        val api = BackendApiClient(client, "https://api.example")

        assertEquals(42, api.sendAccountEmailCode(
            token = "access", email = "current@example.com", currentDeviceId = "device", currentDeviceKey = "proof",
            currentEmail = null, currentVerificationCode = null, purpose = "account_email_change_current",
        ))
        api.verifyCurrentAccountEmailCode("access", "current@example.com", "123456", "device", "proof")
        assertEquals(42, api.sendAccountEmailCode(
            token = "access", email = "new@example.com", currentDeviceId = "device", currentDeviceKey = "proof",
            currentEmail = "current@example.com", currentVerificationCode = "123456",
        ))

        assertEquals(3, requests.size)
        requests.forEach { sent ->
            assertEquals("POST", sent.method)
            assertEquals("Bearer access", sent.header("Authorization"))
            assertEquals("device", sent.header("X-Device-Id"))
            assertEquals("proof", sent.header("X-Device-Key"))
        }
        val send = requests[0]
        val sendBody = Buffer().also { send.body!!.writeTo(it) }.readUtf8().let(::JSONObject)
        assertEquals("/v1/app/security/email-code", send.url.encodedPath)
        assertEquals(setOf("email", "purpose"), sendBody.keys().asSequence().toSet())
        assertEquals("current@example.com", sendBody.getString("email"))
        assertEquals("account_email_change_current", sendBody.getString("purpose"))

        val verify = requests[1]
        val verifyBody = Buffer().also { verify.body!!.writeTo(it) }.readUtf8().let(::JSONObject)
        assertEquals("/v1/app/security/email/verify-current", verify.url.encodedPath)
        assertEquals(setOf("email", "verification_code"), verifyBody.keys().asSequence().toSet())
        assertEquals("current@example.com", verifyBody.getString("email"))
        assertEquals("123456", verifyBody.getString("verification_code"))

        val newEmail = requests[2]
        val newBody = Buffer().also { newEmail.body!!.writeTo(it) }.readUtf8().let(::JSONObject)
        assertEquals("/v1/app/security/email-code", newEmail.url.encodedPath)
        assertEquals(setOf("email", "current_email", "current_verification_code"), newBody.keys().asSequence().toSet())
        assertEquals("new@example.com", newBody.getString("email"))
        assertEquals("current@example.com", newBody.getString("current_email"))
        assertEquals("123456", newBody.getString("current_verification_code"))
    }

    @Test
    fun `username availability uses the pending account token and keeps anonymous registration anonymous`() = runBlocking {
        for (token in listOf(null, "pending-access")) {
            var request: Request? = null
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                request = chain.request()
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body("""{"available":true}""".toResponseBody("application/json".toMediaType())).build()
            }.build()

            assertTrue(BackendApiClient(client, "https://api.example").checkRegistrationUsernameAvailable("Chosen.Name", token))
            val sent = checkNotNull(request)
            assertEquals("GET", sent.method)
            assertEquals("/v1/auth/registration/username/check", sent.url.encodedPath)
            assertEquals("Chosen.Name", sent.url.queryParameter("username"))
            assertEquals(token?.let { "Bearer $it" }, sent.header("Authorization"))
        }
    }

    @Test
    fun `credentials setup atomically sends the pair with account device proof and parses plain user`() = runBlocking {
        var request: Request? = null
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            request = chain.request()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"id":"user-1","username":"chosen_name","email":"tg_12345678901234@a.noki",
                    "is_active":true,"is_admin":false,"has_password":true,"credentials_setup_required":false}"""
                    .toResponseBody("application/json".toMediaType())).build()
        }.build()

        val user = BackendApiClient(client, "https://api.example").setupAccountCredentials(
            "access", "Chosen.Name", "secret123", "device", "proof",
        )
        val sent = checkNotNull(request)
        val body = Buffer().also { sent.body!!.writeTo(it) }.readUtf8().let(::JSONObject)

        assertEquals("POST", sent.method)
        assertEquals("/v1/app/security/credentials", sent.url.encodedPath)
        assertEquals("Bearer access", sent.header("Authorization"))
        assertEquals("device", sent.header("X-Device-Id"))
        assertEquals("proof", sent.header("X-Device-Key"))
        assertEquals(setOf("username", "password"), body.keys().asSequence().toSet())
        assertEquals("Chosen.Name", body.getString("username"))
        assertEquals("secret123", body.getString("password"))
        assertEquals("chosen_name", user.username)
        assertTrue(user.hasPassword)
        assertFalse(user.credentialsSetupRequired)
    }

    @Test
    fun `VPN access sends the release version with authenticated device proof`() = runBlocking {
        var request: Request? = null
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            request = chain.request()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("{\"can_connect\":true}".toResponseBody("application/json".toMediaType())).build()
        }.build()

        val access = BackendApiClient(client, "https://api.example").vpnAccess("access", "device", "proof")
        val sent = checkNotNull(request)

        assertTrue(access.canConnect)
        assertEquals("/v1/vpn/access", sent.url.encodedPath)
        assertEquals("Bearer access", sent.header("Authorization"))
        assertEquals("device", sent.header("X-Device-Id"))
        assertEquals("proof", sent.header("X-Device-Key"))
        assertEquals(BuildConfig.VERSION_CODE.toString(), sent.header("X-Noki-Version-Code"))
    }

    @Test
    fun `backend control plane and streaming retain default protocols`() {
        val controlPlane = defaultBackendControlPlaneClient()
        val streaming = backendStreamingClient(controlPlane)

        assertEquals(OkHttpClient().protocols, controlPlane.protocols)
        assertEquals(controlPlane.protocols, streaming.protocols)
    }

    @Test
    fun `control plane and streaming both have finite total deadlines`() {
        val controlPlane = defaultBackendControlPlaneClient()
        val streaming = backendStreamingClient(controlPlane)

        assertEquals(30_000, controlPlane.callTimeoutMillis)
        assertEquals(30 * 60 * 1_000, streaming.callTimeoutMillis)
        assertEquals(controlPlane.connectTimeoutMillis, streaming.connectTimeoutMillis)
        assertEquals(controlPlane.readTimeoutMillis, streaming.readTimeoutMillis)
        assertEquals(controlPlane.writeTimeoutMillis, streaming.writeTimeoutMillis)
    }

    @Test
    fun `object array and stream expose identical backend error`() {
        val transport = BackendTransport(errorClient(), "https://api.example.com/v1")
        val request = Request.Builder().url("https://api.example.com/v1/test").build()

        val errors = listOf(
            assertBackendError { runBlocking { transport.jsonObject(request) } },
            assertBackendError { runBlocking { transport.jsonArray(request) } },
            assertBackendError { runBlocking { transport.stream(request) {} } },
        )

        errors.forEach {
            assertEquals(422, it.statusCode)
            assertEquals(3_000L, it.retryAfterMillis)
            assertEquals("email: invalid", it.message)
        }
    }

    @Test
    fun `request outside configured origin or path is rejected before network`() {
        val transport = BackendTransport(OkHttpClient(), "https://api.example.com/v1")

        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { transport.jsonObject(Request.Builder().url("https://evil.example/v1/test").build()) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { transport.jsonObject(Request.Builder().url("https://api.example.com/other").build()) }
        }
    }

    @Test
    fun `stream cancellation waits for the writer before releasing its file`() = runBlocking {
        val transport = BackendTransport(responseClient("data".toResponseBody()), "https://api.example.com/v1")
        val request = Request.Builder().url("https://api.example.com/v1/file").build()
        val writing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val job = launch(Dispatchers.Unconfined) {
            transport.stream(request) {
                writing.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }
        }
        try {
            assertTrue(writing.await(10, TimeUnit.SECONDS))
            job.cancel()
            assertFalse("caller must not clean up while the sink is active", job.isCompleted)
        } finally {
            release.countDown()
            job.cancelAndJoin()
        }
    }

    @Test
    fun `cancelling coroutine cancels active okhttp call`() = runBlocking {
        val requestStarted = CountDownLatch(1)
        val callCancelled = CountDownLatch(1)
        val releaseInterceptor = AtomicBoolean(false)
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                requestStarted.countDown()
                while (!releaseInterceptor.get()) {
                    if (chain.call().isCanceled()) {
                        callCancelled.countDown()
                        throw IOException("cancelled")
                    }
                    Thread.sleep(5L)
                }
                throw IOException("test interceptor released")
            })
            .build()
        val transport = BackendTransport(client, "https://api.example.com/v1")
        val request = Request.Builder().url("https://api.example.com/v1/slow").build()
        val requestJob = launch(Dispatchers.IO) {
            runCatching { transport.jsonObject(request) }
        }

        assertTrue("The real OkHttp call did not start", requestStarted.await(1L, TimeUnit.SECONDS))
        requestJob.cancel()
        val cancellationReachedCall = try {
            callCancelled.await(1L, TimeUnit.SECONDS)
        } finally {
            releaseInterceptor.set(true)
            requestJob.cancelAndJoin()
        }

        assertTrue("Coroutine cancellation must cancel the active OkHttp call", cancellationReachedCall)
    }

    @Test
    fun `declared oversized json response is rejected`() {
        val body = ByteArray(MAX_JSON_RESPONSE_BYTES + 1) { 'x'.code.toByte() }
            .toResponseBody("application/json".toMediaType())
        val transport = BackendTransport(responseClient(body), "https://api.example.com/v1")
        val request = Request.Builder().url("https://api.example.com/v1/oversized").build()

        val failure = assertThrows(BackendException::class.java) {
            runBlocking { transport.jsonObject(request) }
        }

        assertEquals("Backend response is too large", failure.message)
    }

    @Test
    fun `streamed oversized json response is rejected when length is unknown`() {
        val bytes = ByteArray(MAX_JSON_RESPONSE_BYTES + 1) { 'x'.code.toByte() }
        val body = object : ResponseBody() {
            private val content = Buffer().write(bytes)

            override fun contentType() = "application/json".toMediaType()

            override fun contentLength(): Long = -1L

            override fun source(): BufferedSource = content
        }
        val transport = BackendTransport(responseClient(body), "https://api.example.com/v1")
        val request = Request.Builder().url("https://api.example.com/v1/oversized").build()

        val failure = assertThrows(BackendException::class.java) {
            runBlocking { transport.jsonObject(request) }
        }

        assertEquals("Backend response is too large", failure.message)
    }

    private fun assertBackendError(block: () -> Unit): BackendException =
        assertThrows(BackendException::class.java, block)

    private fun errorClient(): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(Interceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(422)
                .message("validation")
                .header("Retry-After", "3")
                .body(
                    """{"detail":[{"loc":["body","email"],"msg":"invalid"}]}"""
                        .toResponseBody("application/json".toMediaType()),
                )
                .build()
        })
        .build()

    private fun responseClient(body: ResponseBody): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body)
                .build()
        }
        .build()

    private companion object {
        const val MAX_JSON_RESPONSE_BYTES = 2 * 1024 * 1024
    }
}
