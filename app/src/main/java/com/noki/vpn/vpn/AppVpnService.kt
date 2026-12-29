package com.noki.vpn.vpn

import android.app.Notification
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.noki.vpn.AppNotificationPoller
import com.noki.vpn.VpnIncidentUploader
import com.noki.vpn.data.AtomicStoredSettingsStore
import com.noki.vpn.data.AuthTokenRefresher
import com.noki.vpn.data.AdvancedSettings
import com.noki.vpn.data.AppFilterMode
import com.noki.vpn.data.BackendApiClient
import com.noki.vpn.data.BackendException
import com.noki.vpn.data.BackendRetryPolicy
import com.noki.vpn.data.RuWireGuardSessionJsonParser
import com.noki.vpn.data.BackendVpnSession
import com.noki.vpn.data.DeviceTrafficMonitor
import com.noki.vpn.data.WireGuardKeyStore
import com.noki.vpn.data.EndpointHealthEvents
import com.noki.vpn.data.EndpointRankingPolicy
import com.noki.vpn.data.PinnedServerUnavailableException
import com.noki.vpn.data.PendingLogoutRevocationWorker
import com.noki.vpn.data.SettingsRepository
import com.noki.vpn.data.SettingsUnavailableException
import com.noki.vpn.data.StoredSettings
import com.noki.vpn.data.TemporaryVpnLease
import com.noki.vpn.data.TemporaryVpnLeasePolicy
import com.noki.vpn.data.TemporaryVpnSessionCoordinator
import com.noki.vpn.data.VpnConnectionState
import com.noki.vpn.data.VpnSessionSelection
import com.noki.vpn.data.VpnProfileValidator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.SocketTimeoutException

class AppVpnService : VpnService() {
    private val publication = VpnServicePublication(this)
    private lateinit var underlyingNetworkSource: AndroidUnderlyingNetworkSource
    private val backendApi = BackendApiClient()
    private val notificationHandler = Handler(Looper.getMainLooper())
    private lateinit var delayedTaskScheduler: DelayedTaskScheduler
    private lateinit var notificationController: VpnNotificationController
    private lateinit var notificationFactory: VpnNotificationFactory
    private lateinit var screenStateMonitor: VpnScreenStateMonitor
    private var connectedAtMillis: Long? = null
    private var tunnel: TunHandle?
        get() = connectionOrchestrator.currentTunnel()
        set(value) = connectionOrchestrator.replaceTunnel(value)
    private var currentState: VpnConnectionState
        get() = connectionOrchestrator.currentState()
        set(value) = connectionOrchestrator.updateState(value)
    private lateinit var statsCoordinator: VpnStatsCoordinator
    private var runtimeCoreSequence: Long = 0L
    private val incidents by lazy { VpnIncidentUploader(backendApi, backgroundScope, publication::isCurrent) }
    private lateinit var warmupController: VpnWarmupController<BackendVpnSession>
    private lateinit var connectionPreparer: (UnderlyingNetworkSnapshot?) -> VpnConnectionPreparer
    private lateinit var temporaryVpnCoordinator: TemporaryVpnSessionCoordinator
    private lateinit var settingsStore: AtomicStoredSettingsStore
    private lateinit var connectionOrchestrator: VpnConnectionOrchestrator
    private lateinit var ruTunFactory: AndroidTunInterfaceFactory
    private var backgroundJob: Job = SupervisorJob()
    private var backgroundScope: CoroutineScope = CoroutineScope(backgroundJob + Dispatchers.IO)
    private val destroyCleanupJob: Job = SupervisorJob()
    private val destroyCleanupScope: CoroutineScope = CoroutineScope(destroyCleanupJob + Dispatchers.IO)
    @Volatile
    private var pendingStartOptions: VpnServiceStartCommandPolicy.StartOptions? = null
    private var lastServiceStartId = 0
    private var activeEndpointNetworkKind: EndpointRankingPolicy.NetworkKind = EndpointRankingPolicy.NetworkKind.OTHER
    private val activeUnderlyingNetworkSignature: String?
        get() = connectionOrchestrator.currentUnderlaySignature()
    private lateinit var networkMonitor: VpnNetworkMonitor
    private var notificationServerLabel: String = "Латвия"
    private var activeSettings: StoredSettings?
        get() = connectionOrchestrator.currentSettings()
        set(value) = connectionOrchestrator.updateSettings(value)
    private lateinit var endpointHealthController: VpnEndpointHealthController
    private val measurements by lazy {
        VpnEndpointMeasurements(
            this, backgroundScope, backendApi, connectionOrchestrator, underlyingNetworkSource,
        ) { activeEndpointNetworkKind }
    }
    private lateinit var watchdogController: VpnWatchdogController
    private var lockdownRecoveryActive: Boolean = false
    private var currentRuntimeMode: VpnRuntimeMode = VpnRuntimeMode.ACCOUNT
    private var activeTemporaryLease: TemporaryVpnLease? = null
    private val temporaryLeaseExpiryOwner = Any()
    private val entryRouteLease: EntryRouteLease by lazy {
        EntryRouteLease(
            this, delayedTaskScheduler, connectionOrchestrator, backgroundScope, notificationHandler,
            nowMillis = { entryRouteNowMillis() },
            loadSettings = { settingsStore.load() },
            isActive = {
                publication.isCurrent() && currentRuntimeMode == VpnRuntimeMode.ACCOUNT &&
                    tunnel != null && handover.canMaintainUnderlay()
            },
            currentApi = { handover.currentRuntimeUnderlay()?.network?.let(backendApi::onNetwork) },
            onExpired = ::endRuAuthorization,
            onRefused = { reason, error ->
                failStart(SettingsRepository(this), reason, error, retryBlockedTunnel = false)
            },
            onRestart = { restartVpn(VpnPreparationStrategy.FreshOnly) },
        )
    }
    private val watchdogAlarm = VpnWakeupAlarm<RuntimeOwner>(this, "WATCHDOG")
    private var entryRouteNowMillis: () -> Long = System::currentTimeMillis

    private val probes: VpnReadinessProbes by lazy {
        VpnReadinessProbes(
            connectionOrchestrator, underlyingNetworkSource, SettingsRepository(this),
            currentRuntimeUnderlay = { handover.currentRuntimeUnderlay() },
            recoveryMeasurementPending = { handover.verificationPending },
            relayActive = { entryRouteLease.route != null },
            entryRouteNowMillis = { entryRouteNowMillis() },
            networkKind = { activeEndpointNetworkKind },
            diagnostic = ::recordDiagnostic,
        )
    }

    private val handover: VpnNetworkHandover by lazy {
        VpnNetworkHandover(
            connectionOrchestrator, underlyingNetworkSource, delayedTaskScheduler, backgroundScope,
            notificationHandler, SettingsRepository(this), probes, object : VpnNetworkHandover.Events {
                override val mode get() = currentRuntimeMode
                override val watchdog get() = watchdogController
                override fun route(): VpnNetworkHandover.Route {
                    val expected = entryRouteLease.route
                    val exit = expected?.exitNodeId ?: activeSettings?.profile?.entryRouteExit()
                    return VpnNetworkHandover.Route(exit) { currentRouteMatches(expected) }
                }

                override fun isCurrentService() = publication.isCurrent()
                override fun holdForRuntimeChanges() = this@AppVpnService.holdForRuntimeChanges()
                override fun refreshMonitor() { networkMonitor.refresh() }
                override fun onLoss(revision: Long) { youtubeConnection.observeUnderlay(null, revision) }
                override fun onObservation(
                    observation: UnderlyingNetworkObservation<UnderlyingNetworkSnapshot>,
                    unavailable: Boolean,
                ) = observeConnectingNetwork(observation, unavailable)

                override fun resumeRecovery(runDue: Boolean): Boolean {
                    if (runDue) runDueVpnTasks()
                    return recovery.resume()
                }

                override fun waitForUnderlay() = this@AppVpnService.waitForUnderlay()
                override fun onPathChanged(next: UnderlyingNetworkSnapshot, logChange: Boolean) {
                    val previous = activeEndpointNetworkKind
                    activeEndpointNetworkKind = next.kind
                    if (logChange) VpnServiceLogContext.logNetworkChange(
                        SettingsRepository(this@AppVpnService), notificationServerLabel, previous, next,
                    )
                }

                override fun setUnderlyingNetwork(network: android.net.Network) = setUnderlyingNetworks(arrayOf(network))
                override fun onVerified() = onUnderlayVerified()
                override fun onRebound(reused: Boolean) = onUnderlayRebound(reused)
                override fun restart(temporary: Boolean) {
                    if (temporary) restartTemporaryVpn() else startVpn(VpnPreparationStrategy.CachedFirst)
                }

                override fun reconnect(routeTimedOut: Boolean) = reconnectAfterUnderlayFailure(routeTimedOut)
                override fun diagnostic(message: String, details: String, level: String) =
                    recordDiagnostic(SettingsRepository(this@AppVpnService), message, details, level)
            },
        )
    }
    private val youtubeConnection: YoutubeConnection by lazy {
        YoutubeConnection(
            applicationContext, backgroundScope, SettingsRepository(this),
            api = { handover.currentRuntimeUnderlay()?.network?.let(backendApi::onNetwork) ?: backendApi },
            onConfigurationChanged = { youtubeEndpoint.schedule() },
            probeConnection = { config, quic -> youtubeEndpoint.probe(config, quic) },
            stalledTransports = connectionOrchestrator::youtubeStalledTransports,
            repairConnection = { config -> youtubeEndpoint.repair(config) },
        )
    }
    private val youtubeEndpoint: YoutubeEndpointBinding by lazy {
        YoutubeEndpointBinding(
            youtubeConnection, connectionOrchestrator, probes, SettingsRepository(this),
            backgroundScope, delayedTaskScheduler,
            isActiveAccount = { publication.isCurrent() && currentRuntimeMode == VpnRuntimeMode.ACCOUNT },
            networkSignature = { handover.currentRuntimeUnderlay()?.signature },
            recoveryMeasurementPending = { handover.verificationPending },
        )
    }
    private val recovery: VpnRecoverySchedule by lazy {
        VpnRecoverySchedule(
            connectionOrchestrator, delayedTaskScheduler, underlyingNetworkSource, handover,
            isCurrentAccount = { publication.isCurrent() && currentRuntimeMode == VpnRuntimeMode.ACCOUNT },
            loadSettings = ::loadDesiredRuntimeSettings,
            ensureMonitor = {
                // Starting the same monitor again would cancel an in-flight handover.
                if (currentState != VpnConnectionState.CONNECTED || networkMonitor.registrationEpoch == null) {
                    startNetworkChangeMonitor(activeEndpointNetworkKind)
                }
            },
            refreshMonitor = { networkMonitor.refresh() },
            retryFailedUnderlay = ::retryFailedUnderlay,
        )
    }
    private val runtimeSettings by lazy {
        VpnRuntimeSettings(
            settingsStore, connectionOrchestrator, delayedTaskScheduler, publication,
            refreshSelection = { refreshConnectedVpn(VpnPreparationStrategy.FreshWithCachedFallback) },
            reapplyDomains = {
                if (handover.waitingForUnderlay()) {
                    // The desired lists may already have changed back after the core was stopped.
                    reconnectAfterUnderlayFailure()
                } else if (currentState == VpnConnectionState.CONNECTED || currentState == VpnConnectionState.CONNECTING) {
                    applyRuntimeSettings()
                }
            },
        )
    }

    override fun onCreate() {
        super.onCreate()
        publication.reset()
        delayedTaskScheduler = HandlerDelayedTaskScheduler(notificationHandler)
        notificationFactory = VpnNotificationFactory(this, NOTIFICATION_ID)
        warmupController = VpnWarmupController(
            scheduler = delayedTaskScheduler,
            delayMillis = BACKGROUND_ENDPOINT_WARMUP_DELAY_MS,
        )
        notificationController = VpnNotificationController(
            scheduler = delayedTaskScheduler,
            speedUpdateIntervalMillis = NOTIFICATION_SPEED_UPDATE_INTERVAL_MS,
            pollIntervalMillis = APP_NOTIFICATION_POLL_INTERVAL_MS,
            updateActiveNotification = ::updateActiveNotification,
            pollNotifications = ::pollAppNotifications,
        )
        screenStateMonitor = VpnScreenStateMonitor(
            this, ::handleScreenStateChanged,
            onDeviceIdleExit = ::resumeAfterDeviceIdle,
            onUserUnlocked = { recovery.onUserUnlocked() },
        )
        val tunFactory = AndroidTunInterfaceFactory(this)
        ruTunFactory = tunFactory
        underlyingNetworkSource = AndroidUnderlyingNetworkSource(this)
        networkMonitor = VpnNetworkMonitor.android(
            context = this,
            source = underlyingNetworkSource,
            scheduler = delayedTaskScheduler,
            debounceMillis = NETWORK_CHANGE_DEBOUNCE_MS,
        )
        val connectionRepository = SettingsRepository(this)
        connectionPreparer = { recovery ->
            VpnConnectionPreparer.android(
                applicationContext, connectionRepository, backendApi, recovery, handover::requireRecoveryNetwork,
            ) { underlyingNetworkSource.currentSnapshot()?.kind ?: EndpointRankingPolicy.NetworkKind.OTHER }
        }
        temporaryVpnCoordinator = VpnConnectionPreparer.temporary(applicationContext, connectionRepository, backendApi)
        settingsStore = connectionRepository
        statsCoordinator = VpnStatsCoordinator(
            repository = connectionRepository,
            scope = backgroundScope,
            scheduler = delayedTaskScheduler,
            measureConnectedLatencyMs = {
                if (currentState != VpnConnectionState.CONNECTED || handover.currentRuntimeUnderlay() == null) null else {
                    probes.measureRuntimeReadiness(recovery = false)
                        ?.coerceIn(1L, Int.MAX_VALUE.toLong())
                        ?.toInt()
                }
            },
            onLatencySample = { locationCode, latencyMs ->
                broadcastState(
                    state = currentState,
                    latencyLocationCode = locationCode,
                    latencyMs = latencyMs,
                )
            },
        )
        endpointHealthController = VpnEndpointHealthController(
            scheduler = delayedTaskScheduler,
            intervalMillis = EndpointHealthEvents.HEARTBEAT_INTERVAL_MS,
            launchHeartbeat = { owner, settings ->
                measurements.heartbeat(owner, settings) {
                    endpointHealthController.accepts(it) && watchdogController.hasFreshVpnEvidence()
                }
            },
        )
        watchdogController = VpnWatchdogController(
            scheduler = delayedTaskScheduler,
            nowMillis = SystemClock::elapsedRealtime,
            launchProbe = ::launchWatchdogProbe,
            isLockdown = {
                shouldBlockDirectTraffic()
            },
            evidenceFreshMillis = DATA_PATH_EVIDENCE_FRESH_MS,
            onOverdueProbe = ::holdOverdueProbe,
        )
        val connectedSidecars = OwnedVpnConnectedSidecars(
            onStart = { owner, settings -> startConnectedSidecars(owner, settings) },
            onStop = { owner -> stopConnectedSidecars(owner) },
        )
        val controller = VpnCoreController(applicationContext, protectSocket = { protect(it) }, underlay = underlyingNetworkSource) {
            publication.ifCurrent { startService(VpnServiceCommands.stopIntent(this, releaseRuEntry = false)) }
        }
        connectionOrchestrator = VpnConnectionOrchestrator(
            core = controller,
            tunFactory = tunFactory,
            sidecars = connectedSidecars,
        )
        val screenOn = screenStateMonitor.isInteractive()
        notificationController.setScreenOn(screenOn)
        watchdogController.setScreenOn(screenOn)
        screenStateMonitor.start()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            SettingsRepository(this).recordAppLog(
                category = "vpn",
                message = "vpn_system_mode",
                details = "always_on=$isAlwaysOn; lockdown=$isLockdownEnabled",
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!publication.isCurrent()) return START_NOT_STICKY
        lastServiceStartId = startId
        if (intent == null && !SettingsRepository(this).vpnRunRequested() &&
            !(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && isAlwaysOn)
        ) {
            stopOwnedService(startId)
            return START_NOT_STICKY
        }
        if (intent?.action == VpnServiceCommands.ACTION_TRAFFIC_LIMIT) {
            val accountId = intent.getStringExtra(VpnServiceCommands.EXTRA_LIMIT_ACCOUNT)
            val transition = connectionOrchestrator.transitionSnapshot()
            val applicable = currentRuntimeMode == VpnRuntimeMode.ACCOUNT &&
                transition.operation != VpnConnectionOperation.STOP && accountId != null &&
                try {
                    val stored = settingsStore.load()
                    stored.isAuthenticated && stored.userProfile.backendUserId == accountId &&
                        stored.userProfile.freeTrafficLimitReached
                } catch (_: SettingsUnavailableException) {
                    activeSettings?.userProfile?.backendUserId == accountId
                }
            if (applicable) {
                rejectTrafficLimit()
            } else if (tunnel == null && !transition.active) {
                stopOwnedService(startId)
            }
            return START_STICKY
        }
        val commandSettings = if (VpnServiceStartCommandPolicy.requiresSettings(intent?.action)) {
            try {
                val stored = settingsStore.load()
                notificationFactory.language = stored.personalizationSettings.language
                if (intent?.action != VpnServiceCommands.ACTION_START_TEMPORARY && currentRuntimeMode == VpnRuntimeMode.ACCOUNT &&
                    stored.isAuthenticated && stored.userProfile.freeTrafficLimitReached
                ) {
                    rejectTrafficLimit()
                    return START_STICKY
                }
                stored
            } catch (_: SettingsUnavailableException) {
                // No configuration may be fabricated from unreadable encrypted settings. Keep an
                // already running tunnel, and keep STOP/QUERY available to the user.
                broadcastState(if (tunnel == null) VpnConnectionState.FAILED else currentState, "settings_unavailable")
                if (tunnel == null) {
                    startOwnedForeground(NOTIFICATION_ID, notificationFactory.createStatus("settings_unavailable"))
                    stopOwnedService(startId)
                }
                return START_NOT_STICKY
            }
        } else null
        val temporaryStopDecision = VpnServiceStartCommandPolicy.temporaryStopDecision(
            action = intent?.action,
            runtimeMode = currentRuntimeMode,
        )
        if (VpnServiceStartCommandPolicy.shouldRetryRevoke(intent?.action)) {
            backgroundScope.launch { retryTemporaryRevoke() }
        }
        when (temporaryStopDecision) {
            VpnServiceStartCommandPolicy.TemporaryStopDecision.StopAndRevoke -> {
                stopVpn(startId, revokeTemporaryLease = true)
                return START_STICKY
            }
            VpnServiceStartCommandPolicy.TemporaryStopDecision.RevokeOnly -> {
                revokeTemporaryLeaseWithoutStoppingAccount(startId)
                return START_STICKY
            }
            VpnServiceStartCommandPolicy.TemporaryStopDecision.NotRequested -> Unit
        }
        when (intent?.action) {
            VpnServiceCommands.ACTION_STOP -> stopVpn(startId, releaseRuEntry = intent.getBooleanExtra(VpnServiceCommands.EXTRA_RELEASE_RU_ENTRY, true))
            VpnServiceCommands.ACTION_RESTART -> {
                SettingsRepository(this).setVpnRunRequested(true)
                manualRestartVpn()
            }
            VpnServiceCommands.ACTION_QUERY_STATE -> {
                broadcastCurrentState()
                if (currentState == VpnConnectionState.CONNECTED &&
                    intent.getBooleanExtra(VpnServiceCommands.EXTRA_REFRESH_LATENCY, false)
                ) statsCoordinator.refreshLatency()
            }
            VpnServiceCommands.ACTION_APPLY_SETTINGS -> applyRuntimeSettings()
            else -> {
                val options = VpnServiceCommands.startOptions(intent)
                val repository = SettingsRepository(this)
                if (intent != null) repository.setVpnRunRequested(true)
                val resumeTemporaryLease = intent == null &&
                    commandSettings?.isAuthenticated == false &&
                    TemporaryVpnLeasePolicy.isUsable(
                        repository.loadTemporaryVpnLease(),
                    )
                if (resumeTemporaryLease) startTemporaryVpn() else startRuntime(options)
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        screenStateMonitor.stop()
        stopNetworkChangeMonitor()
        pendingStartOptions = null
        cancelDelayedVpnCallbacks()
        val repository = SettingsRepository(this)
        connectionOrchestrator.shutdown(
            scope = destroyCleanupScope,
            releaseResources = {
                releaseVpnResources(
                    repository = repository,
                    finalState = VpnConnectionState.DISCONNECTED,
                    stopService = false,
                )
            },
            cancelBackgroundWork = backgroundJob::cancel,
        ).invokeOnCompletion {
            destroyCleanupJob.cancel()
        }
        // Deferred core cleanup may overlap a new service instance in the same process.
        youtubeConnection.stop()
        youtubeEndpoint.cancel()
        super.onDestroy()
    }

    private fun admitStart(options: VpnServiceStartCommandPolicy.StartOptions): Boolean {
        val transition = connectionOrchestrator.transitionSnapshot()
        if (transition.active) {
            if (VpnServiceStartCommandPolicy.activeStartDecision(transition.operation) ==
                VpnServiceStartCommandPolicy.ActiveStartDecision.QueueAfterCleanup
            ) {
                pendingStartOptions = options
            }
            broadcastState(currentState)
            return false
        }
        pendingStartOptions = null
        return true
    }

    private fun startVpn(strategy: VpnPreparationStrategy) = startRuntime(VpnServiceStartCommandPolicy.StartOptions(strategy))

    private fun startTemporaryVpn() = startRuntime(VpnServiceStartCommandPolicy.temporary)

    private fun startRuntime(options: VpnServiceStartCommandPolicy.StartOptions) {
        if (!admitStart(options)) return
        val temporary = options.runtimeMode == VpnRuntimeMode.AUTH_TEMP
        if (tunnel != null && currentState == VpnConnectionState.CONNECTED) {
            if (temporary && currentRuntimeMode != VpnRuntimeMode.AUTH_TEMP) return
            if (!temporary && options.strategy.forceRefreshSession) {
                refreshConnectedVpn(options.strategy)
            } else {
                broadcastCurrentState()
                updateActiveNotification()
            }
            return
        }

        if (!temporary) activeTemporaryLease = null
        announceConnecting(options.runtimeMode)
        val repository = SettingsRepository(this)
        repository.recordAppLog("vpn", message = if (temporary) "temporary_vpn_connect_start" else "service_connect_start")
        launchConnectionTransition(repository) { generationId -> performStart(repository, options, generationId) }
    }

    private suspend fun performStart(
        repository: SettingsRepository,
        options: VpnServiceStartCommandPolicy.StartOptions,
        generationId: Long,
    ) {
        when (options.runtimeMode) {
            VpnRuntimeMode.AUTH_TEMP -> performTemporaryStart(repository, generationId)
            VpnRuntimeMode.ACCOUNT -> performFreshStart(repository, options.strategy, generationId)
        }
    }

    private suspend fun performTemporaryStart(
        repository: SettingsRepository,
        generationId: Long,
    ) {
        GeositeAsset.ensureBundledFallback(applicationContext)
        if (!connectionOrchestrator.isCurrent(generationId) || !currentCoroutineContext().isActive) return
        val lease = try {
            temporaryVpnCoordinator.prepare()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            val reason = if (error is BackendException && error.statusCode == 429) {
                "temporary_vpn_limit"
            } else {
                "temporary_vpn_prepare_error"
            }
            failStart(repository, reason, error)
            return
        }
        if (!connectionOrchestrator.isCurrent(generationId) || !currentCoroutineContext().isActive) return
        val baseline = repository.load()
        val settings = baseline.copy(
            profile = lease.profile,
            filterMode = AppFilterMode.ALL_APPS,
            selectedPackages = emptySet(),
            advancedSettings = AdvancedSettings(),
            endpointOptions = emptyList(),
            userProfile = baseline.userProfile.copy(selectedServerCode = lease.locationCode),
            isAuthenticated = false,
            backendAccessToken = null,
            backendRefreshToken = null,
            backendRefreshRequestId = null,
            backendAccessTokenExpiresInSeconds = null,
            backendRefreshExpiresAt = null,
        )
        activeTemporaryLease = lease
        startTunnel(
            repository = repository,
            settings = settings,
            preparationBaseline = baseline,
            preparedMetadata = null,
            generationId = generationId,
            runtimeMode = VpnRuntimeMode.AUTH_TEMP,
            persistSettings = false,
        )
    }

    private fun announceConnecting(runtimeMode: VpnRuntimeMode = currentRuntimeMode) {
        currentRuntimeMode = runtimeMode
        broadcastState(VpnConnectionState.CONNECTING)
        startOwnedForeground(
            NOTIFICATION_ID,
            notificationFactory.create(
                title = "Подключение",
                text = "Запуск VPN...",
                showActions = true,
            ),
        )
    }

    private suspend fun performFreshStart(
        repository: SettingsRepository,
        strategy: VpnPreparationStrategy,
        generationId: Long,
    ) {
        if (!connectionOrchestrator.isCurrent(generationId) || !currentCoroutineContext().isActive) return
        val initial = repository.load()
        val relay = initial.advancedSettings.ruRelayEnabled
        val underlay = if (relay) observeRuConnectingUnderlay(generationId) ?: return else null
        // Start admission while the primary route is being prepared. A newly registered device
        // gets a second chance at startTunnel; start() is idempotent for the same identity.
        if (YoutubeConnection.targetFor(initial) != null) {
            connectionOrchestrator.withLifecycleLock {
                if (connectionOrchestrator.isCurrent(generationId) && currentState == VpnConnectionState.CONNECTING) {
                    observeYoutubeUnderlay(underlay ?: underlyingNetworkSource.currentSnapshot())
                    youtubeConnection.start(initial, runtimeReady = false)
                }
            }
        }
        if (underlay != null) {
            GeositeAsset.ensureBundledFallback(applicationContext)
            performRuWireGuardStart(repository, generationId, RuWireGuardStart(underlay, initial))
            return
        }
        val prepared = coroutineScope {
            val geosite = async(Dispatchers.Default) { GeositeAsset.ensureBundledFallback(applicationContext) }
            val connection = prepareConnectionSettings(
                generationId = generationId,
                repository = repository,
                strategy = strategy,
                destructiveOnFailure = true,
                session = initial,
            )
            geosite.await()
            connection
        } ?: return
        if (!connectionOrchestrator.isCurrent(generationId) || !currentCoroutineContext().isActive) return
        val cachedStart = !strategy.forceRefreshSession && prepared.pendingWarmupSession == null
        if (cachedStart) {
            repository.recordAppLog(
                category = "vpn",
                message = "handover_cached_start",
                details = "endpoint=${prepared.candidateSettings.profile.endpointCode}",
                serverCountry = notificationServerLabel,
            )
        }
        startTunnel(
            repository = repository,
            settings = normalizeInstalledPackages(prepared.candidateSettings),
            preparationBaseline = prepared.preparationBaseline,
            preparedMetadata = prepared,
            generationId = generationId,
        )
        if (cachedStart && currentState == VpnConnectionState.CONNECTED &&
            connectionOrchestrator.isCurrent(generationId)
        ) {
            repository.recordAppLog(
                category = "vpn",
                message = "handover_cached_success",
                details = "endpoint=${prepared.candidateSettings.profile.endpointCode}",
                serverCountry = notificationServerLabel,
                connectionSuccess = true,
            )
        }
    }

    private suspend fun performRuWireGuardStart(
        repository: SettingsRepository,
        generationId: Long,
        attempts: RuWireGuardStart,
    ) {
        fun current() = publication.isCurrent() && connectionOrchestrator.isCurrent(generationId)
        if (!current()) return
        val underlay = attempts.underlay
        val prepared = try {
            attempts.prepare(applicationContext, repository, backendApi, ::current)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            connectionOrchestrator.withLifecycleLock {
                if (!current()) return@withLifecycleLock
                val authorizationRefused = isRuAuthorizationRefusal(error)
                val reason = error.message ?: "ru_wireguard_prepare_failed"
                if (!authorizationRefused && underlyingNetworkSource.currentSnapshot()?.signature != underlay.signature) {
                    restartRuAfterUnderlayChange(generationId)
                } else {
                    val prepareError = if (reason == "ru_wireguard_session_timeout") {
                        SocketTimeoutException(reason).apply { initCause(error) }
                    } else error
                    if (BackendRetryPolicy.isTransient(prepareError)) {
                        handlePrepareFailure(repository, reason, prepareError, destructiveOnFailure = true,
                            session = attempts.baseline)
                    } else {
                        failStart(repository, reason, error,
                            retryBlockedTunnel = !authorizationRefused && error !is PinnedServerUnavailableException)
                    }
                }
            }
            return
        }
        val retainRuCredential = connectionOrchestrator.transitionSnapshot().operation == VpnConnectionOperation.RESTART || connectedAtMillis != null
        val baseline = prepared.baseline
        val entryForRelease = repository.ruEntryForStop()
        var candidateCoreStarted = false
        var candidateCoreStopped = false
        var activated = false
        var retry = false
        try {
            if (!current()) return
            connectionOrchestrator.withLifecycleLock {
                if (!current()) return@withLifecycleLock
                val latest = repository.load()
                if (VpnSettingsTransactionPolicy.candidateBecameStale(baseline, latest)) {
                    failStart(repository, "selection_changed")
                    return@withLifecycleLock
                }
                val settings = normalizeInstalledPackages(latest)
                if (!settings.isAuthenticated || !settings.advancedSettings.ruRelayEnabled ||
                    entryForRelease?.optString("user_id") != settings.userProfile.backendUserId ||
                    entryForRelease.optString("device_id") != settings.backendDeviceId) {
                    failStart(repository, "selection_changed")
                    return@withLifecycleLock
                }
                if (underlyingNetworkSource.currentSnapshot()?.signature != underlay.signature) {
                    restartRuAfterUnderlayChange(generationId)
                    return@withLifecycleLock
                }
                observeYoutubeUnderlay(underlay)
                youtubeConnection.start(settings, runtimeReady = false)
                val established = try {
                    ruTunFactory.establishWireGuard(settings, underlay, prepared.credential.wireguard)
                } catch (error: TunInterfaceConfigurationException) {
                    failStart(repository, error.reason, error)
                    return@withLifecycleLock
                }
                if (established == null) {
                    failStart(repository, "ru_wireguard_interface_error")
                    return@withLifecycleLock
                }
                connectionOrchestrator.stopCore()
                val previous = tunnel
                tunnel = established
                if (previous !== established) previous?.close()
                connectionOrchestrator.updateUnderlay(underlay)
                try {
                    val dual = prepared.ipv6EgressAvailable
                    val config = VpnConfigFactory.buildWireGuard(prepared.credential.wireguard,
                        prepared.privateKey, settings.advancedSettings, GeositeAsset.readSnapshot(applicationContext),
                        youtubeConnection = youtubeConnection.configFor(settings), entryRouteGateway = prepared.credential.routeGateway,
                        ipv6EgressAvailable = dual)
                    candidateCoreStarted = true
                    if (!connectionOrchestrator.startCore(config)) {
                        failStart(repository, "ru_wireguard_runtime_start_failed")
                        return@withLifecycleLock
                    }
                    val ready = attempts.confirm(prepared, settings, entryRouteNowMillis,
                        diagnostic = { recordDiagnostic(repository, "ru_connect_timing", it) },
                    ) { exitId, enrollment, deadline, hasStandby ->
                        if (!current()) return@withLifecycleLock
                        val result = probes.probeRuRoute(repository, exitId, prepared.credential.expiresAtEpochMillis,
                            enrollment = enrollment, deadline = deadline, hasStandby = hasStandby)
                        if (!current()) return@withLifecycleLock
                        if (underlyingNetworkSource.currentSnapshot()?.signature != underlay.signature) {
                            restartRuAfterUnderlayChange(generationId)
                            return@withLifecycleLock
                        }
                        if (!runtimeAccountUnchanged(settings, repository.load())) {
                            failStart(repository, "selection_changed")
                            return@withLifecycleLock
                        }
                        result
                    }
                    if (ready == null) {
                        retry = attempts.canRetry()
                        if (!retry) {
                            if (attempts.exitRejected) failStart(repository, "entry_route_not_confirmed")
                            else failClosedAfterReplacementFailure(repository, settings, "entry_route_not_confirmed")
                        }
                        return@withLifecycleLock
                    }
                    val selectedExit = ready.exit
                    val commit = runtimeSettings.commit(
                        preparationBaseline = baseline,
                        candidate = settings.copy(userProfile = settings.userProfile.copy(
                            selectedServerCode = selectedExit.id,
                            actualCountryCode = selectedExit.countryCode,
                        )),
                        result = VpnSettingsTransactionPolicy.Result.Accepted,
                    )
                    if (!commit.acceptedForActivation) {
                        failStart(repository, "selection_changed")
                        return@withLifecycleLock
                    }
                    val connectedSettings = commit.runtime
                    currentRuntimeMode = VpnRuntimeMode.ACCOUNT
                    entryRouteLease.route = ActiveRuRoute(prepared.credential, selectedExit.id, dual)
                    activeEndpointNetworkKind = underlay.kind
                    notificationServerLabel = VpnServiceLogContext.serverLabel(
                        selectedExit.countryCode, "RU → ${selectedExit.name}",
                        connectedSettings.personalizationSettings.language,
                    )
                    connectedAtMillis = System.currentTimeMillis()
                    val owner = connectionOrchestrator.activateConnected(
                        generationId = generationId,
                        coreId = ++runtimeCoreSequence,
                        tunnel = established,
                        settings = connectedSettings,
                        underlay = underlay,
                    ) ?: return@withLifecycleLock
                    activated = true
                    if (publishConnectedRuntime()) {
                        attempts.recordSuccess()
                        statsCoordinator.recordInitialLatency(connectedSettings, owner, ready.latencyMs)
                        repository.recordAppLog("vpn", message = "ru_wireguard_connected",
                            details = "exit_node=${selectedExit.id}", connectionSuccess = true)
                    }
                    queueRuRelease(repository)
                } finally {
                    if (!activated) {
                        connectionOrchestrator.stopCore()
                        candidateCoreStopped = true
                        entryRouteLease.route = null
                        // Retain the blocking TUN until the replacement is established.
                        if (!retry && tunnel === established && !shouldBlockDirectTraffic()) {
                            tunnel = null
                            established.close()
                        }
                    }
                }
            }
        } finally {
            prepared.privateKey.fill(0)
            if (!activated && (!retainRuCredential || attempts.relayFailed) && (!candidateCoreStarted || candidateCoreStopped)) {
                queueRuRelease(repository, entryForRelease)
            }
        }
        if (retry) performRuWireGuardStart(repository, generationId, attempts)
    }

    private fun launchConnectionTransition(
        repository: SettingsRepository,
        block: suspend (Long) -> Unit,
    ) {
        connectionOrchestrator.launchTransition(
            scope = backgroundScope,
            operation = VpnConnectionOperation.CONNECTION,
            onError = { generationId, error ->
                handleTransitionException(repository, generationId, error)
            },
            block = block,
        )
    }

    private suspend fun handleTransitionException(
        repository: SettingsRepository,
        generationId: Long,
        error: Throwable,
    ) {
        if (!connectionOrchestrator.isCurrent(generationId)) return
        connectionOrchestrator.withLifecycleLock {
            if (!connectionOrchestrator.isCurrent(generationId)) return@withLifecycleLock
            SafeLog.e(TAG, "VPN lifecycle transition failed", error)
            if (error is SettingsUnavailableException) {
                if (currentState == VpnConnectionState.CONNECTED && tunnel != null) {
                    broadcastState(currentState, "settings_unavailable")
                } else if (tunnel != null) {
                    holdTunnelForSettings(repository, error)
                } else {
                    broadcastState(VpnConnectionState.FAILED, "settings_unavailable")
                    startOwnedForeground(NOTIFICATION_ID, notificationFactory.createStatus("settings_unavailable"))
                }
                return@withLifecycleLock
            }
            if (ConnectedWatchdogPolicy.transitionExceptionDecision(isActiveLockdownRecovery()) ==
                ConnectedWatchdogPolicy.TransitionExceptionDecision.KeepTruthfulLockdownFailure &&
                tunnel != null
            ) {
                connectionOrchestrator.stopCore()
                enterTruthfulLockdownFailure(repository, "transition_error")
                return@withLifecycleLock
            }
            failStart(repository, "transition_error", error)
        }
    }

    private suspend fun prepareConnectionSettings(
        generationId: Long,
        repository: SettingsRepository,
        strategy: VpnPreparationStrategy,
        destructiveOnFailure: Boolean,
        session: StoredSettings? = activeSettings,
        sessionSelection: VpnSessionSelection? = null,
        incidentId: String? = null,
        onFailure: (Throwable) -> Unit = {},
    ): PreparedVpnSession? {
        val job = checkNotNull(currentCoroutineContext()[Job])
        fun ensureOwner() {
            job.ensureActive()
            if (!publication.isCurrent() || !connectionOrchestrator.isCurrent(generationId)) {
                throw CancellationException("VPN preparation superseded")
            }
        }
        ensureOwner()
        val outcome = connectionPreparer(null).prepareForStartup(
            repository, strategy, sessionSelection, incidentId,
            cachedRating = { measurements.endpointRatingSnapshot(repository, repository.load()) },
            ensureOwner = ::ensureOwner,
        )
        return when (outcome) {
            is VpnConnectionPreparer.Outcome.Success -> outcome.session
            is VpnConnectionPreparer.Outcome.Failure -> {
                val error = outcome.error
                onFailure(error)
                if (error.message == "unusable_profile") {
                    Log.e(TAG, "Backend returned unusable VPN profile")
                }
                fun applyFailure() {
                    ensureOwner()
                    handlePrepareFailure(repository, prepareFailureReason(error), error, destructiveOnFailure, session)
                }
                // In-tunnel failover already owns this lock. All other API calls run outside it.
                if (connectionOrchestrator.lifecycleMutex.holdsLock(job)) applyFailure()
                else connectionOrchestrator.withLifecycleLock { applyFailure() }
                null
            }
        }
    }

    private fun acceptPreparedMetadata(
        repository: SettingsRepository,
        prepared: PreparedVpnSession,
    ) {
        activeEndpointNetworkKind = prepared.selectedNetworkKind
        prepared.pendingWarmupSession?.let { result ->
            measurements.recordStartupTcpPrecheck(repository, result.selection, result.settings)
            warmupController.setPending(result.session)
        }
    }

    private fun handlePrepareFailure(
        repository: SettingsRepository,
        reason: String,
        error: Throwable?,
        destructiveOnFailure: Boolean,
        session: StoredSettings?,
    ) {
        if (isTerminalAccessDenial(reason)) {
            failStart(repository, reason, error)
            return
        }
        if (destructiveOnFailure) {
            if (currentRuntimeMode == VpnRuntimeMode.ACCOUNT &&
                error != null && BackendRetryPolicy.isTransient(error)
            ) {
                failClosedAfterReplacementFailure(repository, session ?: repository.load(), reason)
                return
            }
            failStart(repository, reason, error, retryBlockedTunnel = false)
            return
        }
        repository.recordAppLog(
            category = "vpn",
            level = "error",
            message = "refresh_prepare_failed",
            details = error?.message,
            errorType = reason,
            serverCountry = notificationServerLabel,
            connectionSuccess = false,
        )
        // The retry already owns a failed tunnel. Keep its blocking policy and
        // session even if encrypted settings were locked during the API request.
        if (currentState == VpnConnectionState.FAILED && tunnel != null &&
            error != null && BackendRetryPolicy.isTransient(error)) {
            failClosedAfterReplacementFailure(repository, session ?: repository.load(), reason)
            return
        }
        val desired = repository.load()
        if (desired.advancedSettings.multiHop.enabled &&
            (activeSettings?.advancedSettings?.multiHop != desired.advancedSettings.multiHop ||
                activeSettings?.let { VpnProfileValidator.isUsable(it) } != true)
        ) {
            failClosedAfterReplacementFailure(repository, desired, reason)
            return
        }
        if (currentState == VpnConnectionState.CONNECTED && tunnel != null) {
            broadcastState(VpnConnectionState.CONNECTED)
            updateActiveNotification()
        } else if (currentState == VpnConnectionState.FAILED && tunnel != null) {
            if (error != null && !BackendRetryPolicy.isTransient(error)) {
                failStart(repository, reason, error, retryBlockedTunnel = false)
                return
            }
            if (ConnectedWatchdogPolicy.retryFailureDecision(
                    isLockdown = isActiveLockdownRecovery(),
                ) == ConnectedWatchdogPolicy.RetryFailureDecision.KeepTruthfulFailedAndReschedule
            ) {
                enterTruthfulLockdownFailure(repository, reason)
            } else {
                startOwnedForeground(
                    NOTIFICATION_ID,
                    notificationFactory.createStatus(reason, trafficBlocked = tunnel?.isAvailable() == true),
                )
                broadcastState(VpnConnectionState.FAILED, reason)
            }
        }
    }

    private fun elapsedSince(startedAtMs: Long): Long {
        return (SystemClock.elapsedRealtime() - startedAtMs).coerceAtLeast(0L)
    }

    private fun cancelDelayedVpnCallbacks() {
        recovery.cancel()
        watchdogAlarm.cancel()
        runtimeSettings.cancel()
        delayedTaskScheduler.cancel(temporaryLeaseExpiryOwner)
        handover.cancelRecovery()
        entryRouteLease.cancel()
        lockdownRecoveryActive = false
    }

    private fun scheduleTransientRecovery(
        repository: SettingsRepository,
        session: StoredSettings,
        incidentId: String?,
        retryUnvalidated: Boolean = false,
        minimumDelayMillis: Long = 0L,
    ) {
        recovery.scheduleTransient(
            repository, session, incidentId, minimumDelayMillis, retryUnvalidated, activeEndpointNetworkKind, notificationServerLabel,
        ) { startDecision, latest ->
            when {
                // This was an API failure, not new evidence of a dead transport.
                // Recheck the still-running tunnel before spending another recovery.
                currentState == VpnConnectionState.CONNECTED && tunnel != null -> handover.requestHealthCheck()
                currentState == VpnConnectionState.FAILED && tunnel != null -> {
                    reconnectFailedClosedVpn(startDecision.allowCachedFallback, latest)
                }
                currentState == VpnConnectionState.FAILED || currentState == VpnConnectionState.DISCONNECTED -> {
                    startVpn(startDecision)
                }
            }
        }
    }

    private suspend fun startTunnel(
        repository: SettingsRepository,
        settings: StoredSettings,
        preparationBaseline: StoredSettings,
        preparedMetadata: PreparedVpnSession?,
        generationId: Long,
        runtimeMode: VpnRuntimeMode = VpnRuntimeMode.ACCOUNT,
        persistSettings: Boolean = true,
    ) = connectionOrchestrator.withLifecycleLock {
        if (!connectionOrchestrator.isCurrent(generationId) ||
            currentState != VpnConnectionState.CONNECTING
        ) {
            return@withLifecycleLock
        }
        if (runtimeMode == VpnRuntimeMode.ACCOUNT &&
            VpnSettingsTransactionPolicy.candidateBecameStale(preparationBaseline, settingsStore.load())) {
            failStart(repository, "selection_changed")
            return@withLifecycleLock
        }
        currentRuntimeMode = runtimeMode
        preparedMetadata?.let { acceptPreparedMetadata(repository, it) }
        notificationServerLabel = runtimeServerLabel(settings)
        val underlyingSnapshot = underlyingNetworkSource.currentSnapshot()
        if (runtimeMode == VpnRuntimeMode.ACCOUNT) {
            observeYoutubeUnderlay(underlyingSnapshot)
            youtubeConnection.start(settings, runtimeReady = false)
        }
        recordDiagnostic(
            repository = repository,
            message = "tunnel_start",
            details = VpnServiceLogContext.startDetails(
                generationId, runtimeMode, settings, activeEndpointNetworkKind, underlyingSnapshot,
            ),
        )

        val established = try {
            connectionOrchestrator.establishTunnel(settings, underlyingSnapshot)
        } catch (error: TunInterfaceConfigurationException) {
            SafeLog.e(TAG, "Failed to apply per-app VPN rules", error)
            failStart(repository, error.reason, error)
            return@withLifecycleLock
        }
        if (established == null) {
            Log.e(TAG, "Failed to establish VPN interface")
            failStart(repository, "interface_error")
            return@withLifecycleLock
        }
        val previousTunnel = tunnel
        tunnel = established
        if (previousTunnel !== established) previousTunnel?.close()
        fun releaseCancelledTunnel() {
            if (shouldBlockDirectTraffic()) return
            if (tunnel === established) tunnel = null
            runCatching { established.close() }
        }
        if (!connectionOrchestrator.isCurrent(generationId)) {
            releaseCancelledTunnel()
            return@withLifecycleLock
        }
        connectionOrchestrator.updateUnderlay(underlyingSnapshot)
        recordDiagnostic(
            repository = repository,
            message = "tun_established",
            details = "generation=$generationId; underlay=${underlyingSnapshot?.details.orEmpty()}",
        )
        underlyingSnapshot?.let { snapshot ->
            repository.recordAppLog(
                category = "vpn",
                message = "vpn_underlying_networks",
                details = snapshot.details,
                serverCountry = notificationServerLabel,
            )
        }
        val alternatives = VpnStartupAlternatives(settings, preparedMetadata?.pendingWarmupSession)
        var attemptSettings = settings
        while (true) {
            currentCoroutineContext().ensureActive()
            if (!connectionOrchestrator.isCurrent(generationId)) return@withLifecycleLock
            if (runtimeMode == VpnRuntimeMode.ACCOUNT &&
                VpnSettingsTransactionPolicy.candidateBecameStale(preparationBaseline, settingsStore.load())) {
                failStart(repository, "selection_changed")
                return@withLifecycleLock
            }
            val config = buildDirectRuntimeConfig(attemptSettings)
            val started = connectionOrchestrator.startCore(config)
            recordDiagnostic(
                repository = repository,
                message = "vpn_core_start_result",
                details = "generation=$generationId; endpoint=${attemptSettings.profile.endpointCode}; started=$started; config_chars=${config.length}",
                level = if (started) "info" else "error",
            )
            val readinessLatencyMs = try {
                if (connectionOrchestrator.isCurrent(generationId)) {
                    probeStartedCore(started) {
                        confirmRuntimeReadiness(repository, attemptSettings,
                            fastStartup = !attemptSettings.advancedSettings.multiHop.enabled)
                    }
                } else null
            } catch (error: Throwable) {
                releaseCancelledTunnel()
                throw error
            }
            if (!connectionOrchestrator.isCurrent(generationId) || !currentCoroutineContext().isActive) {
                connectionOrchestrator.stopCore()
                releaseCancelledTunnel()
                return@withLifecycleLock
            }
            val failureReason = if (started && attemptSettings.profile.entryRoute && readinessLatencyMs == null) {
                "entry_route_not_confirmed"
            } else VpnReadinessPolicy.failureReason(started, readinessLatencyMs)?.code
            if (failureReason == null) {
                finishTunnelConnected(
                    repository = repository,
                    settings = attemptSettings,
                    preparationBaseline = preparationBaseline,
                    generationId = generationId,
                    readinessLatencyMs = readinessLatencyMs,
                    persistSettings = persistSettings,
                    runtimeMode = runtimeMode,
                )
                return@withLifecycleLock
            }

            Log.e(TAG, "VPN core connection failed: $failureReason")
            connectionOrchestrator.stopCore()
            if (runtimeMode != VpnRuntimeMode.ACCOUNT) {
                failStart(repository, failureReason, category = "vpn_core")
                return@withLifecycleLock
            }
            measurements.recordConnectionResult(repository, attemptSettings, success = false)
            val nextSettings = alternatives.nextEndpoint(
                this@AppVpnService, repository, attemptSettings, activeEndpointNetworkKind,
            )
            if (nextSettings != null) {
                repository.recordAppLog(
                    category = "vpn",
                    message = "startup_endpoint_fallback",
                    details = "from=${attemptSettings.profile.endpointCode}; to=${nextSettings.profile.endpointCode}; reason=$failureReason",
                )
                attemptSettings = nextSettings
                continue
            }
            val nextSelection = alternatives.nextNode(attemptSettings)
            if (nextSelection != null) {
                var nextNodeFailure: Throwable? = null
                val nextNode = prepareConnectionSettings(
                    generationId = generationId,
                    repository = repository,
                    strategy = VpnPreparationStrategy.FreshOnly,
                    destructiveOnFailure = false,
                    sessionSelection = nextSelection,
                    onFailure = { nextNodeFailure = it },
                )?.takeIf(alternatives::accepts)
                if (!connectionOrchestrator.isCurrent(generationId)) return@withLifecycleLock
                if (nextNode == null && isTerminalAccessDenial(nextNodeFailure?.let(::prepareFailureReason))) {
                    return@withLifecycleLock
                }
                if (nextNode != null) {
                    attemptSettings = VpnSettingsTransactionPolicy.withRuntimeApplications(nextNode.candidateSettings, settings)
                    alternatives.advance(nextNode)
                    acceptPreparedMetadata(repository, nextNode)
                    notificationServerLabel = runtimeServerLabel(attemptSettings)
                    continue
                }
            }
            failClosedAfterReplacementFailure(
                repository = repository,
                settings = attemptSettings,
                reason = failureReason,
            )
            return@withLifecycleLock
        }
    }

    private fun refreshConnectedVpn(strategy: VpnPreparationStrategy) {
        if (currentRuntimeMode == VpnRuntimeMode.AUTH_TEMP) {
            restartTemporaryVpn()
            return
        }
        val desired = loadDesiredRuntimeSettings() ?: return
        if (entryRouteLease.route != null || desired.advancedSettings.ruRelayEnabled) {
            restartVpn(VpnPreparationStrategy.FreshOnly)
            return
        }
        val activeTunnel = tunnel
        if (activeTunnel == null || currentState != VpnConnectionState.CONNECTED) {
            startVpn(strategy)
            return
        }
        if (connectionOrchestrator.transitionSnapshot().active) {
            broadcastCurrentState()
            return
        }
        val repository = SettingsRepository(this)
        val previousSettings = activeSettings ?: endpointHealthController.currentSettings() ?: desired
        val previousNetworkKind = activeEndpointNetworkKind
        repository.recordAppLog("vpn", message = "service_refresh_start")
        launchConnectionTransition(repository) { generationId ->
            val prepared = prepareConnectionSettings(
                generationId = generationId,
                repository = repository,
                strategy = strategy,
                destructiveOnFailure = false,
            ) ?: return@launchConnectionTransition
            val settings = VpnSettingsTransactionPolicy.withRuntimeApplications(prepared.candidateSettings, previousSettings)
            if (!connectionOrchestrator.isCurrent(generationId)) return@launchConnectionTransition
            replaceCoreOnExistingTunnel(
                repository = repository,
                settings = settings,
                preparationBaseline = prepared.preparationBaseline,
                previousSettings = previousSettings,
                previousNetworkKind = previousNetworkKind,
                activeTunnel = activeTunnel,
                generationId = generationId,
                preparedMetadata = prepared,
            )
        }
    }

    private fun recoverConnectedVpn(failedSettings: StoredSettings) {
        val activeTunnel = tunnel ?: return
        if (currentState != VpnConnectionState.CONNECTED ||
            connectionOrchestrator.transitionSnapshot().active
        ) {
            return
        }
        val repository = SettingsRepository(this)
        val previousSettings = activeSettings ?: endpointHealthController.currentSettings() ?: failedSettings
        if (!ConnectedWatchdogPolicy.automaticRecoveryAllowed(previousSettings.userProfile.serverSelectionMode)) return
        val previousNetworkKind = activeEndpointNetworkKind
        val incident = VpnRecoveryIncident(repository, previousSettings, incidents) { notificationServerLabel }
        val incidentId = incident.id
        val initialOwner = connectionOrchestrator.snapshot().owner
        val initialPath = activeUnderlyingNetworkSignature
        val initialLoss = handover.lossRevision
        val startedAt = SystemClock.elapsedRealtime()
        launchConnectionTransition(repository) { generationId ->
            // Preparing a fresh session can outlast the outage. Do not tear down
            // a revived application flow on evidence from before a slow API call.
            suspend fun recoveryIsObsolete(): Boolean {
                if (currentState != VpnConnectionState.CONNECTED || initialOwner == null || initialPath == null) return false
                fun samePath() = publication.isCurrent() && connectionOrchestrator.isCurrent(generationId) &&
                    connectionOrchestrator.snapshot().owner == initialOwner && tunnel === activeTunnel &&
                    handover.lossRevision == initialLoss && activeUnderlyingNetworkSignature == initialPath &&
                    handover.networkForHealthCheck()?.signature == initialPath
                if (!samePath()) return true
                if (elapsedSince(startedAt) < VpnProbePlanPolicy.WATCHDOG_TOTAL_TIMEOUT_MILLIS) return false
                val result = probes.confirmCurrentPath()
                return connectionOrchestrator.withLifecycleLock {
                    if (!samePath() || result.issue == VpnCoreIssue.MEASUREMENT_BUSY) return@withLifecycleLock true
                    if (!VpnReadinessPolicy.accept(result.delayMs)) return@withLifecycleLock false
                    recovery.resetTransient()
                    watchdogController.recordEvidence(WatchdogEvidence.VPN_PROBE)
                    true
                }
            }
            for ((index, target) in incident.targets.withIndex()) {
                val attempt = index + 1
                val selection = incident.selection(index)
                var prepareFailure: Throwable? = null
                val prepared = prepareConnectionSettings(
                    generationId = generationId,
                    repository = repository,
                    strategy = target.strategy,
                    destructiveOnFailure = false,
                    sessionSelection = selection,
                    incidentId = incidentId,
                    onFailure = { prepareFailure = it },
                )
                if (prepared == null) {
                    val reason = prepareFailure?.let(::prepareFailureReason)
                    if (reason == "selection_changed" || isTerminalAccessDenial(reason)) {
                        return@launchConnectionTransition
                    }
                    if (prepareFailure?.let(BackendRetryPolicy::isTransient) == true) {
                        if (publication.isCurrent() && connectionOrchestrator.isCurrent(generationId) &&
                            currentState == VpnConnectionState.CONNECTED) {
                            scheduleTransientRecovery(repository, failedSettings, incidentId)
                        }
                        return@launchConnectionTransition
                    }
                    continue
                }
                if (!connectionOrchestrator.isCurrent(generationId)) return@launchConnectionTransition
                if (recoveryIsObsolete()) return@launchConnectionTransition
                val recovered = replaceCoreOnExistingTunnel(
                    repository = repository,
                    settings = VpnSettingsTransactionPolicy.withRuntimeApplications(prepared.candidateSettings, previousSettings),
                    preparationBaseline = prepared.preparationBaseline,
                    previousSettings = previousSettings,
                    previousNetworkKind = previousNetworkKind,
                    activeTunnel = activeTunnel,
                    generationId = generationId,
                    preparedMetadata = prepared,
                    rollbackOnFailure = false,
                )
                if (recovered) {
                    // A stale selection or pending rules can supersede a ready core before publication.
                    if (!publication.isCurrent() || !connectionOrchestrator.isCurrent(generationId) ||
                        currentState != VpnConnectionState.CONNECTED ||
                        connectionOrchestrator.snapshot().owner?.generationId != generationId
                    ) return@launchConnectionTransition
                    incident.recovered(prepared, attempt)
                    return@launchConnectionTransition
                }
                incident.exclude(prepared.candidateSettings)
            }
            incident.exhausted()
            connectionOrchestrator.withLifecycleLock {
                if (connectionOrchestrator.isCurrent(generationId) && tunnel === activeTunnel) {
                    failClosedAfterReplacementFailure(
                        repository = repository,
                        settings = previousSettings,
                        reason = "watchdog_recovery_attempts_exhausted",
                    )
                }
            }
        }
    }

    // Called with the lifecycle lock held. Keep the TUN, but do not resume an
    // old DIRECT rule while the new Always VPN rule is waiting to be installed.
    private fun holdForRuntimeChanges(): Boolean {
        if (currentRuntimeMode != VpnRuntimeMode.ACCOUNT) return false
        val applied = activeSettings ?: return false
        val desired = try {
            settingsStore.load()
        } catch (error: SettingsUnavailableException) {
            holdTunnelForSettings(SettingsRepository(this), error)
            return true
        }
        if (!VpnSettingsTransactionPolicy.sameRuntimeOwner(applied, desired)) {
            failStart(SettingsRepository(this), "selection_changed", retryBlockedTunnel = false)
            return true
        }
        if (VpnSettingsTransactionPolicy.sameRuntimeDomains(applied, desired)) return false
        connectionOrchestrator.stopCore()
        showRuntimeReplacement()
        runtimeSettings.scheduleDomainReapply()
        return true
    }

    // The latency callback also publishes the current runtime state, so this
    // gate must run before recording the first latency sample of a new core.
    private fun publishConnectedRuntime(): Boolean {
        if (holdForRuntimeChanges()) return false
        broadcastState(VpnConnectionState.CONNECTED)
        startOwnedForeground(NOTIFICATION_ID, createActiveNotification())
        return true
    }

    private fun loadDesiredRuntimeSettings(): StoredSettings? = try {
        settingsStore.load()
    } catch (_: SettingsUnavailableException) {
        broadcastState(currentState, "settings_unavailable")
        null
    }

    private fun applyRuntimeSettings() {
        if (currentRuntimeMode == VpnRuntimeMode.AUTH_TEMP) {
            broadcastCurrentState()
            return
        }
        val activeTunnel = tunnel
        if (activeTunnel != null && currentState == VpnConnectionState.CONNECTING) {
            if (connectionOrchestrator.transitionSnapshot().active) {
                runtimeSettings.scheduleDomainReapply()
            } else {
                backgroundScope.launch {
                    connectionOrchestrator.withLifecycleLock {
                        if (publication.isCurrent() && tunnel === activeTunnel && handover.waitingForUnderlay()) holdForRuntimeChanges()
                    }
                }
            }
            return
        }
        if (activeTunnel == null || currentState != VpnConnectionState.CONNECTED) {
            broadcastCurrentState()
            return
        }
        if (connectionOrchestrator.transitionSnapshot().active) {
            runtimeSettings.scheduleDomainReapply()
            return
        }
        val repository = SettingsRepository(this)
        val persisted = loadDesiredRuntimeSettings() ?: return
        val previousSettings = activeSettings ?: endpointHealthController.currentSettings() ?: persisted
        val candidate = VpnSettingsTransactionPolicy.withRuntimeDomains(previousSettings, persisted)
        if (candidate.advancedSettings == previousSettings.advancedSettings) {
            broadcastCurrentState()
            return
        }
        val previousNetworkKind = activeEndpointNetworkKind
        launchConnectionTransition(repository) { generationId ->
            replaceCoreOnExistingTunnel(
                repository = repository,
                settings = candidate,
                preparationBaseline = previousSettings,
                previousSettings = previousSettings,
                previousNetworkKind = previousNetworkKind,
                activeTunnel = activeTunnel,
                generationId = generationId,
                runtimeSettingsOnly = true,
            )
        }
    }

    private fun showRuntimeReplacement() {
        broadcastState(VpnConnectionState.CONNECTING, "runtime_replacement_in_progress")
        startOwnedForeground(
            NOTIFICATION_ID,
            notificationFactory.createStatus("runtime_replacement_in_progress",
                trafficBlocked = tunnel?.isAvailable() == true, retrying = true),
        )
    }

    private suspend fun replaceCoreOnExistingTunnel(
        repository: SettingsRepository,
        settings: StoredSettings,
        preparationBaseline: StoredSettings,
        previousSettings: StoredSettings,
        previousNetworkKind: EndpointRankingPolicy.NetworkKind,
        activeTunnel: TunHandle,
        generationId: Long,
        preparedMetadata: PreparedVpnSession? = null,
        runtimeSettingsOnly: Boolean = false,
        rollbackOnFailure: Boolean = true,
        underlay: UnderlyingNetworkSnapshot? = null,
        canActivate: () -> Boolean = { true },
        recoveringTransport: Boolean = false,
    ): Boolean = connectionOrchestrator.withLifecycleLock {
        val state = currentState
        val canReplaceCore = state == VpnConnectionState.CONNECTED ||
            (!rollbackOnFailure && (state == VpnConnectionState.FAILED ||
                recoveringTransport && state == VpnConnectionState.CONNECTING))
        if (!canActivate() || !connectionOrchestrator.isCurrent(generationId) ||
            tunnel !== activeTunnel || !canReplaceCore
        ) {
            return@withLifecycleLock false
        }
        val previousUnderlay = connectionOrchestrator.currentUnderlay()
        if (underlay != null) observeYoutubeUnderlay(underlay)
        val nextConfig = try {
            buildActiveRuntimeConfig(settings)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (runtimeSettingsOnly) runtimeSettings.restoreDomains(repository, previousSettings, settings)
            repository.recordAppLog("vpn", level = "error", message = "runtime_config_invalid",
                errorType = error.javaClass.simpleName)
            broadcastState(state, "runtime_config_invalid")
            return@withLifecycleLock false
        }
        if (preparedMetadata != null) acceptPreparedMetadata(repository, preparedMetadata)
        connectionOrchestrator.pauseConnectedSidecars()

        showRuntimeReplacement()
        connectionOrchestrator.stopCore()
        val explicitRecovery = underlay.takeIf { recoveringTransport }
        val nextStarted = connectionOrchestrator.startCore(nextConfig, explicitRecovery)
        val nextReadiness = probeStartedCore(nextStarted) {
            if (explicitRecovery != null &&
                underlyingNetworkSource.currentSnapshot()?.signature != explicitRecovery.signature) {
                // The native sockets are explicitly bound to this candidate; prove actual VPN traffic
                // and any authorized entry route without treating Android's validation as that proof.
                val exit = entryRouteLease.route?.exitNodeId ?: settings.profile.entryRouteExit()
                if (settings.profile.entryRouteExpiresAt?.let { it <= entryRouteNowMillis() } == true) null
                else probes.confirmRecoveredUnderlay(explicitRecovery, exit).delayMs
            } else confirmRuntimeReadiness(repository, settings)
        }
        if (!canActivate() || !connectionOrchestrator.isCurrent(generationId) || !currentCoroutineContext().isActive) {
            connectionOrchestrator.stopCore()
            return@withLifecycleLock false
        }
        if (nextStarted && VpnReadinessPolicy.accept(nextReadiness)) {
            val connectedSettings = if (runtimeSettingsOnly) {
                runtimeSettings.acceptDomains(repository, settings)
            } else {
                settings
            }
            finishTunnelConnected(
                repository,
                connectedSettings,
                preparationBaseline = preparationBaseline,
                generationId = generationId,
                readinessLatencyMs = nextReadiness,
                persistSettings = !runtimeSettingsOnly,
                activationKind = ConnectedActivationKind.EXISTING_TUN,
                underlay = underlay ?: previousUnderlay,
            )
            return@withLifecycleLock true
        }

        if (runtimeSettingsOnly && nextStarted) {
            // The core accepted these rules. A failed transport probe is not a
            // reason to write the previous DIRECT exception back to preferences.
            failClosedAfterReplacementFailure(repository, settingsStore.load(), "underlay_recovery_exhausted")
            return@withLifecycleLock false
        }

        measurements.recordConnectionResult(repository, settings, success = false)

        val desiredSelectionChanged = VpnSettingsTransactionPolicy.candidateBecameStale(
            previousSettings, repository.load(),
        )
        if (!canActivate() || !rollbackOnFailure || desiredSelectionChanged ||
            (previousSettings.advancedSettings.multiHop.enabled && !VpnProfileValidator.isUsable(previousSettings))) {
            broadcastState(
                VpnConnectionState.FAILED,
                checkNotNull(VpnReadinessPolicy.failureReason(nextStarted, nextReadiness)).code,
            )
            connectionOrchestrator.stopCore()
            warmupController.clear()
            activeEndpointNetworkKind = previousNetworkKind
            notificationServerLabel = runtimeServerLabel(previousSettings)
            return@withLifecycleLock false
        }

        activeEndpointNetworkKind = previousNetworkKind
        notificationServerLabel = runtimeServerLabel(previousSettings)
        connectionOrchestrator.stopCore()
        val previousConfig = buildActiveRuntimeConfig(previousSettings)
        val previousStarted = connectionOrchestrator.startCore(previousConfig)
        val previousReadiness = probeStartedCore(previousStarted) {
            confirmRuntimeReadiness(repository, previousSettings)
        }
        if (!canActivate() || !connectionOrchestrator.isCurrent(generationId) || !currentCoroutineContext().isActive) {
            connectionOrchestrator.stopCore()
            return@withLifecycleLock false
        }
        if (previousStarted && VpnReadinessPolicy.accept(previousReadiness)) {
            if (!canActivate() || !connectionOrchestrator.isCurrent(generationId)) {
                connectionOrchestrator.stopCore()
                return@withLifecycleLock false
            }
            warmupController.clear()
            if (runtimeSettingsOnly) {
                runtimeSettings.restoreDomains(repository, previousSettings, settings)
            } else {
                runtimeSettings.commit(
                    preparationBaseline = preparationBaseline,
                    candidate = settings,
                    result = VpnSettingsTransactionPolicy.Result.RolledBack,
                )
            }
            val owner = checkNotNull(
                connectionOrchestrator.activateConnected(
                    generationId = generationId,
                    coreId = ++runtimeCoreSequence,
                    tunnel = checkNotNull(tunnel),
                    settings = previousSettings,
                    underlay = previousUnderlay,
                    kind = ConnectedActivationKind.ROLLBACK,
                ),
            )
            if (!publishConnectedRuntime()) return@withLifecycleLock true
            statsCoordinator.recordInitialLatency(previousSettings, owner, previousReadiness)
            repository.recordAppLog(
                category = "vpn",
                level = "error",
                message = "service_refresh_rollback",
                details = "failed_endpoint=${settings.profile.endpointCode}; restored_endpoint=${previousSettings.profile.endpointCode}",
                serverCountry = notificationServerLabel,
                connectionSuccess = false,
                endpointRating = measurements.endpointRatingSnapshot(repository, settings),
            )
            return@withLifecycleLock true
        }

        if (runtimeSettingsOnly) {
            runtimeSettings.restoreDomains(repository, previousSettings, settings)
        }
        val failureReason = checkNotNull(
            VpnReadinessPolicy.failureReason(previousStarted, previousReadiness),
        ).code
        failClosedAfterReplacementFailure(
            repository = repository,
            settings = settings,
            reason = failureReason,
        )
        false
    }

    private fun buildDirectRuntimeConfig(settings: StoredSettings) = VpnConfigFactory.build(
        settings.profile, settings.advancedSettings, GeositeAsset.readSnapshot(applicationContext),
        youtubeConnection = youtubeConnection.configFor(settings),
    )

    private fun buildActiveRuntimeConfig(settings: StoredSettings): String {
        // Preferences from older clients did not validate RE2 before saving.
        // Reject malformed expressions before stopping a working native core.
        val rules = settings.advancedSettings
        require(GeositeAsset.validRegexRules(rules.alwaysOnDomains + rules.bypassDomains)) { "domain_regexp_invalid" }
        val route = entryRouteLease.route ?: return buildDirectRuntimeConfig(settings)
        val youtube = youtubeConnection.configFor(settings)
        val session = route.credential
        val key = WireGuardKeyStore.android(applicationContext).getOrCreate()
        return try {
            VpnConfigFactory.buildWireGuard(session.wireguard, key.privateKey,
                settings.advancedSettings, GeositeAsset.readSnapshot(applicationContext),
                youtubeConnection = youtube, entryRouteGateway = session.routeGateway, ipv6EgressAvailable = route.ipv6EgressAvailable)
        } finally {
            key.privateKey.fill(0)
        }
    }

    private suspend fun finishTunnelConnected(
        repository: SettingsRepository,
        settings: StoredSettings,
        preparationBaseline: StoredSettings,
        generationId: Long,
        readinessLatencyMs: Long?,
        persistSettings: Boolean = true,
        activationKind: ConnectedActivationKind = ConnectedActivationKind.NEW_TUN,
        runtimeMode: VpnRuntimeMode = VpnRuntimeMode.ACCOUNT,
        underlay: UnderlyingNetworkSnapshot? = connectionOrchestrator.currentUnderlay(),
    ) {
        currentRuntimeMode = runtimeMode
        val connectedSettings = if (persistSettings) {
            val commit = runtimeSettings.commit(
                preparationBaseline = preparationBaseline,
                candidate = settings,
                result = VpnSettingsTransactionPolicy.Result.Accepted,
            )
            if (!commit.acceptedForActivation) {
                connectionOrchestrator.stopCore()
                failStart(repository, "selection_changed")
                return
            }
            commit.runtime
        } else {
            activeSettings = settings
            settings
        }
        notificationServerLabel = runtimeServerLabel(connectedSettings)
        if (activationKind == ConnectedActivationKind.NEW_TUN || connectedAtMillis == null) {
            connectedAtMillis = System.currentTimeMillis()
        }
        val owner = checkNotNull(
            connectionOrchestrator.activateConnected(
                generationId = generationId,
                coreId = ++runtimeCoreSequence,
                tunnel = checkNotNull(tunnel),
                settings = connectedSettings,
                underlay = underlay,
                kind = activationKind,
            ),
        )
        if (!publishConnectedRuntime()) return
        if (runtimeMode == VpnRuntimeMode.ACCOUNT) {
            recovery.resetTransient()
            statsCoordinator.recordInitialLatency(connectedSettings, owner, readinessLatencyMs)
            measurements.recordConnectionResult(repository, connectedSettings, success = true, latencyMs = readinessLatencyMs)
        }
        repository.recordAppLog(
            category = "vpn",
            message = if (runtimeMode == VpnRuntimeMode.AUTH_TEMP) {
                "temporary_vpn_connect_success"
            } else {
                "service_connect_success"
            },
            details = "server=${connectedSettings.userProfile.selectedServerCode}",
            serverCountry = notificationServerLabel,
            connectionSuccess = true,
            endpointRating = measurements.endpointRatingSnapshot(repository, connectedSettings),
        )
        if (runtimeMode == VpnRuntimeMode.ACCOUNT) {
            incidents.schedule(repository, connectedSettings)
        }
    }

    private fun startConnectedWatchdog(settings: StoredSettings, owner: RuntimeOwner) {
        stopConnectedWatchdog()
        lockdownRecoveryActive = false
        val activeTunnel = tunnel ?: return
        watchdogController.start(
            owner = ConnectedWatchdogPolicy.Owner(
                generationId = owner.generationId,
                tunnelIdentity = System.identityHashCode(activeTunnel),
                coreIdentity = owner.coreId,
            ),
            settings = settings,
            initialVpnEvidence = true,
        )
        updateWatchdogAlarm()
    }

    private fun stopConnectedWatchdog() {
        watchdogController.stop(null)
        watchdogAlarm.cancel()
        recovery.cancelLockdown()
    }

    private fun updateWatchdogAlarm() {
        val owner = connectionOrchestrator.snapshot().owner
        if (owner == null || !publication.isCurrent() || currentRuntimeMode != VpnRuntimeMode.ACCOUNT ||
            !handover.canMaintainUnderlay() || watchdogController.currentOwner() == null ||
            screenStateMonitor.isInteractive()
        ) {
            watchdogAlarm.cancel()
            return
        }
        // A lost network callback must not strand a retained TUN while Handler time is paused.
        watchdogAlarm.schedule(owner, SystemClock.elapsedRealtime() + DATA_PATH_EVIDENCE_FRESH_MS) {
            if (!publication.isCurrent() || connectionOrchestrator.snapshot().owner != owner ||
                currentRuntimeMode != VpnRuntimeMode.ACCOUNT || !handover.canMaintainUnderlay() ||
                screenStateMonitor.isInteractive()
            ) return@schedule
            runDueVpnTasks()
            if (handover.waitingForUnderlay()) networkMonitor.refresh()
            else if (currentState == VpnConnectionState.CONNECTED) watchdogController.runDue()
            updateWatchdogAlarm()
        }
    }

    private fun holdOverdueProbe(lateByMillis: Long) = screenStateMonitor.holdOverdueProbe(lateByMillis) { details ->
        backgroundScope.launch {
            recordDiagnostic(SettingsRepository(this@AppVpnService), "watchdog_overdue", details)
        }
    }

    private fun launchWatchdogProbe(
        owner: ConnectedWatchdogPolicy.Owner,
        settings: StoredSettings,
        targets: List<VpnProbePlanPolicy.ProbeTarget>,
    ): CancelableTask? = handover.launchWatchdogProbe(owner, settings, targets, ::loadDesiredRuntimeSettings) {
        outcome, desired, latencyMs -> handleWatchdogResult(owner, settings, outcome, desired, latencyMs)
    }

    private fun handleWatchdogResult(
        owner: ConnectedWatchdogPolicy.Owner,
        settings: StoredSettings,
        outcome: WatchdogProbeOutcome,
        desired: StoredSettings,
        latencyMs: Long?,
    ) {
        if (outcome == WatchdogProbeOutcome.Healthy) {
            if (liveRuntimeState().reason == "settings_unavailable") broadcastState(currentState, "")
            if (recovery.attempt > 0) recovery.resetTransient()
            latencyMs?.let { latency ->
                SettingsRepository(this).recordEndpointResult(
                    endpointCode = settings.profile.endpointCode,
                    success = true,
                    latencyMs = latency,
                    networkKind = activeEndpointNetworkKind,
                )
            }
        }
        val failure = outcome as? WatchdogProbeOutcome.Unhealthy ?: return
        when (val action = failure.action) {
            WatchdogAction.None -> Unit
            WatchdogAction.WaitForUnderlay -> {
                handover.clearValidation()
                waitForUnderlay()
            }
            WatchdogAction.Refresh -> try {
                when {
                    tunnel?.isAvailable() != true || desired.profile != settings.profile ||
                        VpnSettingsTransactionPolicy.candidateBecameStale(settings, desired) ->
                        restartVpn(VpnPreparationStrategy.FreshOnly)
                    entryRouteLease.route != null || !ConnectedWatchdogPolicy.automaticRecoveryAllowed(settings.userProfile.serverSelectionMode) ->
                        reconnectAfterUnderlayFailure()
                    else -> recoverConnectedVpn(settings)
                }
            } finally {
                failure.recoveryLease?.let { lease ->
                    connectionOrchestrator.activeTransitionJob()?.invokeOnCompletion { lease.cancel() }
                        ?: lease.cancel()
                }
            }
            WatchdogAction.ReleaseOutsideLockdown -> {
                connectionOrchestrator.invalidate()
                failClosedAfterReplacementFailure(
                    repository = SettingsRepository(this),
                    settings = settings,
                    reason = ConnectedWatchdogPolicy.failureReason(isLockdown = false),
                    // Releasing the TUN must not bypass the same recovery window.
                    minimumDelayMillis = watchdogController.lockdownRetryDelayMillis(),
                )
            }
            is WatchdogAction.EnterLockdownFailure -> {
                val repository = SettingsRepository(this)
                connectionOrchestrator.stopCore()
                watchdogController.stop(owner)
                enterTruthfulLockdownFailure(
                    repository = repository,
                    reason = ConnectedWatchdogPolicy.failureReason(isLockdown = true),
                    retryDelayMillis = action.retryDelayMillis,
                )
            }
        }
    }

    private fun isActiveLockdownRecovery(): Boolean {
        return lockdownRecoveryActive && shouldBlockDirectTraffic()
    }

    private fun shouldBlockDirectTraffic(): Boolean =
        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && isLockdownEnabled) ||
            (currentRuntimeMode == VpnRuntimeMode.ACCOUNT &&
                try {
                    SettingsRepository(this).load().advancedSettings.killSwitchEnabled
                } catch (_: SettingsUnavailableException) {
                    // Without trustworthy persisted settings, never relax a retained tunnel.
                    activeSettings?.advancedSettings?.killSwitchEnabled != false
                })

    private fun holdTunnelForSettings(repository: SettingsRepository, error: SettingsUnavailableException) {
        val retained = tunnel
        val session = activeSettings
        connectionOrchestrator.stopCore()
        enterTruthfulLockdownFailure(repository, "settings_unavailable", retryDelayMillis = null)
        if (error.reason != SettingsUnavailableException.Reason.UNAVAILABLE ||
            currentRuntimeMode != VpnRuntimeMode.ACCOUNT || session?.isAuthenticated != true ||
            retained?.isAvailable() != true
        ) {
            recovery.cancel()
            return
        }
        // Keep the blocking descriptor until the same owner can request a fresh profile.
        recovery.scheduleLockdown(delayMillis = null, session = session) { latest ->
            if (tunnel === retained && currentState == VpnConnectionState.FAILED) {
                reconnectFailedClosedVpn(allowCachedFallback = false, session = latest)
            }
        }
    }

    private fun enterTruthfulLockdownFailure(
        repository: SettingsRepository,
        reason: String,
        retryDelayMillis: Long? = watchdogController.lockdownRetryDelayMillis(),
        retryOnCandidate: Boolean = false,
        session: StoredSettings? = activeSettings,
    ) {
        connectionOrchestrator.pauseConnectedSidecars()
        val retrySession = if (retryDelayMillis != null || retryOnCandidate) session ?: loadDesiredRuntimeSettings() else null
        lockdownRecoveryActive = retrySession != null
        repository.recordAppLog(
            category = "vpn",
            level = "error",
            message = reason,
            details = "direct_traffic_blocked=${tunnel?.isAvailable() == true}",
            errorType = reason,
            serverCountry = notificationServerLabel,
            connectionSuccess = false,
        )
        broadcastState(VpnConnectionState.FAILED, reason)
        startOwnedForeground(
            NOTIFICATION_ID,
            notificationFactory.createStatus(reason, trafficBlocked = tunnel?.isAvailable() == true,
                retrying = lockdownRecoveryActive),
        )
        if (retrySession == null) return
        if (retryOnCandidate) {
            scheduleTransientRecovery(repository, retrySession, incidentId = null, retryUnvalidated = true)
        } else if (retryDelayMillis != null) {
            recovery.scheduleLockdown(retryDelayMillis, retrySession) { latest ->
                if (currentState == VpnConnectionState.FAILED && tunnel != null) {
                    reconnectFailedClosedVpn(allowCachedFallback = true, session = latest)
                }
            }
        }
    }

    private fun handleScreenStateChanged(screenOn: Boolean) {
        notificationController.setScreenOn(screenOn)
        if (!screenOn) {
            watchdogController.setScreenOn(false)
            updateWatchdogAlarm()
            return
        }
        watchdogAlarm.cancel()
        runDueVpnTasks()
        networkMonitor.refresh(afterWake = true)
        watchdogController.runDue()
        watchdogController.setScreenOn(true)
    }

    private fun resumeAfterDeviceIdle() {
        val wasBlocked = handover.wasBlocked
        networkMonitor.refresh(afterWake = true)
        runDueVpnTasks()
        if (!wasBlocked && currentState == VpnConnectionState.CONNECTED) handover.requestHealthCheck()
    }

    private fun runDueVpnTasks() {
        youtubeConnection.resumeIfDue()
        delayedTaskScheduler.runDue(temporaryLeaseExpiryOwner)
        entryRouteLease.runDue()
        recovery.runDue()
        handover.runDue()
    }

    private fun startNetworkChangeMonitor(initialKind: EndpointRankingPolicy.NetworkKind) {
        stopNetworkChangeMonitor()
        activeEndpointNetworkKind = initialKind
        val generation = connectionOrchestrator.currentGenerationId()
        fun deliverObservation(action: () -> Unit) {
            val registration = networkMonitor.registrationEpoch ?: return
            val deliver = Runnable {
                if (publication.isCurrent() && registration == networkMonitor.registrationEpoch &&
                    (connectionOrchestrator.isCurrent(generation) || handover.canMaintainUnderlay())) action()
            }
            // refresh() also runs on startup IO; admission must share STOP's main-thread order.
            if (Looper.myLooper() == notificationHandler.looper) deliver.run()
            else notificationHandler.post(deliver)
        }
        networkMonitor.start(onNetworkLost = { lost ->
            deliverObservation { handover.onNetworkLost(lost) }
        }) { observation -> deliverObservation { handleUnderlyingNetworkObservation(observation) } }
    }

    private fun restartRuAfterUnderlayChange(generation: Long) {
        val restart = Runnable {
            if (publication.isCurrent() && connectionOrchestrator.isCurrent(generation) &&
                currentState == VpnConnectionState.CONNECTING) restartVpn(VpnPreparationStrategy.FreshOnly)
        }
        if (Looper.myLooper() == notificationHandler.looper) restart.run()
        else notificationHandler.post(restart)
    }

    private fun observeRuConnectingUnderlay(generation: Long): UnderlyingNetworkSnapshot? {
        val selected = underlyingNetworkSource.currentSnapshot()
        connectionOrchestrator.updateUnderlay(selected)
        if (selected == null) {
            val authSession = settingsStore.load()
            recovery.waitForNetwork {
                // FreshOnly reads the latest plan and route. Only a different account or
                // device invalidates the pending request while the network is absent.
                if (publication.isCurrent() && connectionOrchestrator.isCurrent(generation) &&
                    currentState == VpnConnectionState.CONNECTING &&
                    loadDesiredRuntimeSettings()?.let { sameRuntimeIdentity(authSession, it) } == true) {
                    recovery.clearPending()
                    restartRuAfterUnderlayChange(generation)
                }
            }
        }
        startNetworkChangeMonitor(selected?.kind ?: activeEndpointNetworkKind)
        // Read after registration too: a loss/replacement before onAvailable must not be missed.
        networkMonitor.refresh()
        return selected.takeIf { publication.isCurrent() && connectionOrchestrator.isCurrent(generation) }
    }

    private fun observeYoutubeUnderlay(underlay: UnderlyingNetworkSnapshot?) {
        youtubeConnection.observeUnderlay(underlay?.signature, handover.lossRevision)
    }

    private fun handleUnderlyingNetworkObservation(
        observation: UnderlyingNetworkObservation<UnderlyingNetworkSnapshot>,
    ) {
        if (currentState == VpnConnectionState.CONNECTED && currentRuntimeMode == VpnRuntimeMode.ACCOUNT) {
            activeSettings?.let(youtubeConnection::start)
        }
        handover.observe(observation)
    }

    // Startup can consume a transition before the established tunnel owns the path.
    private fun observeConnectingNetwork(
        observation: UnderlyingNetworkObservation<UnderlyingNetworkSnapshot>,
        unavailable: Boolean,
    ): Boolean {
        observeYoutubeUnderlay(observation.candidate)
        if (unavailable) {
            SettingsRepository(this).recordAppLog(
                category = "vpn",
                message = when (observation.availability) {
                    UnderlyingNetworkAvailability.None -> "underlay_none"
                    UnderlyingNetworkAvailability.Blocked -> "underlay_access_blocked"
                    else -> "underlay_waiting_validation"
                },
                details = observation.candidate?.details,
                serverCountry = notificationServerLabel,
                connectionSuccess = false,
            )
        }
        if (currentState == VpnConnectionState.CONNECTING && !handover.waitingForUnderlay() && currentRuntimeMode == VpnRuntimeMode.ACCOUNT &&
            (loadDesiredRuntimeSettings() ?: return true).advancedSettings.ruRelayEnabled) {
            if (observation.availability == UnderlyingNetworkAvailability.Validated) {
                if (!recovery.resume() && observation.candidate?.signature != activeUnderlyingNetworkSignature) {
                    restartRuAfterUnderlayChange(connectionOrchestrator.currentGenerationId())
                }
            } else if (!recovery.isParked) {
                restartRuAfterUnderlayChange(connectionOrchestrator.currentGenerationId())
            }
            return true
        }
        return false
    }

    private fun onUnderlayVerified() {
        watchdogController.recordEvidence(WatchdogEvidence.VPN_PROBE)
        if (recovery.attempt > 0) recovery.resetTransient()
        if (handover.waitingForUnderlay()) {
            broadcastState(VpnConnectionState.CONNECTED)
            updateWatchdogAlarm()
            startOwnedForeground(NOTIFICATION_ID, createActiveNotification())
        }
    }

    private fun onUnderlayRebound(reused: Boolean) {
        youtubeConnection.onNetworkRebound()
        SettingsRepository(this).recordAppLog("vpn", message = when {
            reused -> "underlay_access_resumed"
            entryRouteLease.route != null -> "ru_wireguard_underlay_rebound"
            else -> "underlay_rebound"
        }, details = "tun_preserved=true; runtime_preserved=true")
    }

    private fun waitForUnderlay() {
        watchdogController.resetNetworkEvidence()
        broadcastState(VpnConnectionState.CONNECTING, "underlay_unavailable")
        updateWatchdogAlarm()
        startOwnedForeground(NOTIFICATION_ID, notificationFactory.createStatus("underlay_unavailable"))
    }

    // Renewal can replace the credential object without changing the route under repair.
    private fun currentRouteMatches(expected: ActiveRuRoute?): Boolean {
        val current = entryRouteLease.route ?: return expected == null
        return expected != null && current.sameTransportAs(expected) &&
            current.credential.expiresAtEpochMillis > System.currentTimeMillis()
    }

    private fun reconnectAfterUnderlayFailure(routeTimedOut: Boolean = false) {
        if (connectionOrchestrator.transitionSnapshot().active) return
        val active = connectionOrchestrator.snapshot()
        val settings = active.activeSettings
        val activeTunnel = tunnel?.takeIf { it.isAvailable() }
        val route = entryRouteLease.route
        val underlay = handover.recoveryCandidate() ?: return
        val revision = handover.lossRevision
        val initiallyValidated = underlyingNetworkSource.currentSnapshot()?.signature == underlay.signature
        val repository = SettingsRepository(this)
        if (currentRuntimeMode == VpnRuntimeMode.AUTH_TEMP) {
            if (initiallyValidated) restartTemporaryVpn()
            else launchConnectionTransition(repository) { generationId ->
                connectionOrchestrator.withLifecycleLock {
                    if (!publication.isCurrent() || !connectionOrchestrator.isCurrent(generationId) ||
                        connectionOrchestrator.snapshot().owner != active.owner || currentRuntimeMode != VpnRuntimeMode.AUTH_TEMP ||
                        handover.lossRevision != revision || handover.recoveryCandidate()?.signature != underlay.signature
                    ) return@withLifecycleLock
                    // A failed authorization handover is not a successful connection. Keep its TUN until
                    // the user stops it or the temporary lease expires; don't silently bypass it.
                    connectionOrchestrator.stopCore()
                    broadcastState(VpnConnectionState.FAILED, "underlay_recovery_exhausted")
                    startOwnedForeground(NOTIFICATION_ID,
                        notificationFactory.createStatus("underlay_recovery_exhausted",
                            trafficBlocked = tunnel?.isAvailable() == true))
                }
            }
            return
        }
        val desired = loadDesiredRuntimeSettings() ?: return
        if (settings == null || activeTunnel == null ||
            !runtimeAccountUnchanged(settings, desired) ||
            (route?.let { it.credential.expiresAtEpochMillis <= entryRouteNowMillis() }
                ?: !VpnProfileValidator.isUsable(settings))
        ) {
            if (initiallyValidated) restartVpn(VpnPreparationStrategy.FreshOnly)
            else launchConnectionTransition(repository) { generationId ->
                connectionOrchestrator.withLifecycleLock {
                    if (!publication.isCurrent() || !connectionOrchestrator.isCurrent(generationId) ||
                        connectionOrchestrator.snapshot().owner != active.owner || currentRuntimeMode != VpnRuntimeMode.ACCOUNT ||
                        handover.lossRevision != revision || handover.recoveryCandidate()?.signature != underlay.signature
                    ) return@withLifecycleLock
                    failClosedAfterReplacementFailure(repository, settingsStore.load(), "underlay_recovery_exhausted")
                }
            }
            return
        }
        fun canReplace(): Boolean = publication.isCurrent() && tunnel === activeTunnel &&
            runtimeAccountUnchanged(settings, settingsStore.load()) && currentRouteMatches(route) &&
            handover.lossRevision == revision && handover.recoveryCandidate()?.signature == underlay.signature
        launchConnectionTransition(repository) { generationId ->
            if (connectionOrchestrator.snapshot().owner != active.owner || !canReplace()) return@launchConnectionTransition
            // The same direct route already failed two independent checks. Ask
            // for a fresh selection while the old TUN still captures traffic.
            if (routeTimedOut && initiallyValidated && route == null && !settings.advancedSettings.ruRelayEnabled) {
                if (restoreOnCandidate(repository, settings, underlay, generationId, revision, excludeFailedNode = true)) {
                    return@launchConnectionTransition
                }
                if (!connectionOrchestrator.isCurrent(generationId) || !publication.isCurrent()) return@launchConnectionTransition
                if (!canReplace() || connectionOrchestrator.snapshot().owner != active.owner) {
                    if (handover.lossRevision == revision && handover.recoveryCandidate()?.signature == underlay.signature &&
                        connectionOrchestrator.snapshot().owner == null
                    ) restartVpn(VpnPreparationStrategy.FreshOnly)
                    return@launchConnectionTransition
                }
            }
            val restored = replaceCoreOnExistingTunnel(
                repository = repository,
                settings = VpnSettingsTransactionPolicy.withRuntimeDomains(settings, settingsStore.load()),
                preparationBaseline = settings,
                previousSettings = settings,
                previousNetworkKind = activeEndpointNetworkKind,
                activeTunnel = activeTunnel,
                generationId = generationId,
                rollbackOnFailure = false,
                underlay = underlay,
                canActivate = ::canReplace,
                recoveringTransport = true,
            )
            if (restored || !connectionOrchestrator.isCurrent(generationId) || !publication.isCurrent()) return@launchConnectionTransition
            if (underlyingNetworkSource.currentSnapshot() != null) {
                restartVpn(VpnPreparationStrategy.FreshOnly)
                return@launchConnectionTransition
            }
            if (canReplace() && route == null && !settings.advancedSettings.ruRelayEnabled &&
                restoreOnCandidate(repository, settings, underlay, generationId, revision, excludeFailedNode = true)
            ) return@launchConnectionTransition
            // This generation may have replaced the capture for changed per-app rules.
            // Only a newer transition or runtime may supersede failure handling.
            connectionOrchestrator.withLifecycleLock {
                if (!connectionOrchestrator.isCurrent(generationId) || !publication.isCurrent() ||
                    connectionOrchestrator.snapshot().owner?.let { it != active.owner } == true
                ) return@withLifecycleLock
                failClosedAfterReplacementFailure(repository, settingsStore.load(), "underlay_recovery_exhausted")
            }
        }
    }

    // FAILED may outlive Android's probe even when the carrier can reach our API.
    // One fresh, bound attempt per backoff. RU enrollment still requires VALIDATED.
    private fun retryFailedUnderlay(settings: StoredSettings, underlay: UnderlyingNetworkSnapshot) {
        val revision = handover.lossRevision
        val repository = SettingsRepository(this)
        launchConnectionTransition(repository) { generationId ->
            if (restoreOnCandidate(repository, settings, underlay, generationId, revision, excludeFailedNode = false)) {
                return@launchConnectionTransition
            }
            connectionOrchestrator.withLifecycleLock {
                if (!publication.isCurrent() || !connectionOrchestrator.isCurrent(generationId) ||
                    currentState == VpnConnectionState.CONNECTED || !sameRuntimeIdentity(settings, settingsStore.load())
                ) return@withLifecycleLock
                failClosedAfterReplacementFailure(repository, settingsStore.load(), "underlay_recovery_exhausted")
            }
        }
    }

    private suspend fun restoreOnCandidate(
        repository: SettingsRepository, settings: StoredSettings, underlay: UnderlyingNetworkSnapshot,
        generationId: Long, revision: Long, excludeFailedNode: Boolean,
    ): Boolean {
        val retained = tunnel
        fun admitted() = publication.isCurrent() && connectionOrchestrator.isCurrent(generationId) &&
            currentRuntimeMode == VpnRuntimeMode.ACCOUNT && !settings.advancedSettings.ruRelayEnabled &&
            entryRouteLease.route == null && underlay.network != null && handover.lossRevision == revision &&
            handover.recoveryCandidate()?.signature == underlay.signature && runtimeAccountUnchanged(settings, settingsStore.load())
        if (!admitted()) return false
        val excluded = if (excludeFailedNode && !settings.advancedSettings.multiHop.enabled &&
            settings.userProfile.serverSelectionMode != com.noki.vpn.data.ServerSelectionMode.SERVER
        ) settings.endpointOptions.firstOrNull { it.code == settings.profile.endpointCode }?.nodeId else null
        val selection = VpnSessionSelection(countryCode = settings.userProfile.selectedCountryCode,
            excludedNodeIds = setOfNotNull(excluded?.takeIf(String::isNotBlank)))
        val outcome = try {
            connectionPreparer(underlay).prepare(VpnPreparationStrategy.FreshOnly, sessionSelection = selection)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            VpnConnectionPreparer.Outcome.Failure(error)
        }
        if (!admitted()) return false
        if (outcome is VpnConnectionPreparer.Outcome.Failure) {
            repository.recordAppLog("vpn", level = "warn", message = "underlay_recovery_prepare_failed",
                errorType = outcome.error.javaClass.simpleName)
            val reason = prepareFailureReason(outcome.error)
            if (isTerminalAccessDenial(reason) || isRuAuthorizationRefusal(outcome.error) ||
                outcome.error is PinnedServerUnavailableException
            ) {
                connectionOrchestrator.withLifecycleLock {
                    if (admitted()) failStart(repository, reason, outcome.error, retryBlockedTunnel = false)
                }
                return true
            }
            return false
        }
        val prepared = (outcome as VpnConnectionPreparer.Outcome.Success).session
        val desired = settingsStore.load()
        val candidate = VpnSettingsTransactionPolicy.withRuntimeDomains(normalizeInstalledPackages(prepared.candidateSettings), desired)
        if (VpnSettingsTransactionPolicy.candidateBecameStale(prepared.preparationBaseline, desired) ||
            candidate.advancedSettings.ruRelayEnabled || candidate.advancedSettings.effectiveProtocol != settings.advancedSettings.effectiveProtocol
        ) return false
        val capture = connectionOrchestrator.withLifecycleLock {
            if (!admitted() || tunnel !== retained) return@withLifecycleLock null
            // A disabled kill switch may have released the TUN. Never route a
            // newly prepared profile through an incompatible per-app policy.
            val requested = installedPackageRules(candidate) as? AppVpnRoutingRules.Ready ?: return@withLifecycleLock null
            val existing = retained?.routingRules ?: installedPackageRules(activeSettings ?: settings)
            if (retained != null && retained.isAvailable() && existing is AppVpnRoutingRules.Ready &&
                existing.capturesSameAppsAs(requested)
            ) return@withLifecycleLock retained
            val created = connectionOrchestrator.establishTunnel(candidate, underlay) ?: return@withLifecycleLock null
            tunnel = created
            if (retained !== created) retained?.close()
            created
        } ?: return false
        return replaceCoreOnExistingTunnel(repository, candidate, prepared.preparationBaseline, settings,
            activeEndpointNetworkKind, capture, generationId, preparedMetadata = prepared,
            rollbackOnFailure = false, underlay = underlay,
            canActivate = { tunnel === capture && capture.isAvailable() && admitted() }, recoveringTransport = true)
    }

    private fun stopPathMaintenance() {
        youtubeConnection.stop()
        youtubeEndpoint.cancel()
        entryRouteLease.route = null
        cancelDelayedVpnCallbacks()
        stopNetworkChangeMonitor()
    }

    private fun stopNetworkChangeMonitor() {
        networkMonitor.stop()
        handover.stopMonitoring()
    }

    private fun failStart(
        repository: SettingsRepository,
        reason: String,
        error: Throwable? = null,
        category: String = "vpn",
        endpointRating: String? = null,
        retryBlockedTunnel: Boolean = true,
    ) {
        stopPathMaintenance()
        recordDiagnostic(
            repository = repository,
            message = "connection_failed",
            details = VpnServiceLogContext.failureDetails(
                reason, error, currentRuntimeMode, currentState, activeSettings,
                activeEndpointNetworkKind, underlyingNetworkSource.currentSnapshot(),
            ),
            level = "error",
        )
        repository.recordAppLog(
            category = category,
            level = "error",
            message = reason,
            details = error?.message,
            errorType = reason,
            serverCountry = notificationServerLabel,
            connectionSuccess = false,
            endpointRating = endpointRating,
        )
        warmupController.clear()
        if (tunnel != null && shouldBlockDirectTraffic()) {
            connectionOrchestrator.stopCore()
            enterTruthfulLockdownFailure(
                repository, reason,
                retryDelayMillis = if (retryBlockedTunnel && !isTerminalAccessDenial(reason)) {
                    watchdogController.lockdownRetryDelayMillis()
                } else null,
            )
            return
        }
        connectionOrchestrator.releaseResourcesWhileOwned(VpnConnectionState.FAILED)
        connectedAtMillis = null
        clearPublishedRuntimeState(repository)
        broadcastState(VpnConnectionState.FAILED, reason)
        if (currentRuntimeMode == VpnRuntimeMode.AUTH_TEMP) {
            val failedGeneration = connectionOrchestrator.currentGenerationId()
            fun ownsFailure() = publication.isCurrent() && connectionOrchestrator.isCurrent(failedGeneration) &&
                currentRuntimeMode == VpnRuntimeMode.AUTH_TEMP && currentState == VpnConnectionState.FAILED
            destroyCleanupScope.launch {
                val staged = stageTemporaryRevoke(repository, ::ownsFailure)
                notificationHandler.post {
                    if (!ownsFailure()) return@post
                    stopOwnedForeground(STOP_FOREGROUND_REMOVE)
                    stopOwnedService(lastServiceStartId.takeIf { it > 0 })
                }
                if (staged) retryTemporaryRevoke()
            }
            return
        }
        stopOwnedForeground(STOP_FOREGROUND_REMOVE)
        stopOwnedService()
    }

    private fun recordDiagnostic(
        repository: SettingsRepository,
        message: String,
        details: String,
        level: String = "info",
    ) {
        repository.recordAppLog(
            category = "diagnostic",
            level = level,
            message = message,
            details = details,
            serverCountry = notificationServerLabel,
        )
    }

    private fun failClosedAfterReplacementFailure(
        repository: SettingsRepository,
        settings: StoredSettings,
        reason: String,
        minimumDelayMillis: Long = 0L,
    ) {
        youtubeConnection.stop()
        youtubeEndpoint.cancel()
        entryRouteLease.route = null
        val isLockdown = tunnel?.isAvailable() == true && shouldBlockDirectTraffic()
        val retryUnvalidated = reason == "underlay_recovery_exhausted" && !settings.advancedSettings.ruRelayEnabled
        when (ConnectedWatchdogPolicy.exhaustedRecoveryDecision(isLockdown)) {
            ConnectedWatchdogPolicy.ExhaustedRecoveryDecision.ReportLockdownBlockedAndRetry -> {
                connectionOrchestrator.stopCore()
                enterTruthfulLockdownFailure(
                    repository, reason, session = settings, retryOnCandidate = retryUnvalidated,
                    retryDelayMillis = if (retryUnvalidated) null else watchdogController.lockdownRetryDelayMillis(),
                )
            }
            ConnectedWatchdogPolicy.ExhaustedRecoveryDecision.ReleaseTunnel -> {
                repository.recordAppLog(
                    category = "vpn_core",
                    level = "error",
                    message = "transient_tunnel_released",
                    details = reason,
                    errorType = reason,
                    serverCountry = notificationServerLabel,
                    connectionSuccess = false,
                    endpointRating = measurements.endpointRatingSnapshot(repository, settings),
                )
                connectionOrchestrator.releaseResourcesWhileOwned(VpnConnectionState.FAILED)
                connectedAtMillis = null
                broadcastState(VpnConnectionState.FAILED, reason)
                startOwnedForeground(
                    NOTIFICATION_ID,
                    notificationFactory.createStatus(reason, retrying = true),
                )
                scheduleTransientRecovery(repository, settings, incidentId = null,
                    retryUnvalidated = retryUnvalidated, minimumDelayMillis = minimumDelayMillis)
            }
        }
    }

    private suspend fun stageTemporaryRevoke(
        repository: SettingsRepository,
        stillOwned: () -> Boolean = { true },
    ): Boolean = try {
        temporaryVpnCoordinator.stageStoredLeaseForRevoke(stillOwned) != null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        repository.recordAppLog(
            category = "vpn", level = "error", message = "temporary_vpn_revoke_stage_failed",
            details = error.javaClass.simpleName, errorType = "temporary_vpn_revoke_stage_failed",
        )
        false
    }

    private suspend fun retryTemporaryRevoke(includeStoredLease: Boolean = false) {
        try {
            if (includeStoredLease) temporaryVpnCoordinator.revokeStoredLease()
            else temporaryVpnCoordinator.retryPendingRevoke()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // A storage error must not strand STOP or tear down an unrelated account tunnel.
            SafeLog.w(TAG, "Temporary VPN release pending", error)
        }
    }

    private fun revokeTemporaryLeaseWithoutStoppingAccount(startId: Int) {
        backgroundScope.launch {
            retryTemporaryRevoke(includeStoredLease = true)
            notificationHandler.post {
                val transitionActive = connectionOrchestrator.transitionSnapshot().active
                if (tunnel == null && !transitionActive) {
                    stopOwnedService(startId)
                }
            }
        }
    }

    private fun rejectTrafficLimit() {
        if (connectionOrchestrator.transitionSnapshot().operation == VpnConnectionOperation.STOP) return
        val repository = SettingsRepository(this)
        pendingStartOptions = null
        cancelDelayedVpnCallbacks()
        launchConnectionTransition(repository) { generationId ->
            connectionOrchestrator.withLifecycleLock {
                if (!publication.isCurrent() || !connectionOrchestrator.isCurrent(generationId)) return@withLifecycleLock
                val entryForRelease = repository.ruEntryForStop()
                failStart(repository, "traffic_limit", retryBlockedTunnel = false)
                if (tunnel == null) publication.ifCurrent { repository.setVpnRunRequested(false) }
                queueRuRelease(repository, entryForRelease)
            }
        }
    }

    // A revocation queue failure must not block local STOP, a queued START or an active VPN.
    private fun queueRuRelease(repository: SettingsRepository, entry: JSONObject? = null) {
        try {
            if (entry != null) repository.stageRuEntryReleaseAfterStop(entry)
            if (repository.hasPendingRuEntryReleases()) PendingRuWireGuardRevokeWorker.enqueue(applicationContext)
        } catch (error: Exception) {
            SafeLog.w(TAG, "Cannot queue RU entry release", error)
        }
    }

    private fun stopVpn(
        startId: Int,
        revokeTemporaryLease: Boolean = currentRuntimeMode == VpnRuntimeMode.AUTH_TEMP,
        releaseRuEntry: Boolean = true,
    ) {
        val repository = SettingsRepository(this)
        val stoppedRuntimeMode = currentRuntimeMode
        var temporaryRevokeStaged = false
        publication.ifCurrent { repository.setVpnRunRequested(false) }
        repository.recordAppLog("vpn", message = "service_disconnect")
        pendingStartOptions = null
        cancelDelayedVpnCallbacks()
        connectionOrchestrator.launchTransition(
            scope = backgroundScope,
            operation = VpnConnectionOperation.STOP,
            awaitPrevious = true,
            onOwnedCompletion = { generationId ->
                if (temporaryRevokeStaged) backgroundScope.launch { retryTemporaryRevoke() }
                notificationHandler.post {
                    // START/STOP delivery and pending consumption share the main
                    // thread. A newer command or destroy invalidates this cleanup.
                    if (!connectionOrchestrator.isCurrent(generationId)) return@post
                    val pending = pendingStartOptions.also { pendingStartOptions = null }
                    if (pending != null) {
                        startRuntime(pending)
                    } else {
                        stopOwnedService(lastServiceStartId.takeIf { it > 0 } ?: startId)
                    }
                }
            },
            onError = { _, error -> throw error },
        ) {
            connectionOrchestrator.withLifecycleLock {
                val entryForRelease = if (releaseRuEntry) repository.ruEntryForStop() else null
                releaseVpnResources(
                    repository = repository,
                    finalState = VpnConnectionState.DISCONNECTED,
                    stopService = false,
                    reason = "user_stop",
                )
                if (releaseRuEntry) queueRuRelease(repository, entryForRelease)
            }
            if (revokeTemporaryLease) {
                temporaryRevokeStaged = stageTemporaryRevoke(repository)
                activeTemporaryLease = null
            }
            if (stoppedRuntimeMode == VpnRuntimeMode.AUTH_TEMP) {
                currentRuntimeMode = VpnRuntimeMode.ACCOUNT
            }
        }
    }

    private fun releaseVpnResources(
        repository: SettingsRepository,
        finalState: VpnConnectionState?,
        stopService: Boolean,
        removeForeground: Boolean = true,
        reason: String? = null,
    ) {
        stopPathMaintenance()
        warmupController.clear()
        connectionOrchestrator.releaseResourcesWhileOwned(
            finalState,
            retainTunnel = finalState == null && shouldBlockDirectTraffic(),
        )
        if (tunnel == null) connectedAtMillis = null
        clearPublishedRuntimeState(repository)
        if (removeForeground) stopOwnedForeground(STOP_FOREGROUND_REMOVE)
        finalState?.let { broadcastState(it, reason) }
        if (stopService) stopOwnedService()
    }

    private fun manualRestartVpn() {
        SettingsRepository(this).recordAppLog("vpn", message = "service_manual_restart")
        if (currentRuntimeMode == VpnRuntimeMode.AUTH_TEMP) {
            restartTemporaryVpn()
            return
        }
        restartVpn(VpnPreparationStrategy.FreshWithCachedFallback)
    }

    private fun reconnectFailedClosedVpn(allowCachedFallback: Boolean, session: StoredSettings) {
        if (session.advancedSettings.ruRelayEnabled) {
            restartVpn(VpnPreparationStrategy.FreshOnly)
            return
        }
        val activeTunnel = tunnel
        if (activeTunnel?.isAvailable() != true || currentState != VpnConnectionState.FAILED) {
            restartVpn(
                if (allowCachedFallback) VpnPreparationStrategy.CachedFirst
                else VpnPreparationStrategy.CachedFirstWithoutFallback,
            )
            return
        }
        if (connectionOrchestrator.transitionSnapshot().active) {
            broadcastCurrentState()
            return
        }
        val repository = SettingsRepository(this)
        repository.recordAppLog("vpn", message = "service_failed_closed_reconnect_start")
        startOwnedForeground(
            NOTIFICATION_ID,
            notificationFactory.createStatus("runtime_replacement_in_progress",
                trafficBlocked = true, retrying = true),
        )
        launchConnectionTransition(repository) { generationId ->
            val prepared = prepareConnectionSettings(
                generationId = generationId,
                repository = repository,
                strategy = if (allowCachedFallback) VpnPreparationStrategy.FreshWithCachedFallback else VpnPreparationStrategy.FreshOnly,
                destructiveOnFailure = false,
                session = session,
            ) ?: return@launchConnectionTransition
            val rules = installedPackageRules(prepared.candidateSettings)
            val settings = normalizeInstalledPackages(prepared.candidateSettings, rules)
            if (!connectionOrchestrator.isCurrent(generationId) || tunnel !== activeTunnel ||
                currentState != VpnConnectionState.FAILED) return@launchConnectionTransition
            // Android fixes application routing when the TUN is established.
            val retained = activeTunnel.routingRules
            if (retained?.capturesSameAppsAs(rules) != true) {
                announceConnecting()
                startTunnel(repository, settings, prepared.preparationBaseline, prepared, generationId)
                return@launchConnectionTransition
            }
            startCoreOnFailedClosedTunnel(
                repository = repository,
                settings = settings,
                preparationBaseline = prepared.preparationBaseline,
                activeTunnel = activeTunnel,
                generationId = generationId,
                preparedMetadata = prepared,
            )
        }
    }

    private suspend fun startCoreOnFailedClosedTunnel(
        repository: SettingsRepository,
        settings: StoredSettings,
        preparationBaseline: StoredSettings,
        activeTunnel: TunHandle,
        generationId: Long,
        preparedMetadata: PreparedVpnSession,
    ) = connectionOrchestrator.withLifecycleLock {
        if (!connectionOrchestrator.isCurrent(generationId) ||
            tunnel !== activeTunnel ||
            currentState != VpnConnectionState.FAILED
        ) {
            return@withLifecycleLock
        }
        acceptPreparedMetadata(repository, preparedMetadata)

        val started = connectionOrchestrator.startCore(buildDirectRuntimeConfig(settings))
        val readinessLatencyMs = probeStartedCore(started) { confirmRuntimeReadiness(repository, settings) }
        if (!connectionOrchestrator.isCurrent(generationId) || !currentCoroutineContext().isActive) {
            connectionOrchestrator.stopCore()
            return@withLifecycleLock
        }
        if (started && VpnReadinessPolicy.accept(readinessLatencyMs)) {
            if (!connectionOrchestrator.isCurrent(generationId)) {
                connectionOrchestrator.stopCore()
                return@withLifecycleLock
            }
            finishTunnelConnected(
                repository,
                settings,
                preparationBaseline = preparationBaseline,
                generationId = generationId,
                readinessLatencyMs = readinessLatencyMs,
                activationKind = ConnectedActivationKind.FAILED_CLOSED_RECOVERY,
            )
            return@withLifecycleLock
        }
        val failureReason = checkNotNull(
            VpnReadinessPolicy.failureReason(started, readinessLatencyMs),
        ).code

        measurements.recordConnectionResult(repository, settings, success = false)
        if (ConnectedWatchdogPolicy.retryFailureDecision(
                isLockdown = isActiveLockdownRecovery(),
            ) == ConnectedWatchdogPolicy.RetryFailureDecision.KeepTruthfulFailedAndReschedule
        ) {
            connectionOrchestrator.stopCore()
            enterTruthfulLockdownFailure(repository, failureReason, session = preparationBaseline)
            return@withLifecycleLock
        }
        failClosedAfterReplacementFailure(
            repository = repository,
            settings = settings,
            reason = failureReason,
        )
    }

    private fun restartVpn(strategy: VpnPreparationStrategy) = restartRuntime(VpnServiceStartCommandPolicy.StartOptions(strategy))

    private fun restartTemporaryVpn() = restartRuntime(VpnServiceStartCommandPolicy.temporary)

    private fun restartRuntime(options: VpnServiceStartCommandPolicy.StartOptions) {
        val repository = SettingsRepository(this)
        pendingStartOptions = null
        handover.cancel()
        handover.cancelReboundEntryCheck()
        connectionOrchestrator.launchTransition(
            scope = backgroundScope,
            operation = VpnConnectionOperation.RESTART,
            awaitPrevious = true,
            onError = { generationId, error ->
                handleTransitionException(repository, generationId, error)
            },
        ) { generationId ->
            connectionOrchestrator.withLifecycleLock {
                val endedRuEntry = entryRouteLease.route?.credential?.let { credential ->
                    val previousSettings = activeSettings ?: repository.load()
                    repository.ruEntryForStop()?.takeIf {
                        runCatching { RuWireGuardSessionJsonParser.parseEntryCredential(it) == credential }.getOrDefault(false)
                    } ?: RuWireGuardSessionJsonParser.encodeEntryCredential(credential)
                        .put("user_id", previousSettings.userProfile.backendUserId).put("device_id", previousSettings.backendDeviceId)
                }
                releaseVpnResources(
                    repository = repository,
                    finalState = null,
                    stopService = false,
                    removeForeground = false,
                )
                if (endedRuEntry != null && !repository.load().advancedSettings.ruRelayEnabled) {
                    queueRuRelease(repository, endedRuEntry)
                }
            }
            if (!connectionOrchestrator.isCurrent(generationId) || !currentCoroutineContext().isActive) return@launchTransition
            announceConnecting(options.runtimeMode)
            val temporary = options.runtimeMode == VpnRuntimeMode.AUTH_TEMP
            repository.recordAppLog("vpn", message = if (temporary) "temporary_vpn_restart_start" else "service_restart_start")
            performStart(repository, options, generationId)
        }
    }

    private fun createActiveNotification(): Notification {
        return notificationFactory.createActive(notificationServerLabel)
    }

    private fun runtimeServerLabel(settings: StoredSettings): String =
        if (entryRouteLease.route != null) notificationServerLabel else VpnServiceLogContext.serverLabel(settings)

    private fun updateActiveNotification() {
        if (currentState != VpnConnectionState.CONNECTED) return
        if (connectionOrchestrator.nokiNvCarrier() != liveRuntimeState().nokiNvCarrier) broadcastState(currentState)
        publication.ifCurrent { notificationFactory.updateActive(notificationServerLabel) }
    }

    private fun pollAppNotifications(): CancelableTask? {
        if (currentState != VpnConnectionState.CONNECTED || currentRuntimeMode != VpnRuntimeMode.ACCOUNT) return null
        val job = backgroundScope.launch {
            val repository = SettingsRepository(this@AppVpnService)
            val generation = repository.appLogGeneration()
            try {
                entryRouteLease.checkAuthorization()
                if (currentState != VpnConnectionState.CONNECTED) return@launch
                val authApi = underlyingNetworkSource.currentSnapshot()?.network?.let(backendApi::onNetwork) ?: backendApi
                AuthTokenRefresher(
                    repository,
                    authApi,
                    onRevocationPending = { PendingLogoutRevocationWorker.enqueue(applicationContext) },
                ).refreshExpiringStoredTokens()
                AppNotificationPoller.retryRegistrationIfNeeded(this@AppVpnService, repository, backendApi) {
                    currentState == VpnConnectionState.CONNECTED && currentRuntimeMode == VpnRuntimeMode.ACCOUNT
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SettingsUnavailableException) {
                // Keep the live tunnel. The next ticker retries against the real settings.
                return@launch
            } catch (error: Exception) {
                repository.recordAppLog("auth", level = "warn", message = "background_token_refresh_failed",
                    errorType = error.javaClass.simpleName, expectedGeneration = generation)
            }
        }
        return CancelableTask(job::cancel)
    }

    private fun startConnectedSidecars(owner: RuntimeOwner, settings: StoredSettings) {
        handover.onActivated()
        entryRouteLease.cancel()
        handover.publishUnderlyingNetwork(owner, connectionOrchestrator.currentUnderlay())
        if (currentRuntimeMode == VpnRuntimeMode.AUTH_TEMP) {
            notificationController.start()
            startNetworkChangeMonitor(activeEndpointNetworkKind)
            scheduleTemporaryLeaseExpiry()
            return
        }
        entryRouteLease.schedule(owner, settings)
        val repository = SettingsRepository(this)
        observeYoutubeUnderlay(connectionOrchestrator.currentUnderlay())
        youtubeConnection.start(settings)
        statsCoordinator.start(settings, owner, checkNotNull(tunnel))
        publication.ifCurrent {
            DeviceTrafficMonitor.stop()
            DeviceTrafficMonitor.start(sessionId = checkNotNull(connectedAtMillis))
        }
        notificationController.start()
        if (settings.advancedSettings.ruRelayEnabled && networkMonitor.isStarted) networkMonitor.refresh()
        else {
            startNetworkChangeMonitor(activeEndpointNetworkKind)
            if (settings.advancedSettings.ruRelayEnabled) networkMonitor.refresh()
        }
        if (entryRouteLease.route != null) {
            startConnectedWatchdog(settings, owner)
            return
        }
        endpointHealthController.start(owner, settings)
        startConnectedWatchdog(settings, owner)
        warmupController.start(owner) { session ->
            measurements.launchBackgroundEndpointWarmup(
                repository = repository,
                session = session,
                settings = settings,
                owner = owner,
            )
        }
    }

    // The caller handles a negative result. On cancellation or exception no caller can adopt this core.
    private inline fun probeStartedCore(started: Boolean, probe: () -> Long?): Long? {
        if (!started) return null
        return try {
            probe()
        } catch (error: Throwable) {
            connectionOrchestrator.stopCore()
            throw error
        }
    }

    private suspend fun confirmRuntimeReadiness(
        repository: SettingsRepository,
        settings: StoredSettings,
        fastStartup: Boolean = false,
    ): Long? {
        if (settings.advancedSettings.ruRelayEnabled) {
            val route = entryRouteLease.route ?: return null
            return probes.probeRuRoute(repository, route.exitNodeId, route.credential.expiresAtEpochMillis,
                enrollment = false, deadline = null)?.delayMs
        }
        val exit = settings.profile.entryRouteExit()
        if (settings.profile.entryRouteExpiresAt?.let { it <= entryRouteNowMillis() } == true) return null
        return if (exit == null) probes.measureRuntimeReadiness(recovery = true, fastStartup = fastStartup)
            else probes.probeEntryRoute(repository, exit, enrollment = false)?.delayMs
    }

    private suspend fun endRuAuthorization(session: ActiveRuRoute, owner: RuntimeOwner?) {
        connectionOrchestrator.withLifecycleLock {
            if (!publication.isCurrent() || entryRouteLease.route !== session || connectionOrchestrator.snapshot().owner != owner ||
                !handover.canMaintainUnderlay() ||
                connectionOrchestrator.transitionSnapshot().active
            ) return@withLifecycleLock
            val baseline = activeSettings ?: return@withLifecycleLock
            val latest = try {
                settingsStore.load()
            } catch (_: SettingsUnavailableException) {
                // The old lease is expired or no longer admissible. Keep its blocking TUN.
                connectionOrchestrator.stopCore()
                enterTruthfulLockdownFailure(SettingsRepository(this), "settings_unavailable", retryDelayMillis = null)
                return@withLifecycleLock
            }
            val expired = session.credential.expiresAtEpochMillis <= entryRouteNowMillis()
            val canRequestNewLease = latest.advancedSettings.ruRelayEnabled && sameRuntimeIdentity(baseline, latest)
            val selectionChanged = VpnSettingsTransactionPolicy.candidateBecameStale(baseline, latest)
            if ((expired || selectionChanged) && owner != null && canRequestNewLease) {
                connectionOrchestrator.stopCore()
                broadcastState(VpnConnectionState.CONNECTING,
                    if (expired) "ru_entry_credential_expired" else "ru_entry_selection_changed")
                // Fresh startup waits for a validated underlay without reusing the expired peer.
                restartVpn(VpnPreparationStrategy.FreshOnly)
            } else if (expired || !canRequestNewLease) {
                failStart(SettingsRepository(this), "ru_wireguard_authorization_revoked", retryBlockedTunnel = false)
            }
        }
    }

    private fun stopConnectedSidecars(owner: RuntimeOwner?) {
        handover.cancelPublication()
        delayedTaskScheduler.cancel(temporaryLeaseExpiryOwner)
        entryRouteLease.cancel()
        handover.cancelReboundEntryCheck()
        if (currentRuntimeMode == VpnRuntimeMode.AUTH_TEMP) {
            stopNetworkChangeMonitor()
            notificationController.stop()
            return
        }
        if (!statsCoordinator.acceptsStop(owner)) return
        statsCoordinator.stop(owner)
        stopNetworkChangeMonitor()
        endpointHealthController.stop(owner)
        stopConnectedWatchdog()
        notificationController.stop()
        publication.ifCurrent { DeviceTrafficMonitor.stop() }
        warmupController.stop(owner)
    }

    private fun scheduleTemporaryLeaseExpiry() {
        val lease = activeTemporaryLease ?: return
        val delayMillis = (lease.expiresAtEpochMillis - System.currentTimeMillis()).coerceAtLeast(0L)
        delayedTaskScheduler.schedule(
            owner = temporaryLeaseExpiryOwner,
            delayMillis = delayMillis,
            task = {
                if (currentRuntimeMode == VpnRuntimeMode.AUTH_TEMP) {
                    publication.ifCurrent { startService(VpnServiceCommands.stopIntent(this)) }
                }
            },
        )
    }

    private fun broadcastCurrentState() {
        if (tunnel == null && currentState == VpnConnectionState.DISCONNECTED &&
            recovery.attempt == 0 &&
            !connectionOrchestrator.transitionSnapshot().active && pendingStartOptions == null
        ) {
            connectedAtMillis = null
            statsCoordinator.reset()
            clearPublishedRuntimeState(SettingsRepository(this))
            broadcastState(VpnConnectionState.DISCONNECTED)
            stopOwnedService()
            return
        }
        broadcastState(currentState)
    }

    private fun broadcastState(
        state: VpnConnectionState,
        reason: String? = null,
        latencyLocationCode: String? = null,
        latencyMs: Int? = null,
    ) {
        val tunPresent = tunnel?.isAvailable() == true
        val publicState = if (state == VpnConnectionState.CONNECTED && !tunPresent) {
            VpnConnectionState.DISCONNECTED
        } else {
            state
        }
        val publicConnectedAtMillis = connectedAtMillis.takeIf { publicState == VpnConnectionState.CONNECTED }
        currentState = publicState
        publication.publish(
            publicState, publicConnectedAtMillis, currentRuntimeMode, connectionOrchestrator.nokiNvCarrier(),
            reason, tunPresent, latencyLocationCode, latencyMs,
        )
    }

    private fun clearPublishedRuntimeState(repository: SettingsRepository) =
        publication.ifCurrent { repository.clearVpnRuntimeState() }

    private fun startOwnedForeground(id: Int, notification: Notification) =
        publication.ifCurrent { startForeground(id, notification) }

    private fun stopOwnedForeground(flags: Int) = publication.ifCurrent { stopForeground(flags) }

    private fun stopOwnedService(startId: Int? = null) = publication.ifCurrent {
        if (startId == null) stopSelf() else stopSelfResult(startId)
    }

    data class LiveRuntimeState(
        val state: VpnConnectionState,
        val connectedAtMillis: Long?,
        val runtimeMode: VpnRuntimeMode,
        val ruSessionId: String? = null,
        val latencyMs: Int? = null,
        val nokiNvCarrier: String = "",
        val reason: String? = null,
        val blockingTunnel: Boolean = false,
        val tunPresent: Boolean = false,
        val revision: Long = 0L,
    )

    companion object {
        private const val TAG = "NokiVpnService"
        const val ACTION_STATE_CHANGED = "com.noki.vpn.STATE_CHANGED"
        const val EXTRA_PUBLICATION_REVISION = "publication_revision"
        const val EXTRA_STATE = "state"
        const val EXTRA_REASON = "reason"
        const val EXTRA_CONNECTED_AT = "connected_at"
        const val EXTRA_RUNTIME_MODE = "runtime_mode"
        const val EXTRA_LATENCY_LOCATION_CODE = "latency_location_code"
        const val EXTRA_LATENCY_MS = "latency_ms"
        const val EXTRA_NOKINV_CARRIER = "nokinv_carrier"
        const val EXTRA_TUN_PRESENT = "tun_present"
        const val EXTRA_BLOCKING_TUNNEL = "blocking_tunnel"
        private const val NOTIFICATION_ID = 1001
        private const val NOTIFICATION_SPEED_UPDATE_INTERVAL_MS = 1_000L
        private const val DATA_PATH_EVIDENCE_FRESH_MS = 5 * 60_000L
        private const val APP_NOTIFICATION_POLL_INTERVAL_MS = 60_000L
        private const val BACKGROUND_ENDPOINT_WARMUP_DELAY_MS = 18_000L
        private const val NETWORK_CHANGE_DEBOUNCE_MS = 250L

        fun liveRuntimeState(): LiveRuntimeState = VpnServicePublication.state
    }
}
