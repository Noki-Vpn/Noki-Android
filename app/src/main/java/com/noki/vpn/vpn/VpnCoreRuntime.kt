package com.noki.vpn.vpn

internal interface VpnCoreRuntime {
    fun start(config: String, tunFd: Int, routingRules: AppVpnRoutingRules.Ready? = null): Boolean

    // Only retained-TUN recovery explicitly admits a selected, unblocked INTERNET candidate.
    fun startForUnderlay(config: String, tunFd: Int, routingRules: AppVpnRoutingRules.Ready?,
                         underlay: UnderlyingNetworkSnapshot): Boolean = start(config, tunFd, routingRules)

    fun rebindNetwork(underlay: UnderlyingNetworkSnapshot? = null): Boolean

    fun refreshNetworkMetadata(underlay: UnderlyingNetworkSnapshot): Boolean = true

    fun invalidateDns(): Boolean = false

    fun updateYoutubeEndpoint(config: String, force: Boolean = false): Boolean = false
    fun prepareYoutubeProbe(quic: Boolean): VpnReadinessProbe? = null
    fun youtubeStalledTransports(): Int = 0
    fun tunResponseState(windowMillis: Long): Int = 0

    fun wake()

    fun stop()

    fun cancelMeasureDelay()

    fun measureDelay(targetUrl: String, timeoutMillis: Long): VpnProbeResult

    fun prepareReadinessCandidates(targetUrls: List<String>, timeoutMillis: Long, watchdog: Boolean = false): VpnReadinessProbe

    fun prepareEntryRoute(exitNodeId: String, generation: Long, enrollment: Boolean): VpnReadinessProbe =
        VpnReadinessProbe(measure = { VpnProbeResult(null) }, cancel = {})

    fun nokiNvCarrier(): String
}

internal class VpnReadinessProbe(
    val measure: () -> VpnProbeResult,
    val cancel: () -> Unit,
)

internal data class VpnProbeResult(
    val delayMs: Long?,
    val issue: VpnCoreIssue? = null,
)
