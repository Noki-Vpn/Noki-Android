package com.noki.vpn.vpn

import org.junit.Assert.assertEquals
import org.junit.Test

class VpnProbePlanPolicyTest {
    @Test
    fun newRuLeaseRetriesEarlyWithoutExtendingTheGraceWindow() {
        var elapsed = 0L
        val checks = mutableListOf(elapsed)
        while (true) {
            elapsed += VpnProbePlanPolicy.exitRetryDelayMs(checks.size, elapsed) ?: break
            checks += elapsed
        }
        assertEquals(listOf(0L, 300L, 900L, 2_000L, 4_000L), checks)
        assertEquals(100L, VpnProbePlanPolicy.exitRetryDelayMs(1, 3_000))
        assertEquals(100L, VpnProbePlanPolicy.exitRetryDelayMs(2, 6_100))
        assertEquals(null, VpnProbePlanPolicy.exitRetryDelayMs(3, 9_200))
    }

    @Test
    fun routineProbeUsesIndependentTargetsInStableOrder() {
        assertEquals(
            listOf("api", "cloudflare", "gstatic"),
            VpnProbePlanPolicy.connectedTargets(recovery = false).map { it.key },
        )
    }

    @Test
    fun recoveryUsesTheSameBoundedTargetSet() {
        assertEquals(
            VpnProbePlanPolicy.connectedTargets(recovery = false),
            VpnProbePlanPolicy.connectedTargets(recovery = true),
        )
        assertEquals(3_000L, VpnProbePlanPolicy.STARTUP_TOTAL_TIMEOUT_MILLIS)
        assertEquals(10_000L, VpnProbePlanPolicy.TOTAL_TIMEOUT_MILLIS)
    }
}
