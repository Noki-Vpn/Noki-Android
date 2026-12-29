package com.noki.vpn.vpn

object VpnHandoverPolicy {
    // Hold a working cellular path only during a soft return to Wi-Fi.
    // Explicit loss, suspension or a UID block bypass the hold immediately.
    internal class WifiReturn {
        private var candidate: String? = null
        private var dueAt = 0L

        // The system can already report Wi-Fi while its first callback is still queued.
        @Synchronized
        fun canKeepCellular(wifi: String, nowMillis: Long): Boolean =
            candidate != wifi || nowMillis < dueAt

        @Synchronized
        fun remainingMillis(eligibleWifi: String?, nowMillis: Long): Long {
            if (candidate != eligibleWifi) {
                candidate = eligibleWifi
                dueAt = nowMillis + 5_000L
            }
            return if (candidate == null) 0L else (dueAt - nowMillis).coerceAtLeast(0L)
        }
    }

    enum class Action {
        NoAction,
        FreshStart,
        RebindNetwork,
    }

    fun action(hasTunnel: Boolean, activeSignature: String?, nextSignature: String): Action = when {
        !hasTunnel -> Action.FreshStart
        activeSignature == nextSignature -> Action.NoAction
        else -> Action.RebindNetwork
    }
}
