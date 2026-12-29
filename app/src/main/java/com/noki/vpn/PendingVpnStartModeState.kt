package com.noki.vpn

import androidx.lifecycle.SavedStateHandle
import com.noki.vpn.vpn.VpnRuntimeMode

internal class PendingVpnStartModeState(
    private val savedStateHandle: SavedStateHandle,
) {
    var mode: VpnRuntimeMode
        get() = runCatching {
            VpnRuntimeMode.valueOf(
                savedStateHandle.get<String>(KEY_PENDING_VPN_START_MODE).orEmpty(),
            )
        }.getOrDefault(VpnRuntimeMode.ACCOUNT)
        set(value) {
            savedStateHandle[KEY_PENDING_VPN_START_MODE] = value.name
        }

    val awaitingResult: Boolean get() = savedStateHandle.get<Boolean>(KEY_START_REQUESTED) == true &&
        savedStateHandle.get<Boolean>(KEY_PERMISSION_RESULT) == null

    fun begin(value: VpnRuntimeMode) {
        mode = value
        savedStateHandle[KEY_START_REQUESTED] = true
        savedStateHandle.remove<Boolean>(KEY_PERMISSION_RESULT)
    }

    fun recordResult(granted: Boolean) {
        if (awaitingResult) savedStateHandle[KEY_PERMISSION_RESULT] = granted
    }

    fun consumeResult(): Pair<VpnRuntimeMode, Boolean>? {
        if (savedStateHandle.get<Boolean>(KEY_START_REQUESTED) != true) return null
        val result = savedStateHandle.get<Boolean>(KEY_PERMISSION_RESULT) ?: return null
        val request = mode to result
        clear()
        return request
    }

    fun clear() {
        savedStateHandle.remove<Boolean>(KEY_START_REQUESTED)
        savedStateHandle.remove<Boolean>(KEY_PERMISSION_RESULT)
    }

    private companion object {
        const val KEY_PENDING_VPN_START_MODE = "pending_vpn_start_mode"
        const val KEY_START_REQUESTED = "vpn_start_requested"
        const val KEY_PERMISSION_RESULT = "vpn_permission_result"
    }
}
