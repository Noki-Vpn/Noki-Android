package com.noki.vpn

import com.noki.vpn.data.AppLanguage
import com.noki.vpn.data.DailyStats
import com.noki.vpn.data.VpnConnectionState

internal object ConnectionStateReducer {
    enum class RuntimeAction {
        None,
        Clear,
    }

    data class LogAction(
        val category: String,
        val level: String = "info",
        val message: String,
        val details: String? = null,
        val errorType: String? = null,
        val connectionSuccess: Boolean? = null,
        val endpointRating: String? = null,
    )

    sealed interface Transition {
        data class Normal(
            val state: AppUiState,
            val runtimeAction: RuntimeAction,
            val logAction: LogAction?,
        ) : Transition

        data class TrafficLimit(val state: AppUiState) : Transition

        data class DeviceLimit(val state: AppUiState) : Transition

        data class EmptySelectedApps(val state: AppUiState) : Transition
    }

    fun reduce(
        current: AppUiState,
        state: VpnConnectionState,
        reason: ConnectionReason,
        connectedAtMillis: Long?,
        nowMillis: Long,
        dailyStats: List<DailyStats>,
        endpointRating: String,
        latencyMs: Int? = null,
        isSnapshot: Boolean = false,
        tunPresent: Boolean = state == VpnConnectionState.CONNECTED,
        blockingTunnel: Boolean = false,
    ): Transition {
        val runtimeState = current.copy(tunPresent = tunPresent, blockingTunnel = tunPresent && blockingTunnel)
        val language = current.personalizationSettings.language
        val rawReason = reason.raw
        if (
            state == VpnConnectionState.DISCONNECTED &&
            current.connectionState == VpnConnectionState.FAILED &&
            rawReason.isBlank()
        ) {
            return Transition.Normal(
                state = runtimeState.copy(dailyStats = dailyStats, connectionLatencyMs = null),
                runtimeAction = if (tunPresent) RuntimeAction.None else RuntimeAction.Clear,
                logAction = null,
            )
        }
        if (state == VpnConnectionState.FAILED && reason is ConnectionReason.TrafficLimit) {
            return Transition.TrafficLimit(
                VpnStartStateReducer.freeTrafficLimitState(runtimeState).copy(
                    userProfile = current.userProfile.copy(subscriptionStatus = "limited"),
                ),
            )
        }
        if (state == VpnConnectionState.FAILED && AppErrorMapper.isDeviceLimitReason(rawReason)) {
            return Transition.DeviceLimit(
                runtimeState.copy(
                    connectionState = VpnConnectionState.FAILED,
                    connectionLatencyMs = null,
                    connectedAtMillis = null,
                    connectionReason = AppErrorMapper.deviceLimitMessage(language),
                    inlineMessage = null,
                ),
            )
        }
        if (state == VpnConnectionState.FAILED && reason is ConnectionReason.EmptySelectedApps) {
            return Transition.EmptySelectedApps(
                runtimeState.copy(
                    connectionState = VpnConnectionState.FAILED,
                    connectionLatencyMs = null,
                    connectedAtMillis = null,
                    connectionReason = AppErrorMapper.localizeConnectionReason(language, rawReason),
                    inlineMessage = null,
                    dialog = AppDialog.EmptySelectedApps,
                    dailyStats = dailyStats,
                ),
            )
        }

        val nextConnectedAtMillis = when (state) {
            VpnConnectionState.CONNECTED -> connectedAtMillis ?: current.connectedAtMillis ?: nowMillis
            VpnConnectionState.CONNECTING -> current.connectedAtMillis
            VpnConnectionState.DISCONNECTED,
            VpnConnectionState.FAILED -> null
        }
        val updateRequired = rawReason == "client_update_required"
        val nextState = runtimeState.copy(
            connectionState = state,
            connectionLatencyMs = latencyMs?.takeIf { state == VpnConnectionState.CONNECTED && it > 0 },
            connectedAtMillis = nextConnectedAtMillis,
            connectionReason = if (state == VpnConnectionState.DISCONNECTED || updateRequired) "" else {
                AppErrorMapper.localizeConnectionReason(language, rawReason, failed = state == VpnConnectionState.FAILED)
            },
            inlineMessage = if (updateRequired) null else inlineMessage(language, state, rawReason),
            androidUpdate = if (updateRequired) current.androidUpdate.copy(isRequired = true) else current.androidUpdate,
            dailyStats = dailyStats,
        )
        return Transition.Normal(
            state = nextState,
            runtimeAction = if (tunPresent) RuntimeAction.None else runtimeAction(state),
            logAction = if (!isSnapshot && state != current.connectionState) {
                logAction(state, rawReason, endpointRating)
            } else null,
        )
    }

    private fun inlineMessage(
        language: AppLanguage,
        state: VpnConnectionState,
        reason: String,
    ): String? {
        return when (state) {
            VpnConnectionState.CONNECTED -> tr(language, "VPN подключен", "VPN connected")
            VpnConnectionState.FAILED -> AppErrorMapper.readableVpnError(language, reason)
            VpnConnectionState.CONNECTING -> tr(language, "Подключение…", "Connecting…")
            VpnConnectionState.DISCONNECTED -> null
        }
    }

    private fun runtimeAction(state: VpnConnectionState): RuntimeAction {
        return when (state) {
            VpnConnectionState.CONNECTED -> RuntimeAction.None
            VpnConnectionState.DISCONNECTED,
            VpnConnectionState.FAILED -> RuntimeAction.Clear
            VpnConnectionState.CONNECTING -> RuntimeAction.None
        }
    }

    private fun logAction(
        state: VpnConnectionState,
        reason: String,
        endpointRating: String,
    ): LogAction? {
        return when (state) {
            VpnConnectionState.CONNECTED -> LogAction(
                category = "vpn",
                message = "connect_success",
                connectionSuccess = true,
                endpointRating = endpointRating,
            )
            VpnConnectionState.FAILED -> LogAction(
                category = "vpn",
                level = "error",
                message = "connect_fail",
                details = reason,
                errorType = reason.ifBlank { "connect_fail" },
                connectionSuccess = false,
                endpointRating = endpointRating,
            )
            VpnConnectionState.DISCONNECTED -> LogAction(
                category = "vpn",
                message = "disconnect",
            )
            VpnConnectionState.CONNECTING -> null
        }
    }

    private fun tr(
        language: AppLanguage,
        russian: String,
        english: String,
    ): String {
        return if (language == AppLanguage.RU) russian else english
    }
}
