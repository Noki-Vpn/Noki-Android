package com.noki.vpn.vpn

import android.content.Context
import android.os.SystemClock
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.noki.vpn.data.AndroidDeviceInfo
import com.noki.vpn.data.BackendApiClient
import com.noki.vpn.data.BackendRuWireGuardSession
import com.noki.vpn.data.RuEntryCredential
import com.noki.vpn.data.RuWireGuardSessionJsonParser
import com.noki.vpn.data.DeviceIdentity
import com.noki.vpn.data.BackendException
import com.noki.vpn.data.AuthTokenRefresher
import com.noki.vpn.data.PendingRuWireGuardRevoke
import com.noki.vpn.data.ServerSelectionMode
import com.noki.vpn.data.SettingsRepository
import com.noki.vpn.data.StoredSettings
import com.noki.vpn.data.RuForeignNode
import com.noki.vpn.data.RecentRuRelayCatalog
import com.noki.vpn.data.WireGuardKeyStore
import com.noki.vpn.data.ClientLatencySampler
import com.noki.vpn.data.EndpointRankingPolicy
import com.noki.vpn.data.PinnedServerUnavailableException
import com.noki.vpn.data.clientLatencyTargetKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit

internal const val RU_ENTRY_PAIR_ATTEMPTS = 3

internal suspend fun BackendApiClient.getOrRegisterRuWireGuardKeyId(
    repository: SettingsRepository, token: String, userId: String, deviceId: String, deviceKey: String, publicKey: String,
    stillCurrent: () -> Boolean = { true },
): String = registerRuWireGuardKey(token, deviceId, deviceKey, publicKey,
    readCachedId = { repository.readRuWireGuardKeyId(userId, deviceId, publicKey) },
    saveRegisteredId = { repository.saveRuWireGuardKeyId(userId, deviceId, publicKey, it) },
    stillCurrent = stillCurrent,
).id

internal data class PreparedRuWireGuardConnection(
    val credential: RuEntryCredential,
    val privateKey: ByteArray,
    val exitNodes: List<RuForeignNode>,
    val enrolled: Boolean = false,
    val relayDualStackAvailable: Boolean = false,
    val standby: RecentRuRelayCatalog.Snapshot? = null,
    val catalogMs: Long = 0,
    val admissionMs: Long = 0,
) {
    fun supportsIpv6(exit: RuForeignNode) =
        relayDualStackAvailable && credential.wireguard.addressV6 != null && exit.ipv6EgressAvailable
}

/** Enroll the device at the selected RU entry. The running tunnel selects the exit. */
internal class RuWireGuardConnectionCoordinator(
    private val context: Context,
    private val repository: SettingsRepository,
    private val api: BackendApiClient,
    private val sampler: ClientLatencySampler = ClientLatencySampler.startup(context),
    private val challengeSigner: (String) -> String = DeviceIdentity::signChallenge,
    private val random: () -> Double = { kotlin.random.Random.nextDouble() },
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    companion object {
        // Only demote a failed path after another relay succeeds on this same network.
        // Never blacklist the sole candidate or persist network identifiers on disk.
        private const val BACKOFF_MS = 120_000L
        private var lastFailure: Triple<String, String, Long>? = null

        @Synchronized
        fun recordFallback(network: String, failedRelay: String, now: Long) {
            if (network.isNotBlank() && network != "none") lastFailure = Triple(network, failedRelay, now)
        }

        @Synchronized
        fun deprioritizedRelay(network: String?, now: Long): String? {
            val (signature, relay, at) = lastFailure ?: return null
            return relay.takeIf { network == signature && now - at in 0 until BACKOFF_MS }
        }
    }

    /** A toggle may prepare the public key only. Admission still belongs to the actual start. */
    suspend fun prepareKeyOnEnable(settings: StoredSettings, networkSignature: () -> String = sampler::networkSignature) {
        val token = settings.backendAccessToken?.takeIf(String::isNotBlank) ?: return
        val device = settings.backendDeviceId
        val user = settings.userProfile.backendUserId
        val deviceKey = settings.backendDeviceKey
        if (!settings.isAuthenticated || !settings.advancedSettings.ruRelayEnabled || settings.advancedSettings.multiHop.enabled ||
            device.isBlank() || user.isBlank() || !DeviceIdentity.isStableDeviceKey(deviceKey) ||
            settings.userProfile.freeTrafficLimitReached) return
        val network = networkSignature().takeUnless { it.isBlank() || it == "none" } ?: return
        val owner = currentCoroutineContext()
        fun current(): Boolean = owner.isActive && network == networkSignature() && repository.load().let { latest ->
            latest.isAuthenticated && latest.advancedSettings.ruRelayEnabled && latest.backendAccessToken == token &&
                latest.ruRelaySelectionRevision == settings.ruRelaySelectionRevision &&
                latest.userProfile.backendUserId == user && latest.backendDeviceId == device && latest.backendDeviceKey == deviceKey &&
                latest.backendDeviceAccessRole == settings.backendDeviceAccessRole && !latest.userProfile.freeTrafficLimitReached
        }
        if (!current()) return
        val pair = WireGuardKeyStore.android(context).getOrCreate()
        val publicKey = try { pair.publicKeyBase64() } finally { pair.privateKey.fill(0) }
        if (repository.readRuWireGuardKeyId(user, device, publicKey) != null) return
        api.getOrRegisterRuWireGuardKeyId(repository, token, user, device, deviceKey, publicKey, ::current)
    }

    suspend fun renew(settings: StoredSettings, credential: RuEntryCredential): RuEntryCredential {
        val token = settings.backendAccessToken?.takeIf(String::isNotBlank)
            ?: throw IllegalStateException("auth_required")
        val keyId = checkNotNull(credential.publicKeyId)
        val renewed = enroll(token, settings.backendDeviceId, settings.backendDeviceKey, keyId, credential.relayNodeId, credential)
        // Older relays return a fresh generation even for renewals.
        check(renewed.relayNodeId == credential.relayNodeId && renewed.publicKeyId == keyId &&
            renewed.leaseGeneration != null && (renewed.wireguard.address != credential.wireguard.address ||
                renewed.leaseGeneration >= checkNotNull(credential.leaseGeneration))
        ) { "ru_entry_renewal_identity_changed" }
        return renewed
    }

    private suspend fun enroll(token: String, device: String, deviceKey: String, publicKeyId: String, relayId: String,
                               renewing: RuEntryCredential? = null, exitNodeId: String? = null): RuEntryCredential =
        DeviceIdentity.withChallengeTransaction {
            val proof = api.createDeviceChallenge(token, device)
            api.enrollRuEntry(token, device, deviceKey, proof.nonce, challengeSigner(proof.nonce), publicKeyId,
                relayId, renewing, exitNodeId)
        }

    suspend fun prepare(
        settings: StoredSettings,
        excludedPairs: Set<Pair<String, String>> = emptySet(),
        excludedRelays: Set<String> = emptySet(),
        underlaySignature: String? = null,
        standby: RecentRuRelayCatalog.Snapshot? = null,
    ): PreparedRuWireGuardConnection = withTimeoutOrNull(30_000L) {
        require(settings.advancedSettings.ruRelayEnabled) {
            "ru_wireguard_selection_invalid"
        }
        val token = settings.backendAccessToken?.takeIf(String::isNotBlank)
            ?: throw IllegalStateException("auth_required")
        val deviceKey = repository.ensureBackendDeviceKey(settings.backendDeviceKey)
        val device = if (settings.backendDeviceId.isNotBlank()) {
            settings.backendDeviceId
        } else {
            val registered = api.registerDevice(
                token = token,
                deviceKey = deviceKey,
                deviceId = null,
                deviceName = AndroidDeviceInfo.deviceName(),
                publicKey = DeviceIdentity.publicKeyBase64(),
                deviceClaims = DeviceIdentity.deviceClaims(context),
                platform = "android",
            )
            val saved = repository.updateAndReturn { current ->
                if (current.backendAccessToken != token || !current.advancedSettings.ruRelayEnabled) {
                    current to false
                } else {
                    current.copy(backendDeviceId = registered.id, backendDeviceKey = registered.deviceKey) to true
                }
            }
            check(saved) { "selection_changed" }
            registered.id
        }
        val pair = WireGuardKeyStore.android(context).getOrCreate()
        try {
            val publicKey = pair.publicKeyBase64()
            val userId = settings.userProfile.backendUserId
            val cached = repository.readRuEntry(userId, device, publicKey)
            val cachedCredential = cached?.let { RuWireGuardSessionJsonParser.parseEntryCredential(it) }
                ?.takeIf { it.publicKeyId != null && it.leaseGeneration != null }
            // Catalog discovery and RTT sampling can outlive a lease during a network outage.
            fun liveCredential() = cachedCredential?.takeIf { it.expiresAtEpochMillis > nowMillis() }
            val savedExits = cached?.getJSONArray("exits")?.let { array ->
                (0 until array.length()).map { index ->
                    val item = array.getJSONObject(index)
                    RuForeignNode(item.getString("id"), item.getString("name"), item.getString("country_code"))
                }
            }.orEmpty()
            // A lease is a credential, not a permanent AUTO choice. Refresh eligibility first.
            // A partial fleet response cannot distinguish a withdrawn pin from a pending DNS lookup.
            val pinnedExit = settings.userProfile.run {
                selectedNodeId.takeIf { serverSelectionMode == ServerSelectionMode.SERVER && it.isNotBlank() }
            }
            val startedAt = SystemClock.elapsedRealtime()
            val discovery = RecentRuRelayCatalog.take(settings, underlaySignature, startedAt)
                ?.takeIf { excludedPairs.isEmpty() && excludedRelays.isEmpty() }
            val retry = standby?.takeIf {
                excludedRelays.isNotEmpty() && it.catalog.exitNodeId == pinnedExit &&
                    it.matches(settings, underlaySignature, startedAt)
            }
            val snapshot = (retry ?: discovery)?.takeIf {
                device == settings.backendDeviceId && deviceKey == settings.backendDeviceKey &&
                    eligibleExits(settings, it.catalog.foreignNodes).any { exit -> exit.selectionWeight > 0 }
            }
            val inventory = try { snapshot?.catalog ?: api.ruRelayCatalog(token, device, deviceKey, pinnedExit) } catch (error: Exception) {
                if (pinnedExit != null && error is BackendException && error.statusCode == 404 &&
                    error.message == "Exit node unavailable"
                ) throw PinnedServerUnavailableException()
                val transient = error is java.io.IOException || error is BackendException && error.statusCode in setOf(502, 503, 504)
                val credential = liveCredential() ?: throw error
                val fallback = eligibleExits(settings, savedExits).filter { credential.relayNodeId to it.id !in excludedPairs }
                if (!transient || credential.relayNodeId in excludedRelays || fallback.isEmpty()) throw error
                // Offline fallback is bounded by the existing credential's expiry and the gateway ACK.
                val exits = EndpointRankingPolicy.rankNodes(fallback, { it.id }, { null }, { 1 }, { null }, random = random)
                return@withTimeoutOrNull PreparedRuWireGuardConnection(credential, pair.privateKey, exits)
            }
            val catalogMs = SystemClock.elapsedRealtime() - startedAt
            EndpointRankingPolicy.requirePinnedServer(settings.userProfile) { id ->
                inventory.foreignNodes.any { it.id == id && it.selectionWeight > 0 }
            }
            val eligible = eligibleExits(settings, inventory.foreignNodes).filter { it.selectionWeight > 0 }
            // An unscoped catalog only includes relays when they share the same entry overlay with its exits.
            val sharedRelayCatalog = pinnedExit != null || inventory.relays.isNotEmpty()
            // A shared entry has a different path to each exit. Rank those paths only after
            // choosing the entry. Only legacy catalogs require an exit before listing relays.
            val scopes = if (sharedRelayCatalog) listOf(eligible) else {
                val samples = if (eligible.size > 1) sampler.measureNodes(eligible,
                    ::clientLatencyTargetKey, { it.probeHost }, { it.probePort }, { it.probeIp }, preferRecent = true) else emptyMap()
                EndpointRankingPolicy.rankNodes(eligible, { it.id }, { samples[clientLatencyTargetKey(it)] },
                    { it.selectionWeight }, { it.metricsAt }, random = random).map { listOf(it) }
            }
            var lastFailure: Exception = BackendException("ru_relay_pair_unavailable", 503)
            var cachedKeyId = repository.readRuWireGuardKeyId(userId, device, publicKey)
            var keyId = cachedKeyId
            suspend fun registerKey(): String =
                api.getOrRegisterRuWireGuardKeyId(repository, token, userId, device, deviceKey, publicKey)
                    .also { keyId = it }
            for (scope in scopes) {
                val catalog = if (sharedRelayCatalog) inventory else try {
                    api.ruRelayCatalog(token, device, deviceKey, scope.single().id)
                } catch (error: BackendException) {
                    when (error.statusCode) {
                        404 -> inventory
                        503 -> { lastFailure = error; continue }
                        else -> throw error
                    }
                }
                val eligibleRelays = catalog.relays.filter { relay ->
                    relay.available && relay.pairReady && relay.id !in excludedRelays &&
                        scope.any { relay.id to it.id !in excludedPairs }
                }
                val avoid = deprioritizedRelay(underlaySignature, SystemClock.elapsedRealtime())
                val targets = eligibleRelays.filter { it.id != avoid && it.selectionWeight > 0 }
                val relaySamples = if (targets.size > 1) sampler.measureNodes(targets,
                    { it.id }, { it.probeHost }, { it.probePort }, { it.probeIp }, preferRecent = true) else emptyMap()
                val relays = EndpointRankingPolicy.rankNodes(eligibleRelays, { it.id }, { relaySamples[it.id] },
                    { it.selectionWeight }, { it.metricsAt }, random = random)
                    .sortedWith(compareBy({ relay -> excludedPairs.count { it.first == relay.id } }, { it.id == avoid }))
                for ((relayIndex, relay) in relays.withIndex()) {
                    // Reserve an attempt for another relay. Never retry a failed pair.
                    val reserve = if (relayIndex < relays.lastIndex) 1 else 0
                    val candidates = scope.filter { relay.id to it.id !in excludedPairs }
                    val samples = if (candidates.size > 1 && candidates.none { it.id in relay.exitRttMs })
                        sampler.recentExitLatencies(candidates) else relay.exitRttMs
                    val relayExits = EndpointRankingPolicy.rankNodes(
                        candidates, { it.id }, { samples[it.id] },
                        { it.selectionWeight }, { it.metricsAt }, random = random,
                    ).take((RU_ENTRY_PAIR_ATTEMPTS - excludedPairs.size - reserve).coerceAtLeast(1))
                    val exit = relayExits.first()
                    try {
                        val reusable = liveCredential()?.takeIf {
                            it.relayNodeId == relay.id && relay.wireguardEndpoint == it.wireguard.endpoint &&
                                !(relay.wireguardDualStackAvailable && exit.ipv6EgressAvailable && it.wireguard.addressV6 == null)
                        }
                        val admissionStarted = SystemClock.elapsedRealtime()
                        val credential = reusable ?: run {
                            val registeredKeyId = keyId ?: registerKey()
                            try {
                                enroll(token, device, deviceKey, registeredKeyId, relay.id, exitNodeId = exit.id)
                            } catch (error: BackendException) {
                                if (registeredKeyId != cachedKeyId || error.statusCode != 403 ||
                                    error.message != "ru_entry_key_unavailable") throw error
                                cachedKeyId = null
                                repository.clearRuWireGuardKeyId(userId, device, publicKey, registeredKeyId)
                                keyId = null
                                enroll(token, device, deviceKey, registerKey(), relay.id, exitNodeId = exit.id)
                            }
                        }
                        val admissionMs = SystemClock.elapsedRealtime() - admissionStarted
                        check(credential.expiresAtEpochMillis > nowMillis()) { "ru_entry_expired" }
                        repository.saveRuEntry(userId, device, publicKey, credential, inventory.foreignNodes)
                        // Keep only eligible alternatives from this exact catalog. No second lease
                        // or device proof until the active attempt has stopped.
                        val standbyPlan = if (sharedRelayCatalog && reserve > 0 && excludedPairs.isEmpty()) {
                            RecentRuRelayCatalog.standby(settings, underlaySignature, snapshot?.startedAt ?: startedAt,
                                catalog.copy(relays = relays.drop(relayIndex + 1)))
                        } else null
                        return@withTimeoutOrNull PreparedRuWireGuardConnection(credential, pair.privateKey, relayExits,
                            enrolled = credential !== cachedCredential, relayDualStackAvailable = relay.wireguardDualStackAvailable,
                            standby = standbyPlan, catalogMs = catalogMs, admissionMs = admissionMs)
                    } catch (error: BackendException) {
                        if (error.statusCode != 503) throw error
                        lastFailure = error
                    }
                }
            }
            throw lastFailure
        } catch (error: Throwable) {
            pair.privateKey.fill(0)
            throw error
        }
    } ?: throw IllegalStateException("ru_wireguard_session_timeout")

    private fun eligibleExits(settings: StoredSettings, exits: List<RuForeignNode>): List<RuForeignNode> = exits.filter { exit ->
        val profile = settings.userProfile
        when (profile.serverSelectionMode) {
            ServerSelectionMode.AUTO -> true
            ServerSelectionMode.COUNTRY -> exit.countryCode.equals(profile.selectedCountryCode, true)
            ServerSelectionMode.SERVER -> exit.id == profile.selectedNodeId
        }
    }

}

internal suspend fun awaitRuWireGuardReady(
    initial: BackendRuWireGuardSession,
    poll: suspend () -> BackendRuWireGuardSession,
    pause: suspend () -> Unit = { delay(2_000) },
): BackendRuWireGuardSession.Ready {
    var response = initial
    repeat(15) {
        if (response is BackendRuWireGuardSession.Ready) return response
        pause()
        response = poll()
        check(response.identity.hasSameAuthorization(initial.identity)) { "ru_wireguard_session_changed" }
    }
    return response as? BackendRuWireGuardSession.Ready
        ?: throw IllegalStateException("ru_wireguard_session_timeout")
}

class PendingRuWireGuardRevokeWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {
    override suspend fun doWork(): Result {
        val repository = SettingsRepository(applicationContext)
        val pending = repository.loadPendingRuWireGuardRevokes().filterNot { it.provisional }
        if (pending.isEmpty() && repository.loadPendingRuEntryReleases().isEmpty()) return Result.success()
        val physical = AndroidUnderlyingNetworkSource(applicationContext).currentObservation().candidate?.network
            ?: return Result.retry()
        val api = BackendApiClient().onNetwork(physical)
        var failed = false
        for (entry in pending) {
            if (revokePendingRuWireGuardSession(api, entry)) repository.clearPendingRuWireGuardRevoke(entry.sessionId)
            else failed = true
        }
        if (!retryPendingRuEntryReleases(repository, api)) failed = true
        return if (failed) Result.retry() else Result.success()
    }

    companion object {
        fun enqueue(context: Context) {
            val request = OneTimeWorkRequestBuilder<PendingRuWireGuardRevokeWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                "pending_ru_wireguard_revoke", ExistingWorkPolicy.REPLACE, request,
            )
        }
    }
}

internal suspend fun retryPendingRuEntryReleases(
    repository: SettingsRepository,
    api: BackendApiClient,
    challengeSigner: (String) -> String = DeviceIdentity::signChallenge,
): Boolean = withTimeoutOrNull(5_000L) {
    val settings = repository.load()
    val userId = settings.userProfile.backendUserId
    val deviceId = settings.backendDeviceId
    val pending = repository.loadPendingRuEntryReleases().filter {
        it.optString("user_id") == userId && it.optString("device_id") == deviceId
    }
    if (pending.isEmpty()) return@withTimeoutOrNull true
    try { AuthTokenRefresher(repository, api).refreshExpiringStoredTokens() }
    catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { return@withTimeoutOrNull false }
    var completed = true
    for (entry in pending) {
        try {
            val current = repository.load()
            check(current.userProfile.backendUserId == userId && current.backendDeviceId == deviceId) { "account_changed" }
            val token = checkNotNull(current.backendAccessToken?.takeIf(String::isNotBlank)) { "auth_required" }
            val credential = RuWireGuardSessionJsonParser.parseEntryCredential(entry)
            val confirmed = DeviceIdentity.withChallengeTransaction {
                val proof = api.createDeviceChallenge(token, deviceId)
                check(repository.load().let { it.userProfile.backendUserId == userId && it.backendDeviceId == deviceId }) { "account_changed" }
                api.releaseRuEntry(token, deviceId, current.backendDeviceKey, proof.nonce, challengeSigner(proof.nonce), credential)
            }
            // Legacy servers cannot distinguish a lost renewal from a repeated release.
            if (confirmed || credential.expiresAtEpochMillis <= System.currentTimeMillis()) {
                repository.clearPendingRuEntryRelease(entry)
            } else completed = false
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { completed = false }
    }
    completed
} ?: false

internal suspend fun revokePendingRuWireGuardSession(
    api: BackendApiClient,
    pending: PendingRuWireGuardRevoke,
): Boolean = try {
    api.revokeRuWireGuardSession(pending.sessionId, pending.revokeToken)
    true
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: BackendException) {
    error.statusCode == 404
} catch (_: Exception) {
    false
}
