package com.noki.vpn.vpn

import com.noki.vpn.data.AdvancedSettings
import com.noki.vpn.data.BackendRuWireGuardConfig
import com.noki.vpn.data.DomainRulePolicy
import com.noki.vpn.data.VlessProfile
import com.noki.vpn.data.VpnProfileValidator
import java.util.Base64
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

object VpnConfigFactory {
    private const val DNS_TAG = "noki-node-dns"
    private const val BOOTSTRAP_TAG = "bootstrap"
    private const val YOUTUBE_TAG = "youtube-ru"
    private const val YOUTUBE_NODE_DNS_TAG = "youtube-node-dns"
    private const val YOUTUBE_EGRESS_DNS_TAG = "youtube-egress-dns"
    private const val ENTRY_ROUTE_HOST = "entry-route.invalid"
    private const val ENTRY_ROUTE_PORT = 62101

    // The same V2Fly private set used by the server compiler, including CGNAT/reserved ranges.
    private val privateCidrs = listOf(
        "0.0.0.0/8", "10.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8", "169.254.0.0/16",
        "172.16.0.0/12", "192.0.0.0/24", "192.0.2.0/24", "192.88.99.0/24", "192.168.0.0/16",
        "198.18.0.0/15", "198.51.100.0/24", "203.0.113.0/24", "224.0.0.0/4", "240.0.0.0/4",
        "255.255.255.255/32", "::/128", "::1/128", "fc00::/7", "fe80::/10", "ff00::/8",
    )

    internal fun build(profile: VlessProfile, advancedSettings: AdvancedSettings, geodata: GeositeAsset.Snapshot,
              youtubeConnection: YoutubeConnectionConfig? = null): String {
        require(!advancedSettings.ruRelayEnabled) { "ru_wireguard_session_required" }
        require(!advancedSettings.gamingModeEnabled || VpnProfileValidator.isUsable(profile, advancedSettings)) { "gaming_profile_invalid" }
        require(profile.multiHop == null && !advancedSettings.multiHop.enabled ||
            VpnProfileValidator.isUsable(profile, advancedSettings)) { "multihop_profile_invalid" }
        val routed = routedConfig(advancedSettings, geodata, JSONArray().put(proxyOutbound(profile, advancedSettings.gamingModeEnabled)),
            mtu = VpnTunnelPolicy.MTU, address = "10.10.0.2/32", dnsServers = listOf(VpnTunnelPolicy.DNS_SERVER),
            youtubeConnection = youtubeConnection, ipv6Available = profile.ipv6EgressAvailable)
        if (profile.entryRoute) blockUntilEntryRoute(routed)
        return routed.toString(2)
    }

    internal fun buildWireGuard(config: BackendRuWireGuardConfig, privateKey: ByteArray,
                       advancedSettings: AdvancedSettings, geodata: GeositeAsset.Snapshot,
                       youtubeConnection: YoutubeConnectionConfig? = null, entryRouteGateway: String? = null,
                       ipv6EgressAvailable: Boolean = false): String {
        require(advancedSettings.ruRelayEnabled) { "wireguard_requires_ru_relay" }
        val active = if (!ipv6EgressAvailable && config.addressV6 != null)
            config.copy(addressV6 = null, allowedIps = listOf("0.0.0.0/0")) else config
        val endpoint = wireGuardEndpoint(active, privateKey, "proxy", keepalive = 5)
        val routed = routedConfig(advancedSettings, geodata, JSONArray(), config.mtu, config.address, config.dns,
            youtubeConnection, active.addressV6 != null, JSONArray().put(endpoint))
        if (entryRouteGateway != null) blockUntilEntryRoute(routed, entryRouteGateway)
        return routed.toString(2)
    }

    private fun blockUntilEntryRoute(config: JSONObject, gateway: String? = null) {
        val route = config.getJSONObject("route")
        val rules = route.getJSONArray("rules")
        val sniffIndex = (0 until rules.length()).first { rules.getJSONObject(it).optString("action") == "sniff" }
        val protected = JSONArray()
        // Keep unconditional family rejection ahead of readiness and sniffing.
        for (index in 0 until sniffIndex) protected.put(rules.getJSONObject(index))
        protected.put(JSONObject().put("type", "logical").put("mode", "and").put("invert", true)
            .put("rules", JSONArray().put(JSONObject().put("clash_mode", "NokiRouteReady"))).put("action", "reject"))
        gateway?.let { protected.put(JSONObject().put("ip_cidr", JSONArray().put("$it/32"))
            .put("port", ENTRY_ROUTE_PORT).put("action", "reject")) }
        protected.put(rules.getJSONObject(sniffIndex)) // Sniff HTTP Host and TLS SNI before testing the reserved name.
        protected.put(JSONObject().put("domain", JSONArray().put(ENTRY_ROUTE_HOST).put("$ENTRY_ROUTE_HOST."))
            .put("action", "reject"))
        for (index in sniffIndex + 1 until rules.length()) protected.put(rules.getJSONObject(index))
        route.put("rules", protected)
    }

    private fun wireGuardEndpoint(config: BackendRuWireGuardConfig, privateKey: ByteArray,
                                  tag: String, keepalive: Int): JSONObject {
        require(privateKey.size == 32 && privateKey.any { it != 0.toByte() } && config.dns.isNotEmpty()) { "wireguard_config_invalid" }
        val peerHost = config.endpoint.substringBeforeLast(':')
        val peerPort = config.endpoint.substringAfterLast(':').toIntOrNull()
        require(peerHost.isNotBlank() && peerPort != null && peerPort in 1..65535) { "wireguard_config_invalid" }
        return JSONObject().put("type", "wireguard").put("tag", tag).put("system", false)
            .put("address", JSONArray().put(config.address).apply { config.addressV6?.let { put(it) } })
            .put("private_key", Base64.getEncoder().encodeToString(privateKey))
            .put("mtu", config.mtu).put("peers", JSONArray().put(JSONObject()
                .put("address", peerHost).put("port", peerPort).put("public_key", config.serverPublicKey)
                .put("allowed_ips", JSONArray(config.allowedIps)).put("persistent_keepalive_interval", keepalive)))
    }

    internal fun youtubeEndpointConfig(connection: YoutubeConnectionConfig): String = youtubeEndpoint(connection).toString()

    internal fun embeddedYoutubeEndpoint(config: String): String? {
        if (!config.contains(YOUTUBE_TAG)) return null
        val endpoints = JSONObject(config).optJSONArray("endpoints") ?: return null
        return (0 until endpoints.length()).map(endpoints::getJSONObject)
            .singleOrNull { it.optString("tag") == YOUTUBE_TAG }?.toString()
    }

    private fun youtubeEndpoint(connection: YoutubeConnectionConfig): JSONObject =
        wireGuardEndpoint(connection.wireguard, connection.privateKey, YOUTUBE_TAG, keepalive = 25)

    fun buildProbe(profile: VlessProfile): String = JSONObject()
        .put("log", JSONObject().put("level", "warn"))
        .put("dns", JSONObject().put("servers", JSONArray().put(bootstrapServer())).put("final", BOOTSTRAP_TAG))
        .put("outbounds", JSONArray().put(proxyOutbound(profile)))
        .put("route", JSONObject().put("final", "proxy").put("auto_detect_interface", true)
            .put("default_domain_resolver", outerResolver()))
        .toString(2)

    private fun routedConfig(settings: AdvancedSettings, geodata: GeositeAsset.Snapshot, outbounds: JSONArray,
                              mtu: Int, address: String, dnsServers: List<String>,
                              youtubeConnection: YoutubeConnectionConfig?, ipv6Available: Boolean,
                              endpoints: JSONArray = JSONArray()): JSONObject {
        val normalized = DomainRulePolicy.normalizeSettings(settings)
        val resolved = GeositeAsset.resolveDomains(geodata.geosite, DomainRulePolicy.geositeSelectors(normalized))
        val russian = if (DomainRulePolicy.RUSSIAN_RESOURCES_RULE in normalized.bypassDomains) {
            domainMatch(listOf(DomainRulePolicy.RUSSIAN_RESOURCES_RULE), resolved)
                ?: throw IllegalArgumentException("geosite_category_ru_empty")
        } else null
        // Reject at SYN pre-match, before sniff or any direct/domain route. Never degrade to silent drop.
        val rules = JSONArray()
        if (!ipv6Available) {
            rules.put(JSONObject().put("ip_version", 6).put("action", "reject").put("no_drop", true))
        }
        // HTTP/3 needs its own hostname even when a DIRECT site shares the destination IP.
        rules.put(JSONObject().put("inbound", JSONArray().put("tun"))
            .put("action", "sniff").put("sniffer", JSONArray().put("http").put("tls").put("quic")))
        rules.put(JSONObject().put("port", JSONArray().put(53)).put("action", "hijack-dns"))
        // Dedicated resolver IPs also match when the HTTPS hostname is unavailable.
        val dohDestinations = JSONArray()
            .put(JSONObject().put("domain", JSONArray().put("dns.google")))
            .put(JSONObject().put("domain_suffix", JSONArray().put("cloudflare-dns.com").put("one.one.one.one")))
            .put(JSONObject().put("ip_cidr", JSONArray(listOf(
                "8.8.8.8/32", "8.8.4.4/32", "2001:4860:4860::8888/128", "2001:4860:4860::8844/128",
                "1.1.1.1/32", "1.0.0.1/32", "2606:4700:4700::1111/128", "2606:4700:4700::1001/128",
            ))))
        rules.put(JSONObject().put("type", "logical").put("mode", "and").put("rules", JSONArray()
            .put(JSONObject().put("type", "logical").put("mode", "or").put("rules", dohDestinations))
            .put(JSONObject().put("port", JSONArray().put(443)))
            .put(JSONObject().put("network", JSONArray().put("tcp").put("udp")))).put("action", "reject"))
        rules
            .put(JSONObject().put("port", JSONArray().put(853)).put("network", JSONArray().put("tcp").put("udp"))
                .put("action", "reject"))
        val dnsRules = JSONArray()
        // Explicit VPN policy wins over every direct route, but never over the safety guards above.
        domainMatch(normalized.alwaysOnDomains, resolved)?.let { match ->
            rules.put(route(JSONObject(match.toString()), "proxy"))
            dnsRules.put(match.put("server", DNS_TAG))
        }
        val youtube = if (normalized.youtubeNoAdsEnabled) {
            domainMatch(listOf(DomainRulePolicy.YOUTUBE_RULE), resolved)
                ?: throw IllegalArgumentException("geosite_youtube_empty")
        } else null
        // The app may still have an AAAA from before the VPN started. Reuse its
        // accepted TCP stream, but dial the detected host over the IPv4-only peer.
        if (youtube != null && ipv6Available) {
            fun youtubeV6(condition: JSONObject) = JSONObject().put("type", "logical").put("mode", "and")
                .put("rules", JSONArray().put(JSONObject().put("ip_version", 6)).put(youtube).put(condition))
            // Do not redirect private destinations, or let them reach the direct rule below.
            val unsupported = JSONObject().put("type", "logical").put("mode", "or").put("rules", JSONArray()
                .put(JSONObject().put("network", "udp")).put(JSONObject().put("ip_cidr", JSONArray(privateCidrs))))
            rules.put(youtubeV6(unsupported).put("action", "reject").put("no_drop", true))
            rules.put(youtubeV6(JSONObject().put("network", "tcp")).put("action", "resolve")
                .put("use_detected_domain", true).put("strategy", "ipv4_only"))
        }
        rules.put(route(JSONObject().put("ip_cidr", JSONArray(privateCidrs)), "direct"))
        if (youtube != null) {
            // Media QUIC is dropped by the gateway. The API must use its TLS-only mixed exit.
            // Keep redirector available for HTTP/3 and the endpoint health check.
            val tcpOnly = JSONObject().put("type", "logical").put("mode", "or").put("rules", JSONArray()
                .put(JSONObject().put("domain", "youtubei.googleapis.com"))
                .put(JSONObject().put("type", "logical").put("mode", "and").put("rules", JSONArray()
                    .put(JSONObject().put("domain_suffix", "googlevideo.com"))
                    .put(JSONObject().put("domain", "redirector.googlevideo.com").put("invert", true)))))
            rules.put(JSONObject().put("type", "logical").put("mode", "and").put("rules", JSONArray()
                .put(JSONObject().put("network", "udp").put("port", 443)).put(tcpOnly))
                .put("action", "reject").put("no_drop", true))
            rules.put(route(networkDomainMatch(youtube, "udp"), YOUTUBE_TAG).put("udp_timeout", "120s"))
            rules.put(route(networkDomainMatch(youtube, "tcp"), YOUTUBE_TAG))
            // HTTPS/SVCB can advertise HTTP/3 and IPv6 hints even with an IPv4-only resolver.
            dnsRules.put(JSONObject().put("type", "logical").put("mode", "and").put("rules", JSONArray()
                .put(youtube).put(JSONObject().put("query_type", JSONArray(listOf("AAAA", "HTTPS", "SVCB")))))
                .put("action", "predefined").put("rcode", "NOERROR"))
            dnsRules.put(JSONObject(youtube.toString()).put("action", "evaluate")
                .put("server", YOUTUBE_NODE_DNS_TAG).put("timeout", "450ms"))
            dnsRules.put(JSONObject().put("action", "respond").put("match_response", true).put("response_rcode", "NOERROR"))
            dnsRules.put(JSONObject(youtube.toString()).put("server", YOUTUBE_EGRESS_DNS_TAG)
                .put("timeout", "1500ms").put("disable_cache", true))
            youtubeConnection?.let { endpoints.put(youtubeEndpoint(it)) }
        }
        // youtube.ru is also in category-ru. Keep its traffic and DNS on the protected routes.
        russian?.let {
            rules.put(route(JSONObject(it.toString()), "direct"))
            dnsRules.put(JSONObject(it.toString()).put("server", BOOTSTRAP_TAG))
        }
        // A failed underlay lookup never falls back to node DNS.
        domainMatch(normalized.bypassDomains.filterNot { it == DomainRulePolicy.RUSSIAN_RESOURCES_RULE }, resolved)?.let { match ->
            rules.put(route(JSONObject(match.toString()), "direct"))
            dnsRules.put(match.put("server", BOOTSTRAP_TAG))
        }
        fun nodeDns(tag: String) = JSONObject().put("type", "tcp").put("tag", tag)
            .put("server", dnsServers.first()).put("server_port", 53).put("detour", "proxy")
            .put("domain_resolver", resolver(BOOTSTRAP_TAG))
        val dns = JSONArray().put(nodeDns(DNS_TAG)).put(bootstrapServer())
        if (normalized.youtubeNoAdsEnabled) {
            // The same Noki resolver, with a separate TCP pool for YouTube's shorter deadline.
            dns.put(nodeDns(YOUTUBE_NODE_DNS_TAG))
            dns.put(JSONObject().put("type", "https").put("tag", YOUTUBE_EGRESS_DNS_TAG)
                .put("server", "8.8.8.8").put("server_port", 443).put("path", "/dns-query")
                .put("tls", JSONObject().put("enabled", true).put("server_name", "dns.google"))
                .put("detour", YOUTUBE_TAG).put("dynamic_detour", true))
        }
        return JSONObject()
            .put("log", JSONObject().put("level", when {
                normalized.connectionLogsEnabled -> "info"
                normalized.errorLogsEnabled -> "error"
                else -> "warn"
            }))
            .put("inbounds", JSONArray().put(JSONObject().put("type", "tun").put("tag", "tun")
                .put("interface_name", "noki0").put("mtu", mtu)
                .put("address", JSONArray().put(address).put("${VpnTunnelPolicy.TUN_IPV6}/128"))
                .put("dns_mode", "hijack").put("dns_address", JSONArray().put(VpnTunnelPolicy.DNS_SERVER))
                // The VPN app is excluded from TUN; mixed's kernel TCP replies would follow its underlay route.
                .put("auto_route", false).put("stack", "gvisor")))
            .put("outbounds", outbounds.put(JSONObject().put("type", "direct").put("tag", "direct")
                .put("domain_resolver", resolver(BOOTSTRAP_TAG))))
            .put("dns", JSONObject().put("servers", dns).put("final", DNS_TAG)
                .put("strategy", if (ipv6Available) "prefer_ipv6" else "ipv4_only")
                .put("reverse_mapping", true).put("rules", dnsRules))
            .put("route", JSONObject().put("rules", rules).put("final", "proxy").put("auto_detect_interface", true)
                .put("default_domain_resolver", resolver(DNS_TAG, ipv6Available)))
            .apply { if (endpoints.length() > 0) put("endpoints", endpoints) }
    }

    private fun route(match: JSONObject, outbound: String): JSONObject = match.put("action", "route").put("outbound", outbound)
    private fun bootstrapServer(): JSONObject = JSONObject().put("type", "local").put("tag", BOOTSTRAP_TAG)
    // The physical path's address family is independent from the VPN exit's IPv6 capability.
    // Keep A/AAAA (including DNS64) available for the protected outer dial, not the inner traffic.
    private fun outerResolver(): JSONObject = JSONObject().put("server", BOOTSTRAP_TAG).put("strategy", "prefer_ipv4")
    private fun resolver(server: String, dual: Boolean = false): JSONObject = JSONObject().put("server", server)
        .put("strategy", if (dual) "prefer_ipv6" else "ipv4_only")

    private fun networkDomainMatch(domains: JSONObject, network: String): JSONObject =
        JSONObject().put("type", "logical").put("mode", "and").put("rules", JSONArray()
            .put(domains).put(JSONObject().put("network", JSONArray().put(network))))

    private fun domainMatch(selectors: List<String>, geosite: Map<String, JSONObject>): JSONObject? {
        val fields = linkedMapOf<String, LinkedHashSet<String>>()
        for (selector in selectors) {
            val values = if (selector.startsWith("geosite:")) geosite.getValue(selector) else {
                val field = when (selector.substringBefore(':')) {
                    "domain" -> "domain_suffix"
                    "full" -> "domain"
                    "regexp" -> "domain_regex"
                    else -> throw IllegalArgumentException("domain_selector_invalid")
                }
                JSONObject().put(field, JSONArray().put(selector.substringAfter(':')))
            }
            for (field in values.keys()) {
                val array = values.getJSONArray(field)
                val target = fields.getOrPut(field) { linkedSetOf() }
                for (index in 0 until array.length()) target += array.getString(index)
            }
        }
        val branches = fields.filterValues { it.isNotEmpty() }.map { (field, values) -> JSONObject().put(field, JSONArray(values)) }
        return when (branches.size) {
            0 -> null
            1 -> branches.single()
            else -> JSONObject().put("type", "logical").put("mode", "or").put("rules", JSONArray(branches))
        }
    }

    private fun proxyOutbound(profile: VlessProfile, gamingModeEnabled: Boolean = false): JSONObject {
        require(profile.host.isNotBlank()) { "vpn_profile_invalid" }
        val port = profile.port.toIntOrNull()
        require(port != null && port in 1..65535) { "vpn_profile_invalid" }
        require(!profile.enableMux && !profile.randomUserAgent && !profile.allowInsecure &&
            profile.spiderX in listOf("", "/")) { "vpn_profile_option_unsupported" }
        val transport = profile.transport.lowercase(Locale.ROOT)
        val kind = profile.proxyType.lowercase(Locale.ROOT)
        val security = profile.security.lowercase(Locale.ROOT)
        require(security in setOf("tls", "reality") && profile.serverName.isNotBlank()) { "vpn_profile_tls_required" }
        if (kind == "nokinv") {
            require(security == "tls" && transport == "nokinv" && profile.transportMode in setOf("", "quic") &&
                profile.publicKey.isBlank() && profile.shortId.isBlank() && profile.flow.isBlank() &&
                profile.nokinvToken.matches(Regex("[A-Za-z0-9_-]{43}")) && profile.nokinvCredentialGeneration > 0) {
                "vpn_profile_nokinv_invalid"
            }
            return JSONObject().put("tag", "proxy").put("type", "nokinv")
                .put("server", profile.host).put("server_port", port)
                .put("token", profile.nokinvToken).put("credential_generation", profile.nokinvCredentialGeneration)
                .put("transport", "quic")
                .put("mode", if (gamingModeEnabled) "gaming" else "balanced").put("path", profile.path.ifBlank { "/tunnel" })
                .put("shaping", "off").put("web_profile", "coherent")
                .put("tls", JSONObject().put("enabled", true).put("server_name", profile.serverName)
                    .put("min_version", "1.3"))
                .put("domain_resolver", outerResolver())
        }
        require(profile.uuid.isNotBlank()) { "vpn_profile_invalid" }
        if (kind == "naive") {
            require(security == "tls" && transport == "naive" && profile.vpnUsername.isNotBlank() &&
                profile.flow.isBlank() && profile.transportMode.isBlank() && profile.requestHost.isBlank() &&
                profile.path in listOf("", "/") && profile.publicKey.isBlank() && profile.shortId.isBlank() &&
                profile.alpn.isBlank()) { "vpn_profile_transport_unsupported" }
            return JSONObject().put("tag", "proxy").put("type", "naive")
                .put("server", profile.host).put("server_port", port)
                .put("username", profile.vpnUsername).put("password", profile.uuid)
                .put("quic", false).put("udp_over_tcp", JSONObject().put("enabled", true).put("version", 2))
                .put("tls", JSONObject().put("enabled", true).put("server_name", profile.serverName))
                .put("domain_resolver", outerResolver())
        }
        val hy2 = kind in setOf("hysteria", "hysteria2", "hy2")
        if (hy2) {
            require(transport in setOf("hysteria", "hysteria2", "hy2") && security == "tls" &&
                profile.flow.isBlank() && profile.transportMode.isBlank() && profile.requestHost.isBlank() &&
                profile.path in listOf("", "/") && profile.publicKey.isBlank() && profile.shortId.isBlank()) { "vpn_profile_transport_unsupported" }
        } else {
            require(kind == "vless" && transport in setOf("tcp", "raw", "xhttp") &&
                profile.flow in listOf("", "xtls-rprx-vision")) { "vpn_profile_transport_unsupported" }
            if (transport == "xhttp") require(profile.transportMode in listOf("", "stream-up") &&
                security == "reality" && profile.flow.isBlank()) { "vpn_profile_transport_unsupported" }
            else require(profile.transportMode.isBlank() && profile.requestHost.isBlank() && profile.path in listOf("", "/")) {
                "vpn_profile_option_unsupported"
            }
        }
        val tls = JSONObject().put("enabled", true).put("server_name", profile.serverName)
        val alpn = profile.alpn.split(',').map(String::trim).filter(String::isNotEmpty)
        if (alpn.isNotEmpty()) tls.put("alpn", JSONArray(alpn)) else if (hy2) tls.put("alpn", JSONArray().put("h3"))
        if (!hy2) tls.put("utls", JSONObject().put("enabled", true).put("fingerprint", profile.fingerprint.ifBlank { "chrome" }))
        if (security == "reality") {
            require(profile.publicKey.isNotBlank()) { "vpn_profile_reality_invalid" }
            tls.put("reality", JSONObject().put("enabled", true).put("public_key", profile.publicKey).put("short_id", profile.shortId))
        } else require(profile.publicKey.isBlank() && profile.shortId.isBlank()) { "vpn_profile_option_unsupported" }
        return JSONObject().put("tag", "proxy").put("type", if (hy2) "hysteria2" else "vless")
            .put("server", profile.host).put("server_port", port).put("tls", tls)
            .put("domain_resolver", outerResolver()).apply {
                if (hy2) put("password", profile.uuid) else {
                    // Keep the existing transport alive even when the app using it is idle.
                    put("tcp_keep_alive", "45s")
                    put("tcp_keep_alive_interval", "15s")
                    put("uuid", profile.uuid)
                    if (profile.flow.isNotBlank()) put("flow", profile.flow)
                    if (transport == "xhttp") put("transport", JSONObject().put("type", "xhttp").put("mode", "stream-up")
                        .put("path", profile.path.ifBlank { "/" }).put("host", profile.requestHost.ifBlank { profile.serverName })
                        .put("x_padding_bytes", "100-1000"))
                }
            }
    }
}
