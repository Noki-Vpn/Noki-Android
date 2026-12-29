package com.noki.vpn.vpn

import com.noki.vpn.data.EndpointRankingPolicy

internal data class UnderlyingNetworkSnapshot(
    val kind: EndpointRankingPolicy.NetworkKind,
    val signature: String,
    val vpnShouldBeMetered: Boolean,
    val details: String,
    val network: android.net.Network? = null,
    val dnsSignature: String = "",
    // Link metadata can change while the Android Network and its live sockets remain usable.
    val linkSignature: String = "",
) {
    fun sameMetadata(other: UnderlyingNetworkSnapshot): Boolean =
        dnsSignature == other.dnsSignature && linkSignature == other.linkSignature &&
            vpnShouldBeMetered == other.vpnShouldBeMetered
}
