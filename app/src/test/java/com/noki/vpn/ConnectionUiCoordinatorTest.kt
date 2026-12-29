package com.noki.vpn

import com.noki.vpn.data.VpnConnectionState
import com.noki.vpn.data.AppLanguage
import com.noki.vpn.data.PersonalizationSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionUiCoordinatorTest {
    @Test
    fun `known and unknown service reasons are parsed once`() {
        assertEquals(ConnectionReason.PermissionDenied, ConnectionReason.parse("permission_denied"))
        assertEquals(ConnectionReason.EmptySelectedApps, ConnectionReason.parse("empty_selected_apps"))
        assertEquals(ConnectionReason.TrafficLimit, ConnectionReason.parse("traffic_limit"))
        assertEquals(ConnectionReason.Unknown("future_reason"), ConnectionReason.parse("future_reason"))
    }

    @Test
    fun `runtime start and readiness failures have distinct messages`() {
        assertEquals(
            "Could not start the VPN. Restart Noki and try again.",
            AppErrorMapper.readableVpnError(AppLanguage.EN, "core_start_error"),
        )
        assertEquals(
            "Could not verify the VPN connection. Check your network or choose another server.",
            AppErrorMapper.readableVpnError(AppLanguage.EN, "runtime_readiness_error"),
        )
        assertEquals(
            "No response through VPN",
            AppErrorMapper.localizeConnectionReason(AppLanguage.EN, "runtime_readiness_error"),
        )
    }

    @Test
    fun `unknown VPN failures keep raw details in diagnostics only`() {
        val raw = "connect(203.0.113.1) failed with token=test_secret"
        for (language in AppLanguage.entries) {
            val result = ConnectionUiCoordinator().reduce(
                current = AppUiState(personalizationSettings = PersonalizationSettings(language = language)),
                state = VpnConnectionState.FAILED,
                reason = ConnectionReason.parse(raw),
                connectedAtMillis = null, nowMillis = 1L, dailyStats = emptyList(), endpointRating = "",
            ) as ConnectionStateReducer.Transition.Normal
            for (text in listOf(result.state.connectionReason, result.state.inlineMessage.orEmpty())) {
                assertTrue(text.contains("VPN-01"))
                assertTrue(!text.contains("203.0.113") && !text.contains("test_secret"))
            }
            assertEquals(raw, result.logAction?.details)
            assertEquals(raw, result.logAction?.errorType)
            assertEquals("", AppErrorMapper.localizeConnectionReason(language, ""))
            assertTrue(AppErrorMapper.localizeConnectionReason(language, "", failed = true).contains("VPN-01"))
            assertTrue(AppErrorMapper.readableVpnError(language, "").contains("VPN-01"))
        }
    }

    @Test
    fun `known VPN failures have short labels and localized instructions`() {
        for (reason in listOf(
            "entry_route_not_confirmed", "ru_entry_unavailable", "ru_wireguard_session_timeout",
            "ru_wireguard_authorization_revoked", "watchdog_recovery_exhausted_lockdown",
            "underlay_recovery_exhausted", "settings_unavailable", "profile_prepare_error", "temporary_vpn_prepare_error",
        )) {
            for (language in AppLanguage.entries) {
                val compact = AppErrorMapper.localizeConnectionReason(language, reason)
                val details = AppErrorMapper.readableVpnError(language, reason)
                assertTrue(reason, compact.length in 1..35)
                assertTrue(reason, details.length > compact.length)
                for (text in listOf(compact, details)) {
                    assertTrue(reason, !text.contains("VPN-01") && !text.contains(reason))
                    assertEquals(reason, language == AppLanguage.RU, text.any { it in 'А'..'я' })
                }
            }
        }
    }

    @Test
    fun `empty selected apps produces typed dialog transition`() {
        val transition = ConnectionUiCoordinator().reduce(
            current = AppUiState(),
            state = VpnConnectionState.FAILED,
            reason = ConnectionReason.EmptySelectedApps,
            connectedAtMillis = null,
            nowMillis = 1L,
            dailyStats = emptyList(),
            endpointRating = "",
        )

        assertTrue(transition is ConnectionStateReducer.Transition.EmptySelectedApps)
    }

    @Test
    fun `traffic limit notice is emitted once per reached session`() {
        val coordinator = ConnectionUiCoordinator()

        assertEquals(
            ConnectionUiCoordinator.LimitNoticeDecision(true, true),
            coordinator.limitNotice(limitReached = true, forceDialog = false, hasActiveDialog = false),
        )
        assertEquals(
            ConnectionUiCoordinator.LimitNoticeDecision(false, false),
            coordinator.limitNotice(limitReached = true, forceDialog = false, hasActiveDialog = false),
        )
        coordinator.limitNotice(limitReached = false, forceDialog = false, hasActiveDialog = false)
        assertEquals(
            ConnectionUiCoordinator.LimitNoticeDecision(true, true),
            coordinator.limitNotice(limitReached = true, forceDialog = false, hasActiveDialog = false),
        )
    }
}
