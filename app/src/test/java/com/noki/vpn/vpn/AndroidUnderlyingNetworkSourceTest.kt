package com.noki.vpn.vpn

import com.noki.vpn.data.EndpointRankingPolicy
import com.noki.vpn.data.clientLatencyTargetKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowConnectivityManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidUnderlyingNetworkSourceTest {
    @Test fun foreignNodeIcmpUsesThePhysicalWifiInterfaceInsteadOfTheActiveVpn() = kotlinx.coroutines.runBlocking {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val manager = context.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val shadow = shadowOf(manager)
        shadow.clearAllNetworks()
        fun network(id: Int, type: Int, transport: Int, name: String): android.net.Network {
            val network = org.robolectric.shadows.ShadowNetwork.newInstance(id)
            val info = org.robolectric.shadows.ShadowNetworkInfo.newInstance(android.net.NetworkInfo.DetailedState.CONNECTED,
                type, 0, true, true)
            val caps = org.robolectric.util.ReflectionHelpers.callConstructor(android.net.NetworkCapabilities::class.java).apply {
                javaClass.getDeclaredMethod("addTransportType", Int::class.javaPrimitiveType).invoke(this, transport)
                for (capability in listOf(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET,
                    android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED,
                    android.net.NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)) {
                    javaClass.getDeclaredMethod("addCapability", Int::class.javaPrimitiveType).invoke(this, capability)
                }
                javaClass.getDeclaredMethod(if (transport != android.net.NetworkCapabilities.TRANSPORT_VPN) "addCapability" else "removeCapability",
                    Int::class.javaPrimitiveType).invoke(this, android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            }
            shadow.addNetwork(network, info)
            shadow.setNetworkCapabilities(network, caps)
            shadow.setLinkProperties(network, android.net.LinkProperties().apply { interfaceName = name })
            shadow.setActiveNetworkInfo(info)
            return network
        }
        val wifi = network(101, android.net.ConnectivityManager.TYPE_WIFI, android.net.NetworkCapabilities.TRANSPORT_WIFI, "wlan0")
        network(102, android.net.ConnectivityManager.TYPE_VPN, android.net.NetworkCapabilities.TRANSPORT_VPN, "tun9")
        assertEquals(wifi, AndroidUnderlyingNetworkSource(context).currentSnapshot()?.network)
        val calls = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String>>()
        val sampler = com.noki.vpn.data.ClientLatencySampler(context = context, boundIcmpPing = { ip, name ->
            calls += ip to name
            if (ip.endsWith(".1")) 21 else 48
        })
        val nodes = listOf(com.noki.vpn.data.RuForeignNode("one", "FR", "FR", probeIp = "203.0.113.1"),
            com.noki.vpn.data.RuForeignNode("two", "NL", "NL", probeIp = "203.0.113.2"))
        val measured = sampler.measureNodes(nodes, ::clientLatencyTargetKey,
            { it.probeHost }, { it.probePort }, { it.probeIp })
        assertEquals(listOf(21, 48), measured.values.sorted())
        assertEquals(mapOf("one" to 21, "two" to 48), sampler.recentExitLatencies(nodes))
        assertTrue(sampler.recentExitLatencies(listOf(nodes.first().copy(probeIp = "203.0.113.9"))).isEmpty())
        assertEquals(setOf("203.0.113.1" to "wlan0", "203.0.113.2" to "wlan0"), calls.toSet())
        val mobile = org.robolectric.shadows.ShadowNetwork.newInstance(103)
        shadow.setLinkProperties(mobile, android.net.LinkProperties().apply { interfaceName = "rmnet0" })
        val server = com.noki.vpn.data.VpnServer("one", "FR", "FR", "fr", "example.invalid", null, true,
            probeIp = "203.0.113.1")
        val locations = listOf(com.noki.vpn.data.ServerLocation("fr", "FR", "France", "", "example.invalid",
            isOnline = true, servers = listOf(server)))
        calls.clear()
        assertEquals(listOf(21), sampler.measure(locations) { mobile }.values.toList())
        var admissions = 0
        assertTrue(sampler.measure(locations) { if (++admissions == 1) mobile else wifi }.isEmpty())
        assertEquals(listOf("203.0.113.1" to "rmnet0", "203.0.113.1" to "rmnet0"), calls.toList())
        shadow.removeNetwork(wifi)
        assertTrue(sampler.recentExitLatencies(nodes).isEmpty())
        assertEquals(emptyMap<String, Int>(), sampler.measureNodes(nodes,
            { it.id }, { it.probeHost }, { it.probePort }, { it.probeIp }))
        assertEquals(2, calls.size)
    }
    @Test
    fun `connection signature is physical while link metadata tracks addresses and routes`() {
        val network = org.robolectric.shadows.ShadowNetwork.newInstance(101)
        fun links(addresses: List<String>, gateway: String = "192.0.2.1") = android.net.LinkProperties().apply {
            interfaceName = "wlan0"
            val addAddress = javaClass.getDeclaredMethod("addLinkAddress", android.net.LinkAddress::class.java)
            addresses.forEach {
                val address = org.robolectric.util.ReflectionHelpers.callConstructor(android.net.LinkAddress::class.java,
                    org.robolectric.util.ReflectionHelpers.ClassParameter.from(String::class.java, it))
                addAddress.invoke(this, address)
            }
            val route = org.robolectric.util.ReflectionHelpers.callConstructor(android.net.RouteInfo::class.java,
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(android.net.IpPrefix::class.java,
                    android.net.IpPrefix(java.net.InetAddress.getByName("0.0.0.0"), 0)),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(java.net.InetAddress::class.java, java.net.InetAddress.getByName(gateway)),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(String::class.java, "wlan0"))
            javaClass.getDeclaredMethod("addRoute", android.net.RouteInfo::class.java).invoke(this, route)
        }
        fun signature(value: android.net.LinkProperties) = AndroidUnderlyingNetworkSource.connectionSignature(
            network, EndpointRankingPolicy.NetworkKind.WIFI, value)
        val addresses = listOf("192.0.2.2/24", "2001:db8::2/64")
        val original = signature(links(addresses))
        assertTrue(AndroidUnderlyingNetworkSource.connectionSignature(
            network, EndpointRankingPolicy.NetworkKind.WIFI, links(addresses), 8) !=
            AndroidUnderlyingNetworkSource.connectionSignature(
                network, EndpointRankingPolicy.NetworkKind.WIFI, links(addresses), 9))
        val reordered = links(addresses.reversed()).apply {
            javaClass.getDeclaredMethod("addDnsServer", java.net.InetAddress::class.java)
                .invoke(this, java.net.InetAddress.getByName("192.0.2.53"))
        }
        assertEquals(original, signature(reordered))
        val updatedIp = links(listOf("192.0.2.3/24", "2001:db8::2/64"))
        val updatedRoute = links(addresses, "192.0.2.254")
        val addedIp = links(addresses + "2001:db8::3/64")
        assertEquals(original, signature(updatedIp))
        assertEquals(original, signature(updatedRoute))
        assertEquals(original, signature(addedIp))
        val initialLinks = AndroidUnderlyingNetworkSource.linkSignature(links(addresses))
        assertEquals(initialLinks, AndroidUnderlyingNetworkSource.linkSignature(reordered))
        assertNotEquals(initialLinks, AndroidUnderlyingNetworkSource.linkSignature(updatedIp))
        assertNotEquals(initialLinks, AndroidUnderlyingNetworkSource.linkSignature(updatedRoute))
        assertNotEquals(initialLinks, AndroidUnderlyingNetworkSource.linkSignature(addedIp))
        assertNotEquals(original, AndroidUnderlyingNetworkSource.connectionSignature(
            org.robolectric.shadows.ShadowNetwork.newInstance(102), EndpointRankingPolicy.NetworkKind.WIFI, links(addresses)))
    }

    @Test
    fun `resolver changes update the DNS signature without exposing identities in diagnostics`() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val connectivity = shadowOf(context.getSystemService(android.net.ConnectivityManager::class.java))
        connectivity.clearAllNetworks()
        val wifi = physicalNetwork(connectivity, 101, wifi = true, validated = true)
        val source = AndroidUnderlyingNetworkSource(context)
        fun snapshot(ip: String, host: String?, active: Boolean = true): UnderlyingNetworkSnapshot {
            val links = android.net.LinkProperties().apply {
                javaClass.getDeclaredMethod("addDnsServer", java.net.InetAddress::class.java)
                    .invoke(this, java.net.InetAddress.getByName(ip))
                javaClass.getDeclaredMethod("setUsePrivateDns", Boolean::class.javaPrimitiveType)
                    .invoke(this, active)
                javaClass.getDeclaredMethod("setPrivateDnsServerName", String::class.java)
                    .invoke(this, host)
            }
            connectivity.setLinkProperties(wifi, links)
            return checkNotNull(source.currentSnapshot())
        }

        val first = snapshot("192.0.2.53", "one.example")
        val changedIp = snapshot("192.0.2.54", "one.example")
        val changedName = snapshot("192.0.2.54", "two.example")
        assertNotEquals(first.dnsSignature, changedIp.dnsSignature)
        assertNotEquals(changedIp.dnsSignature, changedName.dnsSignature)
        assertEquals(first.details, changedIp.details)
        assertEquals(changedIp.details, changedName.details)
        assertTrue(first.details.contains("dns_count=1;"))
        assertTrue(first.details.contains("private_dns=true"))
        assertFalse(first.details.contains("192.0.2.53"))
        assertFalse(first.details.contains("one.example"))
        val automatic = snapshot("192.0.2.54", null)
        val disabled = snapshot("192.0.2.54", null, active = false)
        assertTrue(automatic.details.contains("private_dns=true"))
        assertTrue(disabled.details.contains("private_dns=false"))
        assertNotEquals(automatic.dnsSignature, disabled.dnsSignature)
    }

    @Test
    fun `Android link property callbacks reach the debounced monitor`() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val manager = context.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val scheduler = HandlerDelayedTaskScheduler(android.os.Handler(android.os.Looper.getMainLooper()))
        val monitor = VpnNetworkMonitor.android(context, AndroidUnderlyingNetworkSource(context), scheduler, 25L)
        var observations = 0
        monitor.start { observations++ }
        try {
            val callback = shadowOf(manager).networkCallbacks.single { it !is VpnNetworkMonitor.Companion.DefaultNetworkCallback }
            val network = org.robolectric.shadows.ShadowNetwork.newInstance(101)
            callback.onLinkPropertiesChanged(network, android.net.LinkProperties())
            callback.onLinkPropertiesChanged(network, android.net.LinkProperties())
            shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(25))
            assertEquals(1, observations)
        } finally { monitor.stop() }
    }

    @Test
    fun `default network change refreshes selection without declaring physical loss`() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val connectivity = shadowOf(context.getSystemService(android.net.ConnectivityManager::class.java))
        connectivity.clearAllNetworks()
        val wifi = physicalNetwork(connectivity, 101, wifi = true, validated = true)
        val mobile = physicalNetwork(connectivity, 102, wifi = false, validated = true)
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val monitor = VpnNetworkMonitor.android(context, AndroidUnderlyingNetworkSource(context), HandlerDelayedTaskScheduler(handler), 25L)
        val observed = mutableListOf<UnderlyingNetworkSnapshot?>()
        val lost = mutableListOf<android.net.Network>()
        monitor.start(onNetworkLost = { lost += it }) { observed += it.candidate }
        try {
            shadowOf(handler.looper).idleFor(java.time.Duration.ofMillis(25))
            val callback = connectivity.networkCallbacks.single { it is VpnNetworkMonitor.Companion.DefaultNetworkCallback }
            val before = observed.size
            callback.onLost(wifi)
            callback.onAvailable(mobile)
            shadowOf(handler.looper).idleFor(java.time.Duration.ofMillis(25))
            assertEquals(before + 1, observed.size)
            assertTrue(lost.isEmpty())
        } finally { monitor.stop() }
    }

    @Test
    fun `Android UID blocking selects an unblocked alternative and publishes unblock`() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val connectivity = shadowOf(context.getSystemService(android.net.ConnectivityManager::class.java))
        connectivity.clearAllNetworks()
        val wifi = physicalNetwork(connectivity, 101, wifi = true, validated = true)
        val cellular = physicalNetwork(connectivity, 102, wifi = false, validated = false)
        val source = AndroidUnderlyingNetworkSource(context)
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val monitor = VpnNetworkMonitor.android(context, source, HandlerDelayedTaskScheduler(handler), 25L)
        val emitted = mutableListOf<UnderlyingNetworkObservation<UnderlyingNetworkSnapshot>>()
        fun dispatch() = shadowOf(handler.looper).idleFor(java.time.Duration.ofMillis(25))

        monitor.start(onObservation = emitted::add)
        try {
            val callback = connectivity.networkCallbacks.single { it !is VpnNetworkMonitor.Companion.DefaultNetworkCallback }
            callback.onAvailable(wifi)
            callback.onAvailable(cellular)
            dispatch()
            assertEquals(wifi, emitted.single().candidate?.network)

            callback.onBlockedStatusChanged(wifi, true)
            assertEquals(1, emitted.size)
            dispatch()
            assertEquals(UnderlyingNetworkAvailability.Unvalidated, emitted.last().availability)
            assertEquals(cellular, emitted.last().candidate?.network)

            callback.onBlockedStatusChanged(cellular, true)
            dispatch()
            assertEquals(UnderlyingNetworkAvailability.Blocked, emitted.last().availability)
            assertNull(emitted.last().candidate)
            assertNull(source.currentSnapshot())

            callback.onBlockedStatusChanged(wifi, false)
            callback.onCapabilitiesChanged(wifi, org.robolectric.shadows.ShadowNetworkCapabilities.newInstance())
            shadowOf(handler.looper).idle()
            assertEquals(wifi, emitted.last().candidate?.network)
            assertEquals(UnderlyingNetworkAvailability.Validated, emitted.last().availability)
            val afterUnblock = emitted.size
            shadowOf(handler.looper).idleFor(java.time.Duration.ofSeconds(6))
            assertEquals(afterUnblock, emitted.size)
            assertTrue(callback === connectivity.networkCallbacks.single { it !is VpnNetworkMonitor.Companion.DefaultNetworkCallback })
        } finally { monitor.stop() }
    }

    @Test
    fun `missing unblock is reconciled only by fresh Android status and stale callbacks stay ignored`() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val connectivity = shadowOf(context.getSystemService(android.net.ConnectivityManager::class.java))
        connectivity.clearAllNetworks()
        val wifi = physicalNetwork(connectivity, 101, wifi = true, validated = true)
        val source = AndroidUnderlyingNetworkSource(context)
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val monitor = VpnNetworkMonitor.android(context, source, HandlerDelayedTaskScheduler(handler), 25L)
        val emitted = mutableListOf<UnderlyingNetworkAvailability>()
        val lost = mutableListOf<android.net.Network>()
        val main = shadowOf(handler.looper)
        monitor.start(onNetworkLost = lost::add) { emitted += it.availability }
        try {
            val old = connectivity.networkCallbacks.single { it !is VpnNetworkMonitor.Companion.DefaultNetworkCallback }
            old.onAvailable(wifi)
            old.onBlockedStatusChanged(wifi, true)
            main.idleFor(java.time.Duration.ofMillis(25))
            assertEquals(UnderlyingNetworkAvailability.Blocked, emitted.single())
            main.idleFor(java.time.Duration.ofSeconds(1))
            val fresh = connectivity.networkCallbacks.single { it !is VpnNetworkMonitor.Companion.DefaultNetworkCallback }
            assertTrue(old !== fresh)
            fresh.onAvailable(wifi)
            old.onBlockedStatusChanged(wifi, false)
            old.onLost(wifi)
            main.idleFor(java.time.Duration.ofMillis(25))
            assertTrue(emitted.all { it == UnderlyingNetworkAvailability.Blocked })
            assertNull(source.currentSnapshot())
            assertTrue(lost.isEmpty())

            fresh.onBlockedStatusChanged(wifi, false)
            main.idle()
            assertEquals(UnderlyingNetworkAvailability.Validated, emitted.last())
            assertEquals(wifi, source.currentSnapshot()?.network)
            main.idleFor(java.time.Duration.ofSeconds(6))
            assertTrue(fresh === connectivity.networkCallbacks.single { it !is VpnNetworkMonitor.Companion.DefaultNetworkCallback })
            fresh.onLost(wifi)
            assertEquals(listOf(wifi), lost)
        } finally { monitor.stop() }
    }

    @Test
    fun `a current registration can clear a block retained across registration changes`() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val connectivity = shadowOf(context.getSystemService(android.net.ConnectivityManager::class.java))
        connectivity.clearAllNetworks()
        val wifi = physicalNetwork(connectivity, 101, wifi = true, validated = true)
        val source = AndroidUnderlyingNetworkSource(context)
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val monitor = VpnNetworkMonitor.android(context, source, HandlerDelayedTaskScheduler(handler), 25L)
        val emitted = mutableListOf<UnderlyingNetworkObservation<UnderlyingNetworkSnapshot>>()
        fun dispatch() = shadowOf(handler.looper).idleFor(java.time.Duration.ofMillis(25))

        monitor.start { }
        val old = connectivity.networkCallbacks.single { it !is VpnNetworkMonitor.Companion.DefaultNetworkCallback }
        old.onAvailable(wifi)
        old.onBlockedStatusChanged(wifi, true)
        dispatch()
        monitor.start(onObservation = emitted::add)
        try {
            val current = connectivity.networkCallbacks.single { it !is VpnNetworkMonitor.Companion.DefaultNetworkCallback }
            current.onAvailable(wifi)
            old.onBlockedStatusChanged(wifi, false)
            dispatch()
            assertEquals(UnderlyingNetworkAvailability.Blocked, emitted.single().availability)
            assertNull(source.currentSnapshot())

            current.onBlockedStatusChanged(wifi, false)
            dispatch()
            assertEquals(UnderlyingNetworkAvailability.Validated, emitted.last().availability)
            assertEquals(wifi, source.currentSnapshot()?.network)

            current.onBlockedStatusChanged(wifi, true)
            dispatch()
            assertEquals(UnderlyingNetworkAvailability.Blocked, emitted.last().availability)

            current.onLost(wifi)
            // ConnectivityManager may still return metadata while the loss callback is being delivered.
            current.onBlockedStatusChanged(wifi, true)
            dispatch()
            assertEquals(UnderlyingNetworkAvailability.Validated, emitted.last().availability)
            assertEquals(wifi, source.currentSnapshot()?.network)

            // A network that disappeared while the callback was stopped cannot leave a block on a reused handle.
            current.onAvailable(wifi)
            current.onBlockedStatusChanged(wifi, true)
            monitor.stop()
            connectivity.removeNetwork(wifi)
            assertNull(source.currentSnapshot())
            val replacement = physicalNetwork(connectivity, 101, wifi = true, validated = true)
            assertEquals(replacement, source.currentSnapshot()?.network)
        } finally { monitor.stop() }
    }

    private fun physicalNetwork(
        connectivity: ShadowConnectivityManager,
        id: Int,
        wifi: Boolean,
        validated: Boolean,
    ): android.net.Network {
        val network = org.robolectric.shadows.ShadowNetwork.newInstance(id)
        val info = org.robolectric.shadows.ShadowNetworkInfo.newInstance(android.net.NetworkInfo.DetailedState.CONNECTED,
            if (wifi) android.net.ConnectivityManager.TYPE_WIFI else android.net.ConnectivityManager.TYPE_MOBILE,
            0, true, true)
        val capabilities = org.robolectric.shadows.ShadowNetworkCapabilities.newInstance()
        shadowOf(capabilities).apply {
            addTransportType(if (wifi) android.net.NetworkCapabilities.TRANSPORT_WIFI else android.net.NetworkCapabilities.TRANSPORT_CELLULAR)
            addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
            addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
            if (validated) addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }
        connectivity.addNetwork(network, info)
        connectivity.setNetworkCapabilities(network, capabilities)
        return network
    }

    @Test
    fun `dual Wi-Fi and cellular capabilities use Wi-Fi for ranking and handover`() {
        assertEquals(
            EndpointRankingPolicy.NetworkKind.WIFI,
            AndroidUnderlyingNetworkSource.networkKind(
                hasWifiTransport = true,
                hasCellularTransport = true,
            ),
        )
    }
}
