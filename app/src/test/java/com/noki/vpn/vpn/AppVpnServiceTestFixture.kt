package com.noki.vpn.vpn

import android.os.Looper
import com.noki.vpn.data.AtomicStoredSettingsStore
import com.noki.vpn.data.BackendVpnSession
import com.noki.vpn.data.BackendDevice
import com.noki.vpn.data.BackendApiClient
import com.noki.vpn.data.BackendRuWireGuardConfig
import com.noki.vpn.data.BackendRuWireGuardIdentity
import com.noki.vpn.data.BackendRuWireGuardSession
import com.noki.vpn.data.RuRelaySelection
import com.noki.vpn.data.EndpointSelector
import com.noki.vpn.data.SettingsRepository
import com.noki.vpn.data.SettingsUnavailableException
import com.noki.vpn.data.TemporaryVpnLeaseStore
import com.noki.vpn.data.TemporaryVpnSessionCoordinator
import com.noki.vpn.data.VpnStartCoordinator
import com.noki.vpn.data.VpnSessionSelection
import com.noki.vpn.data.EndpointSelectionMode
import com.noki.vpn.data.hysteriaCandidate
import com.noki.vpn.data.tcpCandidate
import com.noki.vpn.data.DefaultStoredSettingsFactory
import com.noki.vpn.data.EndpointRankingPolicy
import com.noki.vpn.data.StoredSettings
import com.noki.vpn.data.VpnConnectionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.yield
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import org.json.JSONObject
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyStore
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.Security
import java.security.cert.Certificate
import java.util.Collections
import java.util.Date
import javax.crypto.spec.SecretKeySpec
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
internal abstract class AppVpnServiceTestFixture {
    protected fun vpnAlarms(fixture: Fixture): org.robolectric.shadows.ShadowAlarmManager {
        val application = org.robolectric.RuntimeEnvironment.getApplication()
        shadowOf(application).grantPermissions("${application.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        return shadowOf(checkNotNull(fixture.service.getSystemService(android.app.AlarmManager::class.java)))
    }

    protected fun requireSingleAlarm(
        alarms: org.robolectric.shadows.ShadowAlarmManager,
    ): org.robolectric.shadows.ShadowAlarmManager.ScheduledAlarm {
        val scheduled = alarms.scheduledAlarms
        val armFailure = org.robolectric.shadows.ShadowLog.getLogsForTag("AppVpnService").lastOrNull()?.msg
        assertEquals(armFailure, 1, scheduled.size)
        return scheduled.single()
    }

    protected fun ruSession(expiry: Long? = null) = BackendRuWireGuardSession.Ready(
        BackendRuWireGuardIdentity("11111111-1111-4111-8111-111111111111",
            "22222222-2222-4222-8222-222222222222", 1,
            "33333333-3333-4333-8333-333333333333", RuRelaySelection.Auto,
            "44444444-4444-4444-8444-444444444444", "55555555-5555-4555-8555-555555555555",
            1, "66666666-6666-4666-8666-666666666666", 1, null, expiry,
            "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"),
        BackendRuWireGuardConfig("192.0.2.1:51820", java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 7 }),
            "10.87.0.2/32", listOf("1.1.1.1"), 1280, listOf("0.0.0.0/0")),
    )

    @Before
    fun provideInMemoryAndroidKeyStore() {
        Security.addProvider(object : Provider("NokiVpnCommandTest", 1.0, "Test-only Android keystore") {
            init {
                put("KeyStore.AndroidKeyStore", InMemoryAndroidKeyStore::class.java.name)
            }
        })
    }

    @After
    fun removeInMemoryAndroidKeyStore() {
        Security.removeProvider("NokiVpnCommandTest")
    }

    protected class Fixture(
        scope: CoroutineScope,
        private val probeFallback: Boolean = false,
        var workingEndpoint: String? = "hy2",
        private val realSidecars: Boolean = false,
    ) {
        val service = Robolectric.buildService(AppVpnService::class.java).get()
        val firstHealthUpload = kotlinx.coroutines.CompletableDeferred<Unit>()
        val networkSource = AndroidUnderlyingNetworkSource(service)
        val startedEndpoints = mutableListOf<String>()
        val startedConfigs = mutableListOf<JSONObject>()
        val probeTimeouts = java.util.concurrent.CopyOnWriteArrayList<Long>()
        val readinessCandidates = java.util.concurrent.CopyOnWriteArrayList<List<String>>()
        val watchdogProbes = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        val preparationSettings = java.util.concurrent.CopyOnWriteArrayList<StoredSettings>()
        var runtimeRunning = false
        var runtimeCarrier = ""
        var runtimeStops = 0
        var tunResponse = 0
        var tunSamples = 0
        var runtimeRebinds = 0
        var runtimeWakes = 0
        var runtimeRebindSucceeds = true
        var metadataRefreshes = 0
        var dnsRefreshes = 0
        var dnsAccepted = true
        var onRebind: (UnderlyingNetworkSnapshot) -> Unit = {}
        var rejectYoutubeUpdates = false
        val youtubeEndpointUpdates = mutableListOf<Boolean>()
        var appliedYoutubeEndpoint: String? = null
        var tunnelsCreated = 0
        var unavailableTunnel: TunHandle? = null
        var ruBackendCalls = 0
        var networkRegistrationsClosed = 0
        var onProbe: () -> Unit = {}
        var entryRouteProbe = VpnReadinessProbe(measure = { VpnProbeResult(10) }, cancel = {})
        val entryRouteEnrollments = mutableListOf<Boolean>()
        var onConnected: (RuntimeOwner, StoredSettings) -> Unit = { _, _ -> }
        val busyProbes = java.util.concurrent.atomic.AtomicInteger()
        val probeCancels = java.util.concurrent.atomic.AtomicInteger()
        val busyProbeObserved = java.util.concurrent.CountDownLatch(3)
        private val probeActive = java.util.concurrent.atomic.AtomicBoolean()
        @Volatile var settingsUnavailable = false
        var settingsFailure = SettingsUnavailableException.Reason.UNAVAILABLE
        private val store = object : AtomicStoredSettingsStore {
            private var value = DefaultStoredSettingsFactory.create().let {
                it.copy(advancedSettings = it.advancedSettings.copy(ruRelayEnabled = false))
            }
            override fun load(): StoredSettings {
                if (settingsUnavailable) throw SettingsUnavailableException(settingsFailure)
                return value
            }
            override fun <R> updateAndReturn(transform: (StoredSettings) -> Pair<StoredSettings, R>): R {
                val (updated, result) = transform(load())
                value = updated
                return result
            }
        }
        private val scheduler = HandlerDelayedTaskScheduler(android.os.Handler(Looper.getMainLooper()))
        private val preparer = VpnConnectionPreparer(
            store = store,
            currentNetworkKind = { EndpointRankingPolicy.NetworkKind.OTHER },
            resolveStart = { _, _, _, _ -> error("unexpected backend call") },
            refreshAccessToken = { error("unexpected token refresh") },
        )
        val orchestrator = VpnConnectionOrchestrator(
            core = object : VpnCoreRuntime {
                override fun nokiNvCarrier(): String = runtimeCarrier
                override fun start(config: String, tunFd: Int, routingRules: AppVpnRoutingRules.Ready?): Boolean {
                    check(probeFallback)
                    val parsed = JSONObject(config)
                    startedConfigs += parsed
                    val outbound = parsed.getJSONArray("outbounds").getJSONObject(0)
                    startedEndpoints += if (outbound.getString("type") == "hysteria2") "hy2"
                        else outbound.getString("server").substringBefore('.')
                    runtimeRunning = true
                    return runtimeRunning
                }
                override fun stop() { runtimeStops++; runtimeRunning = false }
                override fun wake() { runtimeWakes++ }
                override fun refreshNetworkMetadata(underlay: UnderlyingNetworkSnapshot): Boolean {
                    metadataRefreshes++
                    return true
                }
                override fun invalidateDns(): Boolean {
                    dnsRefreshes++
                    return dnsAccepted
                }
                override fun rebindNetwork(underlay: UnderlyingNetworkSnapshot?): Boolean {
                    runtimeRebinds++
                    onRebind(checkNotNull(underlay))
                    return runtimeRebindSucceeds
                }
                override fun updateYoutubeEndpoint(config: String, force: Boolean): Boolean {
                    youtubeEndpointUpdates += config.isNotEmpty()
                    if (config.isNotEmpty() && rejectYoutubeUpdates) return false
                    appliedYoutubeEndpoint = config.ifEmpty { null }
                    return true
                }
                override fun tunResponseState(windowMillis: Long): Int {
                    tunSamples++
                    return tunResponse
                }
                override fun prepareYoutubeProbe(quic: Boolean) = VpnReadinessProbe({ VpnProbeResult(10) }, {})
                override fun prepareEntryRoute(exitNodeId: String, generation: Long, enrollment: Boolean): VpnReadinessProbe {
                    entryRouteEnrollments += enrollment
                    return entryRouteProbe
                }
                override fun cancelMeasureDelay() { probeCancels.incrementAndGet() }
                override fun prepareReadinessCandidates(targetUrls: List<String>, timeoutMillis: Long, watchdog: Boolean): VpnReadinessProbe {
                    readinessCandidates += targetUrls
                    watchdogProbes += watchdog
                    val completed = java.util.concurrent.atomic.AtomicBoolean()
                    val cancelled = java.util.concurrent.atomic.AtomicBoolean()
                    return VpnReadinessProbe(
                        measure = {
                            if (cancelled.get()) VpnProbeResult(null) else try {
                                measureDelay(targetUrls.first(), timeoutMillis)
                            } finally { completed.set(true) }
                        },
                        cancel = {
                            if (!completed.get() && cancelled.compareAndSet(false, true)) probeCancels.incrementAndGet()
                        },
                    )
                }
                override fun measureDelay(targetUrl: String, timeoutMillis: Long): VpnProbeResult {
                    probeTimeouts += timeoutMillis
                    if (!probeActive.compareAndSet(false, true)) {
                        busyProbes.incrementAndGet()
                        busyProbeObserved.countDown()
                        return VpnProbeResult(null)
                    }
                    try {
                        onProbe()
                        val endpoint = if (ruSession() != null) "ru" else startedEndpoints.lastOrNull()
                        return VpnProbeResult(delayMs = if (runtimeRunning && endpoint != null &&
                            endpoint == workingEndpoint) 30L else null)
                    } finally { probeActive.set(false) }
                }
            },
            tunFactory = object : TunInterfaceFactory {
                override fun establish(settings: StoredSettings, underlay: UnderlyingNetworkSnapshot?): TunHandle {
                    check(probeFallback)
                    tunnelsCreated++
                    return object : TunHandle {
                        override val fd = 7
                        override fun isAvailable() = this !== unavailableTunnel
                        override fun close() = Unit
                    }
                }
            },
            sidecars = OwnedVpnConnectedSidecars(
                onStart = { owner, settings ->
                    onConnected(owner, settings)
                    if (realSidecars) invoke("startConnectedSidecars", owner, settings)
                },
                onStop = { owner ->
                    if (realSidecars && owner != null) invoke("stopConnectedSidecars", owner)
                },
            ),
        )

        init {
            GeositeAsset.ensureBundledFallback(service)
            SettingsRepository(service).updateSettings {
                it.copy(advancedSettings = it.advancedSettings.copy(ruRelayEnabled = false))
            }
            // Do not run onCreate: Android/native adapters are the external
            // boundary; lifecycle arbitration and command handling remain real.
            set("backendApi", BackendApiClient(OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                if (request.url.encodedPath != "/v1/app/endpoint-health-events")
                    throw java.io.IOException("No test response for ${request.url.encodedPath}")
                firstHealthUpload.complete(Unit)
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body("{}".toResponseBody("application/json".toMediaType())).build()
            }.build(), "https://api.example"))
            set("connectionOrchestrator", orchestrator)
            setConnectionPreparer(preparer)
            set("backgroundScope", scope)
            set("delayedTaskScheduler", scheduler)
            set("screenStateMonitor", VpnScreenStateMonitor(service, onScreenStateChanged = {}))
            set("watchdogController", VpnWatchdogController(
                scheduler = scheduler,
                nowMillis = android.os.SystemClock::elapsedRealtime,
                launchProbe = ::launchWatchdogProbe,
                isLockdown = { false },
                evidenceFreshMillis = 1L,
                onOverdueProbe = { late ->
                    AppVpnService::class.java.getDeclaredMethod("holdOverdueProbe", Long::class.javaPrimitiveType)
                        .apply { isAccessible = true }.invoke(service, late) as? CancelableTask
                },
            ))
            set("warmupController", VpnWarmupController<BackendVpnSession>(scheduler, 1L))
            set("statsCoordinator", VpnStatsCoordinator(SettingsRepository(service), scope, scheduler, { null }, { _, _ -> }))
            set("underlyingNetworkSource", networkSource)
            set("notificationFactory", VpnNotificationFactory(service, 1001))
            if (realSidecars) {
                set("connectedAtMillis", System.currentTimeMillis())
                set("notificationController", VpnNotificationController(
                    scheduler, 3_600_000L, 3_600_000L, {}, { null },
                ))
                set("endpointHealthController", VpnEndpointHealthController(
                    scheduler, 3_600_000L, { _, _ -> null },
                ))
            }
            set("settingsStore", store)
            set("networkMonitor", VpnNetworkMonitor(
                source = networkSource::currentObservation,
                scheduler = scheduler,
                debounceMillis = 1L,
                register = { AutoCloseable {} },
            ))
            orchestrator.updateState(VpnConnectionState.CONNECTED)
            orchestrator.replaceTunnel(object : TunHandle {
                override val fd = 7
                override fun close() = Unit
            })
        }

        fun startAccount(strategy: VpnPreparationStrategy = VpnPreparationStrategy.FreshOnly) = invoke("startVpn", strategy)

        fun enableRuStartup() {
            val settings = SettingsRepository(service).updateSettings { current -> current.copy(
                isAuthenticated = true, backendAccessToken = "test-access", backendDeviceId = "test-device",
                backendDeviceKey = "dev_" + "1".repeat(64),
                advancedSettings = current.advancedSettings.copy(ruRelayEnabled = true),
            ) }
            store.updateSettings { settings }
            set("backendApi", BackendApiClient(OkHttpClient.Builder().addInterceptor {
                ruBackendCalls++
                throw java.io.IOException("unexpected test RU request")
            }.build(), "https://api.example"))
        }

        fun selectRuForNextStart(enabled: Boolean) {
            val selected = SettingsRepository(service).updateSettings { current -> current.copy(
                advancedSettings = current.advancedSettings.copy(ruRelayEnabled = enabled),
            ) }
            store.updateSettings { selected }
        }

        fun recordNetworkRegistrations(
            lost: android.net.Network? = null,
            onRegister: () -> Unit = {},
        ): MutableList<() -> Unit> {
            val callbacks = mutableListOf<() -> Unit>()
            set("networkMonitor", VpnNetworkMonitor(
                source = networkSource::currentObservation,
                scheduler = scheduler, debounceMillis = 1L,
                register = { callback ->
                    callbacks += { callback(lost) }
                    onRegister()
                    AutoCloseable { networkRegistrationsClosed++ }
                },
            ))
            return callbacks
        }

        fun refreshNetworkMonitor() {
            (AppVpnService::class.java.getDeclaredField("networkMonitor").apply { isAccessible = true }
                .get(service) as VpnNetworkMonitor).refresh()
        }

        fun publishState(state: VpnConnectionState) {
            AppVpnService::class.java.getDeclaredMethod("broadcastState", VpnConnectionState::class.java,
                String::class.java, String::class.java, Int::class.javaObjectType)
                .apply { isAccessible = true }.invoke(service, state, null, null, null)
        }

        fun releaseResources() {
            AppVpnService::class.java.getDeclaredMethod("releaseVpnResources", SettingsRepository::class.java,
                VpnConnectionState::class.java, Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
                String::class.java).apply { isAccessible = true }
                .invoke(service, SettingsRepository(service), VpnConnectionState.DISCONNECTED, false, true, "test_old_destroy")
        }

        fun setFreeTrafficLimit(freeLocationsOnly: Boolean = false) {
            store.updateSettings {
                it.copy(isAuthenticated = true, userProfile = it.userProfile.copy(
                    backendUserId = "owner", selectedPlanTier = "free", subscriptionStatus = "limited",
                    freeLocationsOnly = freeLocationsOnly, trialTrafficRemainingGb = 0.0,
                ))
            }
        }

        fun enableKillSwitch() {
            store.updateSettings { it.copy(advancedSettings = it.advancedSettings.copy(killSwitchEnabled = true)) }
            SettingsRepository(service).updateSettings {
                it.copy(advancedSettings = it.advancedSettings.copy(killSwitchEnabled = true))
            }
        }

        private var preparationSession: StoredSettings? = null

        fun useOfflinePreparation(
            error: Throwable = java.io.IOException("network lost"),
            onPrepare: () -> Unit = {},
        ) {
            // The real cold-start repository and the preparer read the same account.
            val session = savedSettings().copy(isAuthenticated = true, backendAccessToken = "test-token")
            saveDesiredSettings(session)
            preparationSession = session
            setConnectionPreparer(VpnConnectionPreparer(
                store = store,
                currentNetworkKind = { EndpointRankingPolicy.NetworkKind.OTHER },
                resolveStart = { _, settings, _, _ ->
                    preparationSettings += settings
                    onPrepare()
                    VpnStartCoordinator.StartDecision.Failure(error)
                },
                refreshAccessToken = { error("unexpected token refresh") },
                retryCount = 0,
            ))
        }

        fun useTemporaryPreparation(store: TemporaryVpnLeaseStore = SettingsRepository(service)) {
            val client = OkHttpClient.Builder().addInterceptor { error("unexpected temporary API call") }.build()
            set("temporaryVpnCoordinator", TemporaryVpnSessionCoordinator(
                store = store,
                api = BackendApiClient(client, "https://api.example"),
                publicKeyProvider = { "test-public-key" },
                deviceKeyProvider = { "test-device-key" },
                deviceNameProvider = { "test-device" },
                platformProvider = { "android" },
                challengeSigner = { "test-signature" },
                profileSelector = { error("unexpected temporary profile") },
            ))
        }

        fun useRuSession(session: BackendRuWireGuardSession.Ready, entryCredential: com.noki.vpn.data.RuEntryCredential? = null) {
            val settings = SettingsRepository(service).updateSettings {
                it.copy(isAuthenticated = true, backendAccessToken = "lease-access",
                    backendDeviceId = "66666666-6666-4666-8666-666666666666", backendDeviceKey = "dev_" + "1".repeat(64),
                    userProfile = it.userProfile.copy(backendUserId = "account"),
                    advancedSettings = it.advancedSettings.copy(ruRelayEnabled = true))
            }
            store.updateSettings { settings }
            orchestrator.updateSettings(settings)
            val credential = entryCredential ?: com.noki.vpn.data.RuEntryCredential(session.identity.relayNodeId,
                session.wireguard, "10.240.0.1", session.identity.leaseExpiresAtEpochMillis ?: Long.MAX_VALUE,
                session.identity.publicKeyId, 1L)
            entryLease.route = ActiveRuRoute(credential, session.identity.exitNodeId, false)
            runtimeRunning = true
            workingEndpoint = "ru"
        }

        val entryLease: EntryRouteLease
            get() = AppVpnService::class.java.getDeclaredMethod("getEntryRouteLease")
                .apply { isAccessible = true }.invoke(service) as EntryRouteLease

        fun ruSession() = entryLease.route

        fun prepareRuDeviceKey() {
            com.noki.vpn.data.WireGuardKeyStore(
                file = java.io.File(service.noBackupFilesDir, "ru-wireguard-device-key-v1.bin"),
                wrappingKey = { SecretKeySpec(ByteArray(32) { 1 }, "AES") },
                deleteWrappingKey = {},
                generate = {
                    com.noki.vpn.data.WireGuardKeyPair(ByteArray(32) { if (it == 31) 64 else 8 }, ByteArray(32) { 3 })
                },
            ).getOrCreate()
        }

        fun respondToRuRenewal(vararg statuses: Int) {
            set("backendApi", BackendApiClient(OkHttpClient.Builder().addInterceptor { chain ->
                val status = statuses[ruBackendCalls.coerceAtMost(statuses.lastIndex)]
                ruBackendCalls++
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(status).message("Test failure")
                    .body("""{"detail":"subscription_expired"}""".toResponseBody("application/json".toMediaType()))
                    .build()
            }.build(), "https://api.example"))
        }

        suspend fun checkRuStatus() = entryLease.checkAuthorization()

        fun prepareFailure(error: Throwable, destructive: Boolean = true) {
            AppVpnService::class.java.getDeclaredMethod(
                "handlePrepareFailure", SettingsRepository::class.java, String::class.java,
                Throwable::class.java, Boolean::class.javaPrimitiveType, StoredSettings::class.java,
            ).apply { isAccessible = true }.invoke(
                service, SettingsRepository(service), "profile_prepare_error", error, destructive,
                preparationSession ?: orchestrator.currentSettings(),
            )
        }

        val recovery: VpnRecoverySchedule
            get() = AppVpnService::class.java.getDeclaredMethod("getRecovery")
                .apply { isAccessible = true }.invoke(service) as VpnRecoverySchedule

        fun recoveryAttempt(): Int = recovery.attempt

        fun clearStoredAuth() {
            store.updateSettings { it.copy(isAuthenticated = false, backendAccessToken = null, backendRefreshToken = null) }
        }

        private val connectivity
            get() = shadowOf(checkNotNull(service.getSystemService(android.net.ConnectivityManager::class.java)))

        fun setNetworkAvailability(availability: UnderlyingNetworkAvailability, networkId: Int = 101, cellular: Boolean = false) {
            connectivity.clearAllNetworks()
            if (availability != UnderlyingNetworkAvailability.None) addNetwork(availability, networkId, cellular)
        }

        fun addNetwork(availability: UnderlyingNetworkAvailability, networkId: Int, cellular: Boolean = false) {
            val network = org.robolectric.shadows.ShadowNetwork.newInstance(networkId)
            val info = org.robolectric.shadows.ShadowNetworkInfo.newInstance(
                android.net.NetworkInfo.DetailedState.CONNECTED,
                if (cellular) android.net.ConnectivityManager.TYPE_MOBILE else android.net.ConnectivityManager.TYPE_WIFI,
                0, true, true,
            )
            val capabilities = org.robolectric.shadows.ShadowNetworkCapabilities.newInstance()
            shadowOf(capabilities).apply {
                addTransportType(if (cellular) android.net.NetworkCapabilities.TRANSPORT_CELLULAR
                    else android.net.NetworkCapabilities.TRANSPORT_WIFI)
                addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
                if (availability == UnderlyingNetworkAvailability.Validated) {
                    addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                }
            }
            connectivity.addNetwork(network, info)
            connectivity.setNetworkCapabilities(network, capabilities)
        }

        fun observeNetwork(availability: UnderlyingNetworkAvailability, networkId: Int = 101, cellular: Boolean = false) {
            setNetworkAvailability(availability, networkId, cellular)
            invoke("handleUnderlyingNetworkObservation", networkSource.currentObservation())
        }

        fun savedSettings(): StoredSettings = store.load()

        val probes: VpnReadinessProbes
            get() = AppVpnService::class.java.getDeclaredMethod("getProbes").apply { isAccessible = true }
                .invoke(service) as VpnReadinessProbes

        val handover: VpnNetworkHandover
            get() = AppVpnService::class.java.getDeclaredMethod("getHandover").apply { isAccessible = true }
                .invoke(service) as VpnNetworkHandover

        suspend fun checkWarmEntryRoute(): VpnProbeResult =
            probes.checkReboundRoute("11111111-1111-4111-8111-111111111111")

        suspend fun selectEntryRoute(exit: String, enrollment: Boolean, deadline: Long): Long? =
            probes.probeEntryRoute(SettingsRepository(service), exit, enrollment, deadline)?.delayMs

        // A probe may run outside the lifecycle lock. Join only the current step,
        // leaving scheduled retries to the test's paused main looper.
        suspend fun awaitHandover() {
            yield()
            orchestrator.withLifecycleLock {}
            kotlinx.coroutines.withTimeout(5_000L) { handover.activeJob?.join() }
            yield()
        }

        suspend fun awaitWakeProbe() {
            val inFlight = VpnNetworkHandover::class.java.getDeclaredField("wakeProbeInFlight")
                .apply { isAccessible = true }.get(handover) as java.util.concurrent.atomic.AtomicBoolean
            val watchdog = AppVpnService::class.java.getDeclaredField("watchdogController")
                .apply { isAccessible = true }.get(service) as VpnWatchdogController
            val probe = VpnWatchdogController::class.java.getDeclaredField("activeProbe").apply { isAccessible = true }
            kotlinx.coroutines.withTimeout(5_000L) { while (inFlight.get() || probe.get(watchdog) != null) yield() }
        }

        fun saveDesiredSettings(settings: StoredSettings) {
            store.updateSettings { settings }
            SettingsRepository(service).updateSettings { settings }
        }

        fun saveSettings(settings: StoredSettings) {
            saveDesiredSettings(settings)
            orchestrator.updateSettings(settings)
        }

        suspend fun measureReadiness(fastStartup: Boolean = false): Long? =
            probes.measureRuntimeReadiness(recovery = false, fastStartup = fastStartup)

        fun launchWatchdogProbe(owner: ConnectedWatchdogPolicy.Owner, settings: StoredSettings,
            targets: List<VpnProbePlanPolicy.ProbeTarget>): CancelableTask? =
            AppVpnService::class.java.getDeclaredMethod("launchWatchdogProbe",
                ConnectedWatchdogPolicy.Owner::class.java, StoredSettings::class.java, List::class.java)
                .apply { isAccessible = true }.invoke(service, owner, settings, targets) as? CancelableTask

        suspend fun finishConnectedSettings(settings: StoredSettings) = orchestrator.withLifecycleLock {
            suspendCoroutineUninterceptedOrReturn<Unit> { continuation ->
                val result = AppVpnService::class.java.declaredMethods.single { it.name == "finishTunnelConnected" }
                    .apply { isAccessible = true }.invoke(service, SettingsRepository(service), settings, settings,
                        orchestrator.currentGenerationId(), 30L, false,
                        ConnectedActivationKind.EXISTING_TUN, VpnRuntimeMode.ACCOUNT,
                        orchestrator.currentUnderlay(), continuation)
                if (result === COROUTINE_SUSPENDED) COROUTINE_SUSPENDED else Unit
            }
        }

        fun enableRuAfterPrepare() {
            store.updateSettings { current -> current.copy(
                advancedSettings = current.advancedSettings.copy(ruRelayEnabled = true),
                ruRelaySelectionRevision = current.ruRelaySelectionRevision + 1L,
            ) }
        }

        val runtimeSettings: VpnRuntimeSettings
            get() = AppVpnService::class.java.getDeclaredMethod("getRuntimeSettings")
                .apply { isAccessible = true }.invoke(service) as VpnRuntimeSettings

        val youtubeEndpoint: YoutubeEndpointBinding
            get() = AppVpnService::class.java.getDeclaredMethod("getYoutubeEndpoint")
                .apply { isAccessible = true }.invoke(service) as YoutubeEndpointBinding

        suspend fun applyYoutubeUpdate(schedule: Boolean = true) {
            if (schedule) youtubeEndpoint.schedule()
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500))
            kotlinx.coroutines.yield()
        }

        suspend fun replaceConnected(rollbackOnFailure: Boolean = false,
                                     canActivate: () -> Boolean = { true }): Boolean = suspendCoroutineUninterceptedOrReturn { continuation ->
            val settings = checkNotNull(orchestrator.currentSettings())
            try {
                AppVpnService::class.java.declaredMethods.single { it.name == "replaceCoreOnExistingTunnel" }
                    .apply { isAccessible = true }.invoke(
                        service, SettingsRepository(service), settings, settings, settings,
                        EndpointRankingPolicy.NetworkKind.CELLULAR, orchestrator.currentTunnel(),
                         orchestrator.beginTransition(), null, false, rollbackOnFailure, null, canActivate, false, continuation,
                    )
            } catch (error: java.lang.reflect.InvocationTargetException) {
                throw error.targetException
            }
        }

        suspend fun startPrepared(
            mode: EndpointSelectionMode = EndpointSelectionMode.AUTO,
            failedClosed: Boolean = false,
            nodeId: String? = null,
            freshRecovery: Boolean = false,
            onResolve: (allowCachedFallback: Boolean, selection: VpnSessionSelection) -> Unit = { cached, _ -> check(!cached) },
            recoveryResult: (VpnStartCoordinator.Result) -> VpnStartCoordinator.Result = { it },
        ) {
            val candidates = (1..4).map { tcpCandidate("tcp$it").copy(
                transport = "xhttp", transportMode = "stream-up", path = "/noki", flow = null, nodeId = nodeId,
            ) } +
                hysteriaCandidate("hy2").copy(path = null, nodeId = nodeId)
            val session = BackendVpnSession(
                canConnect = true, profileCode = "auto", locationCode = "lv1", locationName = "Latvia",
                endpointCode = "tcp1", entryHost = "tcp1.example.com", entryPort = 443,
                serverName = "www.lu.lv", proxyType = "vless", transport = "xhttp", transportMode = "stream-up",
                security = "reality", fingerprint = "chrome", requestHost = null, path = "/noki", alpn = null,
                allowInsecure = false, enableMux = false, randomUserAgent = false,
                publicKey = "public", shortId = "short", vpnUsername = "test",
                vpnSecret = "e912e725-2dc7-4b44-85d2-7fbc31a48b5e", flow = null,
                planCode = null, endpointCandidates = candidates,
            )
            if (freshRecovery) store.updateSettings { it.copy(isAuthenticated = true, backendAccessToken = "test-access") }
            val baseline = store.load()
            val profile = EndpointSelector.profileFromCandidate(session, candidates.first())
                .copy(ipv6CapabilityCheckedAtMillis = System.currentTimeMillis())
            val settings = baseline.copy(
                profile = profile,
                userProfile = baseline.userProfile.copy(selectedServerCode = "lv1"),
                endpointOptions = EndpointSelector.optionsFromSession(session),
                advancedSettings = baseline.advancedSettings.copy(endpointSelectionMode = mode),
            )
            val prepared = PreparedVpnSession(
                baseline, settings, EndpointRankingPolicy.NetworkKind.CELLULAR,
                VpnStartCoordinator.Result(
                    settings, session,
                    BackendDevice(id = "device", deviceKey = "key", deviceName = "Phone",
                        platform = "android", accessRole = "owner", isActive = true, lastSeenAt = null),
                    EndpointSelector.EndpointSelectionResult(profile, profile.endpointCode, ""), emptyList(),
                ),
            )
            if (freshRecovery) setConnectionPreparer(VpnConnectionPreparer(
                store = store,
                currentNetworkKind = { prepared.selectedNetworkKind },
                resolveStart = { _, latest, allowCachedFallback, selection ->
                    onResolve(allowCachedFallback, selection)
                    preparationSettings += latest
                    VpnStartCoordinator.StartDecision.FreshSession(recoveryResult(checkNotNull(prepared.pendingWarmupSession)))
                },
                refreshAccessToken = { error("unexpected token refresh") },
            ))
            if (!failedClosed) orchestrator.replaceTunnel(null)
            orchestrator.updateState(if (failedClosed) VpnConnectionState.FAILED else VpnConnectionState.CONNECTING)
            val generation = orchestrator.beginTransition()
            suspendCoroutineUninterceptedOrReturn<Unit> { continuation ->
                val method = AppVpnService::class.java.declaredMethods.single {
                    it.name == if (failedClosed) "startCoreOnFailedClosedTunnel" else "startTunnel"
                }.apply { isAccessible = true }
                val result = try {
                    if (failedClosed) method.invoke(service, SettingsRepository(service), settings, baseline,
                        orchestrator.currentTunnel(), generation, prepared, continuation)
                    else method.invoke(service, SettingsRepository(service), settings, baseline,
                        prepared, generation, VpnRuntimeMode.ACCOUNT, true, continuation)
                } catch (error: java.lang.reflect.InvocationTargetException) {
                    throw error.targetException
                }
                if (result === COROUTINE_SUSPENDED) COROUTINE_SUSPENDED else Unit
            }
        }
        fun stop(startId: Int) = invoke("stopVpn", startId, false, true)

        fun pendingStart(): Any? = AppVpnService::class.java.getDeclaredField("pendingStartOptions")
            .apply { isAccessible = true }.get(service)

        private fun setConnectionPreparer(preparer: VpnConnectionPreparer) {
            set("connectionPreparer", { _: UnderlyingNetworkSnapshot? -> preparer })
        }

        fun set(name: String, value: Any) {
            AppVpnService::class.java.getDeclaredField(name).apply { isAccessible = true }.set(service, value)
        }

        fun invoke(name: String, vararg args: Any) {
            val types = args.map { when (it) { is Boolean -> Boolean::class.javaPrimitiveType; is Int -> Int::class.javaPrimitiveType; else -> it.javaClass } }
            AppVpnService::class.java.getDeclaredMethod(name, *types.toTypedArray())
                .apply { isAccessible = true }.invoke(service, *args)
        }
    }

    // AndroidKeyStore is unavailable on the host JVM. Keep SettingsRepository
    // and AES/GCM real; replace only the platform key storage boundary.
    class InMemoryAndroidKeyStore : KeyStoreSpi() {
        private val key = SecretKeySpec(ByteArray(32) { 1 }, "AES")
        override fun engineGetEntry(alias: String?, protection: KeyStore.ProtectionParameter?) = KeyStore.SecretKeyEntry(key)
        override fun engineGetKey(alias: String?, password: CharArray?): Key = key
        override fun engineLoad(stream: InputStream?, password: CharArray?) = Unit
        override fun engineContainsAlias(alias: String?) = alias == "noki_settings_aes"
        override fun engineAliases() = Collections.enumeration(listOf("noki_settings_aes"))
        override fun engineSize() = 1
        override fun engineIsKeyEntry(alias: String?) = engineContainsAlias(alias)
        override fun engineIsCertificateEntry(alias: String?) = false
        override fun engineGetCertificate(alias: String?): Certificate? = null
        override fun engineGetCertificateChain(alias: String?): Array<Certificate>? = null
        override fun engineGetCertificateAlias(certificate: Certificate?): String? = null
        override fun engineGetCreationDate(alias: String?) = Date(0)
        override fun engineSetKeyEntry(alias: String?, key: Key?, password: CharArray?, chain: Array<Certificate>?) = error("not needed")
        override fun engineSetKeyEntry(alias: String?, key: ByteArray?, chain: Array<Certificate>?) = error("not needed")
        override fun engineSetCertificateEntry(alias: String?, certificate: Certificate?) = error("not needed")
        override fun engineDeleteEntry(alias: String?) = error("not needed")
        override fun engineStore(stream: OutputStream?, password: CharArray?) = error("not needed")
    }
}
