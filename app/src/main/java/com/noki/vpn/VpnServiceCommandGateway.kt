package com.noki.vpn

import android.content.Context
import com.noki.vpn.vpn.VpnServiceCommands

internal interface VpnServiceCommandGateway {
    fun start()
    fun startTemporary()
    fun stop()
    fun trafficLimitReached(accountId: String)
    fun stopAndRevokeTemporary()
    fun restart()
    fun applyRuntimeSettings()
}

internal class AndroidVpnServiceCommandGateway(
    private val context: Context,
) : VpnServiceCommandGateway {
    override fun start() {
        context.startForegroundService(VpnServiceCommands.startIntent(context, refreshSession = true))
    }

    override fun startTemporary() {
        context.startForegroundService(VpnServiceCommands.temporaryStartIntent(context))
    }

    override fun stop() {
        context.startService(VpnServiceCommands.stopIntent(context))
    }

    override fun trafficLimitReached(accountId: String) {
        context.startService(VpnServiceCommands.trafficLimitIntent(context, accountId))
    }

    override fun stopAndRevokeTemporary() {
        context.startService(VpnServiceCommands.stopAndRevokeTemporaryIntent(context))
    }

    override fun restart() {
        context.startService(VpnServiceCommands.restartIntent(context))
    }

    override fun applyRuntimeSettings() {
        context.startService(VpnServiceCommands.applySettingsIntent(context))
    }
}
