package com.noki.vpn.vpn

import org.junit.Assert.assertEquals
import org.junit.Test

class VpnHandoverPolicyTest {
    @Test
    fun unstableWifiCannotResetWorkingCellularFlows() {
        val returning = VpnHandoverPolicy.WifiReturn()
        assertEquals(5_000L, returning.remainingMillis("wifi1", 0))
        assertEquals(2_000L, returning.remainingMillis("wifi1", 3_000))
        assertEquals(0L, returning.remainingMillis(null, 3_500))
        assertEquals(5_000L, returning.remainingMillis("wifi1", 4_000))
        assertEquals(5_000L, returning.remainingMillis("wifi2", 7_000))
        assertEquals(0L, returning.remainingMillis("wifi2", 12_000))
        assertEquals(0L, returning.remainingMillis("wifi2", 12_001))
        // A lost, suspended or UID-blocked cellular network is never eligible.
        assertEquals(0L, returning.remainingMillis(null, 12_002))
    }

    @Test
    fun changedUnderlyingWithTunnelRebindsTheExistingRuntime() {
        assertEquals(
            VpnHandoverPolicy.Plan(
                action = VpnHandoverPolicy.Action.RebindNetwork,
                strategy = VpnPreparationStrategy.CachedFirst,
            ),
            VpnHandoverPolicy.plan(
                hasTunnel = true,
                activeSignature = "wifi-100",
                nextSignature = "cell-101",
            ),
        )
    }

    @Test
    fun unchangedUnderlyingDoesNothing() {
        assertEquals(
            VpnHandoverPolicy.Action.NoAction,
            VpnHandoverPolicy.plan(
                hasTunnel = true,
                activeSignature = "wifi-100",
                nextSignature = "wifi-100",
            ).action,
        )
    }

    @Test
    fun missingTunnelUsesFreshStartWithTransientCacheFallback() {
        val plan = VpnHandoverPolicy.plan(
            hasTunnel = false,
            activeSignature = null,
            nextSignature = "wifi-100",
        )

        assertEquals(VpnHandoverPolicy.Action.FreshStart, plan.action)
        assertEquals(VpnPreparationStrategy.CachedFirst, plan.strategy)
    }
}
