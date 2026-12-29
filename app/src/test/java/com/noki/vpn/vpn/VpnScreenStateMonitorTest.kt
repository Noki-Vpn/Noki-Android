package com.noki.vpn.vpn

import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VpnScreenStateMonitorTest {
    @Test
    fun unlockingIsSeparateFromTurningOnTheDisplayAndStopsWithTheMonitor() {
        val context = RuntimeEnvironment.getApplication()
        val main = shadowOf(Looper.getMainLooper())
        var unlocks = 0
        val monitor = VpnScreenStateMonitor(context, onScreenStateChanged = {}, onUserUnlocked = { unlocks++ })
        monitor.start()
        try {
            context.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
            main.idle()
            assertEquals(0, unlocks)
            context.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT))
            main.idle()
            assertEquals(1, unlocks)
            context.sendBroadcast(Intent(Intent.ACTION_USER_UNLOCKED))
            main.idle()
            assertEquals(2, unlocks)
        } finally { monitor.stop() }
        context.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT))
        main.idle()
        assertEquals(2, unlocks)
    }

    @Test
    fun `leaving Doze is emitted once while the screen stays off`() {
        val context = RuntimeEnvironment.getApplication()
        val power = context.getSystemService(PowerManager::class.java)
        val shadowPower = shadowOf(power)
        shadowPower.setIsInteractive(false)
        shadowPower.setIsDeviceIdleMode(true)
        val screenChanges = mutableListOf<Boolean>()
        var exits = 0
        val monitor = VpnScreenStateMonitor(context, onScreenStateChanged = screenChanges::add,
            onDeviceIdleExit = { exits++ })

        monitor.start()
        try {
            context.sendBroadcast(Intent(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(0, exits)

            shadowPower.setIsDeviceIdleMode(false)
            repeat(2) { context.sendBroadcast(Intent(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)) }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, exits)
            assertEquals(emptyList<Boolean>(), screenChanges)
        } finally { monitor.stop() }
    }
}
