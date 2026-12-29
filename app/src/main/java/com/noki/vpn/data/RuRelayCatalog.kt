package com.noki.vpn.data

import java.security.MessageDigest
import java.util.Locale
import org.json.JSONObject

data class RuRelayCatalogEntry(
    val id: String,
    val name: String,
    val countryCode: String,
    val available: Boolean,
    val unavailableReason: String?,
    val probeHost: String? = null,
    val probePort: Int? = null,
    val pairReady: Boolean = false,
    val selectionWeight: Int = 1,
    val metricsAt: String? = null,
    val probeIp: String? = null,
    val wireguardEndpoint: String? = null,
    val wireguardDualStackAvailable: Boolean = false,
    val exitRttMs: Map<String, Int> = emptyMap(),
)

/** Eligible physical overlay participants; no location or proxy listener is invented. */
data class RuForeignNode(val id: String, val name: String, val countryCode: String, val latencyMs: Int? = null,
    val selectionWeight: Int = 1, val metricsAt: String? = null,
    val probeHost: String? = null, val probePort: Int? = null, val probeIp: String? = null,
    val nameRu: String? = null, val nameEn: String? = null, val ipv6EgressAvailable: Boolean = false)

internal fun List<RuForeignNode>.ruCountryDisplayName(
    countryCode: String,
    language: AppLanguage,
    locations: List<ServerLocation>,
): String {
    val configuredName = firstOrNull { it.countryCode.equals(countryCode, true) }?.let {
        if (language == AppLanguage.RU) it.nameRu else it.nameEn
    }
    return configuredName?.takeIf { it.isNotBlank() }
        ?: locations.firstOrNull { it.countryCode.equals(countryCode, true) }?.country?.takeIf { it.isNotBlank() }
        ?: Locale("", countryCode).getDisplayCountry(Locale(language.tag)).ifBlank { countryCode }
}

// Inventory selection does not change the RU runtime or its route admission.
internal fun usesRuForeignNodeCatalog(ruRelayEnabled: Boolean, foreignNodes: List<RuForeignNode>): Boolean =
    ruRelayEnabled && foreignNodes.isNotEmpty()

data class RuRelayCatalog(
    val exitNodeId: String?,
    val relays: List<RuRelayCatalogEntry>,
    val entryNodeId: String? = null,
    val routeVersion: Int = 1,
    val foreignNodes: List<RuForeignNode> = emptyList(),
)

/** Single-use discovery from the UI. Never carries a selected route, a key or a grant. */
internal object RecentRuRelayCatalog {
    private const val MAX_AGE_MS = 15_000L
    class Snapshot(val startedAt: Long, val network: String, private val audience: ByteArray, val catalog: RuRelayCatalog) {
        fun matches(settings: StoredSettings, signature: String?, now: Long): Boolean {
            if (network != signature || now - startedAt !in 0 until MAX_AGE_MS ||
                !settings.isAuthenticated || !settings.advancedSettings.ruRelayEnabled) return false
            val expected = audience(settings.backendAccessToken ?: return false, settings.backendDeviceId,
                settings.backendDeviceKey, settings.backendDeviceAccessRole, settings.userProfile)
            return audience.contentEquals(expected)
        }
    }

    // Scoped to the current start. This is never published in the UI cache.
    fun standby(settings: StoredSettings, network: String?, startedAt: Long, catalog: RuRelayCatalog): Snapshot? {
        if (network.isNullOrBlank() || network == "none") return null
        return Snapshot(startedAt, network, audience(settings.backendAccessToken ?: return null,
            settings.backendDeviceId, settings.backendDeviceKey, settings.backendDeviceAccessRole, settings.userProfile), catalog)
    }
    private var latest: Snapshot? = null
    private var generation = 0L

    // Keep no bearer token or user details in the process-wide slot.
    private fun audience(token: String, device: String, deviceKey: String, role: String, profile: UserProfile): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(org.json.JSONArray(listOf(
            token, device, deviceKey, role, profile.backendUserId, profile.selectedPlanCode.code,
            profile.selectedPlanCodeRaw, profile.selectedPlanTier, profile.subscriptionStatus, profile.subscriptionExpiresAt,
            profile.freeLocationsOnly, profile.sharedFreeOnly, profile.freeTrafficLimitReached,
        )).toString().toByteArray())

    @Synchronized
    fun invalidate(): Long {
        latest = null
        return ++generation
    }

    @Synchronized
    fun remember(request: Long, startedAt: Long, network: String, token: String,
                 device: BackendDevice, profile: UserProfile, catalog: RuRelayCatalog) {
        if (request != generation || network.isBlank() || network == "none" || token.isBlank() ||
            !device.isActive || device.id.isBlank() || device.deviceKey.isBlank() ||
            device.accessRole.isBlank() || profile.backendUserId.isBlank() ||
            catalog.routeVersion != 1 || catalog.entryNodeId != null || catalog.exitNodeId != null ||
            catalog.relays.none { it.available && it.pairReady && it.selectionWeight > 0 } ||
            catalog.foreignNodes.none { it.selectionWeight > 0 }) return
        latest = Snapshot(startedAt, network, audience(token, device.id, device.deviceKey, device.accessRole, profile), catalog)
    }

    @Synchronized
    fun take(settings: StoredSettings, network: String?, now: Long): Snapshot? {
        val hit = latest
        invalidate() // A slower, in-flight refresh must not repopulate the slot after a start.
        if (settings.userProfile.serverSelectionMode == ServerSelectionMode.SERVER) return null
        return hit?.takeIf { it.matches(settings, network, now) }
    }
}

object RuRelayCatalogJsonParser {
    fun parse(json: JSONObject, expectedExitNodeId: String?, expectedEntryNodeId: String? = null,
              expectedRouteVersion: Int = 1): RuRelayCatalog {
        require(expectedRouteVersion == 1 && json.opt("route_version") == expectedRouteVersion) {
            "ru_route_version_invalid"
        }
        require(json.has("entry_node_id") && json.has("exit_node_id")) { "ru_route_entry_missing" }
        val entryNodeId = if (json.isNull("entry_node_id")) null else canonicalRuUuid(json.getString("entry_node_id"))
        val exitNodeId = if (json.isNull("exit_node_id")) null else canonicalRuUuid(json.getString("exit_node_id"))
        require(exitNodeId == expectedExitNodeId?.let(::canonicalRuUuid) &&
            entryNodeId == expectedEntryNodeId?.let(::canonicalRuUuid) &&
            (entryNodeId == null || entryNodeId != exitNodeId) && (exitNodeId != null || entryNodeId == null)) {
            "ru_relay_catalog_route_mismatch"
        }
        val items = json.getJSONArray("relays")
        val relays = (0 until items.length()).map { index ->
            val item = items.getJSONObject(index)
            val id = canonicalRuUuid(item.getString("id"))
            require(id != entryNodeId && id != exitNodeId) { "ru_route_identity_invalid" }
            val name = item.getString("name").trim()
            val countryCode = item.getString("country_code").uppercase()
            val available = item.opt("available") as? Boolean
                ?: throw IllegalArgumentException("ru_relay_catalog_entry_invalid")
            val pairReady = if (item.has("pair_ready")) item.opt("pair_ready") as? Boolean
                ?: throw IllegalArgumentException("ru_relay_catalog_entry_invalid") else false
            val unavailableReason = item.optString("unavailable_reason")
                .takeIf { it.isNotBlank() && it != "null" }
            val probeHost = item.optBackendString("probe_host")?.trim()?.takeIf { available && pairReady && it.isNotEmpty() }
            require(name.isNotEmpty() && countryCode == "RU") { "ru_relay_catalog_entry_invalid" }
            require(available || unavailableReason != null) { "ru_relay_catalog_reason_missing" }
            val probePort = item.optInt("probe_port", 0).takeIf { probeHost != null && it in 1..65535 }
            val samples = item.optJSONObject("exit_rtt_ms")
            val exitRttMs = if (samples == null || !available || !pairReady) emptyMap() else buildMap {
                for (exit in samples.keys()) {
                    val ms = samples.opt(exit) as? Int ?: continue
                    if (ms in 1..3000) put(exit, ms)
                }
            }
            RuRelayCatalogEntry(id, name, countryCode, available, unavailableReason, probeHost, probePort, pairReady,
                item.selectionWeight(), item.optBackendString("metrics_at"),
                item.optBackendString("probe_ip")?.takeIf { available && pairReady }, item.optBackendString("wireguard_endpoint"),
                wireguardDualStackAvailable = item.opt("wireguard_dual_stack_available") == true, exitRttMs = exitRttMs)
        }
        require(relays.map { it.id }.toSet().size == relays.size) { "ru_relay_catalog_duplicate" }
        require(exitNodeId != null || json.optJSONArray("foreign_nodes") != null) { "ru_foreign_nodes_missing" }
        val foreignItems = json.optJSONArray("foreign_nodes")
        val foreignNodes = (0 until (foreignItems?.length() ?: 0)).map { index ->
            val item = foreignItems!!.getJSONObject(index)
            val id = canonicalRuUuid(item.getString("id"))
            val name = item.getString("name").trim()
            val country = item.getString("country_code").uppercase()
            require(name.isNotEmpty() && country.isNotBlank() && country != "RU") {
                "ru_foreign_node_invalid"
            }
            RuForeignNode(id, name, country, selectionWeight = item.selectionWeight(), metricsAt = item.optBackendString("metrics_at"),
                ipv6EgressAvailable = item.opt("ipv6_egress_available") == true,
                probeHost = item.optBackendString("probe_host"), probePort = item.optBackendInt("probe_port")?.takeIf { it in 1..65535 },
                probeIp = item.optBackendString("probe_ip"),
                nameRu = item.optBackendString("name_ru"), nameEn = item.optBackendString("name_en"))
        }
        require(foreignNodes.map { it.id }.toSet().size == foreignNodes.size) { "ru_foreign_node_duplicate" }
        return RuRelayCatalog(exitNodeId, relays, entryNodeId, expectedRouteVersion, foreignNodes)
    }
}
