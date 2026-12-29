package com.noki.vpn.data

/** Existing state is not readable; treating it as a new install would erase data. */
class SettingsUnavailableException(val reason: Reason) : IllegalStateException("settings_unavailable") {
    enum class Reason { UNAVAILABLE, CORRUPT }
}
