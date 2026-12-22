package com.noki.vpn.vpn

object VpnTunnelPolicy {
    const val MTU: Int = 1500
    const val DNS_SERVER: String = "198.18.0.1"
    // Keep the captured families stable when switching exits on the same TUN.
    const val TUN_IPV6 = "fd4e:6f6b:69ff::2"
}
