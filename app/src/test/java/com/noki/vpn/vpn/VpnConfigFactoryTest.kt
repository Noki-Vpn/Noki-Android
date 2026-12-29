package com.noki.vpn.vpn

import com.noki.vpn.data.AdvancedSettings
import com.noki.vpn.data.BackendRuWireGuardConfig
import com.noki.vpn.data.DomainRulePolicy
import com.noki.vpn.data.MultiHopSettings
import com.noki.vpn.data.VlessProfile
import com.noki.vpn.data.BackendVpnSessionJsonParser
import com.noki.vpn.data.EndpointSelector
import com.noki.vpn.data.EndpointSelectionMode
import com.noki.vpn.data.contractFixture
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnConfigFactoryTest {
    @Test fun dualStackCapturedByTunOnlyUsesAnAvailableExit() {
        val settings = AdvancedSettings(youtubeNoAdsEnabled = true)
        val main = JSONObject(VpnConfigFactory.build(profile().copy(ipv6EgressAvailable = true), settings, geosite, youtubeRemote()))
        val wg = BackendRuWireGuardConfig("203.0.113.10:51820",
            java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 2 }), "10.240.7.2/32",
            listOf("10.240.7.1"), 1280, listOf("0.0.0.0/0", "::/0"), "fd4e:6f6b:6900::af0:702/128")
        fun relay(available: Boolean) = JSONObject(VpnConfigFactory.buildWireGuard(wg, ByteArray(32) { 1 },
            settings.copy(ruRelayEnabled = true), geosite, youtubeRemote(), entryRouteGateway = "10.240.7.1",
            ipv6EgressAvailable = available))
        val throughRelay = relay(true)
        assertEquals(wg.addressV6, throughRelay.getJSONArray("endpoints").getJSONObject(0).getJSONArray("address").getString(1))
        for (config in listOf(main, throughRelay)) {
            assertProtectedDnsRoutes(config)
            assertYoutubeTransport(config)
            assertEquals("prefer_ipv6", config.getJSONObject("dns").getString("strategy"))
            assertFalse(rules(config).any { it.optInt("ip_version") == 6 && it.length() == 3 && it.optString("action") == "reject" })
            assertTrue(config.getJSONArray("inbounds").getJSONObject(0).getJSONArray("address").getString(1).endsWith("/128"))
            assertYoutubeDnsGuard(config)
            val route = rules(config)
            val reject = route.single { it.optString("action") == "reject" &&
                it.optJSONArray("rules")?.optJSONObject(0)?.optInt("ip_version") == 6 }
            assertEquals("and", reject.getString("mode"))
            assertTrue(reject.getBoolean("no_drop"))
            assertTrue(reject.getJSONArray("rules").getJSONObject(1).toString().contains("googlevideo.com"))
            assertTrue(route.indexOf(reject) > route.indexOfFirst { it.optString("action") == "sniff" })
            val unsupported = reject.getJSONArray("rules").getJSONObject(2)
            assertEquals("or", unsupported.getString("mode"))
            assertEquals("udp", unsupported.getJSONArray("rules").getJSONObject(0).getString("network"))
            assertTrue(unsupported.getJSONArray("rules").getJSONObject(1).getJSONArray("ip_cidr").toString().contains("fc00::/7"))
            val resolve = route.single { it.optBoolean("use_detected_domain") }
            assertEquals("resolve", resolve.getString("action"))
            assertEquals("ipv4_only", resolve.getString("strategy"))
            assertFalse(resolve.has("server")) // Keep the node DNS and its configured fallback.
            assertEquals("and", resolve.getString("mode"))
            val conditions = resolve.getJSONArray("rules")
            assertEquals(6, conditions.getJSONObject(0).getInt("ip_version"))
            assertEquals(reject.getJSONArray("rules").getJSONObject(1).toString(), conditions.getJSONObject(1).toString())
            assertEquals("tcp", conditions.getJSONObject(2).getString("network"))
            assertTrue(route.indexOf(reject) < route.indexOf(resolve))
            assertTrue(route.indexOf(resolve) < route.indexOfFirst { it.has("outbound") })
        }
        assertEquals("ipv4_only", relay(false).getJSONObject("dns").getString("strategy"))
        assertFalse(rules(relay(false)).any { it.optBoolean("use_detected_domain") })
        assertFalse(relay(false).getJSONArray("endpoints").toString().contains("::/0"))
        assertEquals(2, relay(true).getJSONArray("endpoints").getJSONObject(0).getJSONArray("address").length())
        assertEquals(6, rules(relay(false)).first().getInt("ip_version"))
    }

    @Test fun dualStackWithoutDedicatedYoutubeDoesNotFilterYoutubeDnsOrAddresses() {
        val config = JSONObject(VpnConfigFactory.build(profile().copy(ipv6EgressAvailable = true),
            AdvancedSettings(), geosite, youtubeRemote()))
        assertEquals("prefer_ipv6", config.getJSONObject("dns").getString("strategy"))
        assertFalse(config.toString().contains("googlevideo.com"))
        assertFalse(config.toString().contains("youtube-ru"))
        assertFalse(rules(config).any { it.optBoolean("use_detected_domain") })
        assertFalse(rules(config).any { it.optInt("ip_version") == 6 })
    }

    private fun assertYoutubeDnsGuard(config: JSONObject) {
        val guard = config.getJSONObject("dns").getJSONArray("rules").getJSONObject(0)
        assertEquals("predefined", guard.getString("action"))
        assertEquals("NOERROR", guard.getString("rcode"))
        assertEquals("and", guard.getString("mode"))
        val match = guard.getJSONArray("rules")
        assertTrue(match.getJSONObject(0).toString().contains("googlevideo.com"))
        assertEquals("""["AAAA","HTTPS","SVCB"]""", match.getJSONObject(1).getJSONArray("query_type").toString())
    }

    @Test fun youtubeTcpFallbackIsLocalAndOnlyForDedicatedMode() {
        fun config(enabled: Boolean) = JSONObject(VpnConfigFactory.build(profile(),
            AdvancedSettings(youtubeNoAdsEnabled = enabled), geosite))
        val routed = rules(config(true))
        val block = routed.indexOfFirst { it.optString("action") == "reject" && it.toString().contains("youtubei.googleapis.com") }
        assertTrue(block > routed.indexOfFirst { it.optString("action") == "sniff" })
        assertTrue(block < routed.indexOfFirst { it.optString("outbound") == "youtube-ru" })
        assertFalse(rules(config(false)).any { it.toString().contains("youtubei.googleapis.com") })
    }

    @Test fun ipv6RejectPrecedesSniffAndEveryRoutingExceptionOnAllTunPaths() {
        val wg = BackendRuWireGuardConfig("203.0.113.10:51820",
            java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 2 }),
            "10.240.7.2/32", listOf("10.240.7.1"), 1280, listOf("0.0.0.0/0"))
        val data = geosite
        val nat = BackendVpnSessionJsonParser.parse(contractFixture("multihop_session_v2.json"))
        for (youtube in listOf(false, true)) {
            val settings = AdvancedSettings(youtubeNoAdsEnabled = youtube,
                bypassDomains = listOf(DomainRulePolicy.RUSSIAN_RESOURCES_RULE, "domain:custom.example"))
            val secondary = if (youtube) youtubeRemote() else null
            val configs = (primaryProfiles() + profile().copy(entryRoute = true)).map {
                JSONObject(VpnConfigFactory.build(it, settings, data, secondary))
            } + nat.endpointCandidates.map { candidate ->
                JSONObject(VpnConfigFactory.build(EndpointSelector.profileFromCandidate(nat, candidate),
                    settings.copy(multiHop = requireNotNull(nat.multiHop).selection), data, secondary))
            } + listOf(null, "10.240.7.1").map { gateway ->
                JSONObject(VpnConfigFactory.buildWireGuard(wg, ByteArray(32) { 1 },
                    settings.copy(ruRelayEnabled = true), data, secondary, gateway))
            }
            for (config in configs) {
                val route = rules(config)
                assertEquals(6, route.first().optInt("ip_version"))
                assertEquals("reject", route.first().getString("action"))
                assertTrue(route.first().getBoolean("no_drop"))
                assertFalse(route.first().has("inbound"))
                assertFalse(route.first().has("network"))
                assertEquals(1, Regex("\\\"ip_version\\\"\\s*:\\s*6").findAll(config.toString()).count())
                val sniff = route.indexOfFirst { it.optString("action") == "sniff" }
                assertTrue(sniff > 0)
                val reserved = route.indexOfFirst { it.optJSONArray("domain")?.toString()?.contains("entry-route.invalid") == true }
                if (reserved >= 0) assertTrue(sniff < reserved)
                assertTrue(route.any { it.optString("outbound") == "direct" && it.toString().contains("custom.example") })
                assertEquals("proxy", config.getJSONObject("route").getString("final"))
                assertEquals("ipv4_only", config.getJSONObject("dns").getString("strategy"))
                assertTrue(config.getJSONArray("inbounds").getJSONObject(0).getJSONArray("address").getString(0).endsWith("/32"))
            }
        }
    }

    @Test fun naiveUsesNativeCronetAndAuthenticatedUotWithoutVlessOptions() {
        val profile = VlessProfile(proxyType = "naive", transport = "naive", security = "tls",
            host = "node.example", port = "443", serverName = "node.example",
            vpnUsername = "test-user", uuid = "test-password")
        val settings = AdvancedSettings(protocol = com.noki.vpn.data.VpnProtocol.NAIVE)
        assertTrue(com.noki.vpn.data.VpnProfileValidator.isUsable(profile, settings))
        val outbound = JSONObject(VpnConfigFactory.buildProbe(profile)).getJSONArray("outbounds").getJSONObject(0)
        assertEquals("naive", outbound.getString("type"))
        assertEquals("test-user", outbound.getString("username"))
        assertEquals("test-password", outbound.getString("password"))
        assertFalse(outbound.getBoolean("quic"))
        assertTrue(outbound.getJSONObject("udp_over_tcp").getBoolean("enabled"))
        assertEquals(2, outbound.getJSONObject("udp_over_tcp").getInt("version"))
        assertEquals(setOf("enabled", "server_name"), outbound.getJSONObject("tls").keys().asSequence().toSet())
        assertFalse(outbound.has("uuid"))
        assertFalse(com.noki.vpn.data.VpnProfileValidator.isUsable(profile.copy(vpnUsername = ""), settings))
        assertThrows(IllegalArgumentException::class.java) {
            VpnConfigFactory.buildProbe(profile.copy(alpn = "h2"))
        }
        assertEquals("", com.noki.vpn.data.RuntimeProfilePolicy.profileAfterServerSelection(profile).vpnUsername)
    }
    @Test fun connectionLogSettingTakesPriorityOverErrorLogs() {
        for ((connection, error, level) in listOf(
            Triple(true, true, "info"),
            Triple(false, true, "error"),
            Triple(false, false, "warn"),
        )) {
            val config = JSONObject(VpnConfigFactory.build(profile(), AdvancedSettings(
                connectionLogsEnabled = connection, errorLogsEnabled = error,
            ), geosite))
            assertEquals(level, config.getJSONObject("log").getString("level"))
        }
    }

    @Test fun retiredIpTunnelDescriptorDoesNotChangeTheCandidate() {
        val value = JSONObject().put("code", "nv").put("entry_host", "node.example")
            .put("proxy_type", "nokinv").put("transport", "nokinv")
        val candidate = BackendVpnSessionJsonParser.parseEndpointCandidate(value)
        value.put("ip_tunnel", true)
        assertEquals(candidate, BackendVpnSessionJsonParser.parseEndpointCandidate(value))
    }

    @Test fun nokinvUsesDeviceCredentialAndOnlyQuicTransport() {
        val token = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 7 })
        val profile = VlessProfile(proxyType = "nokinv", transport = "nokinv", security = "tls",
            host = "node.example", port = "10443", serverName = "node.example", uuid = "",
            nokinvToken = token, nokinvCredentialGeneration = 3)
        val settings = AdvancedSettings(protocol = com.noki.vpn.data.VpnProtocol.NOKINV)
        assertTrue(com.noki.vpn.data.VpnProfileValidator.isUsable(profile, settings))
        val outbound = JSONObject(VpnConfigFactory.buildProbe(profile)).getJSONArray("outbounds").getJSONObject(0)
        assertEquals("nokinv", outbound.getString("type"))
        assertEquals(token, outbound.getString("token"))
        assertEquals(3, outbound.getInt("credential_generation"))
        assertEquals("quic", outbound.getString("transport"))
        assertFalse(outbound.has("quic_version"))
        assertEquals("balanced", outbound.getString("mode"))
        assertFalse(outbound.has("tcp_exchange"))
        assertEquals("off", outbound.getString("shaping"))
        assertEquals("coherent", outbound.getString("web_profile"))
        assertEquals("/tunnel", outbound.getString("path"))
        assertEquals("/custom", JSONObject(VpnConfigFactory.buildProbe(profile.copy(path = "/custom")))
            .getJSONArray("outbounds").getJSONObject(0).getString("path"))
        assertFalse(outbound.has("uuid"))
        assertFalse(outbound.has("ip_tunnel"))
        val youtubeConfig = JSONObject(VpnConfigFactory.build(profile, settings.copy(youtubeNoAdsEnabled = true), geosite))
        val sniff = rules(youtubeConfig).single { it.optString("action") == "sniff" }
        assertEquals("sniff", sniff.getString("action"))
        assertEquals("[\"tun\"]", sniff.getJSONArray("inbound").toString())
        assertFalse(sniff.has("rules"))
        assertTrue(youtubeConfig.getJSONObject("dns").getBoolean("reverse_mapping"))
        for (mode in listOf("", "quic")) {
            val selected = profile.copy(transportMode = mode)
            for (config in listOf(VpnConfigFactory.buildProbe(selected),
                VpnConfigFactory.build(selected, settings, geosite))) {
                val configured = JSONObject(config).getJSONArray("outbounds").getJSONObject(0)
                assertFalse(configured.has("quic_version"))
                assertEquals("quic", configured.getString("transport"))
            }
        }
        for (retired in listOf("tcp", "auto")) {
            assertThrows(IllegalArgumentException::class.java) {
                VpnConfigFactory.buildProbe(profile.copy(transportMode = retired))
            }
        }
        assertFalse(com.noki.vpn.data.VpnProfileValidator.isUsable(profile.copy(nokinvToken = ""), settings))
        assertTrue(com.noki.vpn.data.VpnProfileValidator.isUsable(profile, AdvancedSettings(ruRelayEnabled = false)))
    }
    private val geosite = GeositeAssetTest.snapshot(
        "CATEGORY-RU" to listOf(GeositeAssetTest.domain(2, "russian.example")),
        "SAMPLE" to listOf(GeositeAssetTest.domain(3, "sample.example")),
        "YOUTUBE" to listOf(GeositeAssetTest.domain(2, "youtube.com"),
            GeositeAssetTest.domain(2, "googlevideo.com"), GeositeAssetTest.domain(3, "youtubei.googleapis.com")),
    )

    @Test
    fun gamingUsesOnlyNokiNvAndPassesTheNativeGamingMode() {
        val profile = VlessProfile(proxyType = "nokinv", transport = "nokinv", security = "tls",
            host = "node.example", port = "10443", serverName = "node.example",
            nokinvToken = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 7 }),
            nokinvCredentialGeneration = 1)
        val settings = AdvancedSettings(gamingModeEnabled = true)
        val outbound = JSONObject(VpnConfigFactory.build(profile, settings, geosite))
            .getJSONArray("outbounds").getJSONObject(0)
        assertEquals("nokinv", outbound.getString("type"))
        assertEquals("gaming", outbound.getString("mode"))
        assertFalse(outbound.has("quic_version"))
        for (mode in listOf("", "quic")) {
            val cached = JSONObject(VpnConfigFactory.build(profile.copy(transportMode = mode), settings, geosite))
                .getJSONArray("outbounds").getJSONObject(0)
            assertEquals("quic", cached.getString("transport"))
            assertEquals("gaming", cached.getString("mode"))
            assertFalse(cached.has("quic_version"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            VpnConfigFactory.build(profile(), settings, geosite)
        }
    }

    @Test
    fun nokinvQuicAndGamingUseStandardSessionRoutingWithAndWithoutYoutube() {
        val profile = VlessProfile(proxyType = "nokinv", transport = "nokinv", security = "tls",
            host = "node.example", port = "10443", serverName = "node.example",
            nokinvToken = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 7 }),
            nokinvCredentialGeneration = 1)
        for (transport in listOf("", "quic")) for (gaming in listOf(false, true)) {
            for (selection in EndpointSelectionMode.entries) for (youtube in listOf(false, true)) {
                val settings = AdvancedSettings(protocol = com.noki.vpn.data.VpnProtocol.NOKINV,
                    gamingModeEnabled = gaming, endpointSelectionMode = selection, youtubeNoAdsEnabled = youtube,
                    bypassDomains = listOf("geosite:youtube", "domain:local.example"))
                val youtubeConnection = if (youtube) youtubeRemote() else null
                val config = JSONObject(VpnConfigFactory.build(profile.copy(transportMode = transport),
                    settings, geosite, youtubeConnection))
                val standard = JSONObject(VpnConfigFactory.build(profile(), settings.copy(
                    protocol = com.noki.vpn.data.VpnProtocol.AUTO, gamingModeEnabled = false), geosite, youtubeConnection))
                assertEquals(standard.getJSONObject("route").toString(), config.getJSONObject("route").toString())
                assertEquals(standard.getJSONObject("dns").toString(), config.getJSONObject("dns").toString())
                if (youtube) {
                    assertYoutubeRoute(config)
                    assertYoutubeTransport(config)
                    val dnsRules = config.getJSONObject("dns").getJSONArray("rules")
                    val matches = (0 until dnsRules.length()).map(dnsRules::getJSONObject)
                        .filter { it.has("server") && it.toString().contains("googlevideo.com") }
                    assertEquals(listOf("youtube-node-dns", "youtube-egress-dns", "bootstrap"), matches.map { it.getString("server") })
                }
                val outbound = config.getJSONArray("outbounds").getJSONObject(0)
                assertFalse(outbound.has("ip_tunnel"))
                assertEquals("quic", outbound.getString("transport"))
                assertEquals(if (gaming) "gaming" else "balanced", outbound.getString("mode"))
                assertEquals("bootstrap", outbound.getJSONObject("domain_resolver").getString("server"))
        assertEquals("prefer_ipv4", outbound.getJSONObject("domain_resolver").getString("strategy"))
                val dns = config.getJSONObject("dns")
                val resolver = dns.getJSONArray("servers").getJSONObject(0)
                assertEquals("tcp", resolver.getString("type"))
                assertEquals(VpnTunnelPolicy.DNS_SERVER, resolver.getString("server"))
                assertEquals(53, resolver.getInt("server_port"))
                assertEquals("proxy", resolver.getString("detour"))
                assertEquals("noki-node-dns", dns.getString("final"))
                assertEquals("noki-node-dns", config.getJSONObject("route")
                    .getJSONObject("default_domain_resolver").getString("server"))
                val rules = config.getJSONObject("route").getJSONArray("rules")
                val sniff = (0 until rules.length()).map(rules::getJSONObject)
                    .firstOrNull { it.optString("action") == "sniff" }
                assertTrue(sniff != null)
                assertEquals("[\"tun\"]", sniff!!.getJSONArray("inbound").toString())
                assertFalse(sniff.has("rules"))
                assertEquals("gvisor", config.getJSONArray("inbounds").getJSONObject(0).getString("stack"))
            }
        }
    }

    @Test
    fun nokinvDnsUsesTheExitThroughTheTunnelAndKeepsTheLocalTunDnsAddress() {
        for (host in listOf("93.184.216.34", "node.example")) for (transport in listOf("quic")) {
            val profile = VlessProfile(proxyType = "nokinv", transport = "nokinv", transportMode = transport,
                security = "tls",
                host = host, port = "10443", serverName = "node.example", uuid = "",
                nokinvToken = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 7 }),
                nokinvCredentialGeneration = 1)
            val config = JSONObject(VpnConfigFactory.build(profile,
                AdvancedSettings(protocol = com.noki.vpn.data.VpnProtocol.NOKINV), geosite))
            val dns = config.getJSONObject("dns")
            val nodeDns = dns.getJSONArray("servers").getJSONObject(0)
            assertEquals(VpnTunnelPolicy.DNS_SERVER, nodeDns.getString("server"))
            assertEquals(53, nodeDns.getInt("server_port"))
            assertEquals("tcp", nodeDns.getString("type"))
            assertEquals("proxy", nodeDns.getString("detour"))
            assertEquals("bootstrap", nodeDns.getJSONObject("domain_resolver").getString("server"))
            assertEquals("ipv4_only", nodeDns.getJSONObject("domain_resolver").getString("strategy"))
            assertEquals("local", dns.getJSONArray("servers").getJSONObject(1).getString("type"))
            assertEquals("noki-node-dns", dns.getString("final"))
            assertEquals("noki-node-dns", config.getJSONObject("route")
                .getJSONObject("default_domain_resolver").getString("server"))
            val outbound = config.getJSONArray("outbounds").getJSONObject(0)
            assertEquals(transport, outbound.getString("transport"))
            assertFalse(outbound.has("ip_tunnel"))
            assertEquals("bootstrap", outbound.getJSONObject("domain_resolver").getString("server"))
        assertEquals("prefer_ipv4", outbound.getJSONObject("domain_resolver").getString("strategy"))
            val probeOutbound = JSONObject(VpnConfigFactory.buildProbe(profile)).getJSONArray("outbounds").getJSONObject(0)
            assertFalse(probeOutbound.has("ip_tunnel"))
            assertEquals("bootstrap", probeOutbound.getJSONObject("domain_resolver").getString("server"))
        assertEquals("prefer_ipv4", probeOutbound.getJSONObject("domain_resolver").getString("strategy"))
            assertEquals("198.18.0.1", config.getJSONArray("inbounds").getJSONObject(0)
                .getJSONArray("dns_address").getString(0))
        }
    }

    @Test
    fun emittedConfigurationUsesNativeRouteAndInboundContracts() {
        val config = JSONObject(VpnConfigFactory.build(profile(), AdvancedSettings(), geosite))
        val inbound = config.getJSONArray("inbounds").getJSONObject(0)
        assertEquals("tun", inbound.getString("type"))
        assertEquals(1500, inbound.getInt("mtu"))
        assertEquals("gvisor", inbound.getString("stack"))
        assertEquals("10.10.0.2/32", inbound.getJSONArray("address").getString(0))
        assertFalse(inbound.getBoolean("auto_route"))
        assertEquals("proxy", config.getJSONObject("route").getString("final"))
        assertTrue(config.getJSONObject("route").getBoolean("auto_detect_interface"))
        assertFalse(config.has("routing"))
        assertFalse(config.has("stats"))
        assertFalse(config.has("policy"))
        assertFalse(inbound.has("include_package"))
        assertFalse(inbound.has("exclude_package"))
    }

    @Test
    fun fourProfilesKeepTheirNativeTransportAndTlsIdentity() {
        val profiles = primaryProfiles()
        for ((index, candidate) in profiles.withIndex()) {
            val config = JSONObject(VpnConfigFactory.build(candidate, AdvancedSettings(), geosite))
            val outbound = config.getJSONArray("outbounds").getJSONObject(0)
            assertEquals(candidate.host, outbound.getString("server"))
            assertEquals(candidate.port.toInt(), outbound.getInt("server_port"))
            assertEquals(if (index == 3) "hysteria2" else "vless", outbound.getString("type"))
            val tls = outbound.getJSONObject("tls")
            assertTrue(tls.getBoolean("enabled"))
            assertEquals(candidate.serverName, tls.getString("server_name"))
            if (index < 2) {
                assertEquals(candidate.publicKey, tls.getJSONObject("reality").getString("public_key"))
                assertEquals(candidate.shortId, tls.getJSONObject("reality").getString("short_id"))
            } else assertFalse(tls.has("reality"))
            if (index == 0) {
                val transport = outbound.getJSONObject("transport")
                assertEquals("xhttp", transport.getString("type"))
                assertEquals("stream-up", transport.getString("mode"))
                assertEquals("100-1000", transport.getString("x_padding_bytes"))
                assertEquals("/stream", transport.getString("path"))
                assertEquals("front.example", transport.getString("host"))
            } else assertFalse(outbound.has("transport"))
            if (index == 3) {
                assertFalse(outbound.has("tcp_keep_alive"))
                assertFalse(outbound.has("tcp_keep_alive_interval"))
                assertEquals(candidate.uuid, outbound.getString("password"))
                assertEquals("h3", tls.getJSONArray("alpn").getString(0))
                assertFalse(tls.has("utls"))
            } else {
                assertEquals(candidate.uuid, outbound.getString("uuid"))
                assertEquals("45s", outbound.getString("tcp_keep_alive"))
                assertEquals("15s", outbound.getString("tcp_keep_alive_interval"))
            }
        }
    }

    @Test
    fun backendHysteriaWireValueKeepsTheHy2Profile() {
        val candidate = profile().copy(proxyType = "hysteria", transport = "hysteria", security = "tls",
            port = "2443", flow = "", publicKey = "", shortId = "", alpn = "h3")
        val outbound = JSONObject(VpnConfigFactory.build(candidate, AdvancedSettings(), geosite))
            .getJSONArray("outbounds").getJSONObject(0)
        assertEquals("hysteria2", outbound.getString("type"))
        assertEquals(2443, outbound.getInt("server_port"))
        assertEquals(candidate.uuid, outbound.getString("password"))
        assertFalse(outbound.has("uuid"))
    }

    @Test
    fun disabledGeositeLeavesExplicitUserVpnWithoutRussianIpBypass() {
        val config = JSONObject(VpnConfigFactory.build(profile(), AdvancedSettings(
            alwaysOnDomains = listOf("domain:russian.example", DomainRulePolicy.RUSSIAN_RESOURCES_RULE),
            bypassDomains = listOf("domain:local.example"),
        ), geosite))
        val rules = rules(config)
        val russian = rules.indexOfFirst { it.optJSONArray("domain_suffix")?.toString() == "[\"russian.example\"]" && it.optString("outbound") == "direct" }
        assertEquals(-1, russian)
        assertTrue(rules.any { it.optString("outbound") == "proxy" && it.toString().contains("russian.example") })
        val dns = config.getJSONObject("dns")
        val dnsRules = dns.getJSONArray("rules")
        val explicitVpn = (0 until dnsRules.length()).map(dnsRules::getJSONObject)
            .single { it.toString().contains("russian.example") }
        assertEquals(dns.getString("final"), explicitVpn.getString("server"))
        assertFalse(rules.any { it.optJSONArray("ip_cidr")?.toString()?.contains("5.8.0.0/16") == true &&
            it.optString("outbound") == "direct" })
        assertEquals("proxy", config.getJSONObject("route").getString("final"))
        assertTrue(rules.any { it.optJSONArray("domain_suffix")?.toString() == "[\"local.example\"]" && it.optString("outbound") == "direct" })
        assertFalse(config.toString().contains("geosite:"))
    }

    @Test fun geositeOnOffControlsOnlyItsDomainAndDnsRulesOnOrdinaryAndRuWithYoutube() {
        val wg = BackendRuWireGuardConfig("203.0.113.10:51820",
            java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 2 }),
            "10.240.1.2/32", listOf("1.1.1.1"), 1280, listOf("0.0.0.0/0"))
        for (enabled in listOf(true, false)) for (youtube in listOf(true, false)) {
            val settings = AdvancedSettings(youtubeNoAdsEnabled = youtube,
                bypassDomains = listOf("domain:custom.example") +
                    if (enabled) listOf(DomainRulePolicy.RUSSIAN_RESOURCES_RULE) else emptyList())
            val secondary = if (youtube) youtubeRemote() else null
            val configs = primaryProfiles().map { JSONObject(VpnConfigFactory.build(it, settings, geosite, secondary)) } +
                JSONObject(VpnConfigFactory.buildWireGuard(wg, ByteArray(32) { 1 },
                    settings.copy(ruRelayEnabled = true), geosite, secondary))
            for (config in configs) {
                assertProtectedDnsRoutes(config)
                assertFalse(config.toString().contains("googleapis.cn"))
                val sniffers = rules(config).single { it.optString("action") == "sniff" }.getJSONArray("sniffer")
                assertTrue("HTTP/3 domain routing must not depend on YouTube mode",
                    (0 until sniffers.length()).any { sniffers.getString(it) == "quic" })
                val directRu = rules(config).filter { it.optString("outbound") == "direct" && it.toString().contains("russian.example") }
                assertEquals(if (enabled) 1 else 0, directRu.size)
                val dns = config.getJSONObject("dns").getJSONArray("rules")
                assertEquals(enabled, (0 until dns.length()).map(dns::getJSONObject).any {
                    it.optString("server") == "bootstrap" && it.toString().contains("russian.example") })
                assertFalse(rules(config).any { it.optString("outbound") == "direct" && it.toString().contains("5.8.0.0/16") })
                assertTrue(rules(config).any { it.optString("outbound") == "direct" && it.toString().contains("custom.example") })
                if (youtube) {
                    assertYoutubeRoute(config)
                    assertYoutubeTransport(config)
                    if (enabled) {
                        val traffic = rules(config)
                        assertTrue(traffic.indexOfLast { it.optString("outbound") == "youtube-ru" } < traffic.indexOf(directRu.single()))
                        val dnsRows = (0 until dns.length()).map(dns::getJSONObject)
                        assertTrue(dnsRows.indexOfFirst { it.optString("server") == "youtube-egress-dns" } <
                            dnsRows.indexOfFirst { it.toString().contains("russian.example") })
                    }
                }
            }
        }
    }

    @Test
    fun dnsAndBlocksRemainBeforeDirectAndDnsDialerUsesTheTunnel() {
        val config = JSONObject(VpnConfigFactory.build(profile(), AdvancedSettings(
            bypassDomains = listOf(DomainRulePolicy.RUSSIAN_RESOURCES_RULE, "full:dns.google")), geosite))
        val rules = rules(config)
        val sniff = rules.single { it.optString("action") == "sniff" }
        val hijack = rules.single { it.optString("action") == "hijack-dns" }
        val dot = rules.single { it.optJSONArray("port")?.toString() == "[853]" }
        val doh = rules.single { it.optJSONArray("rules")?.toString()?.contains("cloudflare-dns.com") == true }
        val privateNetworks = rules.single { it.optJSONArray("ip_cidr")?.toString()?.contains("100.64.0.0/10") == true }
        assertEquals("[53]", hijack.getJSONArray("port").toString())
        assertTrue(rules.indexOf(sniff) < rules.indexOf(hijack))
        assertTrue(rules.indexOf(hijack) < rules.indexOf(dot))
        assertTrue(rules.indexOf(dot) < rules.indexOfFirst { it.optString("outbound") == "direct" })
        assertTrue(rules.indexOf(dot) < rules.indexOf(privateNetworks))
        assertEquals(rules.indexOf(hijack) + 1, rules.indexOf(doh))
        assertTrue(rules.indexOf(doh) < rules.indexOfFirst { it.optString("outbound") == "direct" })
        assertEquals("reject", dot.getString("action"))
        assertEquals("and", doh.getString("mode"))
        assertEquals("reject", doh.getString("action"))
        assertEquals("direct", privateNetworks.getString("outbound"))
        val constraints = doh.getJSONArray("rules")
        assertEquals("or", constraints.getJSONObject(0).getString("mode"))
        val destinations = constraints.getJSONObject(0).getJSONArray("rules")
        assertEquals("[\"dns.google\"]", destinations.getJSONObject(0).getJSONArray("domain").toString())
        assertEquals("[\"cloudflare-dns.com\",\"one.one.one.one\"]",
            destinations.getJSONObject(1).getJSONArray("domain_suffix").toString())
        val cidrs = destinations.getJSONObject(2).getJSONArray("ip_cidr")
        assertEquals(setOf("8.8.8.8/32", "8.8.4.4/32", "2001:4860:4860::8888/128", "2001:4860:4860::8844/128",
            "1.1.1.1/32", "1.0.0.1/32", "2606:4700:4700::1111/128", "2606:4700:4700::1001/128"),
            (0 until cidrs.length()).map(cidrs::getString).toSet())
        assertEquals("[443]", constraints.getJSONObject(1).getJSONArray("port").toString())
        assertEquals("[\"tcp\",\"udp\"]", constraints.getJSONObject(2).getJSONArray("network").toString())
        val dns = config.getJSONObject("dns")
        val servers = dns.getJSONArray("servers")
        val server = (0 until servers.length()).map(servers::getJSONObject).single { it.optString("tag") == "noki-node-dns" }
        assertEquals("tcp", server.getString("type"))
        assertEquals("198.18.0.1", server.getString("server"))
        assertEquals("proxy", server.getString("detour"))
        assertEquals("ipv4_only", dns.getString("strategy"))
        assertEquals("bootstrap", dns.getJSONArray("rules").getJSONObject(0).getString("server"))
        assertEquals("[\"russian.example\"]", dns.getJSONArray("rules").getJSONObject(0).getJSONArray("domain_suffix").toString())
        assertEquals("bootstrap", config.getJSONArray("outbounds").getJSONObject(0).getJSONObject("domain_resolver").getString("server"))
        assertTrue(rules.any { it.optInt("ip_version") == 6 && it.optString("action") == "reject" })
        assertFalse(config.toString().contains("ip_is_private"))
    }

    @Test
    fun explicitVpnDomainPrecedesAnOverlappingCustomBypassForTrafficAndDns() {
        val config = JSONObject(VpnConfigFactory.build(profile(), AdvancedSettings(
            alwaysOnDomains = listOf("full:api.example.com", "full:russian.example", "full:api.googleapis.cn"),
            bypassDomains = listOf("domain:example.com", "domain:googleapis.cn", DomainRulePolicy.RUSSIAN_RESOURCES_RULE),
        ), geosite))
        assertProtectedDnsRoutes(config)
        val traffic = rules(config)
        val primary = traffic.indexOfFirst { it.optString("outbound") == "proxy" }
        val customSuffixes = """["example.com","googleapis.cn"]"""
        val custom = traffic.indexOfFirst { it.optString("outbound") == "direct" && it.optJSONArray("domain_suffix")?.toString() == customSuffixes }
        val russian = traffic.indexOfFirst { it.optJSONArray("domain_suffix")?.toString() == "[\"russian.example\"]" }
        assertTrue(primary in 0 until russian)
        assertTrue(primary in 0 until custom)

        val dnsArray = config.getJSONObject("dns").getJSONArray("rules")
        val dns = (0 until dnsArray.length()).map(dnsArray::getJSONObject)
        val protectedDns = dns.indexOfFirst { it.optString("server") == "noki-node-dns" }
        val customDns = dns.indexOfFirst { it.optString("server") == "bootstrap" && it.optJSONArray("domain_suffix")?.toString() == customSuffixes }
        val russianDns = dns.indexOfFirst { it.optJSONArray("domain_suffix")?.toString() == "[\"russian.example\"]" }
        assertTrue(protectedDns in 0 until russianDns)
        assertTrue(protectedDns in 0 until customDns)
        assertEquals(traffic[primary].getJSONArray("domain").toString(),
            dns[protectedDns].getJSONArray("domain").toString())
    }

    @Test
    fun excludedDomainDnsReusesTheDirectTrafficMatcherOnEveryPrimaryPath() {
        val settings = AdvancedSettings(
            alwaysOnDomains = listOf("full:protected.example"),
            bypassDomains = listOf("domain:local.example", "full:exact.example", "regexp:^corp[.]",
                "geosite:sample", "full:protected.example", DomainRulePolicy.RUSSIAN_RESOURCES_RULE),
        )
        val nokinv = VlessProfile(proxyType = "nokinv", transport = "nokinv", transportMode = "quic",
            security = "tls", host = "node.example", port = "10443", serverName = "node.example",
            nokinvToken = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 7 }),
            nokinvCredentialGeneration = 1)
        val wg = BackendRuWireGuardConfig("203.0.113.10:51820",
            java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 2 }),
            "10.240.1.2/32", listOf("1.1.1.1"), 1280, listOf("0.0.0.0/0"))
        val configs = (primaryProfiles() + nokinv).map {
            JSONObject(VpnConfigFactory.build(it, settings, geosite))
        } + JSONObject(VpnConfigFactory.buildWireGuard(wg, ByteArray(32) { 1 },
            settings.copy(ruRelayEnabled = true), geosite))
        for (config in configs) {
            val trafficMatches = rules(config).filter {
                it.optString("outbound") == "direct" && !it.has("ip_cidr")
            }.map { JSONObject(it.toString()).apply { remove("action"); remove("outbound") } }
            val dns = config.getJSONObject("dns")
            val dnsRules = dns.getJSONArray("rules")
            val underlayMatches = (0 until dnsRules.length()).map(dnsRules::getJSONObject)
                .filter { it.optString("server") == "bootstrap" }
                .map { JSONObject(it.toString()).apply { remove("server") } }
            assertEquals(2, trafficMatches.size)
            assertEquals(trafficMatches.size, underlayMatches.size)
            assertEquals(trafficMatches.map(JSONObject::toString).toSet(), underlayMatches.map(JSONObject::toString).toSet())
            assertTrue(underlayMatches.any { it.optJSONArray("domain_suffix")?.toString() == "[\"russian.example\"]" })
            assertFalse(underlayMatches.any { it.toString().contains("googleapis.cn") })
            val custom = underlayMatches.single { it.toString().contains("local.example") }
            assertTrue(custom.toString().contains("domain_regex"))
            assertTrue(custom.toString().contains("exact.example"))
            assertTrue(custom.toString().contains("sample.example"))
            assertFalse(custom.toString().contains("protected.example"))
            assertFalse(custom.toString().contains("ip_cidr"))
            assertFalse(custom.toString().contains("process"))
            val servers = dns.getJSONArray("servers")
            val underlay = (0 until servers.length()).map(servers::getJSONObject)
                .single { it.optString("tag") == "bootstrap" }
            assertEquals("local", underlay.getString("type"))
            assertFalse(underlay.has("detour"))
            assertEquals("noki-node-dns", dns.getString("final"))
            assertEquals("proxy", servers.getJSONObject(0).getString("detour"))
            assertEquals("hijack-dns", rules(config).first { it.has("port") }.getString("action"))
        }
    }

    @Test
    fun youtubeProtectedDnsPrecedesAnOverlappingDirectDnsException() {
        val config = JSONObject(VpnConfigFactory.build(profile(), AdvancedSettings(
            youtubeNoAdsEnabled = true, bypassDomains = listOf("geosite:youtube"),
        ), geosite, youtubeRemote()))
        assertProtectedDnsRoutes(config)
        val dnsRules = config.getJSONObject("dns").getJSONArray("rules")
        val matches = (0 until dnsRules.length()).map(dnsRules::getJSONObject)
            .filter { it.has("server") && it.toString().contains("googlevideo.com") }
        assertEquals(3, matches.size)
        val preferred = matches.first()
        assertEquals("youtube-node-dns", preferred.getString("server"))
        assertEquals("evaluate", preferred.getString("action"))
        assertEquals("450ms", preferred.getString("timeout"))
        assertFalse(preferred.optBoolean("disable_cache"))
        assertYoutubeDnsGuard(config)
        assertEquals("respond", dnsRules.getJSONObject(2).getString("action"))
        val protected = matches[1]
        assertEquals("youtube-egress-dns", protected.getString("server"))
        assertEquals("1500ms", protected.getString("timeout"))
        assertTrue(protected.getBoolean("disable_cache"))
        val servers = config.getJSONObject("dns").getJSONArray("servers")
        val youtubeDns = (0 until servers.length()).map(servers::getJSONObject).associateBy { it.getString("tag") }
        val egress = youtubeDns.getValue("youtube-egress-dns")
        assertEquals("youtube-ru", egress.getString("detour"))
        assertTrue(egress.getBoolean("dynamic_detour"))
        assertEquals("dns.google", egress.getJSONObject("tls").getString("server_name"))
        val direct = matches.last()
        assertEquals("bootstrap", direct.getString("server"))
        val protectedMatch = JSONObject(protected.toString()).apply {
            remove("server"); remove("timeout"); remove("disable_cache")
        }
        val directMatch = JSONObject(direct.toString()).apply { remove("server") }
        assertEquals(protectedMatch.toString(), directMatch.toString())
        val ordinary = JSONObject(VpnConfigFactory.build(profile(), AdvancedSettings(
            youtubeNoAdsEnabled = true, bypassDomains = listOf("domain:local.example"),
        ), geosite, youtubeRemote()))
        val ordinaryDns = ordinary.getJSONObject("dns").getJSONArray("rules")
        assertFalse(ordinaryDns.getJSONObject(0).toString().contains("local.example"))
        assertEquals("bootstrap", (0 until ordinaryDns.length()).map(ordinaryDns::getJSONObject)
            .single { it.toString().contains("local.example") }.getString("server"))
        val traffic = rules(ordinary)
        assertTrue(traffic.indexOfFirst { it.optString("outbound") == "youtube-ru" } <
            traffic.indexOfFirst { it.toString().contains("local.example") })
        assertEquals("direct", traffic.single { it.toString().contains("local.example") }.getString("outbound"))
    }

    @Test
    fun wireGuardHasOnlyTheReadyRuPeerAndKeepsRussianDirect() {
        val wg = BackendRuWireGuardConfig("203.0.113.10:51820", java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 2 }),
            "10.240.1.2/32", listOf("1.1.1.1"), 1280, listOf("0.0.0.0/0"))
        for (multiHop in listOf(false, true)) {
            val config = JSONObject(VpnConfigFactory.buildWireGuard(wg, ByteArray(32) { 1 },
                AdvancedSettings(ruRelayEnabled = true, multiHop = MultiHopSettings(enabled = multiHop),
                    bypassDomains = listOf(DomainRulePolicy.RUSSIAN_RESOURCES_RULE)), geosite))
            val endpoint = config.getJSONArray("endpoints").getJSONObject(0)
            assertEquals("wireguard", endpoint.getString("type"))
            assertFalse(endpoint.getBoolean("system"))
            assertEquals("10.240.1.2/32", endpoint.getJSONArray("address").getString(0))
            assertEquals(1280, endpoint.getInt("mtu"))
            val peers = endpoint.getJSONArray("peers")
            assertEquals(1, peers.length())
            val peer = peers.getJSONObject(0)
            assertEquals("203.0.113.10", peer.getString("address"))
            assertEquals(51820, peer.getInt("port"))
            assertEquals(wg.serverPublicKey, peer.getString("public_key"))
            assertEquals(5, peer.getInt("persistent_keepalive_interval"))
            assertEquals(1280, config.getJSONArray("inbounds").getJSONObject(0).getInt("mtu"))
            assertEquals("10.240.1.2/32", config.getJSONArray("inbounds").getJSONObject(0).getJSONArray("address").getString(0))
            assertEquals("gvisor", config.getJSONArray("inbounds").getJSONObject(0).getString("stack"))
            assertEquals("1.1.1.1", config.getJSONObject("dns").getJSONArray("servers").getJSONObject(0).getString("server"))
            assertEquals("direct", rules(config).first { it.has("domain_suffix") && it.getJSONArray("domain_suffix").toString().contains("russian.example") }.getString("outbound"))
            assertFalse(config.toString().contains("vless"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            VpnConfigFactory.buildWireGuard(wg, ByteArray(32) { 1 }, AdvancedSettings(), geosite)
        }
    }

    @Test
    fun entryRouteRejectsTheControlDestinationEvenAfterReadiness() {
        val wg = BackendRuWireGuardConfig("203.0.113.10:51820", java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 2 }),
            "10.240.7.2/32", listOf("10.240.7.1"), 1280, listOf("0.0.0.0/0"))
        val route = rules(JSONObject(VpnConfigFactory.buildWireGuard(wg, ByteArray(32) { 1 },
            AdvancedSettings(ruRelayEnabled = true), geosite, entryRouteGateway = "10.240.7.1")))
        assertEquals(6, route[0].getInt("ip_version"))
        assertTrue(route[1].getBoolean("invert"))
        assertEquals("NokiRouteReady", route[1].getJSONArray("rules").getJSONObject(0).getString("clash_mode"))
        assertEquals("reject", route[2].getString("action"))
        assertEquals("10.240.7.1/32", route[2].getJSONArray("ip_cidr").getString(0))
        assertEquals(62101, route[2].getInt("port"))
        assertEquals("sniff", route[3].getString("action"))
        assertEquals("reject", route[4].getString("action"))
        val names = route[4].getJSONArray("domain")
        assertEquals(listOf("entry-route.invalid", "entry-route.invalid."),
            (0 until names.length()).map(names::getString))
        assertEquals("hijack-dns", route[5].getString("action"))
    }

    @Test
    fun knownEmptyAttributeMatchCannotSilentlyRemoveAlwaysVpnProtection() {
        assertThrows(IllegalArgumentException::class.java) {
            VpnConfigFactory.build(profile(), AdvancedSettings(
                alwaysOnDomains = listOf("domain:already-protected.example", "geosite:sample@missing"),
                bypassDomains = listOf("domain:example.org"),
            ), geosite)
        }
        assertThrows(IllegalArgumentException::class.java) {
            VpnConfigFactory.build(profile(), AdvancedSettings(alwaysOnDomains = listOf("geosite:unknown")), geosite)
        }
    }

    @Test
    fun wireGuardDnsListKeepsTheExplicitPrimaryWithoutInventingFailover() {
        val wg = BackendRuWireGuardConfig("203.0.113.10:51820", java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 2 }),
            "10.240.1.2/32", listOf("1.1.1.1", "8.8.8.8"), 1280, listOf("0.0.0.0/0"))
        val config = JSONObject(VpnConfigFactory.buildWireGuard(wg, ByteArray(32) { 1 }, AdvancedSettings(ruRelayEnabled = true), geosite))
        val dns = config.getJSONObject("dns").getJSONArray("servers")
        assertEquals(2, dns.length())
        assertEquals("1.1.1.1", dns.getJSONObject(0).getString("server"))
        assertEquals("local", dns.getJSONObject(1).getString("type"))
        assertFalse(dns.toString().contains("8.8.8.8"))
    }

    @Test
    fun wireGuardTunDnsDoesNotAdvertiseItsRemotePublicResolver() {
        val wg = BackendRuWireGuardConfig("203.0.113.10:51820", java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 2 }),
            "10.240.1.2/32", listOf("1.1.1.1", "8.8.8.8"), 1280, listOf("0.0.0.0/0"))
        val config = JSONObject(VpnConfigFactory.buildWireGuard(wg, ByteArray(32) { 1 },
            AdvancedSettings(ruRelayEnabled = true), geosite))

        val inbound = config.getJSONArray("inbounds").getJSONObject(0)
        assertEquals("hijack", inbound.getString("dns_mode"))
        assertEquals("[\"198.18.0.1\"]", inbound.getJSONArray("dns_address").toString())
        val resolver = config.getJSONObject("dns").getJSONArray("servers").getJSONObject(0)
        assertEquals("tcp", resolver.getString("type"))
        assertEquals("1.1.1.1", resolver.getString("server"))
        assertEquals(53, resolver.getInt("server_port"))
        assertEquals("proxy", resolver.getString("detour"))
    }

    @Test
    fun mixedSelectorsBecomeOrBranchesInsteadOfAndOrSilentDrops() {
        val config = JSONObject(VpnConfigFactory.build(profile(), AdvancedSettings(alwaysOnDomains = listOf(
            "domain:secure.example", "full:exact.example", "regexp:^private[.]", "geosite:sample",
        )), geosite))
        val vpn = rules(config).single { it.optString("outbound") == "proxy" }
        assertEquals("or", vpn.getString("mode"))
        val branches = vpn.getJSONArray("rules")
        assertTrue((0 until branches.length()).any { branches.getJSONObject(it).has("domain_regex") })
        assertTrue(branches.toString().contains("exact.example"))
        assertTrue(branches.toString().contains("sample.example"))
        assertTrue(branches.toString().contains("secure.example"))
    }

    @Test
    fun retiredAndUnsupportedProfilesFailBeforeNativePublication() {
        val invalid = listOf(
            profile().copy(transport = "httpupgrade"), profile().copy(transport = "unknown"),
            profile().copy(transport = "xhttp", transportMode = "packet-up"),
            profile().copy(enableMux = true), profile().copy(randomUserAgent = true),
            profile().copy(allowInsecure = true), profile().copy(spiderX = "/custom"),
        )
        invalid.forEach { candidate -> assertThrows(IllegalArgumentException::class.java) { VpnConfigFactory.buildProbe(candidate) } }
        assertThrows(IllegalArgumentException::class.java) {
            VpnConfigFactory.build(profile(), AdvancedSettings(multiHop = MultiHopSettings(enabled = true)), geosite)
        }
    }

    @Test
    fun probeHasOnlyTheNativeProxyAndNoTunOrGeositeDependency() {
        val probe = JSONObject(VpnConfigFactory.buildProbe(profile()))
        assertFalse(probe.has("inbounds"))
        assertFalse(probe.has("endpoints"))
        assertEquals(1, probe.getJSONArray("outbounds").length())
        assertEquals("vless", probe.getJSONArray("outbounds").getJSONObject(0).getString("type"))
        assertTrue(probe.getJSONObject("route").getBoolean("auto_detect_interface"))
        assertFalse(probe.toString().contains("geosite"))
    }

    @Test
    fun youtubeRemainsWireGuardWhenThePrimaryUsesGamingMode() {
        val primary = VlessProfile(proxyType = "nokinv", transport = "nokinv", security = "tls",
            host = "main.example", port = "443", serverName = "main.example",
            nokinvToken = "A".repeat(43), nokinvCredentialGeneration = 7)
        val config = JSONObject(VpnConfigFactory.build(primary, AdvancedSettings(
            youtubeNoAdsEnabled = true, gamingModeEnabled = true), geosite, youtubeRemote()))
        assertEquals("gaming", config.getJSONArray("outbounds").getJSONObject(0).getString("mode"))
        assertYoutubeTransport(config)
    }

    @Test
    fun youtubeConnectsDirectlyForEveryPrimaryProtocolAndOverridesUserBypass() {
        val settings = AdvancedSettings(youtubeNoAdsEnabled = true, bypassDomains = listOf("geosite:youtube"))
        val naive = profile().copy(proxyType = "naive", transport = "naive", security = "tls", flow = "",
            publicKey = "", shortId = "", vpnUsername = "main-user")
        for (primary in primaryProfiles() + naive) {
            val config = JSONObject(VpnConfigFactory.build(primary, settings, geosite, youtubeRemote()))
            assertYoutubeRoute(config)
            assertYoutubeTransport(config)
            assertEquals(1, config.getJSONArray("endpoints").length())
            assertEquals(primary.host, config.getJSONArray("outbounds").getJSONObject(0).getString("server"))
            val routeRules = rules(config)
            assertTrue(routeRules.indexOfFirst { it.optString("outbound") == "youtube-ru" } <
                routeRules.indexOfFirst { it.optString("outbound") == "direct" && it.toString().contains("googlevideo.com") })
        }
    }

    @Test
    fun youtubeConnectsDirectlyWithoutReplacingTheSelectedNatMultiHopEntry() {
        val session = BackendVpnSessionJsonParser.parse(contractFixture("multihop_session_v2.json"))
        val route = requireNotNull(session.multiHop)
        val settings = AdvancedSettings(youtubeNoAdsEnabled = true, multiHop = route.selection)
        for (candidate in session.endpointCandidates) {
            val profile = EndpointSelector.profileFromCandidate(session, candidate)
            val config = JSONObject(VpnConfigFactory.build(profile, settings, geosite, youtubeRemote()))
            assertYoutubeRoute(config)
            assertYoutubeTransport(config)
            assertEquals(route.entryIp, config.getJSONArray("outbounds").getJSONObject(0).getString("server"))
            assertEquals(candidate.entryPort, config.getJSONArray("outbounds").getJSONObject(0).getInt("server_port"))
        }
    }

    @Test
    fun youtubeConnectsDirectlyAlongsideTheWireGuardEndpointForBothRuRoutes() {
        val wg = BackendRuWireGuardConfig("203.0.113.10:51820", java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 2 }),
            "10.240.1.2/32", listOf("1.1.1.1"), 1280, listOf("0.0.0.0/0"))
        for (multiHop in listOf(false, true)) {
            val settings = AdvancedSettings(ruRelayEnabled = true, youtubeNoAdsEnabled = true,
                multiHop = MultiHopSettings(enabled = multiHop))
            val config = JSONObject(VpnConfigFactory.buildWireGuard(wg, ByteArray(32) { 1 }, settings, geosite, youtubeRemote()))
            assertYoutubeRoute(config)
            assertYoutubeTransport(config)
            assertEquals(2, config.getJSONArray("endpoints").length())
            assertEquals("proxy", config.getJSONArray("endpoints").getJSONObject(0).getString("tag"))
            assertEquals(wg.endpoint.substringBefore(':'), config.getJSONArray("endpoints").getJSONObject(0)
                .getJSONArray("peers").getJSONObject(0).getString("address"))
        }
    }

    @Test
    fun youtubeDisabledDoesNotInstallTheSecondaryRouteAndMissingProfileCannotFallThrough() {
        val disabled = JSONObject(VpnConfigFactory.build(profile(), AdvancedSettings(), geosite, youtubeRemote()))
        assertFalse(disabled.toString().contains("youtube-ru"))
        assertFalse(disabled.toString().contains("203.0.113.5"))
        val missing = JSONObject(VpnConfigFactory.build(profile(), AdvancedSettings(youtubeNoAdsEnabled = true), geosite))
        val youtubeRules = rules(missing).filter { it.toString().contains("googlevideo.com") }
        assertEquals(3, youtubeRules.size)
        assertTrue(youtubeRules.single { it.getString("action") == "reject" }.getBoolean("no_drop"))
        assertEquals(2, youtubeRules.count { it.getString("action") == "route" && it.getString("outbound") == "youtube-ru" })
        assertFalse(missing.has("endpoints"))
        assertNull(VpnConfigFactory.embeddedYoutubeEndpoint(missing.toString()))
        assertFalse(youtubeRules.any { it.getString("action") == "resolve" })
        assertEquals("proxy", missing.getJSONObject("route").getString("final"))
    }

    private fun assertYoutubeRoute(config: JSONObject) {
        assertEquals(1, config.getJSONArray("inbounds").length())
        assertEquals("proxy", config.getJSONObject("route").getString("final"))
        assertFalse(config.getJSONArray("inbounds").getJSONObject(0).getJSONArray("address").toString().contains("10.241"))
        val rejects = rules(config).filter { it.toString().contains("googlevideo.com") && it.optString("action") == "reject" }
        val local = rejects.single()
        assertTrue(local.getBoolean("no_drop"))
        assertTrue(local.toString().contains("redirector.googlevideo.com"))
        assertTrue(local.toString().contains("youtubei.googleapis.com"))
        assertTrue(local.toString().contains("udp"))
        assertTrue(local.toString().contains("443"))
        assertEquals(6, rules(config).first().getInt("ip_version"))
        assertEquals("reject", rules(config).first().getString("action"))
        val youtubeRoutes = rules(config).filter { it.optString("outbound") == "youtube-ru" }.associateBy {
            it.getJSONArray("rules").getJSONObject(1).getJSONArray("network").getString(0)
        }
        assertEquals(setOf("tcp", "udp"), youtubeRoutes.keys)
        assertEquals("120s", youtubeRoutes.getValue("udp").getString("udp_timeout"))
        assertFalse(youtubeRoutes.getValue("tcp").has("udp_timeout"))
        assertFalse(rules(config).any { it.optString("action") == "resolve" })
        val dnsRules = config.getJSONObject("dns").getJSONArray("rules")
        assertYoutubeDnsGuard(config)
        val dns = (0 until dnsRules.length()).map(dnsRules::getJSONObject)
            .filter { it.has("server") && it.toString().contains("googlevideo.com") }
        assertEquals("youtube-node-dns", dns.first().getString("server"))
        assertEquals("450ms", dns.first().getString("timeout"))
        assertFalse(dns.first().optBoolean("disable_cache"))
        assertEquals("youtube-egress-dns", dns[1].getString("server"))
        assertEquals("1500ms", dns[1].getString("timeout"))
        val servers = config.getJSONObject("dns").getJSONArray("servers")
        val transports = (0 until servers.length()).map(servers::getJSONObject).associateBy { it.getString("tag") }
        val primary = transports.getValue("noki-node-dns")
        assertEquals("proxy", primary.getString("detour"))
        assertEquals(JSONObject(primary.toString()).put("tag", "youtube-node-dns").toString(),
            transports.getValue("youtube-node-dns").toString())
        val doh = transports.getValue("youtube-egress-dns")
        assertEquals("8.8.8.8", doh.getString("server"))
        assertEquals("youtube-ru", doh.getString("detour"))
        assertTrue(doh.getBoolean("dynamic_detour"))
        assertEquals("dns.google", doh.getJSONObject("tls").getString("server_name"))
    }

    private fun assertProtectedDnsRoutes(config: JSONObject) {
        val dns = config.getJSONObject("dns")
        val servers = dns.getJSONArray("servers")
        val byTag = (0 until servers.length()).map(servers::getJSONObject).associateBy { it.getString("tag") }
        assertEquals(servers.length(), byTag.size)
        assertEquals("noki-node-dns", dns.getString("final"))
        assertEquals(dns.getString("final"), config.getJSONObject("route").getJSONObject("default_domain_resolver").getString("server"))
        // A missing DNS tag can fall through to a later, overlapping DIRECT rule.
        val rules = dns.getJSONArray("rules")
        val targets = (0 until rules.length()).map(rules::getJSONObject).filter { it.has("server") }
        for (target in targets) assertTrue(target.toString(), byTag.containsKey(target.getString("server")))
        assertEquals("proxy", byTag.getValue("noki-node-dns").getString("detour"))
        assertEquals(listOf("bootstrap"), byTag.filterValues { it.getString("type") == "local" }.keys.toList())
    }

    private fun assertYoutubeTransport(config: JSONObject) {
        val endpoints = config.getJSONArray("endpoints")
        val youtube = (0 until endpoints.length()).map(endpoints::getJSONObject).single { it.getString("tag") == "youtube-ru" }
        assertEquals("wireguard", youtube.getString("type"))
        assertFalse(youtube.getBoolean("system"))
        assertEquals("[\"10.241.0.2/32\"]", youtube.getJSONArray("address").toString())
        assertEquals(1280, youtube.getInt("mtu"))
        assertEquals(java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 8 }), youtube.getString("private_key"))
        val peer = youtube.getJSONArray("peers").getJSONObject(0)
        assertEquals("203.0.113.5", peer.getString("address"))
        assertEquals(51820, peer.getInt("port"))
        assertEquals(25, peer.getInt("persistent_keepalive_interval"))
        assertEquals(VpnConfigFactory.youtubeEndpointConfig(youtubeRemote()),
            VpnConfigFactory.embeddedYoutubeEndpoint(config.toString(2)))
        assertEquals("[\"0.0.0.0/0\"]", peer.getJSONArray("allowed_ips").toString())
        assertFalse(youtube.has("bind_interface"))
        assertFalse(youtube.has("detour"))
        assertFalse(config.getJSONArray("outbounds").toString().contains("youtube-ru"))
    }

    private fun youtubeRemote() = YoutubeConnectionConfig(BackendRuWireGuardConfig("203.0.113.5:51820",
        java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 7 }), "10.241.0.2/32",
        listOf("1.1.1.1"), 1280, listOf("0.0.0.0/0")), ByteArray(32) { 8 })

    private fun primaryProfiles() = listOf(
        profile().copy(transport = "xhttp", transportMode = "stream-up", port = "443", flow = "", path = "/stream", requestHost = "front.example"),
        profile(),
        profile().copy(security = "tls", port = "9443", publicKey = "", shortId = ""),
        profile().copy(proxyType = "hysteria2", transport = "hysteria2", security = "tls", port = "2443", flow = "", publicKey = "", shortId = "", alpn = "h3"),
    )

    private fun rules(config: JSONObject): List<JSONObject> = config.getJSONObject("route").getJSONArray("rules")
        .let { array -> (0 until array.length()).map(array::getJSONObject) }

    private fun profile() = VlessProfile(host = "lv.example", port = "8443",
        uuid = "75e9f9e8-a9f8-4d42-9de1-f91f1a210991", flow = "xtls-rprx-vision", security = "reality",
        serverName = "www.example.com", publicKey = "pOCSkrZRwni5dyxWn1-puxPZBrRqtoyd-dwrRAn4ogk", shortId = "abcd")
}
