package com.noki.vpn.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EndpointStartupPreflightPolicyTest {
    @Test
    fun localQueueSaturationOnlyKeepsAnUntestedPortAsAnUnpenalizedFallback() {
        fun select(fallback: Boolean?) = EndpointStartupPreflightPolicy.selectWithTcpPrecheck(
            listOf(tcpCandidate("a"), tcpCandidate("b")), emptyMap(),
            EndpointRankingPolicy.NetworkKind.WIFI, 0L, { 0 },
            canReach = { candidate ->
                if (candidate.code == "a") DeviceLatency.preflightResult { skipped -> skipped(); null }
                else fallback
            },
        )
        val verified = select(true)
        assertEquals("b", verified.selected?.code)
        assertTrue(verified.failedTcpCodes.isEmpty())
        assertTrue(verified.hasReachablePrecheck)
        val fallback = select(false)
        assertEquals("a", fallback.selected?.code)
        assertEquals(listOf("b"), fallback.failedTcpCodes)
        assertFalse(fallback.shouldPenalizeFailedTcp)
        assertFalse(fallback.hasReachablePrecheck)
    }

    @Test
    fun actualTcpTimeoutNeverBecomesAnUntestedFallback() {
        val checked = mutableListOf<String>()
        val result = EndpointStartupPreflightPolicy.selectWithTcpPrecheck(
            listOf(tcpCandidate("a"), tcpCandidate("b")), emptyMap(),
            EndpointRankingPolicy.NetworkKind.WIFI, 0L, { 0 },
            canReach = { candidate ->
                checked += candidate.code
                DeviceLatency.preflightResult { null }
            },
        )
        assertEquals(null, result.selected)
        assertEquals(listOf("a", "b"), checked)
        assertEquals(checked, result.failedTcpCodes)
        assertFalse(result.shouldPenalizeFailedTcp)
    }

    @Test
    fun nativeSecurityPolicyRejectsPacketUpgradeAndUnspecifiedXhttpMode() {
        val stream = tcpCandidate("stream").copy(transport = "xhttp", transportMode = "stream-up", flow = null)
        assertTrue(EndpointSecurityPolicy.isAllowedCandidate(stream))
        for (candidate in listOf(stream.copy(transportMode = "packet-up"),
            stream.copy(transportMode = null), stream.copy(transport = "httpupgrade"),
            stream.copy(transport = "unknown"))) {
            assertFalse(candidate.code, EndpointSecurityPolicy.isAllowedCandidate(candidate))
        }
        assertTrue(EndpointSecurityPolicy.isAllowedCandidate(tcpCandidate("vision")))
        assertTrue(EndpointSecurityPolicy.isAllowedCandidate(tcpCandidate("tls").copy(security = "tls")))
        assertTrue(EndpointSecurityPolicy.isAllowedCandidate(hysteriaCandidate("hy2")))
    }

    @Test
    fun autoReachesHysteriaAfterAllTcpFailuresInOneSelectionOnEveryNetwork() {
        for (network in EndpointRankingPolicy.NetworkKind.entries) {
            val checked = mutableListOf<String>()
            val result = EndpointStartupPreflightPolicy.selectWithTcpPrecheck(
                candidates = (1..4).map { tcpCandidate("tcp$it") } + hysteriaCandidate("hy2"),
                health = emptyMap(),
                networkKind = network,
                nowMillis = 0L,
                rotationIndex = { 0 },
                canReach = { checked += it.code; false },
            )

            assertEquals(network.name, "hy2", result.selected?.code)
            assertEquals(setOf("tcp1", "tcp2", "tcp3", "tcp4"), checked.toSet())
            assertEquals(4, checked.size)
            assertFalse(result.shouldPenalizeFailedTcp)
        }
    }

    @Test
    fun unprovenHysteriaDoesNotValidateEarlierTcpFailures() {
        val result = EndpointStartupPreflightPolicy.selectWithTcpPrecheck(
            candidates = listOf(tcpCandidate("tcp"), hysteriaCandidate("hy2")),
            health = emptyMap(),
            networkKind = EndpointRankingPolicy.NetworkKind.CELLULAR,
            nowMillis = 0L,
            rotationIndex = { 0 },
            canReach = { false },
        )

        assertEquals("hy2", result.selected?.code)
        assertFalse(result.shouldPenalizeFailedTcp)
    }
}
