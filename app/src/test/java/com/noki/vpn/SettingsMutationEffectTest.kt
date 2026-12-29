package com.noki.vpn

import android.app.Application
import androidx.lifecycle.SavedStateHandle
import com.noki.vpn.data.AppFilterMode
import com.noki.vpn.data.AtomicStoredSettingsStore
import com.noki.vpn.data.DefaultStoredSettingsFactory
import com.noki.vpn.data.StoredSettings
import com.noki.vpn.data.VpnConnectionState
import com.noki.vpn.vpn.AppVpnService
import com.noki.vpn.vpn.AppVpnServiceTestFixture.InMemoryAndroidKeyStore
import com.noki.vpn.vpn.VpnRuntimeMode
import com.noki.vpn.vpn.VpnServiceCommands
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import java.security.Provider
import java.security.Security
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsMutationEffectTest {
    @Test fun corruptStoredStateCannotBeReplacedByDefaults() {
        val app = RuntimeEnvironment.getApplication()
        val preferences = app.getSharedPreferences(com.noki.vpn.data.SETTINGS_PREFERENCES_NAME, android.content.Context.MODE_PRIVATE)
        val key = com.noki.vpn.data.SETTINGS_ENCRYPTED_KEY
        val bad = "not-a-valid-encrypted-envelope"
        val backup = """{"language":"RU"}"""
        preferences.edit().clear().putString(key, bad).putString("settings_json", backup).commit()
        val repository = com.noki.vpn.data.SettingsRepository(app)
        val error = runCatching { repository.load() }.exceptionOrNull()
        org.junit.Assert.assertTrue(error is com.noki.vpn.data.SettingsUnavailableException)
        org.junit.Assert.assertTrue(runCatching { repository.updateSettings { it } }.isFailure)
        assertEquals(bad, preferences.getString(key, null))
        assertEquals(backup, preferences.getString("settings_json", null))
    }

    @Test fun refreshingTheStoredOwnerResetsTheDiagnosticHeartbeat() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences(com.noki.vpn.data.SETTINGS_PREFERENCES_NAME, android.content.Context.MODE_PRIVATE)
            .edit().clear().commit()
        val repository = com.noki.vpn.data.SettingsRepository(app)
        repository.updateSettings { it.copy(userProfile = it.userProfile.copy(backendUserId = "a"),
            advancedSettings = it.advancedSettings.copy(connectionLogsEnabled = true, anonymousLogsEnabled = true)) }
        repository.saveEndpointHealthLastHeartbeatAtMillis(123)
        repository.updateSettings { it.copy(userProfile = it.userProfile.copy(backendUserId = "a")) }
        assertEquals(123L, repository.loadEndpointHealthLastHeartbeatAtMillis())
        repository.updateSettings { it.copy(userProfile = it.userProfile.copy(backendUserId = "b")) }
        assertEquals(0L, repository.loadEndpointHealthLastHeartbeatAtMillis())
    }

    @Test fun unreadableIncidentQueueSurvivesEnqueueAndAcknowledgement() {
        val app = RuntimeEnvironment.getApplication()
        val preferences = app.getSharedPreferences(com.noki.vpn.data.SETTINGS_PREFERENCES_NAME, android.content.Context.MODE_PRIVATE)
        preferences.edit().clear().commit()
        val repository = com.noki.vpn.data.SettingsRepository(app)
        val settings = repository.updateSettings { it.copy(userProfile = it.userProfile.copy(backendUserId = "a"),
            advancedSettings = it.advancedSettings.copy(connectionLogsEnabled = true, anonymousLogsEnabled = true)) }
        val incident = com.noki.vpn.data.VpnIncidentReport(
            "first", "timeout", "LV", "lv", 1, "failed", "2026-12-27T00:00:00Z")
        val key = "vpn_incidents_json_encrypted_v1"
        repository.enqueueVpnIncident(incident, settings)
        val saved = requireNotNull(preferences.getString(key, null))
        preferences.edit().putString(key, "unreadable").commit()
        org.junit.Assert.assertThrows(com.noki.vpn.data.SettingsUnavailableException::class.java) {
            repository.enqueueVpnIncident(incident.copy(id = "new"), settings)
        }
        org.junit.Assert.assertThrows(com.noki.vpn.data.SettingsUnavailableException::class.java) {
            repository.removePendingVpnIncident(incident.id)
        }
        assertEquals("unreadable", preferences.getString(key, null))
        preferences.edit().putString(key, saved).commit()
        assertEquals(listOf(incident), repository.loadPendingVpnIncidents())
        repository.updateSettings { it.copy(userProfile = it.userProfile.copy(backendUserId = "b")) }
        repository.enqueueVpnIncident(incident, settings)
        assertEquals(emptyList<com.noki.vpn.data.VpnIncidentReport>(), repository.loadPendingVpnIncidents())
    }

    @Test fun appLogExportsNeverIncludeThePreviousOwnerOrQueuedOldEvents() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences(com.noki.vpn.data.SETTINGS_PREFERENCES_NAME, android.content.Context.MODE_PRIVATE)
            .edit().clear().commit()
        val repository = com.noki.vpn.data.SettingsRepository(app)
        fun auth(token: String) = com.noki.vpn.data.BackendAuthTokens(token, "refresh-$token", expiresInSeconds = 60L)
        repository.replaceAuthAndStagePreviousRefreshToken(auth("owner-a"))
        repository.updateSettings { it.copy(userProfile = it.userProfile.copy(backendUserId = "a"),
            advancedSettings = it.advancedSettings.copy(connectionLogsEnabled = true, anonymousLogsEnabled = true)) }
        repository.recordAppLog("test", message = "previous-owner")
        org.junit.Assert.assertTrue(repository.exportAppLogsFor("owner-a", true)!!.contains("previous-owner"))
        repository.recordAppLog("test", message = "queued-owner-a")
        repository.clearAuthAndStageRefreshToken()
        repository.replaceAuthAndStagePreviousRefreshToken(auth("owner-b"))
        repository.updateSettings { it.copy(userProfile = it.userProfile.copy(backendUserId = "b")) }
        repository.recordAppLog("test", message = "current-owner")
        val exported = repository.exportAppLogsFor("owner-b", true)!!
        org.junit.Assert.assertTrue(exported.contains("current-owner"))
        org.junit.Assert.assertFalse(exported.contains("previous-owner"))
        org.junit.Assert.assertFalse(exported.contains("queued-owner-a"))
        assertNull(repository.exportAppLogsFor("owner-a", true))
    }

    @Test fun realRepositoryKeepsTheRestoredGeositeToggleAcrossEncryptedReloads() {
        val app = RuntimeEnvironment.getApplication()
        val codec = com.noki.vpn.data.StoredSettingsCodec { DefaultStoredSettingsFactory.create() }
        val preset = com.noki.vpn.data.DomainRulePolicy.RUSSIAN_RESOURCES_RULE
        val original = DefaultStoredSettingsFactory.create().let { it.copy(
            advancedSettings = it.advancedSettings.copy(ruRelayEnabled = false, bypassDomains = listOf("domain:custom.example"))) }
        val raw = org.json.JSONObject(codec.encode(original)).apply { remove("geositeRuleVersion") }.toString()
        val preferences = app.getSharedPreferences(com.noki.vpn.data.SETTINGS_PREFERENCES_NAME, android.content.Context.MODE_PRIVATE)
        preferences.edit().clear().putString("settings_json", raw).commit()
        val first = com.noki.vpn.data.SettingsRepository(app).load()
        org.junit.Assert.assertTrue(preset in first.advancedSettings.bypassDomains)
        org.junit.Assert.assertFalse(first.advancedSettings.ruRelayEnabled)
        org.junit.Assert.assertFalse(preferences.contains("settings_json"))
        org.junit.Assert.assertTrue(preferences.contains(com.noki.vpn.data.SETTINGS_ENCRYPTED_KEY))
        val off = AdvancedSettingsStateReducer.removeBypassDomain(AppUiState(advancedSettings = first.advancedSettings), preset)
        val savedOff = com.noki.vpn.data.SettingsRepository(app).updateSettings { it.copy(advancedSettings = off.advancedSettings) }
        repeat(3) { assertEquals(savedOff, com.noki.vpn.data.SettingsRepository(app).load()) }
        val on = AdvancedSettingsStateReducer.addBypassDomain(off, preset)
        val savedOn = com.noki.vpn.data.SettingsRepository(app).updateSettings { it.copy(advancedSettings = on.advancedSettings) }
        assertEquals(savedOn, com.noki.vpn.data.SettingsRepository(app).load())
        org.junit.Assert.assertTrue(preset in savedOn.advancedSettings.bypassDomains)
        org.junit.Assert.assertFalse(savedOn.advancedSettings.ruRelayEnabled)
    }

    @Test fun realRepositoryPersistsTheUpgradeThenKeepsAnExplicitDisableAcrossReloads() {
        val app = RuntimeEnvironment.getApplication()
        val codec = com.noki.vpn.data.StoredSettingsCodec { DefaultStoredSettingsFactory.create() }
        val pair = com.noki.vpn.data.MultiHopSettings(true,
            com.noki.vpn.data.HopSelection(com.noki.vpn.data.ServerSelectionMode.SERVER, nodeId = "entry"),
            com.noki.vpn.data.HopSelection(com.noki.vpn.data.ServerSelectionMode.SERVER, nodeId = "exit"))
        val original = DefaultStoredSettingsFactory.create().let { it.copy(
            userProfile = it.userProfile.copy(selectedPlanTier = "plus"),
            advancedSettings = it.advancedSettings.copy(ruRelayEnabled = false, multiHop = pair, youtubeNoAdsEnabled = true)) }
        val raw = org.json.JSONObject(codec.encode(original)).put("ruRelayDefaultsVersion", 3).toString()
        val preferences = app.getSharedPreferences(com.noki.vpn.data.SETTINGS_PREFERENCES_NAME, android.content.Context.MODE_PRIVATE)
        preferences.edit().clear().putString("settings_json", raw).commit()
        val first = com.noki.vpn.data.SettingsRepository(app).load()
        org.junit.Assert.assertTrue(first.advancedSettings.ruRelayEnabled)
        assertEquals(pair.copy(enabled = false), first.advancedSettings.multiHop)
        org.junit.Assert.assertTrue(first.advancedSettings.youtubeNoAdsEnabled)
        org.junit.Assert.assertFalse(preferences.contains("settings_json"))
        org.junit.Assert.assertTrue(preferences.contains(com.noki.vpn.data.SETTINGS_ENCRYPTED_KEY))
        assertEquals(first, com.noki.vpn.data.SettingsRepository(app).load())
        val disabled = com.noki.vpn.data.SettingsRepository(app).updateSettings {
            it.copy(advancedSettings = it.advancedSettings.copy(ruRelayEnabled = false))
        }
        repeat(3) { assertEquals(disabled, com.noki.vpn.data.SettingsRepository(app).load()) }
        org.junit.Assert.assertFalse(disabled.advancedSettings.ruRelayEnabled)
    }
    @Test fun onlyExplicitRelayEnableSchedulesKeyPreparationAndDirectCancelsIt() {
        val app = RuntimeEnvironment.getApplication()
        val runtime = AppUiRuntime(app, SavedStateHandle(), CoroutineScope(Job().apply { cancel() }))
        val saved = runtime.repository.updateSettings { it.copy(
            advancedSettings = it.advancedSettings.copy(ruRelayEnabled = true),
            userProfile = it.userProfile.copy(backendUserId = "account"),
            isAuthenticated = true, backendAccessToken = "access", backendDeviceId = "device",
            backendDeviceKey = "dev_" + "a".repeat(64),
        ) }
        runtime.authSessionCoordinator.restore(saved)
        runtime.backendDeviceId = saved.backendDeviceId
        runtime.backendDeviceKey = saved.backendDeviceKey
        runtime.uiState = AppUiState(isAuthenticated = true, advancedSettings = saved.advancedSettings,
            userProfile = saved.userProfile)
        runtime.prepareVpnInAdvance()
        assertNull(runtime.vpnPreparationJob)
        runtime.setRuRelayEnabled(false)
        val direct = checkNotNull(runtime.vpnPreparationJob)
        runtime.setRuRelayEnabled(true)
        val enabled = checkNotNull(runtime.vpnPreparationJob)
        org.junit.Assert.assertNotSame(direct, enabled)
        runtime.prepareVpnInAdvance()
        runtime.setRuRelayEnabled(true)
        org.junit.Assert.assertSame(enabled, runtime.vpnPreparationJob)
        val pending = Job()
        runtime.vpnPreparationJob = pending
        runtime.setRuRelayEnabled(false)
        org.junit.Assert.assertTrue(pending.isCancelled)
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun ruPresentationMeasuresEachForeignNodeInsteadOfTheEntryOrYoutubeTunnel() = kotlinx.coroutines.runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val runtime = AppUiRuntime(app, SavedStateHandle(), CoroutineScope(Job().apply { cancel() }))
        val nodes = listOf(com.noki.vpn.data.RuForeignNode("first", "First", "FR", probeHost = "first.example", probePort = 25001),
            com.noki.vpn.data.RuForeignNode("second", "Second", "NL", probeHost = "second.example", probePort = 25002))
        val called = java.util.concurrent.CopyOnWriteArrayList<String>()
        val sampler = com.noki.vpn.data.ClientLatencySampler(tcpConnect = { host, port, _ ->
            called += "$host:$port"
            if (host == "first.example") 21 else 48
        }, tcpAttempts = 1)
        AppUiRuntime::class.java.getDeclaredField("clientLatencySampler").apply { isAccessible = true }.set(runtime, sampler)
        for (youtube in listOf(false, true)) {
            runtime.uiState = AppUiState(ruForeignNodes = nodes, advancedSettings = com.noki.vpn.data.AdvancedSettings(
                ruRelayEnabled = true, youtubeNoAdsEnabled = youtube))
            val samples = runtime.measureClientLatencies(emptyList())
            val updated = BackendSyncCoordinator.withCachedClientLatencies(runtime.uiState, samples)
            assertEquals(listOf(21, 48), updated.ruForeignNodes.map { it.latencyMs })
        }
        assertEquals(setOf("first.example:25001", "second.example:25002"), called.toSet())
    }
    @Before
    fun provideAndroidKeyStore() {
        Security.addProvider(object : Provider("NokiSettingsEffectTest", 1.0, "Test-only Android keystore") {
            init { put("KeyStore.AndroidKeyStore", InMemoryAndroidKeyStore::class.java.name) }
        })
    }

    @After
    fun removeAndroidKeyStore() { Security.removeProvider("NokiSettingsEffectTest") }

    @Test
    fun `persisted mutation returns requested runtime effect`() {
        val coordinator = SettingsMutationCoordinator(EffectSettingsStore())

        val result = coordinator.persistUiFields(AppUiState(), SettingsEffect.ApplyRuntimeSettings)

        assertEquals(SettingsEffect.ApplyRuntimeSettings, result.effect)
    }

    @Test
    fun accountBootstrapUsesTheLatestTunnelStateAfterTemporaryLogin() {
        val runtime = AppUiRuntime(RuntimeEnvironment.getApplication(), SavedStateHandle(), CoroutineScope(Job().apply { cancel() }))
        val prepared = AppUiState(isAuthenticated = true, connectionState = VpnConnectionState.FAILED,
            vpnRuntimeMode = VpnRuntimeMode.AUTH_TEMP, tunPresent = true, blockingTunnel = true)
        val stopped = AppVpnService.LiveRuntimeState(VpnConnectionState.DISCONNECTED, null,
            VpnRuntimeMode.ACCOUNT, revision = 7L)
        val resolved = runtime.withVpnSnapshot(prepared, stopped)
        assertEquals(VpnRuntimeMode.ACCOUNT, resolved.vpnRuntimeMode)
        assertEquals(VpnConnectionState.DISCONNECTED, resolved.connectionState)
        assertEquals(false, resolved.tunPresent)
        assertEquals(false, resolved.blockingTunnel)
        val retained = runtime.withVpnSnapshot(resolved, stopped.copy(state = VpnConnectionState.FAILED,
            revision = 8L, tunPresent = true, blockingTunnel = true))
        assertEquals(true, retained.tunPresent)
        assertEquals(true, retained.blockingTunnel)
    }

    @Test
    fun delayedBroadcastCannotReplayAnOlderTransitionAfterSnapshot() {
        val runtime = AppUiRuntime(RuntimeEnvironment.getApplication(), SavedStateHandle(), CoroutineScope(Job().apply { cancel() }))
        runtime.updateConnectionState(VpnConnectionState.CONNECTED, connectedAtMillis = 123L,
            isSnapshot = true, publicationRevision = 3L)
        runtime.updateConnectionState(VpnConnectionState.CONNECTING, publicationRevision = 2L)
        runtime.updateConnectionState(VpnConnectionState.DISCONNECTED, publicationRevision = 3L)
        assertEquals(VpnConnectionState.CONNECTED, runtime.uiState.connectionState)
        assertEquals(123L, runtime.uiState.connectedAtMillis)
        runtime.updateConnectionState(VpnConnectionState.DISCONNECTED, publicationRevision = 4L)
        runtime.updateConnectionState(VpnConnectionState.CONNECTED, isSnapshot = true, publicationRevision = 3L)
        assertEquals(VpnConnectionState.DISCONNECTED, runtime.uiState.connectionState)
    }

    @Test
    fun freeLimitFromStatsPersistsTheDecisionAndRequestsAnAccountScopedCutoff() {
        val app = RuntimeEnvironment.getApplication()
        val runtime = AppUiRuntime(app, SavedStateHandle(), CoroutineScope(Job().apply { cancel() }))
        val profile = com.noki.vpn.data.UserProfile(backendUserId = "owner", selectedPlanTier = "free")
        runtime.uiState = AppUiState(isAuthenticated = true, userProfile = profile,
            connectionState = VpnConnectionState.CONNECTED, tunPresent = true)
        val limited = profile.copy(subscriptionStatus = "limited")
        val result = BackendSyncResult(
            BackendSyncPatch(limited, emptyList(), emptyList(), emptyList(), runtime.uiState.profile,
                "owner", runtime.uiState.androidUpdate), emptyList(), emptyList(), emptyList(),
        )
        runtime.applyBackendSyncResult(result, BackendRefreshTrigger.Stats, false, 0L, true)
        assertEquals(true, runtime.repository.load().userProfile.freeTrafficLimitReached)
        assertEquals(VpnServiceCommands.trafficLimitIntent(app, "owner").action, shadowOf(app).nextStartedService?.action)
        assertNull(shadowOf(app).nextStartedService)
        assertEquals(VpnConnectionState.FAILED, runtime.uiState.connectionState)
        assertEquals(true, runtime.uiState.tunPresent)
    }

    @Test
    fun changedAppFilterModePersistsBeforeRestartingAnActiveVpnOnlyOnce() {
        val app = RuntimeEnvironment.getApplication()
        val runtime = AppUiRuntime(app, SavedStateHandle(), CoroutineScope(Job().apply { cancel() }))
        for (connection in listOf(VpnConnectionState.CONNECTED, VpnConnectionState.CONNECTING)) {
            for (before in AppFilterMode.entries) for (after in AppFilterMode.entries.filter { it != before }) {
                runtime.uiState = AppUiState(connectionState = connection, filterMode = before,
                    selectedPackages = setOf("example.app"))
                runtime.updateFilterMode(after)
                assertEquals(after, runtime.repository.load().filterMode)
                assertEquals(setOf("example.app"), runtime.repository.load().selectedPackages)
                assertEquals(VpnServiceCommands.restartIntent(app).action, shadowOf(app).nextStartedService?.action)
                runtime.updateFilterMode(after)
                assertNull(shadowOf(app).nextStartedService)
            }
        }
    }

    @Test
    fun changedAppFilterModeWhileOfflineDoesNotConnectOrReplaceAnEmptySelection() {
        val app = RuntimeEnvironment.getApplication()
        val runtime = AppUiRuntime(app, SavedStateHandle(), CoroutineScope(Job().apply { cancel() }))
        for (connection in listOf(VpnConnectionState.DISCONNECTED, VpnConnectionState.FAILED)) {
            runtime.uiState = AppUiState(connectionState = connection, filterMode = AppFilterMode.ALL_APPS)
            runtime.updateFilterMode(AppFilterMode.ONLY_SELECTED)
            assertEquals(AppFilterMode.ONLY_SELECTED, runtime.repository.load().filterMode)
            assertEquals(emptySet<String>(), runtime.repository.load().selectedPackages)
            assertNull(shadowOf(app).nextStartedService)
        }
    }
}

private class EffectSettingsStore : AtomicStoredSettingsStore {
    private var value = DefaultStoredSettingsFactory.create()
    override fun load(): StoredSettings = value
    override fun <R> updateAndReturn(transform: (StoredSettings) -> Pair<StoredSettings, R>): R {
        val (updated, result) = transform(value)
        value = updated
        return result
    }
}
