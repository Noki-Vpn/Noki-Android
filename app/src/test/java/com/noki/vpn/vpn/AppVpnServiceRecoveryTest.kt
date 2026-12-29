package com.noki.vpn.vpn

import android.os.Looper
import com.noki.vpn.data.BackendException
import com.noki.vpn.data.SettingsRepository
import com.noki.vpn.data.SettingsUnavailableException
import com.noki.vpn.data.EndpointSelectionMode
import com.noki.vpn.data.RuntimeProfilePolicy
import com.noki.vpn.data.VpnConnectionState
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf

internal class AppVpnServiceRecoveryTest : AppVpnServiceTestFixture() {
    @Test
    fun blockedRecoveryReplacesTunnelOnlyWhenApplicationRulesDiffer() = runBlocking {
        for (changed in listOf(false, true)) {
            val fixture = Fixture(this, probeFallback = true, workingEndpoint = null)
            fixture.enableKillSwitch()
            fixture.saveSettings(fixture.savedSettings().copy(filterMode = com.noki.vpn.data.AppFilterMode.ALL_APPS))
            fixture.startPrepared(EndpointSelectionMode.MANUAL, freshRecovery = true)
            assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
            val retained = object : TunHandle {
                override val fd = 9
                override val routingRules = AppVpnRoutingRules.Ready(disallowedPackages =
                    setOf(fixture.service.packageName) + if (changed) setOf("old.exclusion") else emptySet())
                var closed = false
                override fun close() { closed = true }
            }
            fixture.orchestrator.replaceTunnel(retained)
            fixture.workingEndpoint = "tcp1"
            fixture.invoke("reconnectFailedClosedVpn", false, fixture.savedSettings())
            fixture.orchestrator.activeTransitionJob()!!.join()
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
            assertEquals(changed, retained.closed)
            assertEquals(changed, fixture.orchestrator.currentTunnel() !== retained)
            fixture.stop(1)
            fixture.orchestrator.activeTransitionJob()!!.join()
        }
    }

    @Test
    fun killSwitchRetainsTunnelAcrossFailuresAndRestartUntilExplicitStop() = runBlocking {
        val fixture = Fixture(this)
        fixture.enableKillSwitch()
        fixture.useOfflinePreparation()
        val tunnel = fixture.orchestrator.currentTunnel()
        fixture.prepareFailure(java.io.IOException("network lost"))
        assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
        assertEquals(tunnel, fixture.orchestrator.currentTunnel())
        assertFalse(shadowOf(fixture.service).isStoppedBySelf)

        fixture.prepareFailure(IllegalStateException("auth_required"))
        assertEquals(tunnel, fixture.orchestrator.currentTunnel())
        fixture.invoke("restartVpn", VpnPreparationStrategy.FreshOnly)
        fixture.orchestrator.activeTransitionJob()!!.join()
        assertEquals(tunnel, fixture.orchestrator.currentTunnel())
        assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())

        fixture.stop(1)
        fixture.orchestrator.activeTransitionJob()!!.join()
        assertNull(fixture.orchestrator.currentTunnel())
        assertEquals(VpnConnectionState.DISCONNECTED, fixture.orchestrator.currentState())
    }

    @Test
    fun killSwitchKeepsFailedStartupAndInvalidatedReadinessBlocked() = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = null)
        fixture.enableKillSwitch()
        fixture.startPrepared()
        assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
        org.junit.Assert.assertNotNull(fixture.orchestrator.currentTunnel())
        fixture.stop(1)
        fixture.orchestrator.activeTransitionJob()!!.join()

        fixture.onProbe = { fixture.orchestrator.invalidate() }
        fixture.startPrepared()
        org.junit.Assert.assertNotNull(fixture.orchestrator.currentTunnel())
        fixture.stop(2)
        fixture.orchestrator.activeTransitionJob()!!.join()
    }

    @Test
    fun transientPreparationFailuresKeepRecoveryAliveAndBackOff() = runBlocking {
        val fixture = Fixture(this)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.useOfflinePreparation()
        fixture.orchestrator.updateState(VpnConnectionState.CONNECTING)
        fixture.prepareFailure(java.io.IOException("network lost"))
        repeat(3) { attempt ->
            if (attempt > 0) {
                shadowOf(Looper.getMainLooper()).idleFor(
                    java.time.Duration.ofMillis(ConnectedWatchdogPolicy.transientRetryDelayMillis(attempt - 1, jitterFraction = 1.0)),
                )
                fixture.orchestrator.activeTransitionJob()!!.join()
            }

            assertFalse("network loss must not stop automatic recovery", shadowOf(fixture.service).isStoppedBySelf)
            assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
            assertNull("failed VPN must release ordinary internet", fixture.orchestrator.currentTunnel())
            assertEquals(attempt + 1, fixture.recoveryAttempt())
            fixture.invoke("broadcastCurrentState")
            assertFalse("QUERY_STATE must preserve the retry", shadowOf(fixture.service).isStoppedBySelf)
            assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
        }
        fixture.stop(1)
        fixture.orchestrator.activeTransitionJob()!!.join()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMinutes(6))
        assertEquals(0, fixture.recoveryAttempt())
        assertEquals(VpnConnectionState.DISCONNECTED, fixture.orchestrator.currentState())
    }

    @Test
    fun offlineRecoveryFindsValidationEvenWithoutAnInitialNetworkCallback(): Unit = runBlocking {
        val fixture = Fixture(this)
        fixture.useOfflinePreparation()
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.None)
        fixture.orchestrator.updateState(VpnConnectionState.CONNECTING)
        fixture.prepareFailure(java.io.IOException("offline"))
        try {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(20))
            assertEquals(true, fixture.recovery.isParked)
            val attempts = fixture.recoveryAttempt()
            fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(16))
            checkNotNull(fixture.orchestrator.activeTransitionJob()).join()
            assertEquals(attempts + 1, fixture.recoveryAttempt())
            assertEquals(false, fixture.recovery.isParked)
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun lockedRecoveryTimerRetainsKillSwitchUntilAFreshNetworkEvent() =
        checkLockedTimer(lockedAtStart = false)

    @Test
    fun lockingSettingsBeforeArmingRecoveryKeepsTheTunnelAndRetriesOnCellular() =
        checkLockedTimer(lockedAtStart = true)

    private fun checkLockedTimer(lockedAtStart: Boolean): Unit = runBlocking {
        val fixture = Fixture(this)
        fixture.useOfflinePreparation()
        fixture.enableKillSwitch()
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.orchestrator.updateState(VpnConnectionState.CONNECTING)
        fixture.settingsUnavailable = lockedAtStart
        fixture.prepareFailure(java.io.IOException("offline"))
        val tunnel = checkNotNull(fixture.orchestrator.currentTunnel())
        fixture.settingsUnavailable = true
        try {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(ConnectedWatchdogPolicy.RECOVERY_WINDOW_MS))
            assertTrue(fixture.recovery.isParked)
            assertTrue(fixture.preparationSettings.isEmpty())
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            assertTrue(AppVpnService.liveRuntimeState().blockingTunnel)
            assertEquals("settings_unavailable", AppVpnService.liveRuntimeState().reason)
            fixture.settingsUnavailable = false
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated, networkId = 102, cellular = lockedAtStart)
            val retry = checkNotNull(fixture.orchestrator.activeTransitionJob())
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated, networkId = 102, cellular = lockedAtStart)
            assertEquals(retry, fixture.orchestrator.activeTransitionJob())
            retry.join()
            assertEquals(1, fixture.preparationSettings.size)
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun unlockAfterNetworkReturnedWhileLockedUsesFreshSettingsOnceAndKeepsBackoff(): Unit = runBlocking {
        for (killSwitch in listOf(false, true)) {
            val fixture = Fixture(this)
            fixture.useOfflinePreparation()
            if (killSwitch) fixture.enableKillSwitch()
            fixture.setNetworkAvailability(UnderlyingNetworkAvailability.None)
            fixture.orchestrator.updateState(VpnConnectionState.CONNECTING)
            fixture.settingsUnavailable = true
            fixture.prepareFailure(java.io.IOException("offline"))
            try {
                fixture.observeNetwork(UnderlyingNetworkAvailability.Validated, networkId = 102, cellular = true)
                fixture.recovery.onUserUnlocked()
                assertTrue(fixture.recovery.isParked)
                assertTrue(fixture.preparationSettings.isEmpty())
                assertEquals(killSwitch, fixture.orchestrator.currentTunnel() != null)
                fixture.settingsUnavailable = false
                fixture.saveDesiredSettings(fixture.savedSettings().copy(backendAccessToken = "rotated-token"))
                fixture.recovery.onUserUnlocked()
                val retry = checkNotNull(fixture.orchestrator.activeTransitionJob())
                fixture.recovery.onUserUnlocked()
                assertEquals(retry, fixture.orchestrator.activeTransitionJob())
                retry.join()
                assertEquals("rotated-token", fixture.preparationSettings.single().backendAccessToken)
                assertFalse(fixture.recovery.isParked)
                repeat(3) { fixture.recovery.onUserUnlocked() }
                assertNull(fixture.orchestrator.activeTransitionJob())
                assertEquals(1, fixture.preparationSettings.size)
            } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
        }
    }

    @Test
    fun lockedRetryCannotCrossStopGenerationOrAccountAndDeviceChanges(): Unit = runBlocking {
        for (change in listOf("stop", "generation", "logout", "account", "device", "device-key")) {
            val fixture = Fixture(this)
            fixture.useOfflinePreparation()
            fixture.enableKillSwitch()
            fixture.setNetworkAvailability(UnderlyingNetworkAvailability.None)
            fixture.orchestrator.updateState(VpnConnectionState.CONNECTING)
            fixture.settingsUnavailable = true
            fixture.prepareFailure(java.io.IOException("offline"))
            try {
                fixture.observeNetwork(UnderlyingNetworkAvailability.Validated, networkId = 102)
                assertTrue(change, fixture.recovery.isParked)
                if (change == "stop") {
                    fixture.stop(1)
                    fixture.orchestrator.activeTransitionJob()?.join()
                }
                fixture.settingsUnavailable = false
                val saved = fixture.savedSettings()
                when (change) {
                    "generation" -> fixture.orchestrator.beginTransition()
                    "logout" -> fixture.clearStoredAuth()
                    "account" -> fixture.saveDesiredSettings(saved.copy(
                        userProfile = saved.userProfile.copy(backendUserId = "another-user")))
                    "device" -> fixture.saveDesiredSettings(saved.copy(backendDeviceId = "another-device"))
                    "device-key" -> fixture.saveDesiredSettings(saved.copy(backendDeviceKey = "dev_" + "2".repeat(64)))
                }
                fixture.recovery.onUserUnlocked()
                fixture.observeNetwork(UnderlyingNetworkAvailability.Validated, networkId = 102)
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofHours(1))
                assertFalse(change, fixture.recovery.isParked)
                assertNull(change, fixture.orchestrator.activeTransitionJob())
                assertTrue(change, fixture.preparationSettings.isEmpty())
            } finally {
                if (change != "stop") { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
            }
        }
    }

    @Test
    fun unlockRestartsOnlyTheHeldOwnerWithFreshSettingsAfterHandoverOrTransitionFailure(): Unit = runBlocking {
        for (handover in listOf(true, false)) {
            val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
            fixture.enableKillSwitch()
            fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
            fixture.startPrepared(EndpointSelectionMode.MANUAL, freshRecovery = true)
            val tunnel = checkNotNull(fixture.orchestrator.currentTunnel())
            val session = fixture.savedSettings()
            try {
                fixture.settingsUnavailable = true
                if (handover) {
                    fixture.observeNetwork(UnderlyingNetworkAvailability.Validated, networkId = 102, cellular = true)
                    fixture.awaitHandover()
                } else {
                    fixture.orchestrator.updateState(VpnConnectionState.FAILED)
                    fixture.invoke("reconnectFailedClosedVpn", false, session)
                    checkNotNull(fixture.orchestrator.activeTransitionJob()).join()
                }
                assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
                assertEquals("settings_unavailable", AppVpnService.liveRuntimeState().reason)
                assertFalse(fixture.runtimeRunning)
                assertTrue(fixture.recovery.isParked)
                assertTrue(AppVpnService.liveRuntimeState().blockingTunnel)
                assertEquals(tunnel, fixture.orchestrator.currentTunnel())
                assertTrue(fixture.preparationSettings.isEmpty())
                fixture.settingsUnavailable = false
                fixture.saveDesiredSettings(session.copy(backendAccessToken = "updated-access"))
                fixture.recovery.onUserUnlocked()
                checkNotNull(fixture.orchestrator.activeTransitionJob()).join()
                assertEquals("updated-access", fixture.preparationSettings.single().backendAccessToken)
                assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
                assertFalse(fixture.recovery.isParked)
            } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
        }
    }

    @Test
    fun aLockedHandoverCannotReopenCorruptSettingsOrAdoptAnotherOwner(): Unit = runBlocking {
        for (corrupt in listOf(false, true)) {
            val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
            fixture.enableKillSwitch()
            fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
            fixture.startPrepared(EndpointSelectionMode.MANUAL, freshRecovery = true)
            val tunnel = checkNotNull(fixture.orchestrator.currentTunnel())
            try {
                if (corrupt) fixture.settingsFailure = SettingsUnavailableException.Reason.CORRUPT
                fixture.settingsUnavailable = true
                fixture.observeNetwork(UnderlyingNetworkAvailability.Validated, networkId = 102, cellular = true)
                fixture.awaitHandover()
                assertEquals(!corrupt, fixture.recovery.isParked)
                fixture.settingsUnavailable = false
                if (!corrupt) fixture.saveDesiredSettings(fixture.savedSettings().copy(backendDeviceId = "other"))
                fixture.recovery.onUserUnlocked()
                assertFalse(fixture.recovery.isParked)
                assertNull(fixture.orchestrator.activeTransitionJob())
                assertFalse(fixture.runtimeRunning)
                assertTrue(fixture.preparationSettings.isEmpty())
                assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
        }
    }

    @Test
    fun earlyReturnOfInternetWithKillSwitchStartsOneRecoveryBeforeBackoffExpires(): Unit = runBlocking {
        val fixture = Fixture(this)
        fixture.useOfflinePreparation()
        fixture.enableKillSwitch()
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.None)
        fixture.orchestrator.updateState(VpnConnectionState.CONNECTING)
        fixture.prepareFailure(java.io.IOException("offline"))
        val tunnel = checkNotNull(fixture.orchestrator.currentTunnel())
        try {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(5))
            fixture.observeNetwork(UnderlyingNetworkAvailability.Unvalidated, networkId = 102)
            assertNull(fixture.orchestrator.activeTransitionJob())
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated, networkId = 102)
            val retry = checkNotNull(fixture.orchestrator.activeTransitionJob())
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated, networkId = 102)
            assertEquals(retry, fixture.orchestrator.activeTransitionJob())
            retry.join()
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated, networkId = 102)
            assertNull(fixture.orchestrator.activeTransitionJob())
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun offlineRecoveryWaitsForValidationThenResumesOnlyOnce() = runBlocking {
        for (killSwitch in listOf(false, true)) {
            val fixture = Fixture(this)
            fixture.useOfflinePreparation()
            if (killSwitch) fixture.enableKillSwitch()
            fixture.setNetworkAvailability(UnderlyingNetworkAvailability.None)
            fixture.orchestrator.updateState(VpnConnectionState.CONNECTING)
            fixture.prepareFailure(java.io.IOException("offline"))
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofHours(1))
            val attempt = fixture.recoveryAttempt()
            assertNull(fixture.orchestrator.activeTransitionJob())
            org.junit.Assert.assertEquals(true, fixture.recovery.isParked)
            assertEquals(killSwitch, fixture.orchestrator.currentTunnel() != null)
            assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
            fixture.observeNetwork(UnderlyingNetworkAvailability.Unvalidated)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofHours(1))
            assertEquals(attempt, fixture.recoveryAttempt())
            assertNull(fixture.orchestrator.activeTransitionJob())
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated)
            val recoveryJob = checkNotNull(fixture.orchestrator.activeTransitionJob())
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated)
            assertEquals(recoveryJob, fixture.orchestrator.activeTransitionJob())
            recoveryJob.join()
            assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
            assertEquals(false, fixture.recovery.isParked)
            fixture.stop(1)
            fixture.orchestrator.activeTransitionJob()!!.join()
        }
    }

    @Test
    fun stoppedOrSupersededOfflineRecoveryCannotRestartOnNetworkReturn() = runBlocking {
        for (invalidation in listOf("stop", "generation", "logout")) {
            val fixture = Fixture(this)
            fixture.useOfflinePreparation()
            fixture.setNetworkAvailability(UnderlyingNetworkAvailability.None)
            fixture.orchestrator.updateState(VpnConnectionState.CONNECTING)
            fixture.prepareFailure(java.io.IOException("offline"))
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMinutes(6))
            org.junit.Assert.assertEquals(true, fixture.recovery.isParked)
            when (invalidation) {
                "stop" -> {
                    fixture.stop(1)
                    fixture.orchestrator.activeTransitionJob()!!.join()
                }
                "generation" -> fixture.orchestrator.beginTransition()
                "logout" -> fixture.clearStoredAuth()
            }
            val attempts = fixture.recoveryAttempt()
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMinutes(6))
            assertNull(invalidation, fixture.orchestrator.activeTransitionJob())
            assertEquals(invalidation, false, fixture.recovery.isParked)
            assertEquals(invalidation, attempts, fixture.recoveryAttempt())
        }
    }

    @Test
    fun permanentPreparationFailureStopsRecovery() = runBlocking {
        val fixture = Fixture(this)
        VpnRecoverySchedule::class.java.getDeclaredField("attempt").apply { isAccessible = true }
                .setInt(fixture.recovery, 2)
        fixture.prepareFailure(IllegalStateException("auth_required"))

        org.junit.Assert.assertTrue(shadowOf(fixture.service).isStoppedBySelf)
        assertEquals(0, fixture.recoveryAttempt())
        assertNull(fixture.orchestrator.currentTunnel())
    }

    @Test
    fun permanentPreparationFailureKeepsKillSwitchWithoutRetry() = runBlocking {
        for (destructive in listOf(false, true)) {
            val fixture = Fixture(this)
            fixture.useOfflinePreparation()
            fixture.enableKillSwitch()
            fixture.orchestrator.updateState(VpnConnectionState.FAILED)
            val tunnel = fixture.orchestrator.currentTunnel()
            fixture.prepareFailure(IllegalStateException("auth_required"), destructive)
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofHours(1))
            assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            assertNull(fixture.orchestrator.activeTransitionJob())
            assertEquals(false, fixture.recovery.isParked)
            assertEquals(0, fixture.recoveryAttempt())
            fixture.stop(1)
            fixture.orchestrator.activeTransitionJob()!!.join()
        }
    }

    @Test
    fun lateQuotaRefusalCannotTearDownASupersedingConnection(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1")
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        val tunnel = checkNotNull(fixture.orchestrator.currentTunnel())
        var superseded = false
        try {
            fixture.useOfflinePreparation(BackendException("traffic_limit", 403)) {
                fixture.orchestrator.invalidate()
                superseded = true
            }
            fixture.startAccount(VpnPreparationStrategy.FreshWithCachedFallback)
            fixture.orchestrator.activeTransitionJob()?.join()
            assertTrue(superseded)
            assertTrue(fixture.runtimeRunning)
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            assertEquals(0, fixture.recoveryAttempt())
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun quotaRefusalOnRefreshStopsTransportButTransientTrafficErrorsDoNot(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.enableKillSwitch()
        fixture.startPrepared(EndpointSelectionMode.MANUAL)
        val tunnel = checkNotNull(fixture.orchestrator.currentTunnel())
        val initialStarts = fixture.startedEndpoints.size
        try {
            fixture.useOfflinePreparation(BackendException("traffic unavailable", 503))
            fixture.startAccount(VpnPreparationStrategy.FreshWithCachedFallback)
            fixture.orchestrator.activeTransitionJob()?.join()
            assertTrue(fixture.runtimeRunning)
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
            fixture.useOfflinePreparation(BackendException("traffic_limit", 403))
            fixture.startAccount(VpnPreparationStrategy.FreshWithCachedFallback)
            fixture.orchestrator.activeTransitionJob()?.join()
            assertFalse(fixture.runtimeRunning)
            assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
            assertEquals("traffic_limit", AppVpnService.liveRuntimeState().reason)
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            assertEquals(initialStarts, fixture.startedEndpoints.size)
            assertEquals(0, fixture.recoveryAttempt())
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun nonDestructiveRefreshFailureKeepsConnectedTunnel() = runBlocking {
        val fixture = Fixture(this)
        val tunnel = fixture.orchestrator.currentTunnel()
        fixture.prepareFailure(java.io.IOException("network lost"), destructive = false)

        assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
        assertEquals(tunnel, fixture.orchestrator.currentTunnel())
        assertEquals(0, fixture.recoveryAttempt())
    }

    @Test
    fun requiredClientUpdateEndsConnectedRefreshWithoutLoggingOut() = runBlocking {
        for (killSwitch in listOf(false, true)) {
            val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1")
            fixture.startPrepared()
            fixture.useOfflinePreparation(BackendException("client_update_required", 426))
            fixture.saveSettings(fixture.savedSettings().let {
                it.copy(isAuthenticated = true, backendAccessToken = "access", backendRefreshToken = "refresh",
                    advancedSettings = it.advancedSettings.copy(killSwitchEnabled = killSwitch))
            })
            val tunnel = fixture.orchestrator.currentTunnel()
            val starts = fixture.startedEndpoints.size

            fixture.startAccount(VpnPreparationStrategy.FreshWithCachedFallback)
            fixture.orchestrator.activeTransitionJob()!!.join()

            assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
            assertEquals(false, fixture.runtimeRunning)
            assertEquals(if (killSwitch) tunnel else null, fixture.orchestrator.currentTunnel())
            assertEquals(starts, fixture.startedEndpoints.size)
            assertEquals(0, fixture.recoveryAttempt())
            assertEquals(true, fixture.savedSettings().isAuthenticated)
            assertEquals("access", fixture.savedSettings().backendAccessToken)
            assertEquals("refresh", fixture.savedSettings().backendRefreshToken)
            assertEquals("client_update_required", shadowOf(fixture.service).broadcastIntents.last {
                it.action == AppVpnService.ACTION_STATE_CHANGED
            }.getStringExtra(AppVpnService.EXTRA_REASON))
        }
    }

    @Test
    fun requiredClientUpdateStopsRecoveryAtTheFirstRejectedPreparation() = runBlocking {
        for ((killSwitch, useCachedProfile) in listOf(false to true, true to true, false to false, true to false)) {
            val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1")
            fixture.startPrepared()
            var prepares = 0
            var startsAtRejection = -1
            fixture.useOfflinePreparation(BackendException("client_update_required", 426)) {
                prepares++
                startsAtRejection = fixture.startedEndpoints.size
            }
            fixture.saveSettings(fixture.savedSettings().let {
                it.copy(isAuthenticated = true, backendAccessToken = "access", backendRefreshToken = "refresh",
                    advancedSettings = it.advancedSettings.copy(killSwitchEnabled = killSwitch))
            })
            val settings = checkNotNull(fixture.orchestrator.currentSettings())
            if (!useCachedProfile) {
                fixture.saveSettings(fixture.savedSettings().let { it.copy(profile = it.profile.copy(uuid = "")) })
                fixture.orchestrator.updateSettings(settings)
            }
            assertEquals(useCachedProfile, RuntimeProfilePolicy.isCachedProfileUsable(fixture.savedSettings()))
            val tunnel = fixture.orchestrator.currentTunnel()
            fixture.workingEndpoint = null

            fixture.invoke("recoverConnectedVpn", settings)
            fixture.orchestrator.activeTransitionJob()!!.join()

            assertEquals(1, prepares)
            assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
            assertEquals(false, fixture.runtimeRunning)
            assertEquals(if (killSwitch) tunnel else null, fixture.orchestrator.currentTunnel())
            assertEquals(startsAtRejection, fixture.startedEndpoints.size)
            assertEquals(0, fixture.recoveryAttempt())
            assertEquals(true, fixture.savedSettings().isAuthenticated)
            assertEquals("access", fixture.savedSettings().backendAccessToken)
            assertEquals("refresh", fixture.savedSettings().backendRefreshToken)
            assertEquals("client_update_required", shadowOf(fixture.service).broadcastIntents.last {
                it.action == AppVpnService.ACTION_STATE_CHANGED
            }.getStringExtra(AppVpnService.EXTRA_REASON))
        }
    }

    @Test
    fun requiredClientUpdateStopsNextNodeFallbackWithoutReplacingItsReason() {
        // All uploads from one fixture must finish before the next fixture
        // opens the same settings and endpoint-health queue.
        for (killSwitch in listOf(false, true)) runBlocking {
            val fixture = Fixture(this, probeFallback = true, workingEndpoint = null)
            var prepares = 0
            var startsAtRejection = -1
            fixture.useOfflinePreparation(BackendException("client_update_required", 426)) {
                prepares++
                startsAtRejection = fixture.startedEndpoints.size
            }
            fixture.saveSettings(fixture.savedSettings().let {
                it.copy(isAuthenticated = true, backendAccessToken = "access", backendRefreshToken = "refresh",
                    advancedSettings = it.advancedSettings.copy(killSwitchEnabled = killSwitch))
            })

            fixture.startPrepared(nodeId = "failed-node")
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofHours(1))

            assertEquals(1, prepares)
            assertEquals(5, startsAtRejection)
            assertEquals(startsAtRejection, fixture.startedEndpoints.size)
            kotlinx.coroutines.withTimeout(3_000) { fixture.firstHealthUpload.await() }
            assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
            assertEquals(false, fixture.runtimeRunning)
            assertEquals(killSwitch, fixture.orchestrator.currentTunnel() != null)
            assertNull(fixture.orchestrator.activeTransitionJob())
            assertEquals(false, fixture.recovery.isParked)
            assertEquals(0, fixture.recoveryAttempt())
            assertEquals(true, fixture.savedSettings().isAuthenticated)
            assertEquals("access", fixture.savedSettings().backendAccessToken)
            assertEquals("refresh", fixture.savedSettings().backendRefreshToken)
            assertEquals("client_update_required", shadowOf(fixture.service).broadcastIntents.last {
                it.action == AppVpnService.ACTION_STATE_CHANGED
            }.getStringExtra(AppVpnService.EXTRA_REASON))
        }
    }

    @Test
    fun requiredClientUpdateKeepsRuKillSwitchWithoutSchedulingRetry() = runBlocking {
        val fixture = Fixture(this)
        fixture.useRuSession(ruSession())
        fixture.enableKillSwitch()
        val tunnel = fixture.orchestrator.currentTunnel()

        AppVpnService::class.java.getDeclaredMethod(
            "failStart", SettingsRepository::class.java, String::class.java, Throwable::class.java,
            String::class.java, String::class.java, Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }.invoke(
            fixture.service, SettingsRepository(fixture.service), "client_update_required",
            BackendException("client_update_required", 426), "vpn", null, true,
        )

        assertEquals(false, AppVpnService::class.java.getDeclaredField("lockdownRecoveryActive")
            .apply { isAccessible = true }.getBoolean(fixture.service))
        fixture.observeNetwork(UnderlyingNetworkAvailability.Validated)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofHours(1))
        assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
        assertEquals(tunnel, fixture.orchestrator.currentTunnel())
        assertEquals(false, fixture.runtimeRunning)
        assertNull(fixture.ruSession())
        assertNull(fixture.orchestrator.activeTransitionJob())
        assertEquals(false, fixture.recovery.isParked)
        assertEquals(0, fixture.recoveryAttempt())
        assertEquals(true, fixture.savedSettings().isAuthenticated)
        assertEquals("lease-access", fixture.savedSettings().backendAccessToken)
        assertEquals("client_update_required", shadowOf(fixture.service).broadcastIntents.last {
            it.action == AppVpnService.ACTION_STATE_CHANGED
        }.getStringExtra(AppVpnService.EXTRA_REASON))
    }

    @Test
    fun invalidCaptureIsNeverPublishedAsProtection(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1")
        fixture.enableKillSwitch()
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL, freshRecovery = true)
        try {
            fixture.unavailableTunnel = checkNotNull(fixture.orchestrator.currentTunnel())
            fixture.publishState(VpnConnectionState.FAILED)
            assertFalse(AppVpnService.liveRuntimeState().tunPresent)
            assertFalse(AppVpnService.liveRuntimeState().blockingTunnel)
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun exhaustedWatchdogCannotReopenTheSamePathOnTheShortApiTimer(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL, freshRecovery = true)
        try {
            val initialStops = fixture.runtimeStops
            fixture.useOfflinePreparation()
            fixture.workingEndpoint = null
            val main = shadowOf(Looper.getMainLooper())
            repeat(ConnectedWatchdogPolicy.MAX_RECOVERIES_IN_WINDOW + 1) {
                fixture.invoke("resumeAfterDeviceIdle")
                fixture.awaitWakeProbe()
                main.idleFor(java.time.Duration.ofMillis(ConnectedWatchdogPolicy.FAILURE_RETRY_MS))
                fixture.awaitWakeProbe()
                fixture.orchestrator.withLifecycleLock {}
                fixture.orchestrator.activeTransitionJob()?.join()
            }
            assertEquals(VpnConnectionState.FAILED, fixture.orchestrator.currentState())
            assertNull(fixture.orchestrator.currentTunnel())
            assertEquals(initialStops + 1, fixture.runtimeStops)
            val attempts = fixture.preparationSettings.size
            assertEquals(ConnectedWatchdogPolicy.MAX_RECOVERIES_IN_WINDOW, attempts)
            repeat(8) { fixture.refreshNetworkMonitor() }
            main.idleFor(java.time.Duration.ofMinutes(3))
            yield()
            fixture.orchestrator.activeTransitionJob()?.join()
            assertEquals(attempts, fixture.preparationSettings.size)
            main.idleFor(java.time.Duration.ofMinutes(7))
            fixture.orchestrator.activeTransitionJob()?.join()
            assertEquals(attempts + 1, fixture.preparationSettings.size)
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun healthyProbeRetiresPendingControlPlaneRetry(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.startPrepared(EndpointSelectionMode.MANUAL, freshRecovery = true)
        try {
            val stops = fixture.runtimeStops
            fixture.useOfflinePreparation()
            fixture.invoke("recoverConnectedVpn", checkNotNull(fixture.orchestrator.currentSettings()))
            fixture.orchestrator.activeTransitionJob()?.join()
            assertEquals(1, fixture.recoveryAttempt())
            val attempts = fixture.preparationSettings.size
            fixture.handover.requestHealthCheck()
            fixture.awaitWakeProbe()
            assertEquals(0, fixture.recoveryAttempt())
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(16))
            yield()
            fixture.orchestrator.activeTransitionJob()?.join()
            assertEquals(attempts, fixture.preparationSettings.size)
            assertEquals(stops, fixture.runtimeStops)
            assertEquals(VpnConnectionState.CONNECTED, fixture.orchestrator.currentState())
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun alwaysVpnSavedOfflineMustReplaceOldDirectRulesBeforeReportingConnected(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        val rule = "domain:protected.example"
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.saveSettings(fixture.savedSettings().let {
            it.copy(advancedSettings = it.advancedSettings.copy(bypassDomains = listOf(rule)))
        })
        fixture.startPrepared(EndpointSelectionMode.MANUAL, freshRecovery = true)
        val tunnel = checkNotNull(fixture.orchestrator.currentTunnel())
        val old = checkNotNull(fixture.orchestrator.currentSettings())
        try {
            fixture.setNetworkAvailability(UnderlyingNetworkAvailability.None)
            fixture.invoke("waitForUnderlay")
            fixture.saveDesiredSettings(old.copy(advancedSettings = old.advancedSettings.copy(
                alwaysOnDomains = listOf(rule), bypassDomains = emptyList(),
            )))
            fixture.invoke("applyRuntimeSettings")
            yield()
            assertFalse(fixture.runtimeRunning)
            assertEquals(VpnConnectionState.CONNECTING, AppVpnService.liveRuntimeState().state)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(600))
            yield()
            fixture.observeNetwork(UnderlyingNetworkAvailability.Validated)
            yield()
            assertEquals(VpnConnectionState.CONNECTING, AppVpnService.liveRuntimeState().state)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(600))
            fixture.orchestrator.activeTransitionJob()?.join()
            assertEquals(VpnConnectionState.CONNECTED, AppVpnService.liveRuntimeState().state)
            assertEquals(tunnel, fixture.orchestrator.currentTunnel())
            assertEquals(0, fixture.runtimeRebinds)
            assertEquals(2, fixture.startedConfigs.size)
            val applied = checkNotNull(fixture.orchestrator.currentSettings()).advancedSettings
            assertEquals(listOf(rule), applied.alwaysOnDomains)
            assertTrue(applied.bypassDomains.isEmpty())
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun losingTheNetworkAfterAcceptingNewRulesMustNotRestoreDirect(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        val rule = "domain:protected.example"
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        fixture.saveSettings(fixture.savedSettings().let {
            it.copy(advancedSettings = it.advancedSettings.copy(bypassDomains = listOf(rule)))
        })
        fixture.startPrepared(EndpointSelectionMode.MANUAL, freshRecovery = true)
        try {
            fixture.saveDesiredSettings(fixture.savedSettings().let {
                it.copy(advancedSettings = it.advancedSettings.copy(alwaysOnDomains = listOf(rule), bypassDomains = emptyList()))
            })
            fixture.workingEndpoint = null
            fixture.invoke("applyRuntimeSettings")
            fixture.orchestrator.activeTransitionJob()?.join()
            val saved = SettingsRepository(fixture.service).load().advancedSettings
            assertEquals(listOf(rule), saved.alwaysOnDomains)
            assertTrue(saved.bypassDomains.isEmpty())
            assertEquals(2, fixture.startedConfigs.size)
            assertFalse(fixture.runtimeRunning)
            assertFalse(AppVpnService.liveRuntimeState().state == VpnConnectionState.CONNECTED)
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }

    @Test
    fun domainEditAtActivationCannotPublishTheStaleRuntime(): Unit = runBlocking {
        val fixture = Fixture(this, probeFallback = true, workingEndpoint = "tcp1", realSidecars = true)
        fixture.setNetworkAvailability(UnderlyingNetworkAvailability.Validated)
        val desired = listOf("domain:protected.example")
        fixture.onConnected = { _, candidate ->
            fixture.onConnected = { _, _ -> }
            fixture.saveDesiredSettings(candidate.copy(advancedSettings = candidate.advancedSettings.copy(alwaysOnDomains = desired)))
        }
        try {
            fixture.startPrepared(EndpointSelectionMode.MANUAL, freshRecovery = true)
            assertFalse(fixture.runtimeRunning)
            assertEquals(VpnConnectionState.CONNECTING, AppVpnService.liveRuntimeState().state)
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(600))
            fixture.orchestrator.activeTransitionJob()?.join()
            assertEquals(VpnConnectionState.CONNECTED, AppVpnService.liveRuntimeState().state)
            assertEquals(desired, fixture.orchestrator.currentSettings()?.advancedSettings?.alwaysOnDomains)
        } finally { fixture.stop(1); fixture.orchestrator.activeTransitionJob()?.join() }
    }
}
