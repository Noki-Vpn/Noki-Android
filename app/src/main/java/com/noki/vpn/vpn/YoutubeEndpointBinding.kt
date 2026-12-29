package com.noki.vpn.vpn

import com.noki.vpn.data.SettingsRepository
import com.noki.vpn.data.VpnConnectionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Applies a YouTube grant to the live core without replacing the main tunnel. */
internal class YoutubeEndpointBinding(
    private val youtube: YoutubeConnection,
    private val runtime: VpnConnectionOrchestrator,
    private val probes: VpnReadinessProbes,
    private val repository: SettingsRepository,
    private val scope: CoroutineScope,
    private val scheduler: DelayedTaskScheduler,
    private val isActiveAccount: () -> Boolean,
    private val networkSignature: () -> String?,
    private val recoveryMeasurementPending: () -> Boolean,
) {
    fun cancel() = scheduler.cancel(this)

    suspend fun repair(config: YoutubeConnectionConfig) {
        runtime.withLifecycleLock {
            if (!isConnected() || runtime.transitionSnapshot().active || !isActive(config)) return@withLifecycleLock
            val repaired = runtime.updateYoutubeEndpoint(VpnConfigFactory.youtubeEndpointConfig(config), force = true)
            if (!repaired) schedule()
            repository.recordAppLog(
                "vpn",
                message = if (repaired) "youtube_peer_reopened" else "youtube_peer_reopen_failed",
            )
        }
    }

    private fun isConnected() = isActiveAccount() && runtime.currentState() == VpnConnectionState.CONNECTED

    fun schedule(attempt: Int = 0) {
        val delayMillis = when (attempt) {
            0, 1, 2 -> 500L
            3 -> 2_000L
            4 -> 4_000L
            5 -> 8_000L
            else -> 15_000L
        }
        scheduler.schedule(this, delayMillis) update@{
            if (runtime.currentState() == VpnConnectionState.CONNECTING || runtime.transitionSnapshot().active) {
                schedule(attempt)
                return@update
            }
            val owner = runtime.snapshot().owner ?: return@update
            if (!isConnected()) return@update
            scope.launch {
                runtime.withLifecycleLock {
                    if (!isConnected() || runtime.snapshot().owner != owner) return@withLifecycleLock
                    val settings = runtime.currentSettings() ?: return@withLifecycleLock
                    val config = youtube.configFor(settings)
                    val applied = runCatching {
                        val endpoint = config?.let(VpnConfigFactory::youtubeEndpointConfig)
                        runtime.updateYoutubeEndpoint(endpoint.orEmpty())
                    }.getOrDefault(false)
                    if (applied) return@withLifecycleLock
                    if (attempt == 2) {
                        if (config != null) runtime.updateYoutubeEndpoint("")
                        repository.recordAppLog(
                            "vpn", level = "error", message = "youtube_endpoint_apply_failed",
                        )
                    }
                    // A renewed grant may not republish identical key material. Retry only the
                    // desired endpoint, re-reading the live grant (including expiry) on each attempt.
                    val retry = if (youtube.configFor(settings) === config) (attempt + 1).coerceAtMost(6) else 0
                    schedule(retry)
                }
            }
        }
    }

    private fun isActive(config: YoutubeConnectionConfig): Boolean =
        runtime.currentSettings()?.let(youtube::configFor) === config

    suspend fun probe(config: YoutubeConnectionConfig, quic: Boolean): Boolean? {
        runtime.activeTransitionJob()?.let { transition ->
            if (withTimeoutOrNull(2_000) { transition.join(); true } != true) return null
        }
        val network = networkSignature() ?: return null
        val owner = runtime.snapshot().owner ?: return null
        fun current(): Boolean = isConnected() &&
            runtime.snapshot().owner == owner && !runtime.transitionSnapshot().active &&
            networkSignature() == network &&
            isActive(config)
        val applied = runtime.withLifecycleLock {
            if (!current() || recoveryMeasurementPending()) return@withLifecycleLock false
            val updated = runtime.updateYoutubeEndpoint(VpnConfigFactory.youtubeEndpointConfig(config))
            if (!updated && current()) schedule()
            updated
        }
        if (!applied) return null
        // libbox shares a single measurement slot with main readiness and entry-route selection.
        // Never wait for that slot while holding the lifecycle lock.
        return withTimeoutOrNull(7_000L) {
            probes.withSlot {
                if (!current() || recoveryMeasurementPending()) return@withSlot null
                // Native timeout starts at preparation, not at measurement.run().
                val probe = runtime.prepareYoutubeProbe(quic) ?: return@withSlot null
                try {
                    val result = EndpointProbeRunner.awaitNativeProbe(probe.measure, probe.cancel)
                    if (result.issue == VpnCoreIssue.MEASUREMENT_BUSY || !current()) null
                    else VpnReadinessPolicy.accept(result.delayMs)
                } finally { probe.cancel() }
            }
        }
    }

}
