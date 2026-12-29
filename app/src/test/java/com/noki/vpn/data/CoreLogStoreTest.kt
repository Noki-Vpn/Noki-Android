package com.noki.vpn.data

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CoreLogStoreTest {
    private val store = CoreLogStore.forContext(RuntimeEnvironment.getApplication())

    @After fun clear() = store.invalidate()

    @Test fun consentChangesDiscardPendingEventsAndPreventCaptureWhileDisabled() {
        val enabled = settings()
        val owner = store.attach(enabled, {}, {})
        store.append(owner, "${CoreLogStore.PREFIX}error inbound/tun[tun]: handshake before opt-out")
        val disabled = enabled.copy(
            advancedSettings = enabled.advancedSettings.copy(connectionLogsEnabled = false, errorLogsEnabled = false),
        )
        store.applySettings(disabled)
        store.append(owner, "${CoreLogStore.PREFIX}error router: connection reset while disabled")
        store.applySettings(enabled)
        store.append(owner, "${CoreLogStore.PREFIX}info outbound/vless[proxy]: connection to example.com:443")

        val text = requireNotNull(store.snapshot(enabled, "token", "device", manual = true)).attachments.single().content
        assertTrue(text.contains("info outbound/vless[proxy] connection to"))
        assertFalse(text.contains("example.com"))
        assertFalse(text.contains("handshake"))
        assertFalse(text.contains("reset"))
    }

    @Test fun automaticUploadsSendNewEventsOnlyAfterSuccessForTheSameAuthenticatedOwner() {
        val settings = settings()
        val owner = store.attach(settings, {}, {})
        store.append(owner, "${CoreLogStore.PREFIX}error dns: lookup failed")
        assertNull(store.snapshot(settings, "other-token", "device", manual = false))
        assertNull(store.snapshot(settings.copy(backendDeviceId = "other-device"), "token", "other-device", manual = false))
        val first = requireNotNull(store.snapshot(settings, "token", "device", manual = false))
        assertEquals(first, store.snapshot(settings, "token", "device", manual = false))
        store.markUploaded(first)
        assertNull(store.snapshot(settings, "token", "device", manual = false))
        store.append(owner, "${CoreLogStore.PREFIX}error router: deadline exceeded")

        val incremental = requireNotNull(store.snapshot(settings, "token", "device", manual = false))
        assertTrue(incremental.attachments.single().content.contains("deadline exceeded"))
        assertFalse(incremental.attachments.single().content.contains("lookup failed"))
        val manual = requireNotNull(store.snapshot(settings, "token", "device", manual = true))
        assertTrue(manual.attachments.single().content.contains("lookup failed"))
    }

    @Test fun knownComponentsAreKeptWithoutTargetsOrSecretFields() {
        val message = "${CoreLogStore.PREFIX}error \u001b[31mERROR\u001b[0m[0011] " +
            "[\u001b[38;5;68m4294967295\u001b[0m 237ms] outbound/nokinv[proxy]: connection reset " +
            "token=abc123 https://example.com/private 94.140.14.14:443"
        assertEquals("error outbound/nokinv[proxy] 237ms connection reset", CoreLogStore.summarize(message, "error"))
        assertEquals("error outbound/nokinv 237ms connection reset",
            CoreLogStore.summarize(message.replace("[proxy]", "[unexpected-tag]"), "error"))
        assertNull(CoreLogStore.summarize(message, "off"))
        assertNull(CoreLogStore.summarize(message.replace("error", "info"), "error"))
        assertNull(CoreLogStore.summarize("${CoreLogStore.PREFIX}error unsupported raw input", "info"))
    }

    @Test fun connectionErrorsKeepOnlyTheFailureCategoryAndKnownTag() {
        val prefix = "${CoreLogStore.PREFIX}error "
        for (cause in listOf("missing IPv6 local address", "missing IPv4 local address",
            "network is unreachable", "no route to host", "cannot assign requested address", "no available network interface")) {
            val raw = "${prefix}endpoint/wireguard[youtube-ru]: connection to [2001:db8::1]:443: $cause token=secret"
            assertEquals("error endpoint/wireguard[youtube-ru] ${cause.lowercase()}", CoreLogStore.summarize(raw, "error"))
            assertNull(CoreLogStore.summarize(raw, "off"))
        }
        assertEquals("error router outbound not found", CoreLogStore.summarize(
            "${prefix}router: connection to example.com:443: outbound not found: private-tag", "error"))
    }

    @Test fun exportRollsTheBoundedTailIntoTwoFiles() {
        val settings = settings()
        val owner = store.attach(settings, {}, {})
        repeat(4_200) {
            store.append(owner, "${CoreLogStore.PREFIX}error [7 237ms] outbound/nokinv[proxy]: connection reset")
        }
        val attachments = requireNotNull(store.snapshot(settings, "token", "device", manual = true)).attachments
        assertEquals(listOf("core.log", "core.log.1"), attachments.map { it.filename })
        assertTrue(attachments.all { it.content.toByteArray(Charsets.UTF_8).size in 1..192 * 1024 })
    }

    @Test fun attachmentsKeepSeparateFilenamesInTheExistingLogsRequest() = runBlocking {
        val requests = mutableListOf<JSONObject>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("/v1/app/logs", request.url.encodedPath)
            val body = Buffer()
            requireNotNull(request.body).writeTo(body)
            requests += JSONObject(body.readUtf8())
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("{}".toResponseBody()).build()
        }.build()
        val api = BackendApiClient(http, "https://logs.example")
        api.uploadAppLogs("token", "device", "device-key", "Phone", "app")
        api.uploadAppLogs("token", "device", "device-key", "Phone", "app", attachments = listOf(
            AppLogAttachment("core.log", "recent\n"),
            AppLogAttachment("core.log.1", "previous\n"),
        ))

        assertFalse(requests.first().has("attachments"))
        val attachments = requests.last().getJSONArray("attachments")
        assertEquals(2, attachments.length())
        assertEquals("core.log", attachments.getJSONObject(0).getString("filename"))
        assertEquals("recent\n", attachments.getJSONObject(0).getString("content"))
        assertEquals("core.log.1", attachments.getJSONObject(1).getString("filename"))
        assertEquals("previous\n", attachments.getJSONObject(1).getString("content"))
    }

    private fun settings() = DefaultStoredSettingsFactory.create().copy(
        isAuthenticated = true,
        userProfile = UserProfile(backendUserId = "account"),
        backendDeviceId = "device",
        backendAccessToken = "token",
        advancedSettings = AdvancedSettings(connectionLogsEnabled = true, anonymousLogsEnabled = true),
    )
}
