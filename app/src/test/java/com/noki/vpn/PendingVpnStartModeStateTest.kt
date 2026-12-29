package com.noki.vpn

import androidx.lifecycle.SavedStateHandle
import com.noki.vpn.vpn.VpnRuntimeMode
import org.junit.Assert.assertEquals
import org.junit.Test

class PendingVpnStartModeStateTest {
    @Test
    fun `result received before startup is consumed exactly once after recreation`() {
        val handle = SavedStateHandle()
        PendingVpnStartModeState(handle).begin(VpnRuntimeMode.AUTH_TEMP)
        PendingVpnStartModeState(handle).recordResult(true)
        val restored = PendingVpnStartModeState(handle)
        assertEquals(VpnRuntimeMode.AUTH_TEMP to true, restored.consumeResult())
        assertEquals(null, restored.consumeResult())
        restored.recordResult(true)
        assertEquals(null, restored.consumeResult())
    }

    @Test
    fun `denial and explicit cancellation never create a granted start`() {
        val handle = SavedStateHandle()
        val pending = PendingVpnStartModeState(handle)
        pending.begin(VpnRuntimeMode.ACCOUNT)
        pending.recordResult(false)
        assertEquals(VpnRuntimeMode.ACCOUNT to false, pending.consumeResult())
        pending.begin(VpnRuntimeMode.AUTH_TEMP)
        pending.clear()
        pending.recordResult(true)
        assertEquals(null, pending.consumeResult())
    }

    @Test
    fun `auth temp mode survives activity state holder recreation`() {
        val handle = SavedStateHandle()
        PendingVpnStartModeState(handle).mode = VpnRuntimeMode.AUTH_TEMP

        val recreated = PendingVpnStartModeState(handle)

        assertEquals(VpnRuntimeMode.AUTH_TEMP, recreated.mode)
    }

    @Test
    fun `invalid saved mode fails closed to account`() {
        val handle = SavedStateHandle(mapOf("pending_vpn_start_mode" to "unknown"))

        assertEquals(VpnRuntimeMode.ACCOUNT, PendingVpnStartModeState(handle).mode)
    }
}
