package com.noki.vpn.vpn

object VpnHandoverPolicy {
    // Hold a working cellular path only during a soft return to Wi-Fi.
    // Explicit loss, suspension or a UID block bypass the hold immediately.
    internal class WifiReturn {
        private var candidate: String? = null
        private var dueAt = 0L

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

    data class Plan(
        val action: Action,
        val strategy: VpnPreparationStrategy,
    )

    fun plan(
        hasTunnel: Boolean,
        activeSignature: String?,
        nextSignature: String?,
    ): Plan {
        return when {
            !hasTunnel -> Plan(
                Action.FreshStart,
                strategy = VpnPreparationStrategy.CachedFirst,
            )
            activeSignature == nextSignature -> Plan(
                Action.NoAction,
                strategy = VpnPreparationStrategy.CachedFirst,
            )
            else -> Plan(
                Action.RebindNetwork,
                strategy = VpnPreparationStrategy.CachedFirst,
            )
        }
    }
}
