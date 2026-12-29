package com.noki.vpn.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EndpointHealthEventsConcurrencyTest {
    @Test
    fun startupBatchIsStoredOnceBeforeUploadAndRespectsChangesOfConsent() = runBlocking {
        val store = InMemoryEndpointHealthEventStore()
        var writes = 0
        store.onQueueUpdated = { writes++ }
        val original = settings("token")
        var current = original
        val reporter = EndpointHealthEventReporter(store, upload = { _, _ -> error("unexpected upload") },
            loadSettings = { current })
        val batch = listOf(event("first"), event("second"))
        reporter.enqueue(original, batch)
        assertEquals(1, writes)
        assertEquals(batch, store.loadEndpointHealthEventQueue())
        current = current.copy(advancedSettings = current.advancedSettings.copy(anonymousLogsEnabled = false))
        reporter.flush(original)
        assertTrue(store.loadEndpointHealthEventQueue().isEmpty())
    }

    @Test
    fun invalidHealthAcknowledgementKeepsTheOriginalBatch() = runBlocking {
        val store = InMemoryEndpointHealthEventStore()
        val queued = listOf(event("queued"))
        store.saveEndpointHealthEventQueue(queued)
        val reporter = EndpointHealthEventReporter(store, upload = { _, _ ->
            throw org.json.JSONException("invalid acknowledgement")
        })
        reporter.flush(settings("token"))
        assertEquals(queued, store.loadEndpointHealthEventQueue())
    }

    @Test
    fun unavailableSettingsKeepQueuedEventsForTheirOriginalSession() = runBlocking {
        val store = InMemoryEndpointHealthEventStore()
        val original = settings("first-token")
        val replacement = settings("second-token")
        var current: StoredSettings? = null
        val queued = listOf(event("queued"))
        store.saveEndpointHealthEventQueue(queued)
        val sent = mutableListOf<Pair<String, List<EndpointHealthEvent>>>()
        val reporter = EndpointHealthEventReporter(store, upload = { token, batch -> sent += token to batch },
            loadSettings = { current ?: throw SettingsUnavailableException(SettingsUnavailableException.Reason.UNAVAILABLE) })
        reporter.recordEvent(original, event("stale"))
        reporter.recordHeartbeatIfDue(original, "endpoint", EndpointRankingPolicy.NetworkKind.WIFI, null)
        reporter.flush(original)
        assertEquals(0L, store.loadEndpointHealthLastHeartbeatAtMillis())
        current = replacement
        reporter.flush(original)
        assertTrue(sent.isEmpty())
        assertEquals(queued, store.loadEndpointHealthEventQueue())
        current = original
        reporter.flush(original)
        assertEquals(listOf("first-token" to queued), sent)
        assertTrue(store.loadEndpointHealthEventQueue().isEmpty())
    }

    @Test
    fun unavailableSettingsAtAcknowledgementCannotEraseReplacementEvents() = runBlocking {
        val store = InMemoryEndpointHealthEventStore()
        val original = settings("first-token")
        var available = true
        val queued = listOf(event("same"))
        store.saveEndpointHealthEventQueue(queued)
        val reporter = EndpointHealthEventReporter(store, upload = { _, _ ->
            available = false
            store.saveEndpointHealthEventQueue(queued)
        }, loadSettings = {
            if (!available) throw SettingsUnavailableException(SettingsUnavailableException.Reason.UNAVAILABLE)
            original
        })
        reporter.flush(original)
        assertFalse(available)
        assertEquals(queued, store.loadEndpointHealthEventQueue())
    }

    @Test
    fun `a rejected token cannot flood health uploads across reporters while waiting for refresh`() = runBlocking {
        val store = InMemoryEndpointHealthEventStore()
        val attempts = mutableListOf<String>()
        fun reporter() = EndpointHealthEventReporter(store, upload = { token, _ ->
            attempts += token
            if (token == "expired") throw BackendException("unauthorized", 401)
        })
        repeat(12) { reporter().recordEvent(settings("expired"), event("test$it")) }
        assertEquals(listOf("expired"), attempts)
        assertEquals(12, store.loadEndpointHealthEventQueue().size)
        reporter().flush(settings("refreshed"))
        assertEquals(listOf("expired", "refreshed"), attempts)
        assertTrue(store.loadEndpointHealthEventQueue().isEmpty())
    }

    @Test
    fun `waiting flush rechecks consent and auth session after acquiring mutex`() = runBlocking {
        for (changeAccount in listOf(false, true)) {
            val store = InMemoryEndpointHealthEventStore()
            val original = settings("old-token")
            var current = original
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var uploads = 0
            val reporter = EndpointHealthEventReporter(
                store, upload = { _, _ -> uploads++; entered.complete(Unit); withTimeout(5_000L) { release.await() } },
                loadSettings = { current },
            )
            store.saveEndpointHealthEventQueue(listOf(event("old")))
            val first = async { reporter.flush(original) }
            withTimeout(5_000L) { entered.await() }
            val waiting = async { reporter.flush(original) }
            yield()
            current = if (changeAccount) settings("new-token") else original.copy(
                advancedSettings = original.advancedSettings.copy(anonymousLogsEnabled = false),
            )
            store.saveEndpointHealthEventQueue(listOf(event("replacement")))
            release.complete(Unit)
            withTimeout(5_000L) { first.await() }
            withTimeout(5_000L) { waiting.await() }
            reporter.recordEvent(original, event("stale"))
            assertEquals(1, uploads)
            assertEquals(if (changeAccount) listOf(event("replacement")) else emptyList(), store.loadEndpointHealthEventQueue())
        }
    }

    @Test
    fun `local logging without automatic consent never uploads or queues telemetry`() = runBlocking {
        val store = InMemoryEndpointHealthEventStore()
        val enabled = settings("token")
        val disabled = enabled.copy(advancedSettings = enabled.advancedSettings.copy(anonymousLogsEnabled = false))
        val reporter = EndpointHealthEventReporter(store, upload = { _, _ -> error("upload without consent") })
        store.saveEndpointHealthEventQueue(listOf(event("persisted")))
        reporter.flush(disabled)
        reporter.recordEvent(disabled, event("new"))
        reporter.recordHeartbeatIfDue(disabled, "heartbeat", EndpointRankingPolicy.NetworkKind.WIFI, null)
        assertEquals(emptyList<EndpointHealthEvent>(), store.loadEndpointHealthEventQueue())
        assertTrue(AppDiagnosticLogPolicy.shouldStoreAppLog(disabled.advancedSettings))
    }

    @Test
    fun `automatic upload preference alone does not enable health logging`() {
        val automaticOnly = AdvancedSettings(
            connectionLogsEnabled = false,
            errorLogsEnabled = false,
            anonymousLogsEnabled = true,
        )

        assertFalse(AppDiagnosticLogPolicy.shouldUploadAutomatically(automaticOnly))
        assertTrue(
            AppDiagnosticLogPolicy.shouldUploadAutomatically(
                automaticOnly.copy(connectionLogsEnabled = true),
            ),
        )
    }

    @Test
    fun `RU and multihop do not append ordinary endpoint events or heartbeats`() = runBlocking {
        val direct = settings("token")
        for (advanced in listOf(
            direct.advancedSettings.copy(ruRelayEnabled = true),
            direct.advancedSettings.copy(multiHop = direct.advancedSettings.multiHop.copy(enabled = true)),
        )) {
            val store = InMemoryEndpointHealthEventStore()
            val current = direct.copy(advancedSettings = advanced)
            var uploads = 0
            val reporter = EndpointHealthEventReporter(
                store, upload = { _, _ -> uploads++ }, loadSettings = { current },
            )

            reporter.recordEvent(current, event("new"))
            reporter.recordEvent(direct, event("stale-direct"))
            reporter.recordHeartbeatIfDue(current, "heartbeat", EndpointRankingPolicy.NetworkKind.WIFI, null)
            reporter.recordHeartbeatIfDue(direct, "stale-heartbeat", EndpointRankingPolicy.NetworkKind.WIFI, null)

            assertEquals(0, uploads)
            assertEquals(emptyList<EndpointHealthEvent>(), store.loadEndpointHealthEventQueue())
            assertEquals(0L, store.loadEndpointHealthLastHeartbeatAtMillis())
        }
    }

    @Test
    fun `concurrent flushes do not upload the same identical batch`() = runBlocking {
        val store = InMemoryEndpointHealthEventStore()
        val firstUploadStarted = CompletableDeferred<Unit>()
        val resumeFirstUpload = CompletableDeferred<Unit>()
        val secondUploadStarted = CompletableDeferred<Unit>()
        val batch = List(EndpointHealthEvents.MAX_BATCH_SIZE) { event("same") }
        val settings = settings(token = "token")
        val firstReporter = EndpointHealthEventReporter(
            store = store,
            upload = { _, events ->
                assertEquals(batch, events)
                firstUploadStarted.complete(Unit)
                withTimeout(5_000L) { resumeFirstUpload.await() }
            },
        )
        val secondReporter = EndpointHealthEventReporter(
            store = store,
            upload = { _, events ->
                assertEquals(batch, events)
                secondUploadStarted.complete(Unit)
            },
        )

        store.saveEndpointHealthEventQueue(batch + batch)
        val firstFlush = async { firstReporter.flush(settings) }
        withTimeout(5_000L) { firstUploadStarted.await() }
        val secondFlush = async { secondReporter.flush(settings) }
        yield()

        assertFalse("second flush must wait for the first acknowledgement", secondUploadStarted.isCompleted)
        resumeFirstUpload.complete(Unit)
        withTimeout(5_000L) { firstFlush.await() }
        withTimeout(5_000L) { secondFlush.await() }

        assertTrue(secondUploadStarted.isCompleted)
        assertEquals(emptyList<EndpointHealthEvent>(), store.loadEndpointHealthEventQueue())
    }

    @Test
    fun `successful flush retains event appended during upload`() = runBlocking {
        val store = InMemoryEndpointHealthEventStore()
        val uploadStarted = CompletableDeferred<Unit>()
        val resumeUpload = CompletableDeferred<Unit>()
        val first = event("first")
        val second = event("second")
        val appendApplied = CompletableDeferred<Unit>()
        store.onQueueUpdated = { queue ->
            if (queue == listOf(first, second)) appendApplied.complete(Unit)
        }
        val flushReporter = EndpointHealthEventReporter(
            store = store,
            upload = { _, events ->
                assertEquals(listOf(first), events)
                uploadStarted.complete(Unit)
                withTimeout(5_000L) { resumeUpload.await() }
            },
        )
        val appendReporter = EndpointHealthEventReporter(store = store, upload = { _, _ -> })
        val uploadSettings = settings(token = "token")

        store.saveEndpointHealthEventQueue(listOf(first))
        val flush = async { flushReporter.flush(uploadSettings) }
        withTimeout(5_000L) { uploadStarted.await() }
        val append = async { appendReporter.recordEvent(settings(token = null), second) }
        withTimeout(5_000L) { appendApplied.await() }
        resumeUpload.complete(Unit)
        withTimeout(5_000L) { flush.await() }
        withTimeout(5_000L) { append.await() }

        assertEquals(listOf(second), store.loadEndpointHealthEventQueue())
    }

    private fun settings(token: String?): StoredSettings =
        DefaultStoredSettingsFactory.create().let { defaults ->
            defaults.copy(
                backendAccessToken = token,
                advancedSettings = defaults.advancedSettings.copy(
                    ruRelayEnabled = false,
                    multiHop = defaults.advancedSettings.multiHop.copy(enabled = false),
                ),
            )
        }

    private fun event(code: String) = EndpointHealthEvent(
        endpointCode = code,
        networkKind = EndpointRankingPolicy.NetworkKind.WIFI,
        eventType = EndpointHealthEventType.ACTIVE_PROBE_SUCCESS,
        success = true,
        slow = false,
        scoreBucket = EndpointScoreBucket.GOOD,
    )
}

private class InMemoryEndpointHealthEventStore : EndpointHealthEventStore {
    private val lock = Any()
    private var queue = emptyList<EndpointHealthEvent>()
    private var lastHeartbeatAtMillis = 0L
    var onQueueUpdated: ((List<EndpointHealthEvent>) -> Unit)? = null

    override fun loadEndpointHealthEventQueue(): List<EndpointHealthEvent> = synchronized(lock) { queue }

    override fun saveEndpointHealthEventQueue(events: List<EndpointHealthEvent>) {
        val updated = synchronized(lock) {
            queue = events
            queue
        }
        onQueueUpdated?.invoke(updated)
    }

    override fun updateEndpointHealthEventQueue(
        transform: (List<EndpointHealthEvent>) -> List<EndpointHealthEvent>,
    ) {
        val updated = synchronized(lock) {
            queue = transform(queue)
            queue
        }
        onQueueUpdated?.invoke(updated)
    }

    override fun loadEndpointHealthLastHeartbeatAtMillis(): Long = synchronized(lock) { lastHeartbeatAtMillis }

    override fun saveEndpointHealthLastHeartbeatAtMillis(value: Long) {
        synchronized(lock) {
            lastHeartbeatAtMillis = value
        }
    }
}
