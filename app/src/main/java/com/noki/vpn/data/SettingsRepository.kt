package com.noki.vpn.data

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Build
import android.util.Base64
import androidx.core.content.edit
import com.noki.vpn.FcmRegistrationStatePolicy
import org.json.JSONObject
import org.json.JSONArray
import java.security.SecureRandom
import java.time.Instant

internal const val SETTINGS_PREFERENCES_NAME = "noki_settings"
internal const val SETTINGS_ENCRYPTED_KEY = "settings_json_encrypted_v2"

internal object SettingsAtomicUpdate {
    fun <T, R> transform(
        lock: Any,
        load: () -> T,
        transform: (T) -> Pair<T, R>,
        save: (T) -> Unit,
    ): R {
        return synchronized(lock) {
            val (updated, result) = transform(load())
            save(updated)
            result
        }
    }
}

internal fun isFreshPackageInstall(
    firstInstallTime: Long,
    lastUpdateTime: Long,
): Boolean = firstInstallTime > 0L && firstInstallTime == lastUpdateTime

private data class AuthSettingsTransition(
    val settings: StoredSettings,
    val refreshTokenToRevoke: String? = null,
    val refreshCommitted: Boolean = false,
)

class SettingsRepository(private val context: Context) : VpnSessionStore, EndpointHealthEventStore,
    AtomicAuthSettingsStore, TemporaryVpnLeaseStore, PendingLogoutRevocationStore {
    private val preferences = context.getSharedPreferences(SETTINGS_PREFERENCES_NAME, Context.MODE_PRIVATE)
    private val appLogBuffer = synchronized(APP_LOG_BUFFERS) {
        APP_LOG_BUFFERS.getOrPut(preferences) { AppLogBuffer() }
    }
    private val settingsCodec = StoredSettingsCodec(::defaultSettings)
    private val cipher = SettingsCipher()
    private val markersStore = SettingsMarkersStore(preferences, ::appVersionCode)
    internal val coreLogs by lazy { CoreLogStore.forContext(context) }

    internal fun ensureSupportGuestToken(): String = synchronized(SETTINGS_LOCK) {
        val key = "support_guest_token_encrypted_v1"
        preferences.getString(key, null)?.let(cipher::decrypt)
            ?.takeIf { it.matches(Regex("support-guest\\.[0-9a-f]{64}")) }
            ?: ("support-guest." + ByteArray(32).also { SecureRandom().nextBytes(it) }
                .joinToString("") { "%02x".format(it) }).also { token ->
                check(preferences.edit().putString(key, cipher.encrypt(token)).commit()) { "support_guest_persist_failed" }
            }
    }

    fun loadInstallOnboardingStep() = markersStore.loadInstallOnboardingStep()

    fun saveInstallOnboardingStep(step: InstallOnboardingStep) = markersStore.saveInstallOnboardingStep(step)

    fun clearVpnRuntimeState() = markersStore.clearVpnRuntimeState()

    internal fun vpnRunRequested() = markersStore.vpnRunRequested()

    internal fun setVpnRunRequested(requested: Boolean) {
        if (!requested) RecentRuRelayCatalog.invalidate()
        markersStore.setVpnRunRequested(requested)
    }

    fun claimFreeTrialNotification(userId: String) = markersStore.claimFreeTrialNotification(userId)

    fun claimFreeTrialDialog(userId: String) = markersStore.claimFreeTrialDialog(userId)

    override fun loadTemporaryVpnLease(): TemporaryVpnLease? = synchronized(TEMPORARY_VPN_LEASE_LOCK) {
        preferences.getString(KEY_TEMPORARY_VPN_LEASE_ENCRYPTED, null)
            ?.let(cipher::decrypt)
            ?.let(TemporaryVpnLeaseCodec::decode)
    }

    override fun saveTemporaryVpnLease(lease: TemporaryVpnLease) {
        synchronized(TEMPORARY_VPN_LEASE_LOCK) {
            val persisted = preferences.edit()
                .putString(
                    KEY_TEMPORARY_VPN_LEASE_ENCRYPTED,
                    cipher.encrypt(TemporaryVpnLeaseCodec.encode(lease)),
                )
                .commit()
            check(persisted) { "temporary_vpn_lease_persist_failed" }
        }
    }

    override fun clearTemporaryVpnLease() {
        synchronized(TEMPORARY_VPN_LEASE_LOCK) {
            val persisted = preferences.edit()
                .remove(KEY_TEMPORARY_VPN_LEASE_ENCRYPTED)
                .commit()
            check(persisted) { "temporary_vpn_lease_clear_failed" }
        }
    }

    override fun loadTemporaryVpnPendingRevoke(): TemporaryVpnPendingRevoke? =
        synchronized(TEMPORARY_VPN_LEASE_LOCK) {
            preferences.getString(KEY_TEMPORARY_VPN_PENDING_REVOKE_ENCRYPTED, null)
                ?.let(cipher::decrypt)
                ?.let(TemporaryVpnPendingRevokeCodec::decode)
        }

    override fun markTemporaryVpnLeasePendingRevoke(lease: TemporaryVpnLease) {
        val pending = TemporaryVpnPendingRevoke(
            sessionId = lease.sessionId,
            controlToken = lease.controlToken,
            expiresAtEpochMillis = lease.expiresAtEpochMillis,
        )
        synchronized(TEMPORARY_VPN_LEASE_LOCK) {
            val persisted = preferences.edit()
                .putString(
                    KEY_TEMPORARY_VPN_PENDING_REVOKE_ENCRYPTED,
                    cipher.encrypt(TemporaryVpnPendingRevokeCodec.encode(pending)),
                )
                .remove(KEY_TEMPORARY_VPN_LEASE_ENCRYPTED)
                .commit()
            check(persisted) { "temporary_vpn_pending_revoke_persist_failed" }
        }
    }

    override fun clearTemporaryVpnPendingRevoke() {
        synchronized(TEMPORARY_VPN_LEASE_LOCK) {
            val persisted = preferences.edit()
                .remove(KEY_TEMPORARY_VPN_PENDING_REVOKE_ENCRYPTED)
                .commit()
            check(persisted) { "temporary_vpn_pending_revoke_clear_failed" }
        }
    }

    fun nextEntryRouteGeneration(): Long = synchronized(RU_WIREGUARD_REVOKE_LOCK) {
        val generation = maxOf(System.currentTimeMillis(), preferences.getLong("entry_route_generation", 0L) + 1L)
        check(preferences.edit().putLong("entry_route_generation", generation).commit()) { "entry_route_generation_persist_failed" }
        generation
    }

    internal fun readRuEntry(userId: String, deviceId: String, publicKey: String): JSONObject? {
        val encrypted = preferences.getString("ru_entry_credential", null) ?: return null
        return runCatching { JSONObject(checkNotNull(cipher.decrypt(encrypted))) }.getOrNull()?.takeIf {
            it.optString("user_id") == userId && it.optString("device_id") == deviceId && it.optString("public_key") == publicKey
        }
    }

    internal fun ruEntryForStop(): JSONObject? = preferences.getString("ru_entry_credential", null)?.let { encrypted ->
        runCatching { JSONObject(checkNotNull(cipher.decrypt(encrypted))) }.getOrNull()
    }

    internal fun readRuWireGuardKeyId(userId: String, deviceId: String, publicKey: String): String? =
        preferences.getString(KEY_RU_WIREGUARD_REGISTRATION, null)?.let { encrypted ->
            runCatching { JSONObject(checkNotNull(cipher.decrypt(encrypted))) }.getOrNull()
        }?.takeIf {
            it.optString("user_id") == userId && it.optString("device_id") == deviceId && it.optString("public_key") == publicKey
        }?.optBackendString("key_id")

    internal fun saveRuWireGuardKeyId(userId: String, deviceId: String, publicKey: String, keyId: String) = synchronized(RU_WIREGUARD_REVOKE_LOCK) {
        val registration = JSONObject().put("user_id", userId).put("device_id", deviceId)
            .put("public_key", publicKey).put("key_id", keyId)
        preferences.edit().putString(KEY_RU_WIREGUARD_REGISTRATION, cipher.encrypt(registration.toString())).apply()
    }

    internal fun clearRuWireGuardKeyId(userId: String, deviceId: String, publicKey: String, keyId: String) = synchronized(RU_WIREGUARD_REVOKE_LOCK) {
        if (readRuWireGuardKeyId(userId, deviceId, publicKey) == keyId) {
            preferences.edit().remove(KEY_RU_WIREGUARD_REGISTRATION).apply()
        }
    }

    private fun ruEntryReleaseOwner(entry: JSONObject): List<String> = listOf(
        entry.optString("user_id"), entry.optString("device_id"), entry.optString("relay_node_id"),
        entry.optString("public_key_id"), entry.getJSONObject("wireguard").getString("address"),
    )

    internal fun hasPendingRuEntryReleases(): Boolean = preferences.contains("ru_entry_pending_releases")

    internal fun loadPendingRuEntryReleases(): List<JSONObject> = synchronized(RU_WIREGUARD_REVOKE_LOCK) {
        val encrypted = preferences.getString("ru_entry_pending_releases", null) ?: return@synchronized emptyList()
        val array = JSONArray(checkNotNull(cipher.decrypt(encrypted)))
        (0 until array.length()).map(array::getJSONObject)
    }

    private fun queueRuEntryRelease(editor: android.content.SharedPreferences.Editor, entry: JSONObject?) {
        val credential = entry?.let { runCatching { RuWireGuardSessionJsonParser.parseEntryCredential(it) }.getOrNull() }
        if (entry != null && credential?.publicKeyId != null && credential.leaseGeneration != null) {
            val owner = ruEntryReleaseOwner(entry)
            val pending = loadPendingRuEntryReleases()
            val newer = pending.any { ruEntryReleaseOwner(it) == owner && it.getLong("lease_generation") > credential.leaseGeneration }
            if (!newer) editor.putString("ru_entry_pending_releases", cipher.encrypt(JSONArray(
                pending.filterNot { ruEntryReleaseOwner(it) == owner } + entry,
            ).toString()))
        }
    }

    internal fun stageRuEntryReleaseAfterStop(entry: JSONObject?) = synchronized(RU_WIREGUARD_REVOKE_LOCK) {
        // A locked keystore is not evidence that the stored credential is absent.
        if (entry == null) return@synchronized
        val editor = preferences.edit()
        queueRuEntryRelease(editor, entry)
        if (ruEntryForStop()?.toString() == entry.toString()) editor.remove("ru_entry_credential")
        check(editor.commit()) { "ru_entry_release_persist_failed" }
    }

    internal fun clearPendingRuEntryRelease(entry: JSONObject) = synchronized(RU_WIREGUARD_REVOKE_LOCK) {
        val remaining = loadPendingRuEntryReleases().filterNot {
            ruEntryReleaseOwner(it) == ruEntryReleaseOwner(entry) && it.getLong("lease_generation") == entry.getLong("lease_generation")
        }
        val editor = preferences.edit()
        if (remaining.isEmpty()) editor.remove("ru_entry_pending_releases")
        else editor.putString("ru_entry_pending_releases", cipher.encrypt(JSONArray(remaining).toString()))
        check(editor.commit()) { "ru_entry_release_clear_failed" }
    }

    internal fun saveRuEntry(userId: String, deviceId: String, publicKey: String, credential: RuEntryCredential, exits: List<RuForeignNode>) {
        val json = RuWireGuardSessionJsonParser.encodeEntryCredential(credential)
            .put("user_id", userId).put("device_id", deviceId).put("public_key", publicKey)
            .put("exits", JSONArray(exits.map { exit -> JSONObject().put("id", exit.id).put("name", exit.name).put("country_code", exit.countryCode) }))
        synchronized(RU_WIREGUARD_REVOKE_LOCK) { persistRuEntry(json) }
    }

    internal fun updateRenewedRuEntry(userId: String, deviceId: String, previous: RuEntryCredential, renewed: RuEntryCredential) {
        synchronized(RU_WIREGUARD_REVOKE_LOCK) {
            val cached = ruEntryForStop() ?: return
            if (cached.optString("user_id") != userId || cached.optString("device_id") != deviceId ||
                runCatching { RuWireGuardSessionJsonParser.parseEntryCredential(cached) }.getOrNull() != previous
            ) return
            persistRuEntry(RuWireGuardSessionJsonParser.encodeEntryCredential(renewed)
                .put("user_id", userId).put("device_id", deviceId).put("public_key", cached.getString("public_key"))
                .put("exits", cached.optJSONArray("exits") ?: JSONArray()))
        }
    }

    private fun persistRuEntry(json: JSONObject) {
        val editor = preferences.edit()
        // A different relay owns a separate /32. Swap the cache and journal its
        // predecessor in one commit, even if activation fails after enrollment.
        val previous = ruEntryForStop()
        if (previous != null && ruEntryReleaseOwner(previous) != ruEntryReleaseOwner(json)) {
            queueRuEntryRelease(editor, previous)
        }
        check(editor.putString("ru_entry_credential", cipher.encrypt(json.toString())).commit()) {
            "ru_entry_credential_persist_failed"
        }
    }

    fun loadPendingRuWireGuardRevokes(): List<PendingRuWireGuardRevoke> =
        synchronized(RU_WIREGUARD_REVOKE_LOCK) { loadPendingRuWireGuardRevokesLocked() }

    private fun loadPendingRuWireGuardRevokesLocked(): List<PendingRuWireGuardRevoke> {
        val encrypted = preferences.getString(KEY_RU_WIREGUARD_PENDING_REVOKE, null) ?: return emptyList()
        val json = JSONArray(checkNotNull(cipher.decrypt(encrypted)) { "ru_revoke_decrypt_failed" })
        return (0 until json.length()).map { index ->
            val item = json.getJSONObject(index)
            PendingRuWireGuardRevoke(
                sessionId = item.getString("session_id"),
                revokeToken = item.getString("revoke_token"),
                provisional = item.optBoolean("provisional", false),
            )
        }
    }

    private fun savePendingRuWireGuardRevokesLocked(items: List<PendingRuWireGuardRevoke>) {
        val editor = preferences.edit()
        if (items.isEmpty()) editor.remove(KEY_RU_WIREGUARD_PENDING_REVOKE) else {
            val json = JSONArray()
            items.forEach { pending -> json.put(JSONObject()
                .put("session_id", pending.sessionId)
                .put("revoke_token", pending.revokeToken)
                .put("provisional", pending.provisional)) }
            editor.putString(KEY_RU_WIREGUARD_PENDING_REVOKE, cipher.encrypt(json.toString()))
        }
        check(editor.commit()) { "ru_revoke_persist_failed" }
    }

    fun stageRuWireGuardRevoke(pending: PendingRuWireGuardRevoke) {
        synchronized(RU_WIREGUARD_REVOKE_LOCK) {
            val existing = loadPendingRuWireGuardRevokesLocked()
            val previous = existing.firstOrNull { it.sessionId == pending.sessionId }
            check(previous == null || previous.revokeToken == pending.revokeToken) {
                "ru_revoke_token_changed"
            }
            if (previous == pending || (previous != null && !previous.provisional)) return@synchronized
            savePendingRuWireGuardRevokesLocked(existing.filterNot { it.sessionId == pending.sessionId } + pending)
        }
    }

    fun recoverProvisionalRuWireGuardRevokes(
        activeSessionId: String?,
        preparationActive: Boolean,
    ): Boolean = synchronized(RU_WIREGUARD_REVOKE_LOCK) {
        val existing = loadPendingRuWireGuardRevokesLocked()
        val recovered = existing.map { pending ->
            if (pending.provisional && !preparationActive && pending.sessionId != activeSessionId)
                pending.copy(provisional = false) else pending
        }
        if (recovered != existing) savePendingRuWireGuardRevokesLocked(recovered)
        recovered.any { !it.provisional }
    }

    fun clearPendingRuWireGuardRevoke(sessionId: String) {
        synchronized(RU_WIREGUARD_REVOKE_LOCK) {
            val existing = loadPendingRuWireGuardRevokesLocked()
            if (existing.any { it.sessionId == sessionId })
                savePendingRuWireGuardRevokesLocked(existing.filterNot { it.sessionId == sessionId })
        }
    }

    fun clearProvisionalRuWireGuardRevoke(sessionId: String, revokeToken: String) {
        synchronized(RU_WIREGUARD_REVOKE_LOCK) {
            val existing = loadPendingRuWireGuardRevokesLocked()
            if (existing.none { it.sessionId == sessionId && it.revokeToken == revokeToken && it.provisional })
                return@synchronized
            savePendingRuWireGuardRevokesLocked(existing.filterNot {
                it.sessionId == sessionId && it.revokeToken == revokeToken && it.provisional
            })
        }
    }

    internal fun hasPendingLogoutRevocations(): Boolean =
        preferences.contains(KEY_PENDING_LOGOUT_REVOCATIONS_ENCRYPTED)

    override fun loadPendingLogoutRevocations(): List<String> =
        synchronized(PENDING_LOGOUT_REVOCATION_LOCK) {
            loadPendingLogoutRevocationsLocked()
        }

    override fun removePendingLogoutRevocation(refreshToken: String) {
        synchronized(PENDING_LOGOUT_REVOCATION_LOCK) {
            val current = loadPendingLogoutRevocationsLocked()
            val remaining = current.filterNot { it == refreshToken }
            if (remaining == current) return@synchronized
            val editor = preferences.edit()
            if (remaining.isEmpty()) {
                editor.remove(KEY_PENDING_LOGOUT_REVOCATIONS_ENCRYPTED)
            } else {
                editor.putString(
                    KEY_PENDING_LOGOUT_REVOCATIONS_ENCRYPTED,
                    cipher.encrypt(PendingLogoutRevocationCodec.encode(remaining)),
                )
            }
            check(editor.commit()) { "pending_logout_revocation_clear_failed" }
        }
    }

    private fun pendingLogoutCiphertext(): String? = try {
        preferences.getString(KEY_PENDING_LOGOUT_REVOCATIONS_ENCRYPTED, null)
    } catch (_: ClassCastException) {
        throw SettingsUnavailableException(SettingsUnavailableException.Reason.CORRUPT)
    }

    private fun loadPendingLogoutRevocationsLocked(): List<String> =
        PendingLogoutRevocationCodec.decode(pendingLogoutCiphertext()?.let(cipher::decryptExisting))

    fun loadDailyStats(): List<DailyStats> {
        return synchronized(STATS_LOCK) {
            loadDailyStatsLocked()
        }
    }

    fun recordDailyStatsSessionStart(
        date: String,
        pingMs: Int? = null,
    ): List<DailyStats> {
        return mutateDailyStats { stats ->
            val current = stats[date] ?: DailyStats(date = date)
            stats[date] = current.copy(
                sessions = current.sessions + 1,
                pingSumMs = current.pingSumMs + (pingMs?.coerceAtLeast(0) ?: 0),
                pingSamples = current.pingSamples + if (pingMs != null) 1 else 0,
            )
        }
    }

    fun addDailyStatsDelta(
        date: String,
        rxBytes: Long,
        txBytes: Long,
        onlineSeconds: Long,
    ): List<DailyStats> {
        if (rxBytes <= 0L && txBytes <= 0L && onlineSeconds <= 0L) {
            return loadDailyStats()
        }
        return mutateDailyStats { stats ->
            val current = stats[date] ?: DailyStats(date = date)
            stats[date] = current.copy(
                rxBytes = (current.rxBytes + rxBytes.coerceAtLeast(0L)).coerceAtLeast(0L),
                txBytes = (current.txBytes + txBytes.coerceAtLeast(0L)).coerceAtLeast(0L),
                onlineSeconds = (current.onlineSeconds + onlineSeconds.coerceAtLeast(0L)).coerceAtLeast(0L),
            )
        }
    }

    fun addDailyStatsPingSample(
        date: String,
        pingMs: Int,
    ): List<DailyStats> {
        val safePing = pingMs.coerceAtLeast(0)
        return mutateDailyStats { stats ->
            val current = stats[date] ?: DailyStats(date = date)
            stats[date] = current.copy(
                pingSumMs = current.pingSumMs + safePing,
                pingSamples = current.pingSamples + 1,
            )
        }
    }

    internal fun appLogGeneration(): Long = appLogBuffer.generation()

    fun recordAppLog(
        category: String,
        level: String = "info",
        message: String,
        details: String? = null,
        errorType: String? = null,
        serverCountry: String? = null,
        apiResponseTimeMs: Long? = null,
        connectionSuccess: Boolean? = null,
        endpointRating: String? = null,
        expectedGeneration: Long = appLogGeneration(),
    ) {
        if (expectedGeneration != appLogGeneration()) return
        if (com.noki.vpn.BuildConfig.DIAGNOSTIC_LOGGING) {
            // Only structured event codes; never emit details, credentials or destinations.
            val eventCode = message.takeIf { it.matches(Regex("[a-z][a-z0-9_]{0,95}")) }
            if (eventCode != null) {
                android.util.Log.i("NokiDiagnostic", "event=$eventCode; api_ms=${apiResponseTimeMs ?: -1}")
            }
        }
        val safeLevel = level.take(32).ifBlank { "info" }
        val schedule = appLogBuffer.enqueue(AppLogEntry(
            timestamp = Instant.now().toString(),
            level = safeLevel,
            category = category.take(64).ifBlank { "app" },
            message = message.takeIf { it.length <= 8192 } ?: "oversized_log_field_omitted",
            details = details?.takeIf { it.length <= 8192 },
            errorType = errorType?.takeIf { it.length <= 1024 }
                ?: message.takeIf { it.length <= 1024 && safeLevel.equals("error", ignoreCase = true) },
            serverCountry = serverCountry?.takeIf { it.length <= 1024 },
            apiResponseTimeMs = apiResponseTimeMs?.coerceAtLeast(0L),
            connectionSuccess = connectionSuccess,
            endpointRating = endpointRating?.takeIf { it.length <= 8192 },
        ), expectedGeneration)
        if (schedule) APP_LOG_WRITER.schedule(
            { runCatching { flushAppLogs() } }, 250L, java.util.concurrent.TimeUnit.MILLISECONDS,
        )
    }

    private fun flushAppLogs() {
        val generation = appLogBuffer.generation()
        // Read consent before taking LOGS_LOCK. Authentication changes take
        // SETTINGS_LOCK then LOGS_LOCK, never the reverse.
        val allowed = runCatching { AppDiagnosticLogPolicy.shouldStoreAppLog(load().advancedSettings) }.getOrDefault(false)
        synchronized(LOGS_LOCK) {
            val batch = appLogBuffer.drain(generation)
            if (!allowed || batch.isEmpty()) return
            val version = appVersionLabel()
            val androidVersion = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
            val model = deviceModelLabel()
            val safe = batch.map { entry ->
                redactAppLogEntry(entry).let { redacted ->
                    redacted.copy(
                        message = redacted.message.take(512),
                        details = redacted.details?.take(2048),
                        errorType = redacted.errorType?.take(128),
                        serverCountry = redacted.serverCountry?.take(128),
                        endpointRating = redacted.endpointRating?.take(4096),
                        appVersion = version,
                        androidVersion = androidVersion,
                        deviceModel = model,
                    )
                }
            }
            saveAppLogsLocked(pruneAppLogs(loadAppLogsLocked() + safe))
        }
    }

    fun loadAppLogs(): List<AppLogEntry> {
        flushAppLogs()
        return synchronized(LOGS_LOCK) { loadAppLogsLocked() }
    }

    fun enqueueVpnIncident(incident: VpnIncidentReport, expected: StoredSettings = load()) = synchronized(SETTINGS_LOCK) {
        val current = loadSettingsLocked()
        if (current.hasSameAuthSessionAs(expected) &&
            current.userProfile.backendUserId == expected.userProfile.backendUserId &&
            AppDiagnosticLogPolicy.shouldUploadAutomatically(current.advancedSettings)
        ) saveVpnIncidentsLocked(loadVpnIncidentsLocked().filterNot { it.id == incident.id } + incident)
    }

    fun loadPendingVpnIncidents(): List<VpnIncidentReport> = synchronized(SETTINGS_LOCK) {
        loadVpnIncidentsLocked()
    }

    fun removePendingVpnIncident(incidentId: String) = synchronized(SETTINGS_LOCK) {
        saveVpnIncidentsLocked(loadVpnIncidentsLocked().filterNot { it.id == incidentId })
    }

    fun clearAppLogs() {
        synchronized(LOGS_LOCK) {
            preferences.edit { clearAppLogScope(this) }
        }
    }

    private fun clearAppLogScope(editor: android.content.SharedPreferences.Editor) {
        appLogBuffer.invalidate()
        editor.remove(KEY_APP_LOGS_ENCRYPTED).remove(KEY_APP_LOGS)
            .putInt(KEY_APP_LOG_SCOPE_VERSION, 1)
    }

    fun exportAppLogs(): String = AppLogStore.export(loadAppLogs())

    internal fun exportAppLogsFor(token: String, manual: Boolean): String? {
        flushAppLogs()
        return synchronized(SETTINGS_LOCK) {
            val current = loadSettingsLocked()
            if (!current.isAuthenticated || current.backendAccessToken != token ||
                (if (manual) !AppDiagnosticLogPolicy.shouldStoreAppLog(current.advancedSettings)
                 else !AppDiagnosticLogPolicy.shouldUploadAutomatically(current.advancedSettings))
            ) return@synchronized null
            synchronized(LOGS_LOCK) { AppLogStore.export(loadAppLogsLocked(), automatic = !manual) }
        }
    }

    internal fun mayUploadAppLogsFor(token: String, manual: Boolean): Boolean = synchronized(SETTINGS_LOCK) {
        val current = loadSettingsLocked()
        current.isAuthenticated && current.backendAccessToken == token &&
            (if (manual) AppDiagnosticLogPolicy.shouldStoreAppLog(current.advancedSettings)
             else AppDiagnosticLogPolicy.shouldUploadAutomatically(current.advancedSettings))
    }

    internal fun markAppLogsAutomaticallyUploadedIfCurrent(token: String) = synchronized(SETTINGS_LOCK) {
        val current = loadSettingsLocked()
        if (current.isAuthenticated && current.backendAccessToken == token) {
            markersStore.markAppLogsAutomaticallyUploaded()
        }
    }

    internal fun attachCoreLogs(onLevelChanged: (String) -> Unit, onConsentChanged: () -> Unit): CoreLogStore.Capture =
        synchronized(SETTINGS_LOCK) {
            coreLogs.attach(loadSettingsLocked(), onLevelChanged, onConsentChanged)
        }

    internal fun snapshotCoreLogs(token: String, deviceId: String?, manual: Boolean): CoreLogStore.Batch? =
        synchronized(SETTINGS_LOCK) {
            val settings = loadSettingsLocked()
            coreLogs.applySettings(settings)
            coreLogs.snapshot(settings, token, deviceId, manual)
        }

    internal fun recordRuCoreDiagnostics(consentGeneration: Long, blocks: List<String>) = synchronized(SETTINGS_LOCK) {
        if (!coreLogs.isCurrentConsent(consentGeneration)) return@synchronized
        for (details in blocks) recordAppLog(category = "vpn_core", message = "ru_native_diagnostic", details = details)
    }

    override fun loadEndpointHealth(): Map<String, EndpointHealth> {
        return synchronized(ENDPOINT_HEALTH_LOCK) {
            EndpointHealthScope.forNetwork(
                raw = loadEndpointHealthLocked(),
                networkKind = EndpointRankingPolicy.NetworkKind.OTHER,
            )
        }
    }

    override fun loadEndpointHealth(networkKind: EndpointRankingPolicy.NetworkKind): Map<String, EndpointHealth> {
        return synchronized(ENDPOINT_HEALTH_LOCK) {
            EndpointHealthScope.forNetwork(
                raw = loadEndpointHealthLocked(),
                networkKind = networkKind,
            )
        }
    }

    fun recordEndpointResult(
        endpointCode: String,
        success: Boolean,
        slow: Boolean = false,
        latencyMs: Long? = null,
        networkKind: EndpointRankingPolicy.NetworkKind = EndpointRankingPolicy.NetworkKind.OTHER,
    ): EndpointHealth? {
        val code = endpointCode.trim()
        if (code.isBlank()) return null
        var updated: EndpointHealth? = null
        synchronized(ENDPOINT_HEALTH_LOCK) {
            val health = loadEndpointHealthLocked().toMutableMap()
            val now = System.currentTimeMillis()
            val key = EndpointHealthScope.key(networkKind, code)
            val previous = health[key] ?: EndpointHealthScope.forNetwork(health, networkKind)[code]
                ?: EndpointHealth()
            updated = EndpointRankingPolicy.updateAfterResult(
                previous = previous,
                success = success,
                nowMillis = now,
                slow = slow,
                latencyMs = latencyMs,
            )
            health[key] = updated
            saveEndpointHealthLocked(health)
        }
        return updated
    }

    fun endpointRatingSnapshot(
        endpointCodes: List<String>,
        networkKind: EndpointRankingPolicy.NetworkKind = EndpointRankingPolicy.NetworkKind.OTHER,
    ): String {
        return EndpointRankingPolicy.ratingSnapshot(endpointCodes, loadEndpointHealth(networkKind))
    }

    override fun nextEndpointRotationIndex(rotationKey: String): Int {
        val safeKey = rotationKey.trim().ifBlank { "default" }
        return synchronized(ENDPOINT_ROTATION_LOCK) {
            val key = KEY_ENDPOINT_ROTATION_PREFIX + Base64.encodeToString(
                safeKey.toByteArray(Charsets.UTF_8),
                Base64.NO_WRAP,
            )
            val current = preferences.getInt(key, 0)
            val next = if (current == Int.MAX_VALUE) 0 else current + 1
            preferences.edit { putInt(key, next) }
            current
        }
    }

    fun shouldUploadAppLogsAutomatically(): Boolean =
        AppDiagnosticLogPolicy.shouldUploadAutomatically(load().advancedSettings) &&
            markersStore.shouldUploadAppLogsAutomatically()

    fun markAppLogsAutomaticallyUploaded() =
        markersStore.markAppLogsAutomaticallyUploaded()

    internal fun loadSeenAppNotificationIds(owner: String): Set<String> =
        markersStore.loadSeenAppNotificationIds(owner)

    internal fun markAppNotificationsSeen(owner: String, ids: Collection<String>) =
        markersStore.markAppNotificationsSeen(owner, ids)

    internal fun loadAppNotificationHistoryState(
        settings: StoredSettings = load(),
    ): StoredAppNotificationHistory =
        synchronized(APP_NOTIFICATION_HISTORY_LOCK) {
            val key = appNotificationHistoryKey(settings)
                ?: return@synchronized StoredAppNotificationHistory()
            AppNotificationHistoryStore.decodeState(
                preferences.getString(key, null)?.let(cipher::decrypt),
            )
        }

    fun acceptAppNotification(
        notification: BackendAppNotification,
        settings: StoredSettings = load(),
        onAccepted: () -> Unit,
    ): Boolean =
        synchronized(SETTINGS_LOCK) {
            if (!AppNotificationHistoryStore.canPersistForSession(
                    isAuthenticated = settings.isAuthenticated,
                    accessToken = settings.backendAccessToken,
                    userId = settings.userProfile.backendUserId,
                    deviceId = settings.backendDeviceId,
                )
            ) {
                return@synchronized false
            }
            val key = appNotificationHistoryKey(settings) ?: return@synchronized false
            val currentSettings = loadSettingsLocked()
            if (!AppNotificationHistoryStore.canPersistForSession(
                    isAuthenticated = currentSettings.isAuthenticated,
                    accessToken = currentSettings.backendAccessToken,
                    userId = currentSettings.userProfile.backendUserId,
                    deviceId = currentSettings.backendDeviceId,
                ) || appNotificationHistoryKey(currentSettings) != key
            ) {
                return@synchronized false
            }
            synchronized(APP_NOTIFICATION_HISTORY_LOCK) {
                val current = AppNotificationHistoryStore.decodeState(
                    preferences.getString(key, null)?.let(cipher::decrypt),
                )
                if (AppNotificationHistoryStore.isDeleted(current, notification.id)) return false
                val updated = AppNotificationHistoryStore.mergeState(current, notification)
                preferences.edit {
                    putString(
                        key,
                        cipher.encrypt(AppNotificationHistoryStore.encodeState(updated)),
                    )
                }
                onAccepted()
            }
            true
        }

    internal fun openAppNotificationHistory(
        settings: StoredSettings = load(),
    ): StoredAppNotificationHistory = mutateAppNotificationHistory(settings) { current ->
        AppNotificationHistoryStore.markRead(current)
    }

    internal fun finishCampaignDelivery(item: BackendAppNotification, settings: StoredSettings) =
        mutateAppNotificationHistory(settings) { current ->
            // A delayed acknowledgement must not resurrect a deletion or clear a newer daily delivery.
            current.copy(notifications = current.notifications.map { row ->
                if (row.id == item.id && row.action == item.action) row.copy(action = null) else row
            })
        }

    internal fun deleteAppNotification(
        notificationId: String,
        settings: StoredSettings = load(),
    ): StoredAppNotificationHistory = mutateAppNotificationHistory(settings) { current ->
        AppNotificationHistoryStore.remove(current, notificationId)
    }

    private fun mutateAppNotificationHistory(
        settings: StoredSettings,
        transform: (StoredAppNotificationHistory) -> StoredAppNotificationHistory,
    ): StoredAppNotificationHistory = synchronized(SETTINGS_LOCK) {
        val key = appNotificationHistoryKey(settings)
            ?: return@synchronized StoredAppNotificationHistory()
        val currentSettings = loadSettingsLocked()
        if (appNotificationHistoryKey(currentSettings) != key) {
            return@synchronized StoredAppNotificationHistory()
        }
        synchronized(APP_NOTIFICATION_HISTORY_LOCK) {
            val current = AppNotificationHistoryStore.decodeState(
                preferences.getString(key, null)?.let(cipher::decrypt),
            )
            val updated = transform(current)
            preferences.edit {
                putString(
                    key,
                    cipher.encrypt(AppNotificationHistoryStore.encodeState(updated)),
                )
            }
            updated
        }
    }

    fun clearAppNotificationHistory(settings: StoredSettings = load()) =
        synchronized(APP_NOTIFICATION_HISTORY_LOCK) {
            appNotificationHistoryKey(settings)?.let { key ->
                preferences.edit { remove(key) }
            }
        }

    private fun appNotificationHistoryKey(settings: StoredSettings): String? =
        AppNotificationHistoryStore.ownerKey(settings.userProfile.backendUserId, settings.backendDeviceId)
            ?.let { KEY_APP_NOTIFICATION_HISTORY_ENCRYPTED_PREFIX + it }

    fun loadLastRegisteredFcmTokenHash(): String =
        markersStore.loadLastRegisteredFcmTokenHash()

    fun loadLastRegisteredFcmDeviceId(): String =
        markersStore.loadLastRegisteredFcmDeviceId()

    fun isFcmPushRegistered(currentDeviceId: String = load().backendDeviceId): Boolean {
        return FcmRegistrationStatePolicy.isRegisteredForCurrentDevice(
            tokenHash = loadLastRegisteredFcmTokenHash(),
            registeredDeviceId = loadLastRegisteredFcmDeviceId(),
            currentDeviceId = currentDeviceId,
        )
    }

    fun isAndroidUpdateAvailable(): Boolean =
        markersStore.isAndroidUpdateAvailable()

    fun markAndroidUpdateAvailable() =
        markersStore.markAndroidUpdateAvailable()

    fun clearAndroidUpdateAvailable() =
        markersStore.clearAndroidUpdateAvailable()

    fun currentAppVersionCode(): Long = appVersionCode()

    fun currentAppVersionName(): String = appVersionName()

    fun clearLastRegisteredFcmTokenHash() =
        markersStore.clearLastRegisteredFcmTokenHash()

    fun saveLastRegisteredFcmTokenHash(tokenHash: String, deviceId: String) =
        markersStore.saveLastRegisteredFcmTokenHash(tokenHash, deviceId)

    override fun loadEndpointHealthEventQueue(): List<EndpointHealthEvent> {
        return synchronized(SETTINGS_LOCK) {
            loadEndpointHealthEventQueueLocked()
        }
    }

    override fun saveEndpointHealthEventQueue(events: List<EndpointHealthEvent>) {
        updateEndpointHealthEventQueue { events }
    }

    override fun updateEndpointHealthEventQueue(
        transform: (List<EndpointHealthEvent>) -> List<EndpointHealthEvent>,
    ) {
        synchronized(SETTINGS_LOCK) {
            val previous = loadEndpointHealthEventQueueLocked()
            val updated = transform(previous)
            if (updated != previous) saveEndpointHealthEventQueueLocked(updated)
        }
    }

    override fun loadEndpointHealthLastHeartbeatAtMillis(): Long =
        preferences.getLong(KEY_ENDPOINT_HEALTH_LAST_HEARTBEAT_AT, 0L)

    override fun saveEndpointHealthLastHeartbeatAtMillis(value: Long) {
        preferences.edit {
            putLong(KEY_ENDPOINT_HEALTH_LAST_HEARTBEAT_AT, value.coerceAtLeast(0L))
        }
    }

    override fun load(): StoredSettings = synchronized(SETTINGS_LOCK) {
        loadSettingsLocked()
    }

    override fun <R> updateAndReturn(transform: (StoredSettings) -> Pair<StoredSettings, R>): R {
        return SettingsAtomicUpdate.transform(
            lock = SETTINGS_LOCK,
            load = ::loadSettingsLocked,
            transform = transform,
            save = ::saveSettingsLocked,
        )
    }

    override fun clearAuthAndStageRefreshToken(): StoredSettings =
        persistAuthTransition { current ->
            AuthSettingsTransition(
                settings = RuntimeProfilePolicy.withoutAccountSession(current).copy(
                    isAuthenticated = false,
                    backendAccessToken = null,
                    backendRefreshToken = null,
                    backendRefreshRequestId = null,
                    backendAccessTokenExpiresInSeconds = null,
                    backendRefreshExpiresAt = null,
                ),
                refreshTokenToRevoke = current.backendRefreshToken,
            )
        }.settings

    override fun stageRefreshRequest(expectedSession: StoredSettings, requestId: String): Pair<StoredSettings, Boolean> =
        synchronized(SETTINGS_LOCK) {
            val current = loadSettingsLocked()
            if (!current.hasSameAuthSessionAs(expectedSession) ||
                (current.backendRefreshRequestId != null && current.backendRefreshRequestId != requestId)
            ) return@synchronized current to false
            val staged = current.copy(backendRefreshRequestId = requestId)
            // Even the same request ID must be committed again: a previous
            // failed commit may only have updated SharedPreferences in memory.
            val encrypted = cipher.encrypt(settingsCodec.encode(staged))
            check(preferences.edit().putString(SETTINGS_ENCRYPTED_KEY, encrypted)
                .remove(KEY_SETTINGS).commit()) { "refresh_request_persist_failed" }
            staged to true
        }

    override fun commitRefreshedAuth(
        expectedSession: StoredSettings,
        tokens: BackendAuthTokens,
        refreshToken: String,
    ): AuthRefreshCommitResult {
        val transition = persistAuthTransition { current ->
            if (current.hasSameAuthSessionAs(expectedSession)) {
                AuthSettingsTransition(
                    settings = current.copy(
                        backendAccessToken = tokens.accessToken,
                        backendRefreshToken = refreshToken,
                        backendRefreshRequestId = null,
                        backendAccessTokenExpiresInSeconds = tokens.expiresInSeconds,
                        backendRefreshExpiresAt = tokens.refreshExpiresAt,
                    ),
                    refreshCommitted = true,
                )
            } else {
                AuthSettingsTransition(
                    settings = current,
                    refreshTokenToRevoke = refreshToken,
                )
            }
        }
        return AuthRefreshCommitResult(transition.settings, transition.refreshCommitted)
    }

    override fun replaceAuthAndStagePreviousRefreshToken(tokens: BackendAuthTokens): AuthSessionCommitResult {
        val refreshToken = tokens.refreshToken?.takeIf { it.isNotBlank() }
        val transition = persistAuthTransition { current ->
            val base = if (current.isAuthenticated) current else RuntimeProfilePolicy.withoutAccountSession(current)
            AuthSettingsTransition(
                settings = base.copy(
                    isAuthenticated = true,
                    userProfile = current.userProfile.copy(credentialsSetupRequired = tokens.credentialsSetupRequired),
                    backendAccessToken = tokens.accessToken,
                    backendRefreshToken = refreshToken,
                    backendRefreshRequestId = null,
                    backendAccessTokenExpiresInSeconds = tokens.expiresInSeconds,
                    backendRefreshExpiresAt = tokens.refreshExpiresAt,
                ),
                refreshTokenToRevoke = current.backendRefreshToken?.takeUnless { it == refreshToken },
            )
        }
        return AuthSessionCommitResult(
            settings = transition.settings,
            previousRefreshTokenStaged = !transition.refreshTokenToRevoke.isNullOrBlank(),
        )
    }

    private fun persistAuthTransition(
        transform: (StoredSettings) -> AuthSettingsTransition,
    ): AuthSettingsTransition = synchronized(PENDING_LOGOUT_REVOCATION_LOCK) {
        synchronized(SETTINGS_LOCK) {
            val previous = loadSettingsLocked()
            val previousEncrypted = preferences.getString(SETTINGS_ENCRYPTED_KEY, null)
            val previousLegacy = preferences.getString(KEY_SETTINGS, null)
            val transition = transform(previous)
            val refreshToken = transition.refreshTokenToRevoke
                ?.trim()
                ?.takeIf(String::isNotBlank)
            // A normal token rotation does not own the logout journal. Only read
            // and replace it when staging a revocation, and never on decode failure.
            val previousJournal = if (refreshToken != null) pendingLogoutCiphertext() else null
            val encryptedJournal = refreshToken?.let { token ->
                val pending = PendingLogoutRevocationCodec.decode(previousJournal?.let(cipher::decryptExisting))
                cipher.encrypt(PendingLogoutRevocationCodec.encode(pending + token))
            }
            val editor = preferences.edit()
                .putString(
                    SETTINGS_ENCRYPTED_KEY,
                    cipher.encrypt(settingsCodec.encode(transition.settings)),
                )
                .remove(KEY_SETTINGS)
            if (encryptedJournal != null) editor.putString(KEY_PENDING_LOGOUT_REVOCATIONS_ENCRYPTED, encryptedJournal)
            val sessionChanged = !transition.refreshCommitted && !previous.hasSameAuthSessionAs(transition.settings)
            if (previous.backendAccessToken != transition.settings.backendAccessToken || sessionChanged) {
                RecentRuRelayCatalog.invalidate()
            }
            if (sessionChanged) clearAutomaticTelemetry(editor)
            // Exclude the log writer while committing both the new owner and
            // removal of the preceding owner's journal in the same editor.
            fun commitOrRestore() {
                if (editor.commit()) return
                // Android commit(false) can still update the in-memory map.
                // Restore the previous durable-token checkpoint, including
                // its already committed rotation request ID, before retrying.
                val rollback = preferences.edit()
                    .putString(SETTINGS_ENCRYPTED_KEY, previousEncrypted)
                    .putString(KEY_SETTINGS, previousLegacy)
                if (refreshToken != null) rollback.putString(KEY_PENDING_LOGOUT_REVOCATIONS_ENCRYPTED, previousJournal)
                rollback.commit()
                error("auth_settings_transition_persist_failed")
            }
            if (sessionChanged) {
                synchronized(LOGS_LOCK) {
                    clearAppLogScope(editor)
                    try { commitOrRestore() } finally { appLogBuffer.invalidate() }
                }
                coreLogs.invalidate()
            } else {
                commitOrRestore()
            }
            coreLogs.applySettings(transition.settings)
            transition
        }
    }

    private fun loadSettingsLocked(): StoredSettings {
        val encryptedExists = preferences.contains(SETTINGS_ENCRYPTED_KEY)
        val legacyExists = preferences.contains(KEY_SETTINGS)
        val raw = try {
            when {
                encryptedExists -> cipher.decryptExisting(checkNotNull(preferences.getString(SETTINGS_ENCRYPTED_KEY, null)))
                legacyExists -> checkNotNull(preferences.getString(KEY_SETTINGS, null))
                else -> null
            }
        } catch (error: SettingsUnavailableException) {
            throw error
        } catch (_: Exception) {
            throw SettingsUnavailableException(SettingsUnavailableException.Reason.UNAVAILABLE)
        }
        var migrated = false
        // Never rewrite either source until the existing payload has passed
        // decoding and normalization, including any legacy migration.
        val settings = settingsCodec.decode(raw) { migrated = true }
        if (migrated || (!encryptedExists && legacyExists)) {
            try {
                check(preferences.edit()
                    .putString(SETTINGS_ENCRYPTED_KEY, cipher.encrypt(settingsCodec.encode(settings)))
                    .remove(KEY_SETTINGS).commit())
            } catch (_: Exception) {
                throw SettingsUnavailableException(SettingsUnavailableException.Reason.UNAVAILABLE)
            }
        }
        return settings
    }

    private fun saveSettingsLocked(settings: StoredSettings) {
        val previous = loadSettingsLocked()
        val ownerChanged = previous.isAuthenticated != settings.isAuthenticated ||
            previous.backendAccessToken.isNullOrBlank() != settings.backendAccessToken.isNullOrBlank() ||
            previous.backendDeviceId != settings.backendDeviceId ||
            previous.userProfile.backendUserId != settings.userProfile.backendUserId
        if (ownerChanged || previous.advancedSettings.ruRelayEnabled != settings.advancedSettings.ruRelayEnabled ||
            previous.backendDeviceKey != settings.backendDeviceKey || previous.backendAccessToken != settings.backendAccessToken ||
            previous.backendDeviceAccessRole != settings.backendDeviceAccessRole
        ) RecentRuRelayCatalog.invalidate()
        val loggingChanged = AppDiagnosticLogPolicy.shouldStoreAppLog(previous.advancedSettings) !=
            AppDiagnosticLogPolicy.shouldStoreAppLog(settings.advancedSettings)
        val editor = preferences.edit()
        if (ownerChanged || !AppDiagnosticLogPolicy.shouldUploadAutomatically(settings.advancedSettings) ||
            !previous.hasSameAuthSessionAs(settings)
        ) clearAutomaticTelemetry(editor)
        editor.putString(SETTINGS_ENCRYPTED_KEY, cipher.encrypt(settingsCodec.encode(settings))).remove(KEY_SETTINGS)
        if (ownerChanged || loggingChanged) {
            synchronized(LOGS_LOCK) {
                clearAppLogScope(editor)
                // A crash cannot revive a previous account's logs after the
                // new account was persisted.
                try { check(editor.commit()) { "settings_log_owner_persist_failed" } }
                finally { appLogBuffer.invalidate() }
            }
        } else {
            editor.apply()
        }
        if (ownerChanged ||
            previous.advancedSettings.connectionLogsEnabled != settings.advancedSettings.connectionLogsEnabled ||
            previous.advancedSettings.errorLogsEnabled != settings.advancedSettings.errorLogsEnabled
        ) coreLogs.applySettings(settings)
    }

    private fun clearAutomaticTelemetry(editor: android.content.SharedPreferences.Editor) {
        editor.remove(KEY_ENDPOINT_HEALTH_EVENTS_ENCRYPTED)
            .remove(KEY_ENDPOINT_HEALTH_LAST_HEARTBEAT_AT)
            .remove(KEY_VPN_INCIDENTS_ENCRYPTED)
    }

    fun loadInstalledApps(): List<AppInfo> {
        val packageManager = context.packageManager
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return packageManager.queryIntentActivities(launcherIntent, 0)
            .asSequence()
            .map { it.activityInfo.applicationInfo }
            .distinctBy { it.packageName }
            .filterNot { it.packageName == context.packageName }
            .map {
                AppInfo(
                    appName = packageManager.getApplicationLabel(it).toString(),
                    packageName = it.packageName,
                    isSystemApp = it.flags and ApplicationInfo.FLAG_SYSTEM != 0 ||
                        it.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP != 0,
                )
            }
            .sortedBy { it.appName.lowercase() }
            .toList()
    }

    @Suppress("DEPRECATION")
    private fun defaultSettings(): StoredSettings {
        val hasStoredSettings = preferences.contains(SETTINGS_ENCRYPTED_KEY) ||
            preferences.contains(KEY_SETTINGS)
        val isFreshInstall = !hasStoredSettings && runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0)
        }.getOrNull()?.let { packageInfo ->
            isFreshPackageInstall(
                firstInstallTime = packageInfo.firstInstallTime,
                lastUpdateTime = packageInfo.lastUpdateTime,
            )
        } == true
        return DefaultStoredSettingsFactory.create(
            sdkInt = Build.VERSION.SDK_INT,
            isFreshInstall = isFreshInstall,
        )
    }

    override fun ensureBackendDeviceKey(existing: String): String {
        if (DeviceIdentity.isStableDeviceKey(existing)) return existing
        return DeviceIdentity.stableDeviceKey(context)
    }

    private fun mutateDailyStats(
        mutation: (MutableMap<String, DailyStats>) -> Unit,
    ): List<DailyStats> {
        return synchronized(STATS_LOCK) {
            val stats = loadDailyStatsLocked().associateBy { it.date }.toMutableMap()
            mutation(stats)
            val result = pruneDailyStats(stats.values.toList())
            saveDailyStatsLocked(result)
            result
        }
    }

    private fun loadDailyStatsLocked(): List<DailyStats> {
        val raw = preferences.getString(KEY_DAILY_STATS_ENCRYPTED, null)
            ?.let(cipher::decrypt)
            ?: preferences.getString(KEY_DAILY_STATS, null)
        return DailyStatsStore.decode(raw)
    }

    private fun saveDailyStatsLocked(stats: List<DailyStats>) {
        preferences.edit {
            putString(KEY_DAILY_STATS_ENCRYPTED, cipher.encrypt(DailyStatsStore.encode(stats)))
            remove(KEY_DAILY_STATS)
        }
    }

    private fun loadAppLogsLocked(): List<AppLogEntry> {
        // Pre-upgrade journals lacked a trustworthy account association.
        // Never attach them to a different or even an unknown current user.
        if (preferences.getInt(KEY_APP_LOG_SCOPE_VERSION, 0) != 1) return emptyList()
        val source = AppLogStorageMigrationPolicy.selectRawSource(
            encryptedRaw = preferences.getString(KEY_APP_LOGS_ENCRYPTED, null)?.let(cipher::decrypt),
            legacyRaw = preferences.getString(KEY_APP_LOGS, null),
        )
        if (source is AppLogStorageMigrationPolicy.RawSource.Empty) return emptyList()
        val raw = when (source) {
            is AppLogStorageMigrationPolicy.RawSource.Encrypted -> source.raw
            is AppLogStorageMigrationPolicy.RawSource.Legacy -> source.raw
            AppLogStorageMigrationPolicy.RawSource.Empty -> return emptyList()
        }
        val logs = AppLogStore.decode(raw)
        if (source is AppLogStorageMigrationPolicy.RawSource.Legacy) {
            return logs.map(::redactAppLogEntry).also(::migrateLegacyAppLogsLocked)
        }
        return logs
    }

    private fun redactAppLogEntry(entry: AppLogEntry): AppLogEntry =
        entry.copy(
            message = AppDiagnosticRedactor.redact(entry.message),
            details = AppDiagnosticRedactor.redactNullable(entry.details),
            errorType = AppDiagnosticRedactor.redactNullable(entry.errorType),
            serverCountry = AppDiagnosticRedactor.redactNullable(entry.serverCountry),
            endpointRating = AppDiagnosticRedactor.redactNullable(entry.endpointRating),
        )

    private fun migrateLegacyAppLogsLocked(logs: List<AppLogEntry>) {
        if (logs.isEmpty()) {
            preferences.edit { remove(KEY_APP_LOGS) }
            return
        }
        saveAppLogsLocked(logs)
    }

    private fun saveAppLogsLocked(logs: List<AppLogEntry>) {
        preferences.edit {
            putString(KEY_APP_LOGS_ENCRYPTED, cipher.encrypt(AppLogStore.encode(logs)))
            putInt(KEY_APP_LOG_SCOPE_VERSION, 1)
            remove(KEY_APP_LOGS)
        }
    }

    private fun loadVpnIncidentsLocked(): List<VpnIncidentReport> =
        VpnIncidentStore.decode(
            preferences.getString(KEY_VPN_INCIDENTS_ENCRYPTED, null)?.let(cipher::decryptExisting),
        )

    private fun saveVpnIncidentsLocked(incidents: List<VpnIncidentReport>) {
        preferences.edit {
            if (incidents.isEmpty()) {
                remove(KEY_VPN_INCIDENTS_ENCRYPTED)
            } else {
                putString(KEY_VPN_INCIDENTS_ENCRYPTED, cipher.encrypt(VpnIncidentStore.encode(incidents)))
            }
        }
    }

    private fun loadEndpointHealthLocked(): Map<String, EndpointHealth> =
        EndpointHealthStore.decode(
            preferences.getString(KEY_ENDPOINT_HEALTH_ENCRYPTED, null)?.let(cipher::decrypt),
        )

    private fun saveEndpointHealthLocked(health: Map<String, EndpointHealth>) {
        preferences.edit {
            putString(KEY_ENDPOINT_HEALTH_ENCRYPTED, cipher.encrypt(EndpointHealthStore.encode(health)))
        }
    }

    private fun loadEndpointHealthEventQueueLocked(): List<EndpointHealthEvent> {
        val raw = try {
            preferences.getString(KEY_ENDPOINT_HEALTH_EVENTS_ENCRYPTED, null)?.let(cipher::decryptExisting)
        } catch (_: ClassCastException) {
            throw SettingsUnavailableException(SettingsUnavailableException.Reason.CORRUPT)
        }
        return EndpointHealthEvents.decodeQueue(raw)
    }

    private fun saveEndpointHealthEventQueueLocked(events: List<EndpointHealthEvent>) {
        preferences.edit {
            putString(KEY_ENDPOINT_HEALTH_EVENTS_ENCRYPTED, cipher.encrypt(EndpointHealthEvents.encodeQueue(events)))
        }
    }

    private fun pruneDailyStats(stats: List<DailyStats>): List<DailyStats> =
        DailyStatsStore.prune(stats)

    private fun pruneAppLogs(logs: List<AppLogEntry>): List<AppLogEntry> =
        AppLogStore.prune(logs)

    private fun appVersionLabel(): String {
        return runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            "${info.versionName ?: "unknown"} (${appVersionCode()})"
        }.getOrDefault("unknown")
    }

    private fun appVersionName(): String {
        return runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull()?.takeIf(String::isNotBlank) ?: com.noki.vpn.BuildConfig.VERSION_NAME
    }

    private fun appVersionCode(): Long {
        return runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
        }.getOrNull()?.takeIf { it > 0 } ?: com.noki.vpn.BuildConfig.VERSION_CODE.toLong()
    }

    private fun deviceModelLabel(): String {
        val manufacturer = Build.MANUFACTURER.orEmpty().trim()
        val model = Build.MODEL.orEmpty().trim()
        return listOf(manufacturer, model)
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .ifBlank { "unknown" }
    }

    private companion object {
        val SETTINGS_LOCK = Any()
        val STATS_LOCK = Any()
        val LOGS_LOCK = Any()
        val APP_LOG_BUFFERS = java.util.WeakHashMap<android.content.SharedPreferences, AppLogBuffer>()
        val APP_LOG_WRITER = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "noki-app-log-writer").apply { isDaemon = true }
        }
        val ENDPOINT_HEALTH_LOCK = Any()
        val ENDPOINT_ROTATION_LOCK = Any()
        val TEMPORARY_VPN_LEASE_LOCK = Any()
        val RU_WIREGUARD_REVOKE_LOCK = Any()
        val PENDING_LOGOUT_REVOCATION_LOCK = Any()
        val APP_NOTIFICATION_HISTORY_LOCK = Any()
        const val KEY_SETTINGS = "settings_json"
        const val KEY_DAILY_STATS_ENCRYPTED = "daily_stats_json_encrypted_v1"
        const val KEY_DAILY_STATS = "daily_stats_json"
        const val KEY_APP_LOG_SCOPE_VERSION = "app_log_scope_version"
        const val KEY_APP_LOGS_ENCRYPTED = "app_logs_json_encrypted_v1"
        const val KEY_APP_LOGS = "app_logs_json"
        const val KEY_VPN_INCIDENTS_ENCRYPTED = "vpn_incidents_json_encrypted_v1"
        const val KEY_ENDPOINT_HEALTH_ENCRYPTED = "endpoint_health_json_encrypted_v1"
        const val KEY_ENDPOINT_HEALTH_EVENTS_ENCRYPTED = "endpoint_health_events_json_encrypted_v1"
        const val KEY_ENDPOINT_HEALTH_LAST_HEARTBEAT_AT = "endpoint_health_last_heartbeat_at"
        const val KEY_ENDPOINT_ROTATION_PREFIX = "endpoint_rotation_"
        const val KEY_TEMPORARY_VPN_LEASE_ENCRYPTED = "temporary_vpn_lease_encrypted_v1"
        const val KEY_RU_WIREGUARD_REGISTRATION = "ru_wireguard_registration_encrypted_v1"
        const val KEY_TEMPORARY_VPN_PENDING_REVOKE_ENCRYPTED =
            "temporary_vpn_pending_revoke_encrypted_v1"
        const val KEY_RU_WIREGUARD_PENDING_REVOKE = "ru_wireguard_pending_revoke_encrypted_v1"
        const val KEY_PENDING_LOGOUT_REVOCATIONS_ENCRYPTED =
            "pending_logout_revocations_encrypted_v1"
        const val KEY_APP_NOTIFICATION_HISTORY_ENCRYPTED_PREFIX =
            "app_notification_history_encrypted_v2_"
    }
}
