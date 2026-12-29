package com.noki.vpn.vpn

import android.content.Context
import android.os.SystemClock
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.noki.vpn.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.util.UUID
import java.util.concurrent.TimeUnit

data class YoutubeConnectionConfig(val wireguard: BackendRuWireGuardConfig, val privateKey: ByteArray)

/** Owns only the additional admission; AppVpnService keeps the single runtime and TUN. */
internal class YoutubeConnection(
    private val context: Context,
    private val scope: CoroutineScope,
    private val repository: SettingsRepository,
    private val api: () -> BackendApiClient,
    private val onConfigurationChanged: () -> Unit,
    private val measureNodes: suspend (List<VpnServer>) -> Map<String, Int> = { nodes ->
        ClientLatencySampler.startup(context).measureNodes(nodes, { it.id }, { it.probeHost }, { it.probePort }, { it.probeIp })
    },
    private val probeConnection: suspend (YoutubeConnectionConfig, Boolean) -> Boolean? = { _, _ -> null },
    private val repairConnection: suspend (YoutubeConnectionConfig) -> Unit = {},
    private val stalledTransports: () -> Int = { 0 },
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    @Volatile private var configuration: YoutubeConnectionConfig? = null
    @Volatile private var validUntil = 0L
    @Volatile private var target: String? = null
    private var job: Job? = null
    private var expiry: Job? = null
    private var wakeup: Channel<Unit>? = null
    private var renewAtMillis = Long.MAX_VALUE
    private var readyRuntime: CompletableDeferred<Unit>? = null
    @Volatile private var sequence = 0L
    @Volatile private var networkRevision = 0L
    private var underlaySignature: String? = null
    private var underlayLossRevision = 0L

    fun configFor(settings: StoredSettings): YoutubeConnectionConfig? =
        targetFor(settings)?.let { requested ->
            configuration.takeIf { target == requested && validUntil > nowMillis() }
        }

    @Synchronized fun start(settings: StoredSettings, runtimeReady: Boolean = true) {
        val next = targetFor(settings)
        if (next == target && job?.isActive == true) {
            if (runtimeReady) readyRuntime?.complete(Unit)
            return
        }
        val hadConfiguration = configuration != null
        stop()
        if (hadConfiguration) onConfigurationChanged()
        if (next == null) return
        target = next
        val owner = sequence
        val runtime = CompletableDeferred<Unit>()
        if (runtimeReady) runtime.complete(Unit)
        readyRuntime = runtime
        val signal = Channel<Unit>(Channel.CONFLATED)
        wakeup = signal
        job = scope.launch {
            try {
                run(owner, next, runtime, signal)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                publish(owner, null)
                runCatching { repository.recordAppLog("vpn", level = "error", message = "youtube_prepare_failed",
                    errorType = error.javaClass.simpleName) }
            }
        }
    }

    @Synchronized fun resumeIfDue() {
        if (nowMillis() >= renewAtMillis) wakeup?.trySend(Unit)
    }

    // Admission can outlive a whole core replacement. A loss followed by the
    // same Android Network is a new path too, unlike a DNS-only metadata edit.
    @Synchronized fun observeUnderlay(signature: String?, lossRevision: Long) {
        if (lossRevision < underlayLossRevision ||
            (signature == underlaySignature && lossRevision == underlayLossRevision)) return
        underlaySignature = signature
        underlayLossRevision = lossRevision
        networkRevision++
        if (signature != null) wakeup?.trySend(Unit)
    }

    @Synchronized fun onNetworkRebound() {
        networkRevision++
        wakeup?.trySend(Unit)
    }

    @Synchronized fun stop() {
        sequence++
        target = null
        job?.cancel()
        job = null
        readyRuntime = null
        wakeup = null
        renewAtMillis = Long.MAX_VALUE
        expiry?.cancel()
        expiry = null
        configuration = null
        validUntil = 0L
    }

    @Synchronized private fun publish(owner: Long, value: YoutubeConnectionConfig?, expiresAt: Long = 0L) {
        if (owner != sequence) return
        val changed = !sameConfiguration(configuration, value)
        configuration = value
        validUntil = expiresAt
        expiry?.cancel()
        expiry = value?.let {
            scope.launch {
                delay((expiresAt - nowMillis()).coerceAtLeast(0))
                // A cancelled expiry may already be waiting for this monitor when the lease renews.
                synchronized(this@YoutubeConnection) {
                    if (validUntil == expiresAt) publish(owner, null)
                }
            }
        }
        if (changed) onConfigurationChanged()
    }

    private suspend fun run(owner: Long, expectedTarget: String, runtime: Deferred<Unit>, signal: Channel<Unit>) {
        var grant: BackendYoutubeAccess? = null
        var admissionStartedAt = SystemClock.elapsedRealtime()
        val pair = WireGuardKeyStore.android(context).getOrCreate()
        try {
            val publicKey = pair.publicKeyBase64()
            var keyId: String? = null
            var pendingPolls = 0
            var requestId = UUID.randomUUID().toString()
            var transientFailures = 0
            var selectionSamples: List<RuRelayRttSample>? = null
            var pendingRetryAt = 0L
            var identityRecreations = 0
            val failedNodes = linkedSetOf<String>()
            var failoverRequestId: String? = null
            var createRequestRevision: Long? = null
            var grantRevision: Long? = null
            var selectionRevision = networkRevision

            // Exclusions and measured RTTs belong to one physical path. If a create POST
            // may already have committed, preserve its exact idempotency key and payload until
            // the response is reconciled; otherwise old underlay failures must not bias selection.
            fun refreshSelectionRevision() {
                val revision = networkRevision
                if (revision != selectionRevision && createRequestRevision == null) {
                    selectionRevision = revision
                    selectionSamples = null
                    failedNodes.clear()
                }
            }

            fun resetAdmission() {
                admissionStartedAt = SystemClock.elapsedRealtime()
                publish(owner, null)
                grant = null
                selectionSamples = null
                pendingRetryAt = 0L
                pendingPolls = 0
                requestId = UUID.randomUUID().toString()
                transientFailures = 0
                failedNodes.clear()
                failoverRequestId = null
                createRequestRevision = null
                grantRevision = null
                selectionRevision = networkRevision
            }
            suspend fun requestAlternative(nodeId: String): BackendYoutubeAccess? {
                refreshSelectionRevision()
                if (failedNodes.size >= 8 && nodeId !in failedNodes) return null
                failedNodes.add(nodeId)
                val replacementId = failoverRequestId ?: UUID.randomUUID().toString().also {
                    failoverRequestId = it
                    createRequestRevision = networkRevision
                }
                val requestedRevision = checkNotNull(createRequestRevision)
                // Only the backend knows which other nodes are eligible now, even after a single-node startup.
                return try {
                    authorized { client, token, current ->
                        check(targetFor(current) == expectedTarget) { "youtube_selection_changed" }
                        client.createYoutubeAccess(token, replacementId, current.backendDeviceId,
                            current.backendDeviceKey, checkNotNull(keyId), selectionSamples.orEmpty(), failedNodes.toList())
                    }.also {
                        grantRevision = requestedRevision
                        failoverRequestId = null
                        createRequestRevision = null
                        refreshSelectionRevision()
                    }
                } catch (error: BackendException) {
                    if (error.statusCode != 409 || error.message != "youtube_no_alternative") throw error
                    failoverRequestId = null
                    createRequestRevision = null
                    refreshSelectionRevision()
                    null
                }
            }
            fun sampleStalls(): Int {
                val flags = stalledTransports()
                if (flags and MEDIA_CLOSED != 0) {
                    repository.recordAppLog("vpn", level = "warn", message = "youtube_media_no_first_reply_closed")
                }
                return flags and (STALLED_TCP or STALLED_UDP)
            }
            var peerRetryMillis = 0L
            suspend fun checkPeer(config: YoutubeConnectionConfig, nodeId: String?, transport: Int): BackendYoutubeAccess? {
                val revision = networkRevision
                fun stillRelevant() = owner == sequence && revision == networkRevision &&
                    configuration === config && validUntil > nowMillis() &&
                    (transport == 0 || sampleStalls() and transport != 0)
                val quic = transport == STALLED_UDP
                var probe = probeConnection(config, quic)
                if (probe == false) {
                    delay(300)
                    if (!stillRelevant()) return null
                    probe = probeConnection(config, quic)
                }
                if (probe == null || !stillRelevant()) return null
                if (probe) {
                    if (!quic) peerRetryMillis = 0L
                    // A reachable redirector does not imply a reply on the stalled application flow.
                    if (transport != 0) {
                        repository.recordAppLog("vpn", level = "warn", message =
                            if (quic) "youtube_udp_stalled_probe_ok" else "youtube_tcp_stalled_probe_ok")
                        return null
                    }
                    failedNodes.clear()
                    failoverRequestId = null
                    return null
                }
                if (configFor(repository.load()) !== config) return null

                repository.recordAppLog("vpn", level = "warn", message = when (transport) {
                    STALLED_UDP -> "youtube_quic_stall_confirmed"
                    STALLED_TCP -> "youtube_tcp_stall_confirmed"
                    else -> "youtube_health_probe_failed_twice"
                })
                try {
                    if (nodeId != null) requestAlternative(nodeId)?.let { return it }
                    failedNodes.clear()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: BackendException) {
                    if (!BackendRetryPolicy.isTransient(error)) throw error
                    if (stillRelevant()) repairConnection(config)
                    throw error
                }
                if (stillRelevant()) {
                    repairConnection(config)
                    peerRetryMillis = if (peerRetryMillis == 0L) 5_000L else minOf(60_000L, peerRetryMillis * 3)
                }
                return null
            }

            admission@ while (currentCoroutineContext().isActive && owner == sequence) {
                try {
                    val settings = repository.load()
                    check(targetFor(settings) == expectedTarget) { "youtube_selection_changed" }
                    if (grant?.let { it.expiresAtEpochMillis <= nowMillis() } == true) {
                        resetAdmission()
                    }
                    val previous = grant
                    refreshSelectionRevision()
                    val responseRevision = networkRevision
                    val reconcilingGrant = failoverRequestId == null && grantRevision?.let { it != responseRevision } == true
                    // A lost POST may have revoked a ready grant too. Recover it before polling or renewing.
                    val pendingDue = previous?.status == "pending" && pendingRetryAt != 0L &&
                        SystemClock.elapsedRealtime() >= pendingRetryAt
                    val replacement = if (!reconcilingGrant && previous?.nodeId != null &&
                        (failoverRequestId != null || pendingDue)) {
                        requestAlternative(previous.nodeId).also {
                            // After a full pass the next attempt may use a recovered node.
                            // Keep exclusions and the request ID on a lost response (exception).
                            if (it == null) failedNodes.clear()
                            pendingRetryAt = if (it == null) SystemClock.elapsedRealtime() + 60_000L else 0L
                        }
                    } else null
                    val response = replacement ?: authorized { client, token, current ->
                        check(targetFor(current) == expectedTarget) { "youtube_selection_changed" }
                        if (previous == null) {
                            if (selectionSamples == null) {
                                val sampleRevision = networkRevision
                                val nodes = try { client.youtubeNodes(token, current.backendDeviceId, current.backendDeviceKey) }
                                    catch (error: BackendException) { if (error.statusCode == 404) emptyList() else throw error }
                                val samples = if (nodes.size > 1) measureNodes(nodes) else emptyMap()
                                selectionSamples = if (sampleRevision == networkRevision) {
                                    nodes.distinctBy { it.id }.mapNotNull { node ->
                                        samples[node.id]?.takeIf { it in 1..3000 }?.let { RuRelayRttSample(node.id, it) }
                                    }.take(64)
                                } else emptyList()
                            }
                            val user = current.userProfile.backendUserId
                            val device = current.backendDeviceId
                            suspend fun register(): String =
                                client.getOrRegisterRuWireGuardKeyId(
                                    repository, token, user, device, current.backendDeviceKey, publicKey)
                            suspend fun create(id: String): BackendYoutubeAccess {
                                // A retry after a lost response must replay the same RTTs and ID,
                                // then poll that grant if its first POST used another network.
                                if (createRequestRevision == null) createRequestRevision = responseRevision
                                return client.createYoutubeAccess(token, requestId, device,
                                    current.backendDeviceKey, id, selectionSamples.orEmpty()).also {
                                    grantRevision = createRequestRevision
                                    createRequestRevision = null
                                    refreshSelectionRevision()
                                }
                            }
                            val registered = keyId ?: repository.readRuWireGuardKeyId(user, device, publicKey)
                            keyId = registered ?: register()
                            try {
                                create(checkNotNull(keyId))
                            } catch (error: BackendException) {
                                if (registered == null || error.statusCode != 403 ||
                                    error.message != "youtube_wireguard_key_unavailable") throw error
                                repository.clearRuWireGuardKeyId(user, device, publicKey, registered)
                                keyId = null
                                keyId = register()
                                create(checkNotNull(keyId))
                            }
                        } else if (reconcilingGrant) {
                            // The old lease may already have been revoked by the POST. Keep the
                            // returned grant identity, but poll it using the current physical path
                            // before exposing an admission selected on the previous network.
                            client.pollYoutubeAccess(token, current.backendDeviceId, current.backendDeviceKey, previous.grantId)
                        } else if (previous.status == "ready") {
                            client.renewYoutubeAccess(token, current.backendDeviceId, current.backendDeviceKey, previous)
                        } else {
                            client.pollYoutubeAccess(token, current.backendDeviceId, current.backendDeviceKey, previous.grantId)
                        }
                    }
                    if (replacement == null && previous != null) require(response.grantId == previous.grantId && response.mode == previous.mode &&
                        (previous.nodeId == null || response.nodeId == previous.nodeId) &&
                        response.revokeToken == previous.revokeToken &&
                        response.generation in previous.generation..(previous.generation + 1)) {
                        "youtube_access_identity_changed"
                    }
                    grant = response
                    if (replacement != null) publish(owner, null)
                    // A poll or renewal verifies the identity on the path used by that request.
                    // A POST keeps the revision of its *first* attempt even after retries.
                    if (previous != null && replacement == null) grantRevision = responseRevision
                    if (response.status != "blocked" && grantRevision != networkRevision) {
                        // Never discard a committed admission: the next iteration reconciles
                        // this exact grant, and stop() will revoke it if the session ends meanwhile.
                        publish(owner, null)
                        continue@admission
                    }
                    transientFailures = 0
                    val current = repository.load()
                    check(targetFor(current) == expectedTarget) { "youtube_selection_changed" }
                    if (response.status == "blocked") {
                        if (needsFreshAdmission(response, nowMillis())) {
                            resetAdmission()
                            delay(2_000)
                            continue
                        }
                        publish(owner, null)
                        synchronized(this@YoutubeConnection) {
                            if (owner == sequence) renewAtMillis = response.expiresAtEpochMillis
                        }
                        // A blocked grant is not usable. Wait for its expiry, then perform a new
                        // authorized admission; a network change is not permission to bypass it.
                        while (nowMillis() < response.expiresAtEpochMillis && owner == sequence) {
                            val remaining = response.expiresAtEpochMillis - nowMillis()
                            withTimeoutOrNull(minOf(remaining, 30_000L)) { signal.receive() }
                        }
                        resetAdmission()
                        delay(2_000)
                        continue@admission
                    }
                    if (response.status == "ready") {
                        pendingRetryAt = 0L
                        pendingPolls = 0
                        val config = runtimeConfig(response, checkNotNull(keyId), pair.privateKey)
                        val accepted = synchronized(this@YoutubeConnection) {
                            if (owner != sequence || grantRevision != networkRevision) {
                                false
                            } else {
                                publish(owner, config, response.expiresAtEpochMillis)
                                grantRevision = null
                                true
                            }
                        }
                        if (!accepted) {
                            publish(owner, null)
                            continue@admission
                        }
                        if (admissionStartedAt >= 0L) {
                            repository.recordAppLog("vpn", message = "youtube_admission_ready",
                                details = "elapsed_ms=${SystemClock.elapsedRealtime() - admissionStartedAt}")
                            admissionStartedAt = -1L
                        }
                        val now = nowMillis()
                        val renewAt = now + renewDelayMillis(response.expiresAtEpochMillis, now)
                        synchronized(this@YoutubeConnection) {
                            if (owner == sequence) renewAtMillis = renewAt
                        }
                        val nodeId = response.nodeId
                        withTimeoutOrNull(renewAt - now) { runtime.await() }
                        var nextHealth = 0L
                        var nextUdp = 0L
                        var nextTcp = 0L
                        // Only sample application counters on each tick. No periodic UDP traffic while idle.
                        while (nowMillis() < renewAt && owner == sequence) {
                            val tick = nowMillis()
                            val stalled = if (runtime.isCompleted) sampleStalls() else 0
                            val transport = when {
                                stalled and STALLED_UDP != 0 && tick >= nextUdp -> STALLED_UDP
                                stalled and STALLED_TCP != 0 && tick >= nextTcp -> STALLED_TCP
                                else -> 0
                            }
                            if (runtime.isCompleted && (transport != 0 || tick >= nextHealth)) {
                                val alternative = checkPeer(config, nodeId, transport)
                                if (alternative != null) {
                                    grant = alternative
                                    publish(owner, null)
                                    continue@admission
                                }
                                val checkedAt = nowMillis()
                                if (peerRetryMillis > 0) nextHealth = checkedAt + peerRetryMillis
                                else if (transport != STALLED_UDP) nextHealth = checkedAt + 75_000
                                if (transport == STALLED_UDP) nextUdp = checkedAt + 15_000
                                if (transport == STALLED_TCP) nextTcp = checkedAt + 15_000
                            }
                            val wait = minOf(2_000L, renewAt - nowMillis())
                            if (withTimeoutOrNull(wait) { signal.receive() } != null) nextHealth = 0
                        }
                    } else {
                        // Pending renewals also need a deadline independent of the ten-minute lease.
                        if (response.nodeId != null && pendingRetryAt == 0L) {
                            pendingRetryAt = SystemClock.elapsedRealtime() + 12_000L
                        }
                        if (replacement != null) pendingPolls = 0
                        val wait = pendingPollDelayMillis(pendingPolls++)
                        delay(if (pendingRetryAt == 0L) wait else minOf(wait, pendingRetryAt - SystemClock.elapsedRealtime()))
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (error is BackendException && error.statusCode == 409 &&
                        error.message in setOf("youtube_grant_closed", "youtube_generation_stale") && grant?.status == "ready") {
                        // The server can close a lease before our local expiry timer fires.
                        resetAdmission()
                        delay(2_000)
                        continue
                    }
                    if (error is BackendException && error.statusCode == 409 &&
                        error.message == "youtube_wireguard_identity_changed" && grant != null) {
                        publish(owner, null)
                        if (identityRecreations >= 2) {
                            repository.recordAppLog("vpn", level = "error", message = "youtube_endpoint_changed_limit",
                                errorType = "youtube_wireguard_identity_changed")
                            awaitCancellation()
                        }
                        val previous = checkNotNull(grant)
                        // Keep the old grant for stop() cleanup until DELETE is acknowledged.
                        // Resolve the underlay again on every attempt, including after a rebound.
                        var failures = 0
                        while (owner == sequence && !revokeYoutubeGrant(api(), previous.grantId, previous.revokeToken)) {
                            if (failures == 0) {
                                repository.recordAppLog("vpn", level = "warn", message = "youtube_endpoint_change_revoke_failed",
                                    errorType = "youtube_wireguard_identity_changed")
                            }
                            withTimeoutOrNull(transientRetryDelayMillis(failures++)) { signal.receive() }
                        }
                        if (owner != sequence) return
                        currentCoroutineContext().ensureActive()
                        identityRecreations++
                        resetAdmission()
                        continue
                    }
                    if (!BackendRetryPolicy.isTransient(error)) {
                        publish(owner, null)
                        repository.recordAppLog("vpn", level = "error", message = "youtube_access_blocked",
                            errorType = error.javaClass.simpleName)
                        awaitCancellation()
                    }
                    val retry = transientRetryDelayMillis(transientFailures)
                    val remaining = grant?.let { it.expiresAtEpochMillis - nowMillis() }
                    withTimeoutOrNull(minOf(retry, remaining ?: retry)) { signal.receive() }
                    transientFailures = (transientFailures + 1).coerceAtMost(4)
                }
            }
        } finally {
            publish(owner, null)
            pair.privateKey.fill(0)
            grant?.let { last -> withContext(NonCancellable) {
                if (!revokeYoutubeGrant(api(), last.grantId, last.revokeToken) &&
                    last.expiresAtEpochMillis > nowMillis()) {
                    runCatching { PendingYoutubeRevokeWorker.enqueue(context, last) }.onFailure {
                        repository.recordAppLog("vpn", level = "error", message = "youtube_revoke_enqueue_failed",
                            errorType = it.javaClass.simpleName)
                    }
                }
            } }
        }
    }

    private suspend fun <T> authorized(action: suspend (BackendApiClient, String, StoredSettings) -> T): T {
        val client = api()
        var current = repository.load()
        try {
            return action(client, checkNotNull(current.backendAccessToken), current)
        } catch (error: BackendException) {
            if (error.statusCode != 401) throw error
            checkNotNull(AuthTokenRefresher(repository, client,
                onRevocationPending = { PendingLogoutRevocationWorker.enqueue(context) }).refreshStoredTokens()) {
                "auth_required"
            }
            current = repository.load()
            return action(client, checkNotNull(current.backendAccessToken), current)
        }
    }

    companion object {
        private const val STALLED_TCP = 1
        private const val STALLED_UDP = 2
        private const val MEDIA_CLOSED = 4
        internal fun pendingPollDelayMillis(attempt: Int) = when (attempt) {
            0 -> 350L
            1 -> 750L
            2 -> 1_250L
            else -> 2_000L
        }
        internal fun targetFor(settings: StoredSettings): String? {
            if (!settings.isAuthenticated || settings.userProfile.isFreePlan ||
                !settings.advancedSettings.youtubeNoAdsEnabled || settings.backendDeviceId.isBlank()) return null
            return listOf(settings.userProfile.backendUserId, settings.backendDeviceId, settings.backendDeviceKey).joinToString("|")
        }

        internal fun transientRetryDelayMillis(failures: Int): Long =
            (2_000L shl failures.coerceIn(0, 4)).coerceAtMost(30_000L)

        internal fun needsFreshAdmission(grant: BackendYoutubeAccess, now: Long): Boolean =
            grant.status == "blocked" && grant.expiresAtEpochMillis <= now

        internal fun renewDelayMillis(expiresAt: Long, now: Long): Long =
            ((expiresAt - now).coerceAtLeast(0L) * 2 / 3).coerceIn(1L, 300_000L)

        internal fun sameConfiguration(previous: YoutubeConnectionConfig?, next: YoutubeConnectionConfig?): Boolean =
            previous?.wireguard == next?.wireguard

        internal fun runtimeConfig(grant: BackendYoutubeAccess, keyId: String, privateKey: ByteArray): YoutubeConnectionConfig {
            require(grant.status == "ready" && grant.mode == "wireguard") { "youtube_access_not_ready" }
            require(grant.publicKeyId == keyId) { "youtube_access_key_mismatch" }
            return YoutubeConnectionConfig(checkNotNull(grant.wireguard), privateKey)
        }
    }
}

private suspend fun revokeYoutubeGrant(api: BackendApiClient, id: String, token: String): Boolean =
    withTimeoutOrNull(6_000) {
        try { api.revokeYoutubeAccess(id, token); true }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (error: BackendException) { error.statusCode == 404 }
        catch (_: Exception) { false }
    } == true

class PendingYoutubeRevokeWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (inputData.getLong("expires", 0) <= System.currentTimeMillis()) return Result.success()
        val id = inputData.getString("grant") ?: return Result.failure()
        val token = inputData.getString("token")?.let(SettingsCipher()::decrypt) ?: return Result.retry()
        val physical = AndroidUnderlyingNetworkSource(applicationContext).currentObservation().candidate?.network
            ?: return Result.retry()
        return if (revokeYoutubeGrant(BackendApiClient().onNetwork(physical), id, token)) Result.success() else Result.retry()
    }

    companion object {
        internal fun enqueue(context: Context, grant: BackendYoutubeAccess) {
            val request = OneTimeWorkRequestBuilder<PendingYoutubeRevokeWorker>()
                .setInputData(workDataOf("grant" to grant.grantId, "expires" to grant.expiresAtEpochMillis,
                    "token" to SettingsCipher().encrypt(grant.revokeToken)))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueue(request)
        }
    }
}
