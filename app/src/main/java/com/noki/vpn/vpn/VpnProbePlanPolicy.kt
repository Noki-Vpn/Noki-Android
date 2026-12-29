package com.noki.vpn.vpn

import com.noki.vpn.data.NokiBackendConfig

object VpnProbePlanPolicy {
    const val TOTAL_TIMEOUT_MILLIS = 10_000L
    const val STARTUP_TOTAL_TIMEOUT_MILLIS = 3_000L
    const val WATCHDOG_TOTAL_TIMEOUT_MILLIS = 4_000L
    // Give the first relay one full libbox request (3.9 s) plus dispatch slack.
    // The final relay keeps all native retries, including delayed peer installation.
    const val FIRST_RELAY_ACK_MILLIS = 4_100L

    // A direct selection gets a single native 2.5 s attempt per check instead
    // of two nested retries. A roaming WireGuard peer has a different budget.
    const val DIRECT_HANDOVER_ACK_MS = 2_650L
    const val HANDOVER_RETRY_MS = 250L
    const val TUN_SAMPLE_MS = 6_000L

    // Warm WireGuard route selection retries a lost ACK with the same generation
    // (two 3.9 s attempts within libbox's 8 s deadline). Allow dispatch overhead.
    const val ENTRY_ROUTE_RECHECK_TIMEOUT_MILLIS = 8_500L

    // The relay can be ready slightly before the exit. Fit quick retries inside
    // the previous four-second grace window, counting time spent on the wire.
    private val exitRetryAtMs = longArrayOf(300, 900, 2_000, 4_000)

    fun exitRetryDelayMs(failedChecks: Int, elapsedMs: Long): Long? {
        if (failedChecks >= 3 && elapsedMs >= exitRetryAtMs.last()) return null
        val target = exitRetryAtMs.getOrNull(failedChecks - 1) ?: return null
        return (target - elapsedMs).coerceAtLeast(100L)
    }

    data class ProbeTarget(
        val key: String,
        val url: String,
    )

    private val targets = listOf(
        ProbeTarget(
            key = "api",
            url = NokiBackendConfig.backendProbeHealthUrl,
        ),
        ProbeTarget(
            key = "cloudflare",
            url = "https://cp.cloudflare.com/generate_204",
        ),
        ProbeTarget(
            key = "gstatic",
            url = "https://www.gstatic.com/generate_204",
        ),
    )

    @Suppress("UNUSED_PARAMETER")
    fun connectedTargets(recovery: Boolean): List<ProbeTarget> {
        return targets
    }

    fun candidateTargets(): List<ProbeTarget> = targets
}
