package com.noki.vpn.vpn

import android.content.Context
import android.content.Intent

enum class VpnRuntimeMode {
    ACCOUNT,
    AUTH_TEMP,
}

object VpnServiceStartCommandPolicy {
    enum class ActiveStartDecision { QueueAfterCleanup, CoalesceWithRestart, Ignore }

    enum class TemporaryStopDecision { NotRequested, StopAndRevoke, RevokeOnly }

    internal fun activeStartDecision(operation: VpnConnectionOperation?): ActiveStartDecision = when (operation) {
        VpnConnectionOperation.STOP -> ActiveStartDecision.QueueAfterCleanup
        VpnConnectionOperation.RESTART -> ActiveStartDecision.CoalesceWithRestart
        VpnConnectionOperation.CONNECTION, null -> ActiveStartDecision.Ignore
    }

    data class StartOptions(
        val strategy: VpnPreparationStrategy,
        val runtimeMode: VpnRuntimeMode = VpnRuntimeMode.ACCOUNT,
    )

    val temporary = StartOptions(VpnPreparationStrategy.FreshOnly, VpnRuntimeMode.AUTH_TEMP)

    fun startOptions(
        isNullIntent: Boolean,
        action: String?,
        refreshSessionExtra: Boolean,
    ): StartOptions {
        if (action == VpnServiceCommands.ACTION_START_TEMPORARY) return temporary
        val isSystemAlwaysOn = action == SYSTEM_VPN_SERVICE_ACTION
        val forceRefreshSession = isNullIntent || isSystemAlwaysOn || refreshSessionExtra
        return StartOptions(
            strategy = if (forceRefreshSession) VpnPreparationStrategy.FreshWithCachedFallback else VpnPreparationStrategy.CachedFirst,
            runtimeMode = VpnRuntimeMode.ACCOUNT,
        )
    }

    internal fun requiresSettings(action: String?) = when (action) {
        VpnServiceCommands.ACTION_STOP, VpnServiceCommands.ACTION_STOP_AND_REVOKE_TEMPORARY,
        VpnServiceCommands.ACTION_QUERY_STATE -> false
        else -> true
    }

    internal fun shouldRetryRevoke(action: String?) =
        action != VpnServiceCommands.ACTION_START_TEMPORARY && action != VpnServiceCommands.ACTION_STOP_AND_REVOKE_TEMPORARY

    fun temporaryStopDecision(
        action: String?,
        runtimeMode: VpnRuntimeMode,
    ): TemporaryStopDecision {
        if (action != VpnServiceCommands.ACTION_STOP_AND_REVOKE_TEMPORARY) return TemporaryStopDecision.NotRequested
        return if (runtimeMode == VpnRuntimeMode.AUTH_TEMP) {
            TemporaryStopDecision.StopAndRevoke
        } else {
            TemporaryStopDecision.RevokeOnly
        }
    }

    private const val SYSTEM_VPN_SERVICE_ACTION = "android.net.VpnService"
}

/** Intent contract shared by the app, the quick settings tile and VPN notifications. */
internal object VpnServiceCommands {
    private const val ACTION_START = "com.noki.vpn.START"
    const val ACTION_START_TEMPORARY = "com.noki.vpn.START_TEMPORARY"
    const val ACTION_STOP = "com.noki.vpn.STOP"
    const val ACTION_TRAFFIC_LIMIT = "com.noki.vpn.TRAFFIC_LIMIT"
    const val EXTRA_LIMIT_ACCOUNT = "limit_account"
    const val EXTRA_RELEASE_RU_ENTRY = "release_ru_entry"
    const val ACTION_STOP_AND_REVOKE_TEMPORARY =
        "com.noki.vpn.STOP_AND_REVOKE_AUTH_TEMP"
    const val ACTION_RESTART = "com.noki.vpn.RESTART"
    const val ACTION_QUERY_STATE = "com.noki.vpn.QUERY_STATE"
    const val EXTRA_REFRESH_LATENCY = "refresh_latency"
    const val ACTION_APPLY_SETTINGS = "com.noki.vpn.APPLY_SETTINGS"
    private const val EXTRA_REFRESH_SESSION = "refresh_session"

    private fun command(context: Context, action: String) =
        Intent(context, AppVpnService::class.java).setAction(action)

    fun startIntent(context: Context, refreshSession: Boolean = false): Intent =
        command(context, ACTION_START).putExtra(EXTRA_REFRESH_SESSION, refreshSession)

    fun temporaryStartIntent(context: Context) = command(context, ACTION_START_TEMPORARY)

    fun stopIntent(context: Context, releaseRuEntry: Boolean = true) =
        command(context, ACTION_STOP).apply {
            if (!releaseRuEntry) putExtra(EXTRA_RELEASE_RU_ENTRY, false)
        }

    fun trafficLimitIntent(context: Context, accountId: String): Intent =
        command(context, ACTION_TRAFFIC_LIMIT).putExtra(EXTRA_LIMIT_ACCOUNT, accountId)

    fun stopAndRevokeTemporaryIntent(context: Context) = command(context, ACTION_STOP_AND_REVOKE_TEMPORARY)

    fun restartIntent(context: Context) = command(context, ACTION_RESTART)

    fun queryStateIntent(context: Context, refreshLatency: Boolean = false): Intent =
        command(context, ACTION_QUERY_STATE).putExtra(EXTRA_REFRESH_LATENCY, refreshLatency)

    fun applySettingsIntent(context: Context) = command(context, ACTION_APPLY_SETTINGS)

    fun startOptions(intent: Intent?) = VpnServiceStartCommandPolicy.startOptions(
        isNullIntent = intent == null,
        action = intent?.action,
        refreshSessionExtra = intent?.getBooleanExtra(EXTRA_REFRESH_SESSION, false) == true,
    )
}
