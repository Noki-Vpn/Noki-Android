package com.noki.vpn.vpn

import android.content.Context
import android.content.Intent
import com.noki.vpn.NokiQuickSettingsTileService
import com.noki.vpn.data.VpnConnectionState
import com.noki.vpn.vpn.AppVpnService.LiveRuntimeState

/** Only the newest service can publish state, commit settings or operate the foreground notification. */
internal class VpnServicePublication(private val context: Context) {
    // The global owner is a token. It must not retain an Android Service after onDestroy.
    private val token = Any()

    init {
        synchronized(lock) { owner = token }
    }

    fun isCurrent() = owner === token

    fun <T> ifCurrent(action: () -> T): T? = synchronized(lock) {
        if (isCurrent()) action() else null
    }

    fun reset() = ifCurrent {
        state = disconnected.copy(revision = state.revision + 1)
    }

    fun publish(
        status: VpnConnectionState,
        connectedAtMillis: Long?,
        mode: VpnRuntimeMode,
        carrier: String,
        reason: String?,
        tunPresent: Boolean,
        latencyLocationCode: String?,
        latencyMs: Int?,
    ) = ifCurrent {
        val previous = state
        val connected = status == VpnConnectionState.CONNECTED
        val sameConnection = previous.state == status && previous.connectedAtMillis == connectedAtMillis &&
            previous.runtimeMode == mode && previous.ruSessionId == null
        val next = LiveRuntimeState(
            revision = previous.revision + 1,
            state = status,
            connectedAtMillis = connectedAtMillis.takeIf { connected },
            runtimeMode = mode,
            nokiNvCarrier = carrier.takeIf { connected }.orEmpty(),
            reason = (reason ?: previous.reason.takeIf { previous.state == status })?.takeIf(String::isNotEmpty),
            blockingTunnel = status == VpnConnectionState.FAILED && tunPresent,
            tunPresent = tunPresent,
            latencyMs = if (connected) latencyMs?.takeIf { it > 0 } ?: previous.latencyMs.takeIf { sameConnection } else null,
        )
        state = next
        context.sendBroadcast(next.toIntent(reason, latencyLocationCode))
        NokiQuickSettingsTileService.requestTileRefresh(context)
    }

    private fun LiveRuntimeState.toIntent(eventReason: String?, location: String?) =
        Intent(AppVpnService.ACTION_STATE_CHANGED)
            .setPackage(context.packageName)
            .putExtra(AppVpnService.EXTRA_PUBLICATION_REVISION, revision)
            .putExtra(AppVpnService.EXTRA_STATE, this.state.name)
            .putExtra(AppVpnService.EXTRA_REASON, eventReason.orEmpty())
            .putExtra(AppVpnService.EXTRA_CONNECTED_AT, connectedAtMillis ?: 0L)
            .putExtra(AppVpnService.EXTRA_RUNTIME_MODE, runtimeMode.name)
            .putExtra(AppVpnService.EXTRA_NOKINV_CARRIER, nokiNvCarrier)
            .putExtra(AppVpnService.EXTRA_TUN_PRESENT, tunPresent)
            .putExtra(AppVpnService.EXTRA_BLOCKING_TUNNEL, blockingTunnel)
            .also { intent ->
                location?.takeIf(String::isNotBlank)?.let { intent.putExtra(AppVpnService.EXTRA_LATENCY_LOCATION_CODE, it) }
                latencyMs?.let { intent.putExtra(AppVpnService.EXTRA_LATENCY_MS, it) }
            }

    companion object {
        private val lock = Any()
        @Volatile private var owner: Any? = null
        private val disconnected = LiveRuntimeState(VpnConnectionState.DISCONNECTED, null, VpnRuntimeMode.ACCOUNT)

        @Volatile var state = disconnected
            private set
    }
}
