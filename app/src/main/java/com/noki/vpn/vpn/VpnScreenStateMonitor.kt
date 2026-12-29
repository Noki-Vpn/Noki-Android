package com.noki.vpn.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager

internal class VpnScreenStateMonitor(
    private val context: Context,
    private val onScreenStateChanged: (Boolean) -> Unit,
    private val onDeviceIdleExit: () -> Unit = {},
    private val onUserUnlocked: () -> Unit = {},
) {
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private var registered = false
    private var screenOn = false
    private var deviceIdle = false
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!registered) return
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON -> updateScreenState(true)
                Intent.ACTION_SCREEN_OFF -> updateScreenState(false)
                Intent.ACTION_USER_PRESENT, Intent.ACTION_USER_UNLOCKED -> onUserUnlocked()
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> updateDeviceIdleState()
            }
        }
    }

    fun isInteractive(): Boolean = powerManager.isInteractive

    fun start() {
        if (registered) return
        screenOn = isInteractive()
        deviceIdle = powerManager.isDeviceIdleMode
        context.registerReceiver(
            receiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(Intent.ACTION_USER_UNLOCKED)
                addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            },
        )
        registered = true
    }

    private fun updateDeviceIdleState() {
        val idle = powerManager.isDeviceIdleMode
        val exitedIdle = deviceIdle && !idle
        deviceIdle = idle
        updateScreenState(isInteractive())
        if (exitedIdle) onDeviceIdleExit()
    }

    private fun updateScreenState(next: Boolean) {
        if (screenOn == next) return
        screenOn = next
        onScreenStateChanged(next)
    }

    fun holdOverdueProbe(lateByMillis: Long, onOverdue: (String) -> Unit): CancelableTask? {
        val interactive = powerManager.isInteractive
        onOverdue("late_ms=$lateByMillis; screen_on=$interactive; idle=${powerManager.isDeviceIdleMode}")
        if (interactive) return null
        val timeout = 2 * VpnProbePlanPolicy.WATCHDOG_TOTAL_TIMEOUT_MILLIS +
            ConnectedWatchdogPolicy.FAILURE_RETRY_MS + VpnProbePlanPolicy.TOTAL_TIMEOUT_MILLIS
        val lock = runCatching {
            powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Noki:VpnWatchdog").apply {
                setReferenceCounted(false)
                acquire(timeout)
            }
        }.onFailure { SafeLog.w("AppVpnService", "Could not keep the overdue VPN check awake", it) }
            .getOrNull() ?: return null
        return CancelableTask { if (lock.isHeld) lock.release() }
    }

    fun stop() {
        if (!registered) return
        runCatching { context.unregisterReceiver(receiver) }
        registered = false
    }
}
