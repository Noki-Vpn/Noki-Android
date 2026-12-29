package com.noki.vpn.vpn

import android.app.AlarmManager
import android.app.Notification
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.noki.vpn.AppNotificationPoller
import com.noki.vpn.AppLogUploadCoordinator
import com.noki.vpn.NokiQuickSettingsTileService
import com.noki.vpn.data.AtomicStoredSettingsStore
import com.noki.vpn.data.AuthTokenRefresher
import com.noki.vpn.data.AdvancedSettings
import com.noki.vpn.data.AndroidDeviceInfo
import com.noki.vpn.data.AppFilterMode
import com.noki.vpn.data.AppDiagnosticLogPolicy
import com.noki.vpn.data.BackendApiClient
import com.noki.vpn.data.BackendException
import com.noki.vpn.data.BackendRetryPolicy
import com.noki.vpn.data.RecentRuRelayCatalog
import com.noki.vpn.data.RuEntryCredential
import com.noki.vpn.data.RuWireGuardSessionJsonParser
import com.noki.vpn.data.BackendVpnSession
import com.noki.vpn.data.DeviceTrafficMonitor
import com.noki.vpn.data.DeviceIdentity
import com.noki.vpn.data.WireGuardKeyStore
import com.noki.vpn.data.EndpointHealth
import com.noki.vpn.data.EndpointHealthEvent
import com.noki.vpn.data.EndpointHealthEventReporter
import com.noki.vpn.data.EndpointHealthEventType
import com.noki.vpn.data.EndpointHealthEvents
import com.noki.vpn.data.EndpointRankingPolicy
import com.noki.vpn.data.PinnedServerUnavailableException
import com.noki.vpn.data.EndpointGroupPolicy
import com.noki.vpn.data.EndpointSelector
import com.noki.vpn.data.EndpointSelectionMode
import com.noki.vpn.data.EndpointTransportPolicy
import com.noki.vpn.data.PendingLogoutRevocationWorker
import com.noki.vpn.data.hasSameAuthSessionAs
import com.noki.vpn.data.SettingsRepository
import com.noki.vpn.data.SettingsUnavailableException
import com.noki.vpn.data.StoredSettings
import com.noki.vpn.data.TemporaryVpnLease
import com.noki.vpn.data.TemporaryVpnLeasePolicy
import com.noki.vpn.data.TemporaryVpnSessionCoordinator
import com.noki.vpn.data.VpnConnectionState
import com.noki.vpn.data.VpnIncidentReport
import com.noki.vpn.data.VpnSessionSelection
import com.noki.vpn.data.VpnStartCoordinator
import com.noki.vpn.data.VpnProfileValidator
import com.noki.vpn.data.VpnProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.net.SocketTimeoutException
import java.util.Locale
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class AppVpnService : VpnService() {
    private val publicStateOwner = synchronized(publicStateLock) { publicStateSequence.incrementAndGet() }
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
    private val readinessMutex = Mutex()
    private val incidentUploadMutex = Mutex()
    private val wakeProbeInFlight = AtomicBoolean(false)
    private val wakeCheckPending = AtomicBoolean(false)
    private val underlayLossRevision = AtomicLong()
    @Volatile private var reboundLossRevision: Long? = 0L
    @Volatile private var confirmedUnvalidatedUnderlay: String? = null
    private lateinit var warmupController: VpnWarmupController<BackendVpnSession>
    private lateinit var connectionPreparer: VpnConnectionPreparer
    private lateinit var temporaryVpnCoordinator: TemporaryVpnSessionCoordinator
    private lateinit var settingsStore: AtomicStoredSettingsStore
    private lateinit var connectionOrchestrator: VpnConnectionOrchestrator
    private lateinit var ruTunFactory: AndroidTunInterfaceFactory
    private data class ActiveRuRoute(val credential: RuEntryCredential, val exitNodeId: String, val ipv6EgressAvailable: Boolean) {
        fun sameTransportAs(other: ActiveRuRoute): Boolean = exitNodeId == other.exitNodeId &&
            credential.relayNodeId == other.credential.relayNodeId && credential.publicKeyId == other.credential.publicKeyId &&
            credential.wireguard == other.credential.wireguard && credential.routeGateway == other.credential.routeGateway
    }
    @Volatile private var ruRoute: ActiveRuRoute? = null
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
    private var lastUnderlyingAvailability: UnderlyingNetworkAvailability? = null
    private var lastUnvalidatedSignature: String? = null
    private var notificationServerLabel: String = "Латвия"
    private var activeSettings: StoredSettings?
        get() = connectionOrchestrator.currentSettings()
        set(value) = connectionOrchestrator.updateSettings(value)
    private lateinit var endpointHealthController: VpnEndpointHealthController
    private lateinit var watchdogController: VpnWatchdogController
    private var lockdownRecoveryActive: Boolean = false
    private var currentRuntimeMode: VpnRuntimeMode = VpnRuntimeMode.ACCOUNT
    private var activeTemporaryLease: TemporaryVpnLease? = null
    private val lockdownRecoveryOwner = Any()
    private val selectionReprepareOwner = Any()
    private val runtimeDomainReapplyOwner = Any()
    private val temporaryLeaseExpiryOwner = Any()
    private val transientRecoveryOwner = Any()
    private val underlayOutageOwner = Any()
    private val wifiReturn = VpnHandoverPolicy.WifiReturn()
    private val metadataRetryOwner = Any()
    private val underlayRebindOwner = Any()
    private val publishNetworkOwner = Any()
    private data class RebindRetry(val owner: RuntimeOwner?, val signature: String, val lossRevision: Long)
    private val pendingRebind = AtomicReference<RebindRetry?>()
    private val nextUnvalidatedCheckAt = AtomicLong()
    private val recoveryPreparationUnderlay = AtomicReference<UnderlyingNetworkSnapshot?>()
    private val tunSampleOwner = Any()
    private val reboundEntryCheck = AtomicReference<Job?>()
    private val entryRouteExpiryOwner = Any()
    private val ruEntryRenewalAlarm = VpnWakeupAlarm<Pair<RuntimeOwner, RuEntryCredential>>(this, "RU_ENTRY_RENEW")
    private val watchdogAlarm = VpnWakeupAlarm<RuntimeOwner>(this, "WATCHDOG")
    private var entryRouteNowMillis: () -> Long = System::currentTimeMillis
    private var nextRuEntryRenewalAt = 0L
    private val youtubeRoutingOwner = Any()
    private val youtubeConnection by lazy {
        YoutubeConnection(applicationContext, backgroundScope, SettingsRepository(this),
            api = { currentRuntimeUnderlay()?.network?.let(backendApi::onNetwork) ?: backendApi },
            onConfigurationChanged = { scheduleYoutubeRoutingUpdate() }, probeConnection = ::probeYoutubeConnection,
            stalledTransports = { connectionOrchestrator.youtubeStalledTransports() },
            repairConnection = { config ->
                connectionOrchestrator.withLifecycleLock {
                    if (isCurrentService() && currentState == VpnConnectionState.CONNECTED &&
                        !connectionOrchestrator.transitionSnapshot().active && isActiveYoutubeConfig(config)) {
                        val repaired = connectionOrchestrator.updateYoutubeEndpoint(
                            VpnConfigFactory.youtubeEndpointConfig(config), force = true)
                        if (!repaired) scheduleYoutubeRoutingUpdate()
                        SettingsRepository(this@AppVpnService).recordAppLog("vpn",
                            message = if (repaired) "youtube_peer_reopened" else "youtube_peer_reopen_failed")
                    }
                }
            })
    }
    @Volatile private var transientRecoveryAttempt = 0
    @Volatile private var pendingNetworkRecovery: (() -> Unit)? = null
    private val lockdownRecoveryTask = {
        if (currentState == VpnConnectionState.FAILED && tunnel != null) {
            reconnectFailedClosedVpn(allowCachedFallback = true)
        }
    }
    private val selectionReprepareTask = {
        if (currentState == VpnConnectionState.CONNECTED && tunnel != null) {
            if (connectionOrchestrator.transitionSnapshot().active) {
                scheduleFreshSelectionPrepare()
            } else {
                refreshConnectedVpn(allowCachedFallback = true)
            }
        }
    }
    private val runtimeDomainReapplyTask = {
        if (isCurrentService() && tunnel != null) {
            if (waitingForUnderlay()) {
                // The desired lists may already have changed back after the core was stopped.
                reconnectAfterUnderlayFailure()
            } else if (currentState == VpnConnectionState.CONNECTED || currentState == VpnConnectionState.CONNECTING) {
                applyRuntimeSettings()
            }
        }
    }
    override fun onCreate() {
        super.onCreate()
        publishIfCurrentService { updateLiveRuntimeState(VpnConnectionState.DISCONNECTED, null) }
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
        screenStateMonitor = VpnScreenStateMonitor(this, ::handleScreenStateChanged,
            onDeviceIdleExit = ::resumeAfterDeviceIdle)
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
        val startCoordinator = VpnStartCoordinator(
            context = applicationContext,
            repository = connectionRepository,
            startupTcpPrecheckTimeoutMs = STARTUP_TCP_PRECHECK_TIMEOUT_MS,
            onDiagnostic = { details ->
                connectionRepository.recordAppLog(
                    category = "vpn",
                    message = "profile_prepare_diagnostic",
                    details = details,
                )
            },
        )
        connectionPreparer = VpnConnectionPreparer(
            store = connectionRepository,
            currentNetworkKind = {
                recoveryPreparationUnderlay.get()?.kind ?: underlyingNetworkSource.currentSnapshot()?.kind
                    ?: EndpointRankingPolicy.NetworkKind.OTHER
            },
            resolveStart = { token, settings, fallback, sessionSelection ->
                val recovery = recoveryPreparationUnderlay.get()
                val coordinator = if (recovery == null) startCoordinator else VpnStartCoordinator(
                    context = applicationContext,
                    repository = connectionRepository,
                    backendApi = backendApi,
                    recoveryNetwork = { requireRecoveryNetwork(recovery) },
                    recoveryNetworkKind = recovery.kind,
                    startupTcpPrecheckTimeoutMs = STARTUP_TCP_PRECHECK_TIMEOUT_MS,
                )
                coordinator.resolveStart(
                    token = token,
                    settings = settings,
                    knownDevices = emptyList(),
                    allowCachedFallback = fallback,
                    sessionSelection = sessionSelection,
                )
            },
            refreshAccessToken = {
                try {
                    AuthTokenRefresher(
                        connectionRepository,
                        recoveryPreparationUnderlay.get()?.let { backendApi.onNetwork(requireRecoveryNetwork(it)) }
                            ?: backendApi,
                        onRevocationPending = {
                            PendingLogoutRevocationWorker.enqueue(applicationContext)
                        },
                    ).refreshStoredTokens()?.accessToken
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    null
                }
            },
            retryCount = FRESH_SESSION_RETRY_COUNT,
            deadlineMillis = FRESH_SESSION_DEADLINE_MS,
            nowMillis = SystemClock::elapsedRealtime,
        )
        temporaryVpnCoordinator = TemporaryVpnSessionCoordinator(
            store = connectionRepository,
            api = backendApi,
            publicKeyProvider = DeviceIdentity::publicKeyBase64,
            deviceKeyProvider = { DeviceIdentity.stableDeviceKey(applicationContext) },
            deviceNameProvider = AndroidDeviceInfo::deviceName,
            platformProvider = { "android" },
            challengeSigner = DeviceIdentity::signChallenge,
            profileSelector = { session ->
                EndpointSelector.profileForSession(
                    context = applicationContext,
                    session = session,
                    settings = AdvancedSettings(),
                    directOnly = false,
                )
            },
        )
        settingsStore = connectionRepository
        statsCoordinator = VpnStatsCoordinator(
            repository = connectionRepository,
            scope = backgroundScope,
            scheduler = delayedTaskScheduler,
            measureConnectedLatencyMs = {
                if (currentState != VpnConnectionState.CONNECTED || currentRuntimeUnderlay() == null) null else {
                    measureRuntimeReadiness(recovery = false)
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
            launchHeartbeat = ::launchEndpointHealthHeartbeat,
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
            publishIfCurrentService { startService(Intent(this, AppVpnService::class.java).setAction(ACTION_STOP)
                .putExtra(EXTRA_RELEASE_RU_ENTRY, false)) }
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
        if (!isCurrentService()) return START_NOT_STICKY
        lastServiceStartId = startId
        if (intent == null && !SettingsRepository(this).vpnRunRequested() &&
            !(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && isAlwaysOn)
        ) {
            stopOwnedService(startId)
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_TRAFFIC_LIMIT) {
            val accountId = intent.getStringExtra(EXTRA_LIMIT_ACCOUNT)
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
        val commandSettings = if (intent?.action !in setOf(ACTION_STOP, ACTION_STOP_AND_REVOKE_TEMPORARY, ACTION_QUERY_STATE)) {
            try {
                val stored = settingsStore.load()
                notificationFactory.language = stored.personalizationSettings.language
                if (intent?.action != ACTION_START_TEMPORARY && currentRuntimeMode == VpnRuntimeMode.ACCOUNT &&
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
        if (intent?.action != ACTION_START_TEMPORARY && intent?.action != ACTION_STOP_AND_REVOKE_TEMPORARY) {
            backgroundScope.launch { temporaryVpnCoordinator.retryPendingRevoke() }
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
            ACTION_STOP -> stopVpn(startId, releaseRuEntry = intent.getBooleanExtra(EXTRA_RELEASE_RU_ENTRY, true))
            ACTION_RESTART -> {
                SettingsRepository(this).setVpnRunRequested(true)
                manualRestartVpn()
            }
            ACTION_QUERY_STATE -> {
                broadcastCurrentState()
                if (currentState == VpnConnectionState.CONNECTED &&
                    intent.getBooleanExtra(EXTRA_REFRESH_LATENCY, false)
                ) statsCoordinator.refreshLatency()
            }
            ACTION_APPLY_SETTINGS -> applyRuntimeSettings()
            else -> {
                val options = VpnServiceStartCommandPolicy.startOptions(
                    isNullIntent = intent == null,
                    action = intent?.action,
                    refreshSessionExtra = intent?.getBooleanExtra(EXTRA_REFRESH_SESSION, false) == true,
                )
                val repository = SettingsRepository(this)
                if (intent != null) repository.setVpnRunRequested(true)
                val resumeTemporaryLease = intent == null &&
                    commandSettings?.isAuthenticated == false &&
                    TemporaryVpnLeasePolicy.isUsable(
                        repository.loadTemporaryVpnLease(),
                    )
                if (options.runtimeMode == VpnRuntimeMode.AUTH_TEMP || resumeTemporaryLease) {
                    startTemporaryVpn()
                } else {
                    startVpn(
                        strategy = options.strategy,
                    )
                }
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
        delayedTaskScheduler.cancel(youtubeRoutingOwner)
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

    private fun startVpn(
        strategy: VpnPreparationStrategy,
    ) {
        if (!admitStart(VpnServiceStartCommandPolicy.StartOptions(strategy))) return
        if (tunnel != null && currentState == VpnConnectionState.CONNECTED) {
            if (strategy.forceRefreshSession) {
                refreshConnectedVpn(allowCachedFallback = strategy.allowCachedFallback)
                return
            }
            broadcastCurrentState()
            updateActiveNotification()
            return
        }

        currentRuntimeMode = VpnRuntimeMode.ACCOUNT
        activeTemporaryLease = null
        announceConnecting(VpnRuntimeMode.ACCOUNT)
        val repository = SettingsRepository(this)
        repository.recordAppLog("vpn", message = "service_connect_start")
        launchConnectionTransition(repository) { generationId ->
            performFreshStart(
                repository = repository,
                strategy = strategy,
                generationId = generationId,
            )
        }
    }

    private fun startTemporaryVpn() {
        if (!admitStart(VpnServiceStartCommandPolicy.StartOptions(
                strategy = VpnPreparationStrategy.FreshOnly,
                runtimeMode = VpnRuntimeMode.AUTH_TEMP,
            ))) return
        if (tunnel != null && currentState == VpnConnectionState.CONNECTED) {
            if (currentRuntimeMode == VpnRuntimeMode.AUTH_TEMP) {
                broadcastCurrentState()
                updateActiveNotification()
            }
            return
        }

        currentRuntimeMode = VpnRuntimeMode.AUTH_TEMP
        announceConnecting(VpnRuntimeMode.AUTH_TEMP)
        val repository = SettingsRepository(this)
        repository.recordAppLog("vpn", message = "temporary_vpn_connect_start")
        launchConnectionTransition(repository) { generationId ->
            performTemporaryStart(repository, generationId)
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
            createNotification(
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
            performRuWireGuardStart(repository, generationId, underlay)
            return
        }
        val prepared = coroutineScope {
            val geosite = async(Dispatchers.Default) { GeositeAsset.ensureBundledFallback(applicationContext) }
            val connection = prepareConnectionSettings(
                generationId = generationId,
                repository = repository,
                strategy = strategy,
                destructiveOnFailure = true,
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
        underlay: UnderlyingNetworkSnapshot,
        excludedPairs: Set<Pair<String, String>> = emptySet(),
        excludedRelays: Set<String> = emptySet(),
        deadline: Long = SystemClock.elapsedRealtime() + 30_000L,
        standby: RecentRuRelayCatalog.Snapshot? = null,
    ) {
        if (!isCurrentService() || !connectionOrchestrator.isCurrent(generationId)) return
        val prepareStarted = SystemClock.elapsedRealtime()
        var baseline = repository.load()
        val prepared = try {
            val physicalNetwork = underlay.network
                ?: throw IllegalStateException("underlay_unavailable")
            val preparationApi = backendApi.onNetwork(physicalNetwork)
            val coordinator = RuWireGuardConnectionCoordinator(
                applicationContext, repository, preparationApi,
            )
            withTimeoutOrNull((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(1L)) {
                try {
                    coordinator.prepare(baseline, excludedPairs, excludedRelays, underlay.signature, standby)
                } catch (expired: BackendException) {
                    if (expired.statusCode != 401) throw expired
                    val refreshed = AuthTokenRefresher(repository, preparationApi,
                        onRevocationPending = { PendingLogoutRevocationWorker.enqueue(applicationContext) },
                    ).refreshStoredTokens()
                    check(refreshed != null) { "auth_required" }
                    baseline = repository.load()
                    coordinator.prepare(baseline, excludedPairs, excludedRelays)
                }
            } ?: error("ru_wireguard_session_timeout")
        } catch (cancelled: CancellationException) {
            runCatching {
                if (repository.recoverProvisionalRuWireGuardRevokes(
                    activeSessionId = null, preparationActive = false,
                )) PendingRuWireGuardRevokeWorker.enqueue(applicationContext)
            }
            throw cancelled
        } catch (error: Throwable) {
            connectionOrchestrator.withLifecycleLock {
                if (!isCurrentService() || !connectionOrchestrator.isCurrent(generationId)) return@withLifecycleLock
                val authorizationRefused = isRuAuthorizationRefusal(error)
                val reason = error.message ?: "ru_wireguard_prepare_failed"
                if (!authorizationRefused && underlyingNetworkSource.currentSnapshot()?.signature != underlay.signature) {
                    restartRuAfterUnderlayChange(generationId)
                } else {
                    val prepareError = if (reason == "ru_wireguard_session_timeout") {
                        SocketTimeoutException(reason).apply { initCause(error) }
                    } else error
                    if (BackendRetryPolicy.isTransient(prepareError)) {
                        handlePrepareFailure(repository, reason, prepareError, destructiveOnFailure = true)
                    } else {
                        failStart(repository, reason, error,
                            retryBlockedTunnel = !authorizationRefused && error !is PinnedServerUnavailableException)
                    }
                }
            }
            return
        }
        val retainRuCredential = connectionOrchestrator.transitionSnapshot().operation == VpnConnectionOperation.RESTART || connectedAtMillis != null
        val preparedAt = SystemClock.elapsedRealtime()
        val entryForRelease = repository.ruEntryForStop()
        var candidateCoreStarted = false
        var candidateCoreStopped = false
        var activated = false
        val attemptedPairs = mutableSetOf<Pair<String, String>>()
        var failedRelay: String? = null
        var retry = false
        try {
            if (!connectionOrchestrator.isCurrent(generationId)) return
            connectionOrchestrator.withLifecycleLock {
                if (!connectionOrchestrator.isCurrent(generationId)) return@withLifecycleLock
                if (VpnSettingsTransactionPolicy.candidateBecameStale(baseline, repository.load())) {
                    failStart(repository, "selection_changed")
                    return@withLifecycleLock
                }
                val settings = normalizeInstalledPackages(repository.load())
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
                    val dual = prepared.supportsIpv6(prepared.exitNodes.first())
                    val config = VpnConfigFactory.buildWireGuard(prepared.credential.wireguard,
                        prepared.privateKey, settings.advancedSettings, GeositeAsset.readSnapshot(applicationContext),
                        youtubeConnection = youtubeConnection.configFor(settings), entryRouteGateway = prepared.credential.routeGateway,
                        ipv6EgressAvailable = dual)
                    candidateCoreStarted = true
                    if (!connectionOrchestrator.startCore(config)) {
                        failStart(repository, "ru_wireguard_runtime_start_failed")
                        return@withLifecycleLock
                    }
                    val coreReadyAt = SystemClock.elapsedRealtime()
                    val remainingAttempts = RU_ENTRY_PAIR_ATTEMPTS - excludedPairs.size
                    var selectedExit = prepared.exitNodes.first()
                    var readiness: Long? = null
                    var exitRejected = false
                    for ((index, exit) in prepared.exitNodes.take(remainingAttempts).withIndex()) {
                        // A different address family needs a fresh DNS and routing policy on retry.
                        if (dual != prepared.supportsIpv6(exit)) break
                        if (!isCurrentService() || !connectionOrchestrator.isCurrent(generationId)) return@withLifecycleLock
                        val hasStandby = index == 0 && remainingAttempts > 1 &&
                            prepared.standby?.matches(settings, underlay.signature, SystemClock.elapsedRealtime()) == true
                        val result = probeRuRoute(repository, exit.id, prepared.credential.expiresAtEpochMillis,
                            enrollment = prepared.enrolled && index == 0, deadline = deadline, hasStandby = hasStandby)
                        recordDiagnostic(repository, "ru_connect_timing",
                            "prepare_ms=${preparedAt - prepareStarted} core_ms=${coreReadyAt - preparedAt} " +
                                "catalog_ms=${prepared.catalogMs} admission_ms=${prepared.admissionMs} " +
                                "elapsed_ms=${SystemClock.elapsedRealtime() - prepareStarted} enrolled=${prepared.enrolled} " +
                                "attempt=${excludedPairs.size + index + 1} ready=${VpnReadinessPolicy.accept(result?.delayMs)}")
                        if (!isCurrentService() || !connectionOrchestrator.isCurrent(generationId)) return@withLifecycleLock
                        if (underlyingNetworkSource.currentSnapshot()?.signature != underlay.signature) {
                            restartRuAfterUnderlayChange(generationId)
                            return@withLifecycleLock
                        }
                        val latest = repository.load()
                        if (!latest.advancedSettings.ruRelayEnabled || !runtimeAccountUnchanged(settings, latest)) {
                            failStart(repository, "selection_changed")
                            return@withLifecycleLock
                        }
                        val leaseValid = prepared.credential.expiresAtEpochMillis > entryRouteNowMillis()
                        if (VpnReadinessPolicy.accept(result?.delayMs) && leaseValid) {
                            selectedExit = exit
                            readiness = result?.delayMs
                            break
                        }
                        val relay = prepared.credential.relayNodeId
                        attemptedPairs += relay to exit.id
                        if (result?.issue == VpnCoreIssue.ENTRY_ROUTE_NO_HANDSHAKE ||
                            (hasStandby && result?.issue == VpnCoreIssue.PROXY_TCP_TIMEOUT)) failedRelay = relay
                        exitRejected = result?.issue == VpnCoreIssue.ENTRY_ROUTE_EXIT_REJECTED
                        if (!leaseValid || !exitRejected || SystemClock.elapsedRealtime() >= deadline) break
                    }
                    if (readiness == null) {
                        retry = attemptedPairs.isNotEmpty() && attemptedPairs.size < remainingAttempts &&
                            SystemClock.elapsedRealtime() < deadline
                        if (!retry) {
                            if (exitRejected) failStart(repository, "entry_route_not_confirmed")
                            else failClosedAfterReplacementFailure(repository, settings, "entry_route_not_confirmed")
                        }
                        return@withLifecycleLock
                    }
                    val commit = commitSettingsTransaction(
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
                    ruRoute = ActiveRuRoute(prepared.credential, selectedExit.id, dual)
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
                        if (standby != null && excludedRelays.size == 1) {
                            RuWireGuardConnectionCoordinator.recordFallback(
                                underlay.signature, excludedRelays.single(), SystemClock.elapsedRealtime())
                        }
                        statsCoordinator.recordInitialLatency(connectedSettings, owner, readiness)
                        repository.recordAppLog("vpn", message = "ru_wireguard_connected",
                            details = "exit_node=${selectedExit.id}", connectionSuccess = true)
                    }
                    if (repository.loadPendingRuEntryReleases().isNotEmpty()) {
                        PendingRuWireGuardRevokeWorker.enqueue(applicationContext)
                    }
                } finally {
                    if (!activated) {
                        connectionOrchestrator.stopCore()
                        candidateCoreStopped = true
                        ruRoute = null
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
            if (!activated && (!retainRuCredential || failedRelay != null) && (!candidateCoreStarted || candidateCoreStopped)) {
                repository.stageRuEntryReleaseAfterStop(entryForRelease)
                if (repository.loadPendingRuEntryReleases().isNotEmpty()) {
                    PendingRuWireGuardRevokeWorker.enqueue(applicationContext)
                }
            }
        }
        if (retry) {
            performRuWireGuardStart(repository, generationId, underlay, excludedPairs + attemptedPairs,
                excludedRelays + listOfNotNull(failedRelay), deadline,
                standby = prepared.standby.takeIf { failedRelay != null })
        }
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
                    connectionOrchestrator.stopCore()
                    enterTruthfulLockdownFailure(repository, "settings_unavailable", retryDelayMillis = null)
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
        sessionSelection: VpnSessionSelection? = null,
        incidentId: String? = null,
        onFailure: (Throwable) -> Unit = {},
    ): PreparedVpnSession? {
        val job = checkNotNull(currentCoroutineContext()[Job])
        fun ensureOwner() {
            job.ensureActive()
            if (!isCurrentService() || !connectionOrchestrator.isCurrent(generationId)) {
                throw CancellationException("VPN preparation superseded")
            }
        }
        ensureOwner()
        val startedAtMs = SystemClock.elapsedRealtime()
        val outcome = connectionPreparer.prepare(
            strategy = strategy,
            sessionSelection = sessionSelection,
            onRetry = { attempt, error ->
                repository.recordAppLog(
                    category = "vpn",
                    message = "fresh_session_retry",
                    details = incidentDetails(
                        incidentId,
                        "attempt=$attempt; error_type=${prepareFailureReason(error)}",
                    ),
                )
            },
            onCachedFallback = { error ->
                repository.recordAppLog(
                    category = "vpn",
                    level = "error",
                    message = "connect_fail",
                    details = incidentDetails(incidentId, error.message),
                    errorType = prepareFailureReason(error),
                    apiResponseTimeMs = elapsedSince(startedAtMs),
                    connectionSuccess = false,
                )
                repository.recordAppLog(
                    category = "vpn",
                    message = "cached_profile_start",
                    details = "fresh_session_error=${prepareFailureReason(error)}",
                    endpointRating = endpointRatingSnapshot(repository, repository.load()),
                )
            },
        )
        ensureOwner()
        return when (outcome) {
            is VpnConnectionPreparer.Outcome.Success -> outcome.session.also { prepared ->
                prepared.pendingWarmupSession?.let { result ->
                    repository.recordAppLog(
                        category = "vpn",
                        message = "endpoint_selected",
                        details = "endpoint=${result.selection.endpointCode}",
                        endpointRating = result.selection.endpointRating,
                    )
                    repository.recordAppLog(
                        category = "vpn",
                        message = "vpn_session_created",
                        apiResponseTimeMs = elapsedSince(startedAtMs),
                        endpointRating = repository.endpointRatingSnapshot(
                            result.settings.endpointOptions.map { it.code },
                            result.selection.networkKind,
                        ),
                    )
                }
            }
            is VpnConnectionPreparer.Outcome.Failure -> {
                val error = outcome.error
                onFailure(error)
                if (error.message != "auth_required" && error.message != "unusable_profile") {
                    repository.recordAppLog(
                        category = "vpn",
                        level = "error",
                        message = "connect_fail",
                        details = incidentDetails(incidentId, error.message),
                        errorType = prepareFailureReason(error),
                        apiResponseTimeMs = elapsedSince(startedAtMs),
                        connectionSuccess = false,
                    )
                }
                if (error.message == "unusable_profile") {
                    Log.e(TAG, "Backend returned unusable VPN profile")
                }
                fun applyFailure() {
                    ensureOwner()
                    handlePrepareFailure(repository, prepareFailureReason(error), error, destructiveOnFailure)
                }
                // In-tunnel failover already owns this lock. All other API calls run outside it.
                if (connectionOrchestrator.lifecycleMutex.holdsLock(job)) applyFailure()
                else connectionOrchestrator.withLifecycleLock { applyFailure() }
                null
            }
        }
    }

    private suspend fun acceptPreparedMetadata(
        repository: SettingsRepository,
        prepared: PreparedVpnSession,
    ) {
        activeEndpointNetworkKind = prepared.selectedNetworkKind
        prepared.pendingWarmupSession?.let { result ->
            recordStartupTcpPrecheck(repository, result.selection, result.settings)
            warmupController.setPending(result.session)
        }
    }

    private fun handlePrepareFailure(
        repository: SettingsRepository,
        reason: String,
        error: Throwable?,
        destructiveOnFailure: Boolean,
    ) {
        if (isTerminalAccessDenial(reason)) {
            failStart(repository, reason, error)
            return
        }
        if (destructiveOnFailure) {
            if (currentRuntimeMode == VpnRuntimeMode.ACCOUNT &&
                error != null && BackendRetryPolicy.isTransient(error)
            ) {
                failClosedAfterReplacementFailure(repository, repository.load(), reason)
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
            if (error != null && BackendRetryPolicy.isTransient(error)) {
                failClosedAfterReplacementFailure(repository, activeSettings ?: repository.load(), reason)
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

    private fun installedPackageRules(settings: StoredSettings): AppVpnRoutingRules =
        AppVpnRoutingPolicy.rules(
            appPackageName = packageName,
            filterMode = settings.filterMode,
            selectedPackages = settings.selectedPackages,
            isInstalled = { candidate ->
                runCatching { packageManager.getApplicationInfo(candidate, 0) }.isSuccess
            },
        )

    private fun normalizeInstalledPackages(
        settings: StoredSettings,
        routingRules: AppVpnRoutingRules = installedPackageRules(settings),
    ): StoredSettings {
        return if (routingRules.removedPackages.isEmpty()) {
            settings
        } else {
            settings.copy(selectedPackages = settings.selectedPackages - routingRules.removedPackages)
        }
    }

    private fun commitSettingsTransaction(
        preparationBaseline: StoredSettings,
        candidate: StoredSettings,
        result: VpnSettingsTransactionPolicy.Result,
    ): VpnSettingsTransactionPolicy.RuntimeCommitOutcome {
        val previousRuntime = activeSettings ?: preparationBaseline
        val outcome = synchronized(publicStateLock) {
            if (!isCurrentService()) throw CancellationException("service_owner_changed")
            settingsStore.updateAndReturn { persisted ->
                VpnSettingsTransactionPolicy.commitRuntimeCandidate(
                    previousRuntime = previousRuntime,
                    preparationBaseline = preparationBaseline,
                    candidate = candidate,
                    result = result,
                    persisted = persisted,
                ).let { it.persisted to it }
            }
        }
        activeSettings = outcome.runtime
        if (outcome.requiresFreshPrepare) scheduleFreshSelectionPrepare()
        if (outcome.requiresDomainReapply) scheduleRuntimeDomainReapply()
        return outcome
    }

    private fun scheduleFreshSelectionPrepare() {
        delayedTaskScheduler.schedule(
            owner = selectionReprepareOwner,
            delayMillis = RUNTIME_SETTINGS_RETRY_DELAY_MS,
            task = selectionReprepareTask,
        )
    }

    private fun restoreRuntimeDomainSettings(
        repository: SettingsRepository,
        previousSettings: StoredSettings,
        candidateSettings: StoredSettings,
    ) {
        val outcome = synchronized(publicStateLock) {
            if (!isCurrentService()) return
            repository.updateAndReturn { persisted ->
                VpnSettingsTransactionPolicy.rollbackRuntimeDomains(
                    previous = previousSettings,
                    candidate = candidateSettings,
                    persisted = persisted,
                ).let { it.persisted to it }
            }
        }
        activeSettings = outcome.runtime
        if (outcome.requiresReapply) scheduleRuntimeDomainReapply()
    }

    private fun scheduleRuntimeDomainReapply() {
        delayedTaskScheduler.schedule(
            owner = runtimeDomainReapplyOwner,
            delayMillis = RUNTIME_SETTINGS_RETRY_DELAY_MS,
            task = runtimeDomainReapplyTask,
        )
    }

    private fun cancelDelayedVpnCallbacks() {
        pendingNetworkRecovery = null
        watchdogAlarm.cancel()
        delayedTaskScheduler.cancel(selectionReprepareOwner)
        delayedTaskScheduler.cancel(runtimeDomainReapplyOwner)
        delayedTaskScheduler.cancel(lockdownRecoveryOwner)
        delayedTaskScheduler.cancel(temporaryLeaseExpiryOwner)
        delayedTaskScheduler.cancel(transientRecoveryOwner)
        delayedTaskScheduler.cancel(underlayOutageOwner)
        delayedTaskScheduler.cancel(publishNetworkOwner)
        cancelRebindRetry()
        cancelReboundEntryCheck()
        cancelEntryRouteExpiry()
        nextRuEntryRenewalAt = 0L
        wakeCheckPending.set(false)
        transientRecoveryAttempt = 0
        lockdownRecoveryActive = false
    }

    private fun scheduleTransientRecovery(
        repository: SettingsRepository,
        settings: StoredSettings,
        incidentId: String?,
        retryUnvalidated: Boolean = false,
        minimumDelayMillis: Long = 0L,
    ) {
        val attempt = transientRecoveryAttempt
        val delayMillis = ConnectedWatchdogPolicy.transientRetryDelayMillis(attempt).coerceAtLeast(minimumDelayMillis)
        transientRecoveryAttempt = (attempt + 1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        repository.recordAppLog(
            category = "vpn",
            message = "control_plane_retry_scheduled",
            details = incidentDetails(
                incidentId,
                "attempt=${attempt + 1}; delay_ms=$delayMillis; network_kind=${activeEndpointNetworkKind.name.lowercase(Locale.ROOT)}",
            ),
            serverCountry = notificationServerLabel,
            connectionSuccess = false,
        )
        scheduleAccountRecovery(transientRecoveryOwner, delayMillis, retryUnvalidated) {
            val startDecision = ConnectedWatchdogPolicy.transientStartDecision(attempt)
            when {
                currentRuntimeMode == VpnRuntimeMode.AUTH_TEMP -> Unit
                // This was an API failure, not new evidence of a dead transport.
                // Recheck the still-running tunnel before spending another recovery.
                currentState == VpnConnectionState.CONNECTED && tunnel != null -> requestReboundHealthCheck()
                currentState == VpnConnectionState.FAILED && tunnel != null -> {
                    reconnectFailedClosedVpn(
                        allowCachedFallback = startDecision.allowCachedFallback,
                    )
                }
                currentState == VpnConnectionState.FAILED || currentState == VpnConnectionState.DISCONNECTED -> {
                    startVpn(
                        strategy = startDecision,
                    )
                }
            }
        }
    }

    private fun scheduleAccountRecovery(
        owner: Any,
        delayMillis: Long,
        retryUnvalidated: Boolean = false,
        task: () -> Unit,
    ) {
        val generationId = connectionOrchestrator.currentGenerationId()
        val authSession = loadDesiredRuntimeSettings() ?: return
        val failedOffline = currentState == VpnConnectionState.FAILED &&
            (if (retryUnvalidated) recoveryCandidate() == null else underlyingNetworkSource.currentSnapshot() == null)
        delayedTaskScheduler.cancel(transientRecoveryOwner)
        delayedTaskScheduler.cancel(lockdownRecoveryOwner)
        pendingNetworkRecovery = null
        // A live tunnel already owns a monitor. Restarting it here would cancel
        // a pending socket handover and reset its retry count on every API error.
        if (currentState != VpnConnectionState.CONNECTED || networkMonitor.registrationEpoch == null) {
            startNetworkChangeMonitor(activeEndpointNetworkKind)
        }
        fun resume() {
            pendingNetworkRecovery = null
            if (!isCurrentService() || !connectionOrchestrator.isCurrent(generationId) ||
                currentRuntimeMode == VpnRuntimeMode.AUTH_TEMP) return
            val latest = loadDesiredRuntimeSettings() ?: run {
                // Wait for a real network or wake event. A locked store is not a failed link.
                if (currentState == VpnConnectionState.FAILED) pendingNetworkRecovery = ::resume
                return
            }
            if (!sameRuntimeIdentity(authSession, latest) ||
                (currentState == VpnConnectionState.CONNECTED &&
                    VpnSettingsTransactionPolicy.candidateBecameStale(authSession, latest))
            ) return
            val observation = underlyingNetworkSource.currentObservation()
            val candidate = observation.candidate?.takeIf {
                retryUnvalidated && currentState == VpnConnectionState.FAILED &&
                    !latest.advancedSettings.ruRelayEnabled && it.network != null &&
                    observation.availability == UnderlyingNetworkAvailability.Unvalidated
            }
            if (observation.availability != UnderlyingNetworkAvailability.Validated && candidate == null) {
                pendingNetworkRecovery = ::resume
                return
            }
            if (connectionOrchestrator.transitionSnapshot().active) {
                delayedTaskScheduler.schedule(owner, REBIND_RETRY_MS, ::resume)
                return
            }
            delayedTaskScheduler.cancel(owner)
            if (candidate != null) retryFailedUnderlay(latest, candidate) else task()
        }
        // A real offline -> validated edge may short-circuit backoff once. A failed
        // retry on an already usable network must still observe the normal backoff.
        if (failedOffline) pendingNetworkRecovery = ::resume
        delayedTaskScheduler.schedule(owner, delayMillis, ::resume)
        networkMonitor.refresh()
    }

    private fun resetTransientRecovery() {
        pendingNetworkRecovery = null
        delayedTaskScheduler.cancel(transientRecoveryOwner)
        transientRecoveryAttempt = 0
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
            details = buildString {
                append("generation=").append(generationId)
                append("; runtime_mode=").append(runtimeMode.name.lowercase(Locale.ROOT))
                append("; endpoint=").append(settings.profile.endpointCode)
                append("; proxy_type=").append(settings.profile.proxyType)
                append("; transport=").append(settings.profile.transport)
                append("; transport_mode=").append(settings.profile.transportMode)
                append("; security=").append(settings.profile.security)
                append("; port=").append(settings.profile.port)
                append("; network_kind=").append(activeEndpointNetworkKind.name.lowercase(Locale.ROOT))
                append("; underlay=").append(underlyingSnapshot?.details.orEmpty())
            },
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
        if (!connectionOrchestrator.isCurrent(generationId)) {
            if (!shouldBlockDirectTraffic()) {
                tunnel = null
                runCatching { established.close() }
            }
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
        // Resolve legacy pins against the full catalog, before excluding the failed port.
        val pinnedGroup = settings.advancedSettings.takeIf {
            it.endpointSelectionMode == EndpointSelectionMode.MANUAL && !it.gamingModeEnabled
        }?.let { manual ->
            if (manual.manualEndpointGroupKey.isBlank() && manual.manualEndpointCode.isBlank()) ""
            else EndpointGroupPolicy.resolveManualGroupKey(manual, settings.endpointOptions, settings.profile)
        }
        var fallbackSession = preparedMetadata?.pendingWarmupSession?.session?.takeIf {
            runtimeMode == VpnRuntimeMode.ACCOUNT && pinnedGroup?.isBlank() != true
        }
        val excludedCodes = preparedMetadata?.pendingWarmupSession?.selection
            ?.precheckFailedEndpointCodes.orEmpty().toMutableSet()
        val excludedNodeIds = mutableSetOf<String>()
        val attemptedTransportGroups = mutableSetOf<String>()
        var excludeNokiNv = false
        var attemptSettings = settings
        while (true) {
            currentCoroutineContext().ensureActive()
            if (!connectionOrchestrator.isCurrent(generationId)) return@withLifecycleLock
            if (runtimeMode == VpnRuntimeMode.ACCOUNT &&
                VpnSettingsTransactionPolicy.candidateBecameStale(preparationBaseline, settingsStore.load())) {
                failStart(repository, "selection_changed")
                return@withLifecycleLock
            }
            excludedCodes += attemptSettings.profile.endpointCode
            attemptedTransportGroups += EndpointGroupPolicy.groupKey(attemptSettings.profile)
            val config = VpnConfigFactory.build(
                attemptSettings.profile,
                attemptSettings.advancedSettings,
                GeositeAsset.readSnapshot(applicationContext),
                youtubeConnection = youtubeConnection.configFor(attemptSettings),
            )
            val started = connectionOrchestrator.startCore(config)
            recordDiagnostic(
                repository = repository,
                message = "vpn_core_start_result",
                details = "generation=$generationId; endpoint=${attemptSettings.profile.endpointCode}; started=$started; config_chars=${config.length}",
                level = if (started) "info" else "error",
            )
            if (!connectionOrchestrator.isCurrent(generationId)) {
                connectionOrchestrator.stopCore()
                if (!shouldBlockDirectTraffic()) {
                    if (tunnel === established) tunnel = null
                    runCatching { established.close() }
                }
                return@withLifecycleLock
            }
            var readinessCompleted = false
            val readinessLatencyMs = try {
                (if (started) confirmRuntimeReadiness(repository, attemptSettings,
                    fastStartup = !attemptSettings.advancedSettings.multiHop.enabled) else null)
                    .also { readinessCompleted = true }
            } finally {
                if (!readinessCompleted) {
                    connectionOrchestrator.stopCore()
                    if (!shouldBlockDirectTraffic()) {
                        if (tunnel === established) tunnel = null
                        runCatching { established.close() }
                    }
                }
            }
            if (!connectionOrchestrator.isCurrent(generationId) || !currentCoroutineContext().isActive) {
                connectionOrchestrator.stopCore()
                if (!shouldBlockDirectTraffic()) {
                    if (tunnel === established) tunnel = null
                    runCatching { established.close() }
                }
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
            val health = repository.recordEndpointResult(
                endpointCode = attemptSettings.profile.endpointCode,
                success = false,
                networkKind = activeEndpointNetworkKind,
            )
            val failedSettings = attemptSettings
            val failedNetworkKind = activeEndpointNetworkKind
            backgroundScope.launch {
                recordEndpointHealthEvent(
                    repository = repository,
                    settings = failedSettings,
                    endpointCode = failedSettings.profile.endpointCode,
                    networkKind = failedNetworkKind,
                    eventType = EndpointHealthEventType.CONNECT_FAIL,
                    success = false,
                    slow = false,
                    health = health,
                )
            }
            if (attemptSettings.advancedSettings.effectiveProtocol == VpnProtocol.AUTO &&
                attemptSettings.profile.proxyType.equals("nokinv", true)) excludeNokiNv = true
            val remaining = fallbackSession?.endpointCandidates.orEmpty()
                .filterNot { it.code in excludedCodes || excludeNokiNv && it.proxyType.equals("nokinv", true) }
            val retrySettings = if (pinnedGroup == null) attemptSettings.advancedSettings
                else attemptSettings.advancedSettings.copy(manualEndpointGroupKey = pinnedGroup)
            val alternatives = EndpointGroupPolicy.startupAlternatives(
                remaining, retrySettings, attemptedTransportGroups,
            )
            val nextSelection = if (alternatives.isNotEmpty() && fallbackSession != null) {
                EndpointSelector.selectionForSession(
                    context = this@AppVpnService,
                    session = fallbackSession.copy(endpointCandidates = alternatives),
                    settings = retrySettings,
                    endpointHealth = repository.loadEndpointHealth(activeEndpointNetworkKind),
                    rotationIndex = repository::nextEndpointRotationIndex,
                    networkKind = activeEndpointNetworkKind,
                )
            } else null
            val nextSettings = nextSelection?.let { attemptSettings.copy(profile = it.profile) }
            if (nextSettings != null &&
                nextSettings.profile.endpointCode !in excludedCodes &&
                VpnProfileValidator.isUsable(nextSettings)
            ) {
                repository.recordAppLog(
                    category = "vpn",
                    message = "startup_endpoint_fallback",
                    details = "from=${attemptSettings.profile.endpointCode}; to=${nextSettings.profile.endpointCode}; reason=$failureReason",
                )
                attemptSettings = nextSettings.copy(advancedSettings = EndpointGroupPolicy.settingsAfterSelection(
                    nextSettings.advancedSettings, nextSettings.profile.endpointCode, nextSettings.endpointOptions,
                ))
                continue
            }
            if (attemptSettings.advancedSettings.multiHop.enabled) {
                failClosedAfterReplacementFailure(repository, attemptSettings, failureReason)
                return@withLifecycleLock
            }
            val failedNodeId = fallbackSession?.endpointCandidates?.firstOrNull { it.code == attemptSettings.profile.endpointCode }?.nodeId
            if (!failedNodeId.isNullOrBlank() && excludedNodeIds.add(failedNodeId) &&
                attemptSettings.userProfile.serverSelectionMode != com.noki.vpn.data.ServerSelectionMode.SERVER
            ) {
                var nextNodeFailure: Throwable? = null
                val nextNode = prepareConnectionSettings(
                    generationId = generationId,
                    repository = repository,
                    strategy = VpnPreparationStrategy.FreshOnly,
                    destructiveOnFailure = false,
                    sessionSelection = VpnSessionSelection(
                        countryCode = attemptSettings.userProfile.selectedCountryCode,
                        excludedNodeIds = excludedNodeIds.toSet(),
                        excludeNokiNv = excludeNokiNv,
                    ),
                    onFailure = { nextNodeFailure = it },
                )?.takeIf { candidate ->
                    val next = candidate.candidateSettings
                    next.endpointOptions.none {
                        it.code == next.profile.endpointCode && it.nodeId.orEmpty() in excludedNodeIds
                    } && (pinnedGroup == null || EndpointGroupPolicy.groupKey(next.profile) == pinnedGroup)
                }
                if (!connectionOrchestrator.isCurrent(generationId)) return@withLifecycleLock
                if (nextNode == null && isTerminalAccessDenial(nextNodeFailure?.let(::prepareFailureReason))) {
                    return@withLifecycleLock
                }
                if (nextNode != null) {
                    attemptSettings = normalizeInstalledPackages(nextNode.candidateSettings)
                    fallbackSession = nextNode.pendingWarmupSession?.session
                    excludedCodes.clear()
                    attemptedTransportGroups.clear()
                    excludedCodes += nextNode.pendingWarmupSession?.selection?.precheckFailedEndpointCodes.orEmpty()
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

    private fun refreshConnectedVpn(allowCachedFallback: Boolean) {
        if (currentRuntimeMode == VpnRuntimeMode.AUTH_TEMP) {
            restartTemporaryVpn()
            return
        }
        val desired = loadDesiredRuntimeSettings() ?: return
        if (ruRoute != null || desired.advancedSettings.ruRelayEnabled) {
            restartVpn(VpnPreparationStrategy.FreshOnly)
            return
        }
        val activeTunnel = tunnel
        if (activeTunnel == null || currentState != VpnConnectionState.CONNECTED) {
            startVpn(strategy = if (allowCachedFallback) VpnPreparationStrategy.FreshWithCachedFallback else VpnPreparationStrategy.FreshOnly,)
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
                strategy = if (allowCachedFallback) VpnPreparationStrategy.FreshWithCachedFallback else VpnPreparationStrategy.FreshOnly,
                destructiveOnFailure = false,
            ) ?: return@launchConnectionTransition
            val settings = normalizeInstalledPackages(prepared.candidateSettings)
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
        val countryCode = previousSettings.userProfile.selectedCountryCode
        val failedLocationCode = previousSettings.userProfile.selectedServerCode
        val targets = ConnectedWatchdogPolicy.recoveryTargets(failedLocationCode)
        val failedNodeIds = mutableSetOf<String>()
        previousSettings.endpointOptions.firstOrNull { it.code == previousSettings.profile.endpointCode }
            ?.nodeId?.takeIf(String::isNotBlank)?.let(failedNodeIds::add)
        val incidentId = UUID.randomUUID().toString()
        val initialOwner = connectionOrchestrator.snapshot().owner
        val initialPath = activeUnderlyingNetworkSignature
        val initialLoss = underlayLossRevision.get()
        val startedAt = SystemClock.elapsedRealtime()
        launchConnectionTransition(repository) { generationId ->
            // Preparing a fresh session can outlast the outage. Do not tear down
            // a revived application flow on evidence from before a slow API call.
            suspend fun recoveryIsObsolete(): Boolean {
                if (currentState != VpnConnectionState.CONNECTED || initialOwner == null || initialPath == null) return false
                fun samePath() = isCurrentService() && connectionOrchestrator.isCurrent(generationId) &&
                    connectionOrchestrator.snapshot().owner == initialOwner && tunnel === activeTunnel &&
                    underlayLossRevision.get() == initialLoss && activeUnderlyingNetworkSignature == initialPath &&
                    currentRuntimeUnderlay()?.signature == initialPath
                if (!samePath()) return true
                if (elapsedSince(startedAt) < VpnProbePlanPolicy.WATCHDOG_TOTAL_TIMEOUT_MILLIS) return false
                return connectionOrchestrator.withLifecycleLock {
                    if (!samePath()) return@withLifecycleLock true
                    val result = withRecoveryMeasurement {
                        measureReadinessInSlot(recovery = false, watchdog = true)
                    }
                    if (!samePath() || result.issue == VpnCoreIssue.MEASUREMENT_BUSY) return@withLifecycleLock true
                    if (!VpnReadinessPolicy.accept(result.delayMs)) return@withLifecycleLock false
                    resetTransientRecovery()
                    watchdogController.recordEvidence(WatchdogEvidence.VPN_PROBE)
                    true
                }
            }
            repository.recordAppLog(
                category = "vpn",
                message = "watchdog_cached_attempt",
                details = "incident_id=$incidentId; attempt=1; country=$countryCode; location=$failedLocationCode",
                serverCountry = notificationServerLabel,
                connectionSuccess = false,
            )
            var cachedPrepareFailure: Throwable? = null
            val cachedPrepared = prepareConnectionSettings(
                generationId = generationId,
                repository = repository,
                strategy = VpnPreparationStrategy.CachedFirst,
                destructiveOnFailure = false,
                incidentId = incidentId,
                onFailure = { cachedPrepareFailure = it },
            )
            if (cachedPrepared == null && isTerminalAccessDenial(cachedPrepareFailure?.let(::prepareFailureReason))) {
                return@launchConnectionTransition
            }
            if (cachedPrepared == null && cachedPrepareFailure?.let(BackendRetryPolicy::isTransient) == true) {
                if (isCurrentService() && connectionOrchestrator.isCurrent(generationId) &&
                    currentState == VpnConnectionState.CONNECTED) {
                    scheduleTransientRecovery(repository, previousSettings, incidentId)
                }
                return@launchConnectionTransition
            }
            if (cachedPrepared != null) {
                if (recoveryIsObsolete()) return@launchConnectionTransition
                val recovered = replaceCoreOnExistingTunnel(
                    repository = repository,
                    settings = normalizeInstalledPackages(cachedPrepared.candidateSettings),
                    preparationBaseline = cachedPrepared.preparationBaseline,
                    previousSettings = previousSettings,
                    previousNetworkKind = previousNetworkKind,
                    activeTunnel = activeTunnel,
                    generationId = generationId,
                    preparedMetadata = cachedPrepared,
                    rollbackOnFailure = false,
                )
                if (recovered) {
                    completeWatchdogRecovery(
                        repository = repository,
                        prepared = cachedPrepared,
                        incidentId = incidentId,
                        countryCode = countryCode,
                        failedLocationCode = failedLocationCode,
                        attempt = 1,
                        cached = true,
                    )
                    return@launchConnectionTransition
                }
            }
            val attempts = targets.asSequence().flatMap { target ->
                List(target.attempts) { target }
            }
            for ((index, target) in attempts.withIndex()) {
                val attempt = index + 2
                repository.recordAppLog(
                    category = "vpn",
                    message = "watchdog_recovery_attempt",
                    details = "incident_id=$incidentId; attempt=$attempt; country=$countryCode; location=${target.locationCode.orEmpty()}; exclude=${target.excludeLocationCode.orEmpty()}",
                    serverCountry = notificationServerLabel,
                    connectionSuccess = false,
                )
                var prepareFailure: Throwable? = null
                val prepared = prepareConnectionSettings(
                    generationId = generationId,
                    repository = repository,
                    strategy = VpnPreparationStrategy.FreshOnly,
                    destructiveOnFailure = false,
                    sessionSelection = VpnSessionSelection(
                        countryCode = countryCode,
                        locationCode = target.locationCode,
                        excludeLocationCode = target.excludeLocationCode.takeIf {
                            failedNodeIds.isEmpty() && previousSettings.userProfile.serverSelectionMode == com.noki.vpn.data.ServerSelectionMode.AUTO
                        },
                        excludedNodeIds = if (target.excludeLocationCode != null) failedNodeIds.toSet() else emptySet(),
                    ),
                    incidentId = incidentId,
                    onFailure = { prepareFailure = it },
                )
                if (prepared == null) {
                    if (isTerminalAccessDenial(prepareFailure?.let(::prepareFailureReason))) {
                        return@launchConnectionTransition
                    }
                    if (prepareFailure?.let(BackendRetryPolicy::isTransient) == true) {
                        if (isCurrentService() && connectionOrchestrator.isCurrent(generationId) &&
                            currentState == VpnConnectionState.CONNECTED) {
                            scheduleTransientRecovery(repository, previousSettings, incidentId)
                        }
                        return@launchConnectionTransition
                    }
                    continue
                }
                if (!connectionOrchestrator.isCurrent(generationId)) return@launchConnectionTransition
                if (recoveryIsObsolete()) return@launchConnectionTransition
                val recovered = replaceCoreOnExistingTunnel(
                    repository = repository,
                    settings = normalizeInstalledPackages(prepared.candidateSettings),
                    preparationBaseline = prepared.preparationBaseline,
                    previousSettings = previousSettings,
                    previousNetworkKind = previousNetworkKind,
                    activeTunnel = activeTunnel,
                    generationId = generationId,
                    preparedMetadata = prepared,
                    rollbackOnFailure = false,
                )
                if (recovered) {
                    completeWatchdogRecovery(
                        repository = repository,
                        prepared = prepared,
                        incidentId = incidentId,
                        countryCode = countryCode,
                        failedLocationCode = failedLocationCode,
                        attempt = attempt,
                        cached = false,
                    )
                    return@launchConnectionTransition
                }
                prepared.candidateSettings.let { candidate ->
                    candidate.endpointOptions.firstOrNull { it.code == candidate.profile.endpointCode }
                        ?.nodeId?.takeIf(String::isNotBlank)?.let(failedNodeIds::add)
                }
            }
            repository.recordAppLog(
                category = "vpn",
                level = "error",
                message = "watchdog_recovery_exhausted",
                details = "incident_id=$incidentId; attempts=${targets.sumOf { it.attempts } + 1}; location=$failedLocationCode",
                errorType = "runtime_readiness_probe_failed",
                serverCountry = notificationServerLabel,
                connectionSuccess = false,
            )
            enqueueVpnIncident(
                repository = repository,
                settings = previousSettings,
                incident = VpnIncidentReport(
                    id = incidentId,
                    reason = "runtime_readiness_probe_failed",
                    countryCode = countryCode,
                    locationCode = failedLocationCode,
                    recoveryAttempts = targets.sumOf { it.attempts } + 1,
                    outcome = "failed",
                    occurredAt = Instant.now().toString(),
                ),
            )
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

    private suspend fun completeWatchdogRecovery(
        repository: SettingsRepository,
        prepared: PreparedVpnSession,
        incidentId: String,
        countryCode: String,
        failedLocationCode: String,
        attempt: Int,
        cached: Boolean,
    ) {
        resetTransientRecovery()
        repository.recordAppLog(
            category = "vpn",
            message = if (cached) "watchdog_cached_success" else "watchdog_recovery_success",
            details = "incident_id=$incidentId; attempt=$attempt; location=${prepared.candidateSettings.userProfile.selectedServerCode}",
            serverCountry = notificationServerLabel,
            connectionSuccess = true,
        )
        enqueueVpnIncident(
            repository = repository,
            settings = prepared.candidateSettings,
            incident = VpnIncidentReport(
                id = incidentId,
                reason = "runtime_readiness_probe_failed",
                countryCode = countryCode,
                locationCode = failedLocationCode,
                recoveryAttempts = attempt,
                outcome = "recovered",
                occurredAt = Instant.now().toString(),
            ),
        )
        scheduleIncidentUpload(repository, prepared.candidateSettings)
    }

    private fun enqueueVpnIncident(
        repository: SettingsRepository,
        settings: StoredSettings,
        incident: VpnIncidentReport,
    ) {
        try {
            repository.enqueueVpnIncident(incident, settings)
        } catch (_: SettingsUnavailableException) {
            // Unavailable diagnostics must not abort recovery or overwrite an unreadable queue.
            return
        }
    }

    private fun scheduleIncidentUpload(repository: SettingsRepository, settings: StoredSettings) {
        if (!AppDiagnosticLogPolicy.shouldUploadAutomatically(settings.advancedSettings)) return
        backgroundScope.launch {
            incidentUploadMutex.withLock {
                try {
                    val latest = repository.load()
                    if (isCurrentService() && latest.hasSameAuthSessionAs(settings)) {
                        uploadPendingVpnIncidents(repository, latest)
                    }
                } catch (_: SettingsUnavailableException) {
                    // Leave the queue untouched until the account can be verified.
                    return@withLock
                }
            }
        }
    }

    private suspend fun uploadPendingVpnIncidents(
        repository: SettingsRepository,
        settings: StoredSettings,
    ) {
        if (!AppDiagnosticLogPolicy.shouldUploadAutomatically(settings.advancedSettings)) return
        val token = settings.backendAccessToken?.takeIf(String::isNotBlank) ?: return
        val coordinator = AppLogUploadCoordinator(
            exportLogs = repository::exportAppLogs,
            shouldUploadAutomatically = { false },
            markAutomaticallyUploaded = {},
            upload = { request ->
                val current = repository.load()
                if (!current.hasSameAuthSessionAs(settings) ||
                    !AppDiagnosticLogPolicy.shouldUploadAutomatically(current.advancedSettings)
                ) throw CancellationException("Diagnostic upload no longer permitted")
                backendApi.uploadAppLogs(
                    token = request.token,
                    deviceId = request.deviceId,
                    deviceKey = request.deviceKey,
                    deviceName = request.deviceName,
                    logsText = request.logsText,
                    incident = request.incident,
                    attachments = request.attachments,
                )
            },
            repository = repository,
        )
        val context = AppLogUploadCoordinator.DeviceContext(
            token = token,
            deviceId = settings.backendDeviceId.takeIf(String::isNotBlank),
            deviceKey = settings.backendDeviceKey.takeIf(String::isNotBlank),
            deviceName = AndroidDeviceInfo.deviceName(),
        )
        for (incident in repository.loadPendingVpnIncidents()) {
            val uploaded = try {
                coordinator.uploadIncident(context, incident)
                true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            if (!uploaded) return
            repository.removePendingVpnIncident(incident.id)
        }
    }

    // Called with the lifecycle lock held. Keep the TUN, but do not resume an
    // old DIRECT rule while the new Always VPN rule is waiting to be installed.
    private fun holdForPendingDomains(): Boolean {
        if (currentRuntimeMode != VpnRuntimeMode.ACCOUNT) return false
        val applied = activeSettings ?: return false
        val desired = try {
            settingsStore.load()
        } catch (_: SettingsUnavailableException) {
            connectionOrchestrator.stopCore()
            enterTruthfulLockdownFailure(SettingsRepository(this), "settings_unavailable", retryDelayMillis = null)
            return true
        }
        if (VpnSettingsTransactionPolicy.sameRuntimeDomains(applied, desired)) return false
        connectionOrchestrator.stopCore()
        showRuntimeReplacement()
        scheduleRuntimeDomainReapply()
        return true
    }

    // The latency callback also publishes the current runtime state, so this
    // gate must run before recording the first latency sample of a new core.
    private fun publishConnectedRuntime(): Boolean {
        if (holdForPendingDomains()) return false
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
                scheduleRuntimeDomainReapply()
            } else {
                backgroundScope.launch {
                    connectionOrchestrator.withLifecycleLock {
                        if (isCurrentService() && tunnel === activeTunnel && waitingForUnderlay()) holdForPendingDomains()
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
            scheduleRuntimeDomainReapply()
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

    private fun scheduleYoutubeRoutingUpdate(attempt: Int = 0) {
        val delayMillis = when (attempt) {
            0, 1, 2 -> 500L
            3 -> 2_000L
            4 -> 4_000L
            5 -> 8_000L
            else -> 15_000L
        }
        delayedTaskScheduler.schedule(youtubeRoutingOwner, delayMillis) {
            if (currentState == VpnConnectionState.CONNECTING || connectionOrchestrator.transitionSnapshot().active) {
                scheduleYoutubeRoutingUpdate(attempt)
                return@schedule
            }
            val owner = connectionOrchestrator.snapshot().owner ?: return@schedule
            if (currentState != VpnConnectionState.CONNECTED || currentRuntimeMode != VpnRuntimeMode.ACCOUNT) return@schedule
            backgroundScope.launch {
                connectionOrchestrator.withLifecycleLock {
                    if (!isCurrentService() || connectionOrchestrator.snapshot().owner != owner ||
                        currentState != VpnConnectionState.CONNECTED
                    ) return@withLifecycleLock
                    val settings = activeSettings ?: return@withLifecycleLock
                    val config = youtubeConnection.configFor(settings)
                    val applied = runCatching {
                        val endpoint = config?.let(VpnConfigFactory::youtubeEndpointConfig)
                        connectionOrchestrator.updateYoutubeEndpoint(endpoint.orEmpty())
                    }.getOrDefault(false)
                    if (applied) return@withLifecycleLock
                    if (attempt == 2) {
                        if (config != null) connectionOrchestrator.updateYoutubeEndpoint("")
                        SettingsRepository(this@AppVpnService).recordAppLog(
                            "vpn", level = "error", message = "youtube_endpoint_apply_failed",
                        )
                    }
                    // A renewed grant may not republish identical key material. Retry only the
                    // desired endpoint, re-reading the live grant (including expiry) on each attempt.
                    val retry = if (youtubeConnection.configFor(settings) === config) (attempt + 1).coerceAtMost(6) else 0
                    scheduleYoutubeRoutingUpdate(retry)
                }
            }
        }
    }

    private fun isActiveYoutubeConfig(config: YoutubeConnectionConfig): Boolean =
        activeSettings?.let(youtubeConnection::configFor) === config

    private suspend fun probeYoutubeConnection(config: YoutubeConnectionConfig, quic: Boolean): Boolean? {
        connectionOrchestrator.activeTransitionJob()?.let { transition ->
            if (withTimeoutOrNull(2_000) { transition.join(); true } != true) return null
        }
        val network = currentRuntimeUnderlay()?.signature ?: return null
        val owner = connectionOrchestrator.snapshot().owner ?: return null
        fun current(): Boolean = isCurrentService() && currentState == VpnConnectionState.CONNECTED &&
            connectionOrchestrator.snapshot().owner == owner && !connectionOrchestrator.transitionSnapshot().active &&
            currentRuntimeUnderlay()?.signature == network &&
            isActiveYoutubeConfig(config)
        val applied = connectionOrchestrator.withLifecycleLock {
            if (!current() || recoveryMeasurementPending()) return@withLifecycleLock false
            val updated = connectionOrchestrator.updateYoutubeEndpoint(VpnConfigFactory.youtubeEndpointConfig(config))
            if (!updated && current()) scheduleYoutubeRoutingUpdate()
            updated
        }
        if (!applied) return null
        // libbox shares a single measurement slot with main readiness and entry-route selection.
        // Never wait for that slot while holding the lifecycle lock.
        return withTimeoutOrNull(7_000L) {
            readinessMutex.withLock {
                if (!current() || recoveryMeasurementPending()) return@withLock null
                // Native timeout starts at preparation, not at measurement.run().
                val probe = connectionOrchestrator.prepareYoutubeProbe(quic) ?: return@withLock null
                try {
                    val result = EndpointProbeRunner.awaitNativeProbe(probe.measure, probe.cancel)
                    if (result.issue == VpnCoreIssue.MEASUREMENT_BUSY || !current()) null
                    else VpnReadinessPolicy.accept(result.delayMs)
                } finally { probe.cancel() }
            }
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
            if (runtimeSettingsOnly) restoreRuntimeDomainSettings(repository, previousSettings, settings)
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
        var nextReadinessCompleted = false
        val nextReadiness = try {
            val latency = if (!nextStarted) null else if (explicitRecovery != null &&
                underlyingNetworkSource.currentSnapshot()?.signature != explicitRecovery.signature) {
                // The native sockets are explicitly bound to this candidate; prove actual VPN traffic
                // and any authorized entry route without treating Android's validation as that proof.
                val exit = ruRoute?.exitNodeId ?: settings.profile.entryRouteExit()
                if (settings.profile.entryRouteExpiresAt?.let { it <= entryRouteNowMillis() } == true) null
                else confirmRecoveredUnderlay(explicitRecovery, exit).delayMs
            } else confirmRuntimeReadiness(repository, settings)
            latency.also { nextReadinessCompleted = true }
        } finally {
            if (!nextReadinessCompleted) connectionOrchestrator.stopCore()
        }
        if (!canActivate() || !connectionOrchestrator.isCurrent(generationId) || !currentCoroutineContext().isActive) {
            connectionOrchestrator.stopCore()
            return@withLifecycleLock false
        }
        if (nextStarted && VpnReadinessPolicy.accept(nextReadiness)) {
            if (!canActivate() || !connectionOrchestrator.isCurrent(generationId)) {
                connectionOrchestrator.stopCore()
                return@withLifecycleLock false
            }
            val connectedSettings = if (runtimeSettingsOnly) {
                val outcome = synchronized(publicStateLock) {
                    if (!isCurrentService()) throw CancellationException("service_owner_changed")
                    repository.updateAndReturn { persisted ->
                        VpnSettingsTransactionPolicy.acceptRuntimeDomains(
                            candidate = settings,
                            persisted = persisted,
                        ).let { it.persisted to it }
                    }
                }
                outcome.also {
                    activeSettings = outcome.runtime
                    if (outcome.requiresReapply) scheduleRuntimeDomainReapply()
                }.runtime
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

        val failedHealth = repository.recordEndpointResult(
            endpointCode = settings.profile.endpointCode,
            success = false,
            networkKind = activeEndpointNetworkKind,
        )
        recordEndpointHealthEvent(
            repository = repository,
            settings = settings,
            endpointCode = settings.profile.endpointCode,
            networkKind = activeEndpointNetworkKind,
            eventType = EndpointHealthEventType.CONNECT_FAIL,
            success = false,
            slow = false,
            health = failedHealth,
        )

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
        var previousReadinessCompleted = false
        val previousReadiness = try {
            (if (previousStarted) confirmRuntimeReadiness(repository, previousSettings) else null)
                .also { previousReadinessCompleted = true }
        } finally {
            if (!previousReadinessCompleted) connectionOrchestrator.stopCore()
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
                restoreRuntimeDomainSettings(repository, previousSettings, settings)
            } else {
                commitSettingsTransaction(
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
                endpointRating = endpointRatingSnapshot(repository, settings),
            )
            return@withLifecycleLock true
        }

        if (runtimeSettingsOnly) {
            restoreRuntimeDomainSettings(repository, previousSettings, settings)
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

    private fun buildActiveRuntimeConfig(settings: StoredSettings): String {
        // Preferences from older clients did not validate RE2 before saving.
        // Reject malformed expressions before stopping a working native core.
        val rules = settings.advancedSettings
        require(GeositeAsset.validRegexRules(rules.alwaysOnDomains + rules.bypassDomains)) { "domain_regexp_invalid" }
        val youtube = youtubeConnection.configFor(settings)
        val route = ruRoute ?: return VpnConfigFactory.build(settings.profile, settings.advancedSettings,
            GeositeAsset.readSnapshot(applicationContext), youtubeConnection = youtube)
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
        if (runtimeMode == VpnRuntimeMode.ACCOUNT) resetTransientRecovery()
        val connectedSettings = if (persistSettings) {
            val commit = commitSettingsTransaction(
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
            statsCoordinator.recordInitialLatency(connectedSettings, owner, readinessLatencyMs)
            val health = repository.recordEndpointResult(
                endpointCode = connectedSettings.profile.endpointCode,
                success = true,
                latencyMs = readinessLatencyMs,
                networkKind = activeEndpointNetworkKind,
            )
            recordEndpointHealthEvent(
                repository = repository,
                settings = connectedSettings,
                endpointCode = connectedSettings.profile.endpointCode,
                networkKind = activeEndpointNetworkKind,
                eventType = EndpointHealthEventType.CONNECT_SUCCESS,
                success = true,
                slow = false,
                health = health,
            )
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
            endpointRating = endpointRatingSnapshot(repository, connectedSettings),
        )
        if (runtimeMode == VpnRuntimeMode.ACCOUNT) {
            scheduleIncidentUpload(repository, connectedSettings)
        }
    }

    private suspend fun recordStartupTcpPrecheck(
        repository: SettingsRepository,
        selection: EndpointSelector.EndpointSelectionResult,
        settings: StoredSettings,
    ) {
        val failedCodes = selection.precheckFailedEndpointCodes
        if (failedCodes.isEmpty()) return
        if (selection.precheckShouldPenalizeFailures) {
            failedCodes.forEach { endpointCode ->
                val health = repository.recordEndpointResult(
                    endpointCode = endpointCode,
                    success = false,
                    networkKind = selection.networkKind,
                )
                recordEndpointHealthEvent(
                    repository = repository,
                    settings = settings,
                    endpointCode = endpointCode,
                    networkKind = selection.networkKind,
                    eventType = EndpointHealthEventType.STARTUP_PRECHECK_FAIL,
                    success = false,
                    slow = false,
                    health = health,
                )
            }
        } else {
            failedCodes.forEach { endpointCode ->
                recordEndpointHealthEvent(
                    repository = repository,
                    settings = settings,
                    endpointCode = endpointCode,
                    networkKind = selection.networkKind,
                    eventType = EndpointHealthEventType.STARTUP_PRECHECK_FAIL,
                    success = false,
                    slow = false,
                    health = repository.loadEndpointHealth(selection.networkKind)[endpointCode],
                )
            }
        }
        val serverLabel = VpnServiceLogContext.serverLabel(settings)
        repository.recordAppLog(
            category = "vpn",
            level = "error",
            message = VpnCoreIssue.PROXY_TCP_TIMEOUT.logMessage,
            details = "source=startup_precheck; failed_count=${failedCodes.size}; selected=${selection.endpointCode}; penalty=${selection.precheckShouldPenalizeFailures}",
            errorType = VpnCoreIssue.PROXY_TCP_TIMEOUT.logMessage,
            serverCountry = serverLabel,
            connectionSuccess = false,
            endpointRating = repository.endpointRatingSnapshot(failedCodes + selection.endpointCode, selection.networkKind),
        )
        repository.recordAppLog(
            category = "vpn",
            level = if (selection.precheckShouldPenalizeFailures) "info" else "warning",
            message = if (selection.precheckShouldPenalizeFailures) {
                "endpoint_startup_tcp_precheck_fallback"
            } else {
                "endpoint_startup_tcp_precheck_unreachable"
            },
            details = "failed_tcp=${failedCodes.joinToString(",")}; selected=${selection.endpointCode}; penalty=${selection.precheckShouldPenalizeFailures}",
            serverCountry = serverLabel,
            endpointRating = repository.endpointRatingSnapshot(failedCodes + selection.endpointCode, selection.networkKind),
        )
    }

    private suspend fun recordEndpointHealthEvent(
        repository: SettingsRepository,
        settings: StoredSettings,
        endpointCode: String,
        networkKind: EndpointRankingPolicy.NetworkKind,
        eventType: EndpointHealthEventType,
        success: Boolean,
        slow: Boolean,
        health: EndpointHealth?,
    ) {
        EndpointHealthEventReporter(repository, backendApi).recordEvent(
            settings = settings,
            event = EndpointHealthEvent(
                endpointCode = endpointCode,
                networkKind = networkKind,
                eventType = eventType,
                success = success,
                slow = slow,
                scoreBucket = EndpointHealthEvents.scoreBucket(health),
            ),
        )
    }

    private fun launchEndpointHealthHeartbeat(
        owner: RuntimeOwner,
        settings: StoredSettings,
    ): CancelableTask {
        val job = backgroundScope.launch {
            if (currentState != VpnConnectionState.CONNECTED ||
                !endpointHealthController.accepts(owner)
            ) {
                return@launch
            }
            val repository = SettingsRepository(this@AppVpnService)
            if (watchdogController.hasFreshVpnEvidence() &&
                endpointHealthController.accepts(owner)
            ) {
                EndpointHealthEventReporter(repository, backendApi).recordHeartbeatIfDue(
                    settings = settings,
                    endpointCode = settings.profile.endpointCode,
                    networkKind = activeEndpointNetworkKind,
                    health = repository.loadEndpointHealth(activeEndpointNetworkKind)[settings.profile.endpointCode],
                )
            }
        }
        return CancelableTask(job::cancel)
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
        delayedTaskScheduler.cancel(lockdownRecoveryOwner)
    }

    private fun updateWatchdogAlarm() {
        val owner = connectionOrchestrator.snapshot().owner
        if (owner == null || !isCurrentService() || currentRuntimeMode != VpnRuntimeMode.ACCOUNT ||
            !canMaintainUnderlay() || watchdogController.currentOwner() == null ||
            screenStateMonitor.isInteractive()
        ) {
            watchdogAlarm.cancel()
            return
        }
        // A lost network callback must not strand a retained TUN while Handler time is paused.
        watchdogAlarm.schedule(owner, SystemClock.elapsedRealtime() + DATA_PATH_EVIDENCE_FRESH_MS) {
            if (!isCurrentService() || connectionOrchestrator.snapshot().owner != owner ||
                currentRuntimeMode != VpnRuntimeMode.ACCOUNT || !canMaintainUnderlay() ||
                screenStateMonitor.isInteractive()
            ) return@schedule
            runDueVpnTasks()
            if (waitingForUnderlay()) networkMonitor.refresh()
            else if (currentState == VpnConnectionState.CONNECTED) watchdogController.runDue()
            updateWatchdogAlarm()
        }
    }

    private fun holdOverdueProbe(lateByMillis: Long): CancelableTask? {
        val power = getSystemService(PowerManager::class.java) ?: return null
        val interactive = power.isInteractive
        backgroundScope.launch {
            recordDiagnostic(SettingsRepository(this@AppVpnService), "watchdog_overdue",
                "late_ms=$lateByMillis; screen_on=$interactive; idle=${power.isDeviceIdleMode}")
        }
        if (interactive) return null
        val timeout = 2 * VpnProbePlanPolicy.WATCHDOG_TOTAL_TIMEOUT_MILLIS +
            ConnectedWatchdogPolicy.FAILURE_RETRY_MS + VpnProbePlanPolicy.TOTAL_TIMEOUT_MILLIS
        val lock = runCatching {
            power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Noki:VpnWatchdog").apply {
                setReferenceCounted(false)
                acquire(timeout)
            }
        }.onFailure { SafeLog.w("AppVpnService", "Could not keep the overdue VPN check awake", it) }
            .getOrNull() ?: return null
        return CancelableTask { if (lock.isHeld) lock.release() }
    }

    private fun launchWatchdogProbe(
        owner: ConnectedWatchdogPolicy.Owner,
        settings: StoredSettings,
        targets: List<VpnProbePlanPolicy.ProbeTarget>,
    ): CancelableTask? {
        val probeGeneration = connectionOrchestrator.currentGenerationId()
        val runtimeOwner = RuntimeOwner(owner.generationId, owner.coreIdentity)
        fun ownsRuntime() = isCurrentService() && connectionOrchestrator.isCurrent(probeGeneration) &&
            connectionOrchestrator.snapshot().owner == runtimeOwner &&
            tunnel?.let(System::identityHashCode) == owner.tunnelIdentity
        fun refreshUnderlay() {
            // A delayed or missing network callback must not leave the watchdog skipping every check.
            notificationHandler.post {
                if (ownsRuntime() && canMaintainUnderlay()) networkMonitor.refresh()
            }
        }
        val networkSignature = currentRuntimeUnderlay()?.signature
        if (networkSignature == null || activeUnderlyingNetworkSignature != networkSignature ||
            underlayLossRevision.get() != reboundLossRevision || waitingForUnderlay()
        ) {
            refreshUnderlay()
            return null
        }
        fun admittedSettings(): StoredSettings? {
            if (!ownsRuntime() || currentState != VpnConnectionState.CONNECTED ||
                connectionOrchestrator.transitionSnapshot().active || pendingRebind.get() != null ||
                activeSettings?.profile != settings.profile || !watchdogController.accepts(owner)
            ) return null
            return loadDesiredRuntimeSettings()?.takeIf { persisted ->
                ownsRuntime() && persisted.isAuthenticated == settings.isAuthenticated &&
                    persisted.userProfile.backendUserId == settings.userProfile.backendUserId &&
                    persisted.backendDeviceId == settings.backendDeviceId &&
                    persisted.backendDeviceKey == settings.backendDeviceKey
            }
        }
        if (admittedSettings() == null) return null
        val job = backgroundScope.launch {
            val result = try {
                readinessMutex.withLock {
                    measureReadinessInSlot(recovery = false, watchdog = true, connectedTargets = targets)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // Feed exceptions into the same confirmation path instead of stranding activeProbe.
                SafeLog.w("AppVpnService", "Watchdog readiness check failed", error)
                VpnProbeResult(null, VpnCoreIssue.fromThrowable(error))
            }
            if (!currentCoroutineContext().isActive) return@launch
            connectionOrchestrator.withLifecycleLock {
                if (!currentCoroutineContext().isActive) return@withLifecycleLock
                val desired = admittedSettings()
                if (desired == null) {
                    watchdogController.discardProbe(owner)
                    return@withLifecycleLock
                }
                // The physical network can change before its debounced callback arrives.
                val observation = underlyingNetworkSource.currentObservation()
                if (currentRuntimeUnderlay(observation)?.signature != networkSignature ||
                    underlayLossRevision.get() != reboundLossRevision
                ) {
                    watchdogController.resetNetworkEvidence()
                    refreshUnderlay()
                    return@withLifecycleLock
                }
                val latencyMs = result.delayMs
                val outcome = watchdogController.completeProbe(
                    owner, latencyMs,
                    underlayValidated = observation.availability == UnderlyingNetworkAvailability.Validated,
                    measurementBusy = result.issue == VpnCoreIssue.MEASUREMENT_BUSY,
                )
                if (outcome == WatchdogProbeOutcome.Healthy) {
                    if (liveRuntimeState().reason == "settings_unavailable") broadcastState(currentState, "")
                    if (transientRecoveryAttempt > 0) resetTransientRecovery()
                    latencyMs?.let { latency ->
                        SettingsRepository(this@AppVpnService).recordEndpointResult(
                            endpointCode = settings.profile.endpointCode,
                            success = true,
                            latencyMs = latency,
                            networkKind = activeEndpointNetworkKind,
                        )
                    }
                }
                val failure = outcome as? WatchdogProbeOutcome.Unhealthy ?: return@withLifecycleLock
                when (val action = failure.action) {
                    WatchdogAction.None -> Unit
                    WatchdogAction.WaitForUnderlay -> {
                        confirmedUnvalidatedUnderlay = null
                        waitForUnderlay()
                        refreshUnderlay()
                    }
                    WatchdogAction.Refresh -> try {
                        when {
                            tunnel?.isAvailable() != true || desired.profile != settings.profile ||
                                VpnSettingsTransactionPolicy.candidateBecameStale(settings, desired) ->
                                restartVpn(VpnPreparationStrategy.FreshOnly)
                            ruRoute != null || !ConnectedWatchdogPolicy.automaticRecoveryAllowed(settings.userProfile.serverSelectionMode) ->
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
                            repository = SettingsRepository(this@AppVpnService),
                            settings = settings,
                            reason = ConnectedWatchdogPolicy.failureReason(isLockdown = false),
                            // Releasing the TUN must not bypass the same recovery window.
                            minimumDelayMillis = watchdogController.lockdownRetryDelayMillis(),
                        )
                    }
                    is WatchdogAction.EnterLockdownFailure -> {
                        val repository = SettingsRepository(this@AppVpnService)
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
        }
        return CancelableTask(job::cancel)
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

    private fun enterTruthfulLockdownFailure(
        repository: SettingsRepository,
        reason: String,
        retryDelayMillis: Long? = watchdogController.lockdownRetryDelayMillis(),
        retryOnCandidate: StoredSettings? = null,
    ) {
        connectionOrchestrator.pauseConnectedSidecars()
        lockdownRecoveryActive = retryDelayMillis != null || retryOnCandidate != null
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
        if (retryOnCandidate != null) {
            scheduleTransientRecovery(repository, retryOnCandidate, incidentId = null, retryUnvalidated = true)
        } else if (retryDelayMillis != null) {
            scheduleAccountRecovery(
                owner = lockdownRecoveryOwner,
                delayMillis = retryDelayMillis,
                task = lockdownRecoveryTask,
            )
        }
    }

    // Let pending handover checks take the next free slot ahead of periodic measurements.
    private fun recoveryMeasurementPending(): Boolean =
        pendingRebind.get() != null || reboundEntryCheck.get() != null || wakeCheckPending.get()

    private suspend fun measureRuntimeReadiness(
        recovery: Boolean,
        fastStartup: Boolean = false,
        watchdog: Boolean = false,
        connectedTargets: List<VpnProbePlanPolicy.ProbeTarget> = VpnProbePlanPolicy.connectedTargets(recovery),
    ): Long? = readinessMutex.withLock {
        if (!recovery && !watchdog && recoveryMeasurementPending()) return@withLock null
        measureReadinessInSlot(recovery, fastStartup, watchdog, connectedTargets)
            .delayMs.takeIf(VpnReadinessPolicy::accept)
    }

    // The blocking native call can outlive its cancelled coroutine. A timeout before
    // dispatch (or a busy libbox slot) says nothing about network reachability.
    private suspend fun runTimedProbe(probe: VpnReadinessProbe, budgetMs: Long): VpnProbeResult {
        val started = AtomicBoolean()
        return try {
            withTimeoutOrNull(budgetMs) {
                EndpointProbeRunner.awaitNativeProbe(measure = {
                    started.set(true)
                    probe.measure()
                }, cancel = probe.cancel)
            } ?: VpnProbeResult(null, if (started.get()) VpnCoreIssue.PROXY_TCP_TIMEOUT else VpnCoreIssue.MEASUREMENT_BUSY)
        } finally {
            probe.cancel()
        }
    }

    private suspend fun measureReadinessInSlot(
        recovery: Boolean,
        fastStartup: Boolean = false,
        watchdog: Boolean,
        connectedTargets: List<VpnProbePlanPolicy.ProbeTarget> = VpnProbePlanPolicy.connectedTargets(recovery),
        budgetMs: Long = when {
            watchdog -> VpnProbePlanPolicy.WATCHDOG_TOTAL_TIMEOUT_MILLIS
            fastStartup -> VpnProbePlanPolicy.STARTUP_TOTAL_TIMEOUT_MILLIS
            else -> VpnProbePlanPolicy.TOTAL_TIMEOUT_MILLIS
        },
    ): VpnProbeResult {
        val repository = SettingsRepository(this)
        val checkedTunnel = tunnel
        if (watchdog && checkedTunnel?.isAvailable() != true) {
            recordDiagnostic(repository, "watchdog_probe", "issue=tun_unavailable", level = "error")
            return VpnProbeResult(null)
        }
        val startedAt = SystemClock.elapsedRealtime()
        val probe = connectionOrchestrator.prepareReadinessCandidates(connectedTargets.map { it.url }, budgetMs, watchdog)
        val result = runTimedProbe(probe, budgetMs)
        currentCoroutineContext().ensureActive()
        if (watchdog && (tunnel !== checkedTunnel || checkedTunnel?.isAvailable() != true)) {
            recordDiagnostic(repository, "watchdog_probe", "issue=tun_unavailable", level = "error")
            return VpnProbeResult(null)
        }
        recordDiagnostic(
            repository = repository,
            message = if (watchdog) "watchdog_probe" else "readiness_probe",
            details = readinessDiagnosticDetails(
                targetKey = connectedTargets.joinToString(",") { it.key },
                result = result,
                recovery = recovery,
                fallback = false,
                elapsedMs = SystemClock.elapsedRealtime() - startedAt,
            ),
            level = if (VpnReadinessPolicy.accept(result.delayMs) || result.issue == VpnCoreIssue.MEASUREMENT_BUSY) "info" else "error",
        )
        return result
    }

    private fun readinessDiagnosticDetails(
        targetKey: String,
        result: VpnProbeResult,
        recovery: Boolean,
        fallback: Boolean,
        elapsedMs: Long,
    ): String = buildString {
        append("target=").append(targetKey)
        append("; recovery=").append(recovery)
        append("; fallback=").append(fallback)
        append("; delay_ms=").append(result.delayMs ?: -1L)
        append("; elapsed_ms=").append(elapsedMs)
        append("; issue=").append(result.issue?.logMessage.orEmpty())
        append("; state=").append(currentState.name.lowercase(Locale.ROOT))
        append("; endpoint=").append(activeSettings?.profile?.endpointCode.orEmpty())
        append("; network_kind=").append(activeEndpointNetworkKind.name.lowercase(Locale.ROOT))
        append("; underlay=").append(underlyingNetworkSource.currentSnapshot()?.details.orEmpty())
    }

    private fun launchBackgroundEndpointWarmup(
        repository: SettingsRepository,
        session: BackendVpnSession,
        settings: StoredSettings,
        owner: RuntimeOwner,
    ): CancelableTask? {
        if (settings.advancedSettings.multiHop.enabled) return null
        if (settings.advancedSettings.endpointSelectionMode != EndpointSelectionMode.AUTO) return null
        val endpointCode = settings.profile.endpointCode
        val underlaySignature = connectionOrchestrator.currentUnderlaySignature() ?: return null
        val networkKind = activeEndpointNetworkKind
        val isCurrent = {
            val snapshot = connectionOrchestrator.snapshot()
            connectionOrchestrator.isCurrent(owner.generationId) && snapshot.owner == owner &&
                snapshot.state == VpnConnectionState.CONNECTED &&
                snapshot.activeSettings?.hasSameAuthSessionAs(settings) == true &&
                snapshot.activeSettings.profile.endpointCode == endpointCode &&
                snapshot.underlay?.signature == underlaySignature &&
                underlyingNetworkSource.currentSnapshot()?.signature == underlaySignature
        }
        val job = backgroundScope.launch {
            EndpointProbeRunner(this@AppVpnService, repository,
                endpointHealthReporter = EndpointHealthEventReporter(repository, backendApi),
            ).probeAutoCandidates(
                session = session,
                settings = settings,
                isCurrent = isCurrent,
                networkKind = networkKind,
            )
        }
        return CancelableTask(job::cancel)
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
        val wasBlocked = lastUnderlyingAvailability == UnderlyingNetworkAvailability.Blocked
        networkMonitor.refresh(afterWake = true)
        runDueVpnTasks()
        if (!wasBlocked && currentState == VpnConnectionState.CONNECTED) requestReboundHealthCheck()
    }

    private fun runDueVpnTasks() {
        youtubeConnection.resumeIfDue()
        delayedTaskScheduler.runDue(temporaryLeaseExpiryOwner)
        delayedTaskScheduler.runDue(entryRouteExpiryOwner)
        delayedTaskScheduler.runDue(lockdownRecoveryOwner)
        delayedTaskScheduler.runDue(transientRecoveryOwner)
        delayedTaskScheduler.runDue(underlayOutageOwner)
        delayedTaskScheduler.runDue(wifiReturn)
        delayedTaskScheduler.runDue(metadataRetryOwner)
        delayedTaskScheduler.runDue(underlayRebindOwner)
        delayedTaskScheduler.runDue(publishNetworkOwner)
        delayedTaskScheduler.runDue(tunSampleOwner)
    }

    private fun checkConnectionAfterWake() {
        if (!wakeCheckPending.get()) return
        val generation = connectionOrchestrator.currentGenerationId()
        val activeTunnel = tunnel ?: return
        val network = currentRuntimeUnderlay() ?: return
        fun admitted(): Boolean = isCurrentService() && connectionOrchestrator.isCurrent(generation) && tunnel === activeTunnel &&
            currentState == VpnConnectionState.CONNECTED && !connectionOrchestrator.transitionSnapshot().active &&
            activeUnderlyingNetworkSignature == network.signature &&
            reboundLossRevision == underlayLossRevision.get() &&
            currentRuntimeUnderlay()?.signature == network.signature
        if (!admitted() || !wakeProbeInFlight.compareAndSet(false, true)) return
        backgroundScope.launch {
            try {
                val resumed = connectionOrchestrator.withLifecycleLock {
                    if (!admitted()) false else {
                        if (!wakeCheckPending.compareAndSet(true, false)) return@withLifecycleLock false
                        connectionOrchestrator.wake()
                        if (currentRuntimeMode == VpnRuntimeMode.ACCOUNT) watchdogController.onWake()
                        else watchdogController.resetNetworkEvidence(preserveHealthyEvidence = true)
                        true
                    }
                }
                if (!resumed) return@launch
                if (currentRuntimeMode == VpnRuntimeMode.ACCOUNT) return@launch
                val owner = watchdogController.currentOwner()
                val latency = measureRuntimeReadiness(recovery = false, watchdog = true)
                connectionOrchestrator.withLifecycleLock {
                    if (!admitted() || (owner != null && !watchdogController.accepts(owner))) return@withLifecycleLock
                    if (VpnReadinessPolicy.accept(latency)) watchdogController.recordEvidence(WatchdogEvidence.VPN_PROBE)
                    // A failed HTTP target does not prove existing application sockets are broken.
                    SettingsRepository(this@AppVpnService).recordAppLog("vpn", message = "vpn_wake_probe",
                        details = "healthy=${VpnReadinessPolicy.accept(latency)}; runtime_preserved=true")
                }
            } finally {
                wakeProbeInFlight.set(false)
                checkConnectionAfterWake()
            }
        }
    }

    private fun startNetworkChangeMonitor(initialKind: EndpointRankingPolicy.NetworkKind) {
        stopNetworkChangeMonitor()
        activeEndpointNetworkKind = initialKind
        lastUnderlyingAvailability = null
        lastUnvalidatedSignature = null
        val generation = connectionOrchestrator.currentGenerationId()
        fun deliverObservation(action: () -> Unit) {
            val registration = networkMonitor.registrationEpoch ?: return
            val deliver = Runnable {
                if (isCurrentService() && registration == networkMonitor.registrationEpoch &&
                    (connectionOrchestrator.isCurrent(generation) || canMaintainUnderlay())) action()
            }
            // refresh() also runs on startup IO; admission must share STOP's main-thread order.
            if (Looper.myLooper() == notificationHandler.looper) deliver.run()
            else notificationHandler.post(deliver)
        }
        networkMonitor.start(onNetworkLost = { lost ->
            deliverObservation {
                if (canMaintainUnderlay() &&
                    connectionOrchestrator.currentUnderlay()?.network == lost) {
                    youtubeConnection.observeUnderlay(null, underlayLossRevision.incrementAndGet())
                    confirmedUnvalidatedUnderlay = null
                    lastUnvalidatedSignature = null
                    watchdogController.resetNetworkEvidence()
                    cancelReboundEntryCheck()
                }
            }
        }) { observation -> deliverObservation { handleUnderlyingNetworkObservation(observation) } }
    }

    private fun waitingForUnderlay(): Boolean = currentState == VpnConnectionState.CONNECTING &&
        connectionOrchestrator.snapshot().owner != null && tunnel != null &&
        !connectionOrchestrator.transitionSnapshot().active

    private fun canMaintainUnderlay(): Boolean = currentState == VpnConnectionState.CONNECTED || waitingForUnderlay()

    private fun currentRuntimeUnderlay(
        observation: UnderlyingNetworkObservation<UnderlyingNetworkSnapshot> = underlyingNetworkSource.currentObservation(),
    ): UnderlyingNetworkSnapshot? = observation.candidate?.takeIf {
        observation.availability == UnderlyingNetworkAvailability.Validated ||
            (observation.availability == UnderlyingNetworkAvailability.Unvalidated &&
                it.signature == confirmedUnvalidatedUnderlay && underlayLossRevision.get() == reboundLossRevision)
    }

    private fun restartRuAfterUnderlayChange(generation: Long) {
        val restart = Runnable {
            if (isCurrentService() && connectionOrchestrator.isCurrent(generation) &&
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
            pendingNetworkRecovery = {
                // FreshOnly reads the latest plan and route. Only a different account or
                // device invalidates the pending request while the network is absent.
                if (isCurrentService() && connectionOrchestrator.isCurrent(generation) &&
                    currentState == VpnConnectionState.CONNECTING &&
                    loadDesiredRuntimeSettings()?.let { sameRuntimeIdentity(authSession, it) } == true) {
                    pendingNetworkRecovery = null
                    restartRuAfterUnderlayChange(generation)
                }
            }
        }
        startNetworkChangeMonitor(selected?.kind ?: activeEndpointNetworkKind)
        // Read after registration too: a loss/replacement before onAvailable must not be missed.
        networkMonitor.refresh()
        return selected.takeIf { isCurrentService() && connectionOrchestrator.isCurrent(generation) }
    }

    private fun observeYoutubeUnderlay(underlay: UnderlyingNetworkSnapshot?) {
        youtubeConnection.observeUnderlay(underlay?.signature, underlayLossRevision.get())
    }

    private fun handleUnderlyingNetworkObservation(
        observation: UnderlyingNetworkObservation<UnderlyingNetworkSnapshot>,
    ) {
        if (currentState == VpnConnectionState.CONNECTED && currentRuntimeMode == VpnRuntimeMode.ACCOUNT) {
            activeSettings?.let(youtubeConnection::start)
        }
        // An earlier VPN probe only vouches for the current unvalidated interval.
        if (observation.availability == UnderlyingNetworkAvailability.Validated) confirmedUnvalidatedUnderlay = null
        val usableUnderlay = currentRuntimeUnderlay(observation)
        val availability = if (usableUnderlay != null) UnderlyingNetworkAvailability.Validated else observation.availability
        val previousAvailability = lastUnderlyingAvailability
        val unvalidatedSignature = observation.candidate?.signature.takeIf {
            availability == UnderlyingNetworkAvailability.Unvalidated
        }
        val pathChanged = previousAvailability != availability || lastUnvalidatedSignature != unvalidatedSignature
        lastUnderlyingAvailability = availability
        lastUnvalidatedSignature = unvalidatedSignature
        if (currentState == VpnConnectionState.FAILED && availability == UnderlyingNetworkAvailability.Unvalidated) {
            pendingNetworkRecovery?.invoke()
            return
        }
        val wifi = usableUnderlay?.takeIf {
            availability == UnderlyingNetworkAvailability.Validated &&
                it.kind == EndpointRankingPolicy.NetworkKind.WIFI &&
                currentState == VpnConnectionState.CONNECTED &&
                currentRuntimeMode == VpnRuntimeMode.ACCOUNT &&
                underlayLossRevision.get() == reboundLossRevision &&
                connectionOrchestrator.currentUnderlay()?.let { current ->
                    current.kind == EndpointRankingPolicy.NetworkKind.CELLULAR && underlyingNetworkSource.stillValidated(current)
                } == true
        }
        val remaining = wifiReturn.remainingMillis(wifi?.signature, SystemClock.elapsedRealtime())
        delayedTaskScheduler.cancel(wifiReturn)
        if (remaining > 0L) {
            delayedTaskScheduler.schedule(wifiReturn, remaining) { networkMonitor.refresh() }
            return
        }
        observeYoutubeUnderlay(observation.candidate)
        if (previousAvailability != availability && availability != UnderlyingNetworkAvailability.Validated
        ) {
            SettingsRepository(this).recordAppLog(
                category = "vpn",
                message = when (availability) {
                    UnderlyingNetworkAvailability.None -> "underlay_none"
                    UnderlyingNetworkAvailability.Blocked -> "underlay_access_blocked"
                    else -> "underlay_waiting_validation"
                },
                details = observation.candidate?.details,
                serverCountry = notificationServerLabel,
                connectionSuccess = false,
            )
        }
        if (currentState == VpnConnectionState.CONNECTING && !waitingForUnderlay() && currentRuntimeMode == VpnRuntimeMode.ACCOUNT &&
            (loadDesiredRuntimeSettings() ?: return).advancedSettings.ruRelayEnabled) {
            if (observation.availability == UnderlyingNetworkAvailability.Validated) {
                val recovery = pendingNetworkRecovery
                if (recovery != null) recovery()
                else if (observation.candidate?.signature != activeUnderlyingNetworkSignature) {
                    restartRuAfterUnderlayChange(connectionOrchestrator.currentGenerationId())
                }
            } else if (pendingNetworkRecovery == null) {
                restartRuAfterUnderlayChange(connectionOrchestrator.currentGenerationId())
            }
            return
        }
        if (usableUnderlay == null && canMaintainUnderlay()) {
            val waiting = waitingForUnderlay()
            if (availability == UnderlyingNetworkAvailability.None && previousAvailability != availability) {
                youtubeConnection.observeUnderlay(null, underlayLossRevision.incrementAndGet())
                confirmedUnvalidatedUnderlay = null
                watchdogController.resetNetworkEvidence()
            } else if (pathChanged) {
                watchdogController.resetNetworkEvidence()
            }
            if (pathChanged || observation.candidate == null) {
                cancelRebindRetry()
            }
            cancelReboundEntryCheck()
            if (waiting && availability == UnderlyingNetworkAvailability.Unvalidated) {
                observation.candidate?.let(::checkUnvalidatedUnderlay)
            } else if (!waiting && pathChanged) {
                scheduleUnderlayOutage()
            }
            return
        }
        if (usableUnderlay != null) {
            delayedTaskScheduler.cancel(underlayOutageOwner)
            nextUnvalidatedCheckAt.set(0L)
            runDueVpnTasks()
            val recovery = pendingNetworkRecovery
            if (recovery != null) {
                recovery()
                return
            }
            // The same cellular Network can regain VALIDATED with dead sockets and no onLost.
            val verifyExisting = observation.availability == UnderlyingNetworkAvailability.Validated &&
                (previousAvailability == UnderlyingNetworkAvailability.Blocked ||
                    previousAvailability == UnderlyingNetworkAvailability.Unvalidated)
            handleUnderlyingNetworkSnapshot(usableUnderlay, verifyExisting = verifyExisting)
        }
    }

    private fun scheduleUnderlayOutage() {
        val owner = connectionOrchestrator.snapshot().owner ?: return
        val grace = if (lastUnderlyingAvailability == UnderlyingNetworkAvailability.Blocked) {
            UID_BLOCKED_GRACE_MS
        } else UNDERLAY_OUTAGE_GRACE_MS
        delayedTaskScheduler.schedule(underlayOutageOwner, grace) {
            backgroundScope.launch {
                connectionOrchestrator.withLifecycleLock {
                    if (!isCurrentService() ||
                        currentState != VpnConnectionState.CONNECTED || connectionOrchestrator.snapshot().owner != owner
                    ) return@withLifecycleLock
                    val latest = underlyingNetworkSource.currentObservation()
                    if (currentRuntimeUnderlay(latest) != null) return@withLifecycleLock
                    if (connectionOrchestrator.transitionSnapshot().active) {
                        scheduleUnderlayOutage()
                        return@withLifecycleLock
                    }
                    // Losing VALIDATED alone does not invalidate existing TCP connections.
                    val candidate = latest.candidate
                    val revision = underlayLossRevision.get()
                    if (latest.availability == UnderlyingNetworkAvailability.Unvalidated &&
                        candidate != null && candidate.signature == activeUnderlyingNetworkSignature &&
                        revision == reboundLossRevision
                    ) {
                        rebindUnderlyingNetwork(candidate, revision, checkExisting = true)
                        return@withLifecycleLock
                    }
                    if (latest.availability == UnderlyingNetworkAvailability.None) {
                        youtubeConnection.observeUnderlay(null, underlayLossRevision.incrementAndGet())
                        confirmedUnvalidatedUnderlay = null
                    }
                    waitForUnderlay()
                    if (latest.availability == UnderlyingNetworkAvailability.Unvalidated) {
                        candidate?.let(::checkUnvalidatedUnderlay)
                    }
                }
            }
        }
    }

    private fun waitForUnderlay() {
        watchdogController.resetNetworkEvidence()
        broadcastState(VpnConnectionState.CONNECTING, "underlay_unavailable")
        updateWatchdogAlarm()
        startOwnedForeground(NOTIFICATION_ID, notificationFactory.createStatus("underlay_unavailable"))
    }

    private fun checkUnvalidatedUnderlay(candidate: UnderlyingNetworkSnapshot) {
        val now = SystemClock.elapsedRealtime()
        val nextCheck = nextUnvalidatedCheckAt.get()
        if (now < nextCheck || !nextUnvalidatedCheckAt.compareAndSet(nextCheck, now + UNVALIDATED_RECHECK_MS)) return
        handleUnderlyingNetworkSnapshot(candidate)
    }

    private fun handleUnderlyingNetworkSnapshot(nextUnderlyingSnapshot: UnderlyingNetworkSnapshot, verifyExisting: Boolean = false) {
        if (!canMaintainUnderlay()) return
        val previousKind = activeEndpointNetworkKind
        val nextKind = nextUnderlyingSnapshot.kind
        val previousUnderlay = connectionOrchestrator.currentUnderlay()
        val previousSignature = previousUnderlay?.signature
        val lossRevision = underlayLossRevision.get()
        // Android may repeat the same snapshot faster than the retry timer fires.
        // Keep the original deadline and failure count for this physical path.
        val pending = pendingRebind.get()
        if (pending != null && pending.signature == nextUnderlyingSnapshot.signature &&
            pending.lossRevision == lossRevision && pending.owner == connectionOrchestrator.snapshot().owner
        ) return
        val plan = VpnHandoverPolicy.plan(
            hasTunnel = tunnel != null,
            activeSignature = previousSignature.takeIf { lossRevision == reboundLossRevision },
            nextSignature = nextUnderlyingSnapshot.signature,
        )
        if (plan.action == VpnHandoverPolicy.Action.NoAction) {
            if (verifyExisting || waitingForUnderlay()) {
                rebindUnderlyingNetwork(nextUnderlyingSnapshot, lossRevision, checkExisting = true)
                return
            }
            if (previousUnderlay?.dnsSignature != nextUnderlyingSnapshot.dnsSignature ||
                previousUnderlay?.linkSignature != nextUnderlyingSnapshot.linkSignature ||
                previousUnderlay?.vpnShouldBeMetered != nextUnderlyingSnapshot.vpnShouldBeMetered) {
                refreshUnderlyingMetadata(nextUnderlyingSnapshot)
            } else {
                connectionOrchestrator.updateUnderlay(nextUnderlyingSnapshot)
            }
            checkConnectionAfterWake()
            return
        }
        activeEndpointNetworkKind = nextKind
        SettingsRepository(this).recordAppLog(
            category = "vpn",
            level = "info",
            message = "endpoint_network_changed",
            details = buildString {
                append("from=${previousKind.name.lowercase(Locale.ROOT)}; ")
                append("to=${nextKind.name.lowercase(Locale.ROOT)}")
                append("; underlying_changed=true")
                append("; vpn_metered=${nextUnderlyingSnapshot.vpnShouldBeMetered}")
                append("; underlay=${nextUnderlyingSnapshot.details}")
            },
            serverCountry = notificationServerLabel,
        )
        when (plan.action) {
            VpnHandoverPolicy.Action.NoAction -> Unit
            VpnHandoverPolicy.Action.FreshStart -> {
                if (currentRuntimeMode == VpnRuntimeMode.AUTH_TEMP) {
                    restartTemporaryVpn()
                } else {
                    startVpn(
                        strategy = plan.strategy,
                    )
                }
            }
            VpnHandoverPolicy.Action.RebindNetwork -> {
                // Authorization has no periodic connected watchdog; verify the new transport before accepting it.
                rebindUnderlyingNetwork(nextUnderlyingSnapshot, lossRevision,
                    checkExisting = currentRuntimeMode == VpnRuntimeMode.AUTH_TEMP)
            }
        }
    }

    private fun applyUnderlyingMetadata(next: UnderlyingNetworkSnapshot): Boolean {
        val previous = connectionOrchestrator.currentUnderlay() ?: return false
        if (previous.signature != next.signature) return false
        val metadataChanged = previous.linkSignature != next.linkSignature ||
            previous.vpnShouldBeMetered != next.vpnShouldBeMetered
        return (!metadataChanged || connectionOrchestrator.refreshNetworkMetadata(next)) &&
            (previous.dnsSignature == next.dnsSignature || connectionOrchestrator.invalidateDns())
    }

    private fun retryUnderlyingMetadata(next: UnderlyingNetworkSnapshot, attempt: Int) {
        if (attempt >= 3) return
        val owner = connectionOrchestrator.snapshot().owner
        delayedTaskScheduler.schedule(metadataRetryOwner, REBIND_RETRY_MS shl attempt) {
            if (isCurrentService() && connectionOrchestrator.snapshot().owner == owner) {
                refreshUnderlyingMetadata(next, attempt + 1)
            }
        }
    }

    private fun refreshUnderlyingMetadata(next: UnderlyingNetworkSnapshot, attempt: Int = 0) {
        val owner = connectionOrchestrator.snapshot().owner
        val revision = underlayLossRevision.get()
        backgroundScope.launch {
            connectionOrchestrator.withLifecycleLock {
                val latest = currentRuntimeUnderlay()
                if (currentState != VpnConnectionState.CONNECTED ||
                    !isCurrentService() || connectionOrchestrator.snapshot().owner != owner ||
                    activeUnderlyingNetworkSignature != next.signature || revision != underlayLossRevision.get() ||
                    latest == null || latest.signature != next.signature || latest.dnsSignature != next.dnsSignature ||
                    latest.linkSignature != next.linkSignature || latest.vpnShouldBeMetered != next.vpnShouldBeMetered
                ) return@withLifecycleLock
                val previous = connectionOrchestrator.currentUnderlay() ?: return@withLifecycleLock
                val linksChanged = previous.linkSignature != next.linkSignature
                val metadataChanged = linksChanged || previous.vpnShouldBeMetered != next.vpnShouldBeMetered
                if (!applyUnderlyingMetadata(next)) {
                    retryUnderlyingMetadata(next, attempt)
                    return@withLifecycleLock
                }
                delayedTaskScheduler.cancel(metadataRetryOwner)
                connectionOrchestrator.updateUnderlay(next)
                if (metadataChanged) publishUnderlyingNetwork(owner, next)
                // DHCP/RAs can modify routes on the same interface. Confirm a broken path, rather
                // than close existing connections simply because an address or route appeared.
                if (linksChanged) {
                    if (currentRuntimeMode == VpnRuntimeMode.AUTH_TEMP) {
                        rebindUnderlyingNetwork(next, revision, checkExisting = true)
                    } else requestReboundHealthCheck()
                }
            }
        }
    }

    // Renewal can replace the credential object without changing the route under repair.
    private fun currentRouteMatches(expected: ActiveRuRoute?): Boolean {
        val current = ruRoute ?: return expected == null
        return expected != null && current.sameTransportAs(expected) &&
            current.credential.expiresAtEpochMillis > System.currentTimeMillis()
    }

    private fun cancelRebindRetry() {
        pendingRebind.set(null)
        delayedTaskScheduler.cancel(underlayRebindOwner)
    }

    private fun rebindUnderlyingNetwork(
        next: UnderlyingNetworkSnapshot, lossRevision: Long, attempt: Int = 0, checkExisting: Boolean = false,
        retry: RebindRetry? = null, alreadyBound: Boolean = false,
    ) {
        val owner = connectionOrchestrator.snapshot().owner
        val activeTunnel = tunnel ?: return
        val activeRuRoute = ruRoute
        val mode = currentRuntimeMode
        val recovering = waitingForUnderlay()
        fun candidate(): UnderlyingNetworkSnapshot? = if (recovering || checkExisting) underlyingNetworkSource.currentObservation().let {
            it.candidate.takeIf { _ -> it.availability != UnderlyingNetworkAvailability.Blocked }
        } else currentRuntimeUnderlay()
        fun admitted(): Boolean = isCurrentService() &&
            connectionOrchestrator.snapshot().owner == owner &&
            connectionOrchestrator.transitionSnapshot().operation != VpnConnectionOperation.STOP &&
            connectionOrchestrator.transitionSnapshot().operation != VpnConnectionOperation.RESTART &&
            tunnel === activeTunnel && currentRuntimeMode == mode && currentRouteMatches(activeRuRoute) &&
            (if (recovering) waitingForUnderlay() else currentState == VpnConnectionState.CONNECTED ||
                checkExisting && waitingForUnderlay()) &&
            underlayLossRevision.get() == lossRevision &&
            candidate()?.signature == next.signature
        fun defer(delayMs: Long, nextAttempt: Int?, bound: Boolean = false) {
            val ticket = RebindRetry(owner, next.signature, lossRevision)
            pendingRebind.set(ticket)
            delayedTaskScheduler.schedule(underlayRebindOwner, delayMs) {
                if (pendingRebind.get() !== ticket) return@schedule
                if (!admitted()) {
                    if (pendingRebind.compareAndSet(ticket, null) && isCurrentService() && canMaintainUnderlay()) {
                        networkMonitor.refresh()
                    }
                } else if (nextAttempt != null) {
                    rebindUnderlyingNetwork(next, lossRevision, nextAttempt, checkExisting, ticket, bound)
                } else if (connectionOrchestrator.transitionSnapshot().active) {
                    defer(REBIND_RETRY_MS, nextAttempt = null)
                } else {
                    reconnectAfterUnderlayFailure()
                    val transition = connectionOrchestrator.activeTransitionJob()
                    if (transition == null) pendingRebind.compareAndSet(ticket, null)
                    else transition.invokeOnCompletion { pendingRebind.compareAndSet(ticket, null) }
                }
            }
        }
        backgroundScope.launch {
            connectionOrchestrator.withLifecycleLock {
                if (retry != null && !pendingRebind.compareAndSet(retry, null)) return@withLifecycleLock
                if (!admitted() || (!checkExisting && activeUnderlyingNetworkSignature == next.signature &&
                        reboundLossRevision == lossRevision)) return@withLifecycleLock
                if (retry == null) {
                    if (pendingRebind.get() == RebindRetry(owner, next.signature, lossRevision)) return@withLifecycleLock
                    cancelRebindRetry()
                    if (!checkExisting) {
                        cancelReboundEntryCheck()
                        watchdogController.resetNetworkEvidence()
                    }
                }
                if (holdForPendingDomains()) return@withLifecycleLock
                val exit = activeRuRoute?.exitNodeId ?: activeSettings?.profile?.entryRouteExit()
                val checkCurrentPath = checkExisting && activeUnderlyingNetworkSignature == next.signature &&
                    reboundLossRevision == lossRevision
                var metadataApplied = true
                val existing = if (checkCurrentPath) {
                    connectionOrchestrator.wake()
                    metadataApplied = applyUnderlyingMetadata(next)
                    confirmRecoveredUnderlay(next, exit, EXISTING_PATH_CHECK_MS)
                } else null
                if (!admitted()) return@withLifecycleLock
                if (existing?.issue == VpnCoreIssue.MEASUREMENT_BUSY) {
                    defer(REBIND_RETRY_MS, attempt)
                    return@withLifecycleLock
                }
                val existingReady = VpnReadinessPolicy.accept(existing?.delayMs)
                // A rebind closes live application sockets. Confirm a failure on the same path first.
                if (checkCurrentPath && !existingReady && attempt == 0) {
                    defer(ConnectedWatchdogPolicy.FAILURE_RETRY_MS, nextAttempt = 1)
                    return@withLifecycleLock
                }
                val ready = existingReady || run {
                    // The native binding can change even on failure. Only a committed rebind
                    // may make the previous signature eligible for NoAction again.
                    reboundLossRevision = null
                    val bound = alreadyBound || connectionOrchestrator.rebindNetwork(next)
                    if (bound && (recovering || checkExisting)) {
                        val confirmation = confirmRecoveredUnderlay(next, exit)
                        if (confirmation.issue == VpnCoreIssue.MEASUREMENT_BUSY && admitted()) {
                            defer(REBIND_RETRY_MS, attempt, bound = true)
                            return@withLifecycleLock
                        }
                        VpnReadinessPolicy.accept(confirmation.delayMs)
                    } else bound
                }
                if (!admitted()) {
                    if (!existingReady) notificationHandler.post {
                        if (isCurrentService() && connectionOrchestrator.snapshot().owner == owner &&
                            tunnel === activeTunnel && canMaintainUnderlay() && reboundLossRevision == null
                        ) networkMonitor.refresh()
                    }
                    return@withLifecycleLock
                }
                if (ready) {
                    if (holdForPendingDomains()) return@withLifecycleLock
                    // A healthy data path does not prove DNS/metadata was installed.
                    // Keep the last committed snapshot until the native retry succeeds.
                    if (!existingReady || metadataApplied) {
                        delayedTaskScheduler.cancel(metadataRetryOwner)
                        connectionOrchestrator.updateUnderlay(next)
                        publishUnderlyingNetwork(owner, next)
                    } else retryUnderlyingMetadata(next, 0)
                    activeEndpointNetworkKind = next.kind
                    reboundLossRevision = lossRevision
                    cancelRebindRetry()
                    if (recovering || checkExisting) {
                        confirmedUnvalidatedUnderlay = next.signature.takeIf {
                            underlyingNetworkSource.currentSnapshot()?.signature != it
                        }
                        wakeCheckPending.set(false)
                        watchdogController.recordEvidence(WatchdogEvidence.VPN_PROBE)
                        if (transientRecoveryAttempt > 0) resetTransientRecovery()
                        if (recovering) {
                            broadcastState(VpnConnectionState.CONNECTED)
                            updateWatchdogAlarm()
                            startOwnedForeground(NOTIFICATION_ID, createActiveNotification())
                        }
                    } else if (exit != null) confirmReboundEntryRoute(exit, ::admitted)
                    else requestReboundHealthCheck()
                    if (!existingReady && mode == VpnRuntimeMode.ACCOUNT) checkReboundTraffic(next.signature, lossRevision)
                    youtubeConnection.onNetworkRebound()
                    SettingsRepository(this@AppVpnService).recordAppLog("vpn",
                        message = when {
                            existingReady -> "underlay_access_resumed"
                            activeRuRoute != null -> "ru_wireguard_underlay_rebound"
                            else -> "underlay_rebound"
                        },
                        details = "tun_preserved=true; runtime_preserved=true")
                } else if (candidate()?.signature == next.signature) {
                    // A candidate with INTERNET but no VALIDATED capability can still carry the VPN.
                    // Count its unsuccessful probes too; never loop forever on the same core/endpoint.
                    val validated = currentRuntimeUnderlay()?.signature == next.signature
                    if (!validated && !recovering) waitForUnderlay()
                    if (attempt < 2) defer(if (validated) REBIND_RETRY_MS else UNVALIDATED_RECHECK_MS, attempt + 1)
                    else defer(0L, nextAttempt = null)
                }
            }
        }
    }

    // Called with the lifecycle lock held. Do not wait on stats/YouTube here.
    private suspend fun withRecoveryMeasurement(check: suspend () -> VpnProbeResult): VpnProbeResult {
        if (!readinessMutex.tryLock()) return VpnProbeResult(null, VpnCoreIssue.MEASUREMENT_BUSY)
        try {
            return check()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            SafeLog.w("AppVpnService", "Underlay verification failed", error)
            return VpnProbeResult(null, VpnCoreIssue.fromThrowable(error))
        } finally {
            readinessMutex.unlock()
        }
    }

    private suspend fun confirmRecoveredUnderlay(
        next: UnderlyingNetworkSnapshot,
        exit: String?,
        budgetMs: Long = VpnProbePlanPolicy.WATCHDOG_TOTAL_TIMEOUT_MILLIS,
    ): VpnProbeResult = withRecoveryMeasurement {
        if (exit != null) {
            val repository = SettingsRepository(this)
            val proof = checkReboundRouteInSlot(repository, exit)
            if (proof.issue == VpnCoreIssue.MEASUREMENT_BUSY) return@withRecoveryMeasurement proof
            if (!VpnReadinessPolicy.accept(proof.delayMs)) {
                recordDiagnostic(repository, "underlay_entry_route_check",
                    "issue=${proof.issue?.logMessage ?: "entry_route_not_confirmed"}", level = "warn")
                return@withRecoveryMeasurement proof
            }
            val observation = underlyingNetworkSource.currentObservation()
            if (observation.availability == UnderlyingNetworkAvailability.Blocked ||
                observation.candidate?.signature != next.signature) return@withRecoveryMeasurement VpnProbeResult(null)
        }
        measureReadinessInSlot(recovery = false, watchdog = true, budgetMs = budgetMs)
    }

    private suspend fun checkReboundRouteInSlot(repository: SettingsRepository, exit: String): VpnProbeResult {
        // A healthy relay may need 3 s for the acknowledgement, separately from the external probe.
        val probe = connectionOrchestrator.prepareEntryRoute(exit, repository.nextEntryRouteGeneration(), false)
        val budget = if (ruRoute != null) VpnProbePlanPolicy.ENTRY_ROUTE_RECHECK_TIMEOUT_MILLIS
            else VpnProbePlanPolicy.DIRECT_HANDOVER_ACK_MS
        return runTimedProbe(probe, budget)
    }

    private fun requestReboundHealthCheck() {
        wakeCheckPending.set(true)
        checkConnectionAfterWake()
    }

    private fun confirmReboundEntryRoute(exit: String, admitted: () -> Boolean) {
        // Keep ownership during the retry gap. Release the lifecycle lock between
        // checks so STOP and a newer network can supersede this generation.
        val check = backgroundScope.launch(start = CoroutineStart.LAZY) {
            val repository = SettingsRepository(this@AppVpnService)
            var failures = 0
            var onlyTimeouts = true
            while (isActive) {
                val proof = connectionOrchestrator.withLifecycleLock {
                    if (!admitted()) return@withLifecycleLock null
                    withRecoveryMeasurement { checkReboundRouteInSlot(repository, exit) }
                } ?: return@launch
                if (!admitted()) return@launch
                if (VpnReadinessPolicy.accept(proof.delayMs)) {
                    requestReboundHealthCheck()
                    return@launch
                }
                if (proof.issue != VpnCoreIssue.MEASUREMENT_BUSY) {
                    failures++
                    onlyTimeouts = onlyTimeouts && proof.issue == VpnCoreIssue.PROXY_TCP_TIMEOUT
                    repository.recordAppLog("vpn", message = "entry_route_recheck_failed",
                        details = "attempt=$failures; issue=${proof.issue?.name.orEmpty()}")
                    if (failures >= 2) {
                        notificationHandler.post {
                            if (admitted()) reconnectAfterUnderlayFailure(routeTimedOut = onlyTimeouts)
                        }
                        return@launch
                    }
                }
                delay(VpnProbePlanPolicy.HANDOVER_RETRY_MS)
            }
        }
        reboundEntryCheck.getAndSet(check)?.cancel()
        check.invokeOnCompletion { reboundEntryCheck.compareAndSet(check, null) }
        check.start()
    }

    private fun checkReboundTraffic(network: String, revision: Long) {
        val owner = connectionOrchestrator.snapshot().owner ?: return
        val started = SystemClock.elapsedRealtime()
        delayedTaskScheduler.schedule(tunSampleOwner, VpnProbePlanPolicy.TUN_SAMPLE_MS) {
            backgroundScope.launch {
                connectionOrchestrator.withLifecycleLock {
                    val elapsed = SystemClock.elapsedRealtime() - started
                    if (!isCurrentService() || currentState != VpnConnectionState.CONNECTED ||
                        connectionOrchestrator.snapshot().owner != owner || connectionOrchestrator.transitionSnapshot().active ||
                        revision != underlayLossRevision.get() || currentRuntimeUnderlay()?.signature != network ||
                        activeUnderlyingNetworkSignature != network || elapsed > 30_000L
                    ) return@withLifecycleLock
                    // No traffic is normal on a locked phone. Several silent destinations
                    // warrant a fresh watchdog check, never a blind disconnect.
                    val state = connectionOrchestrator.tunResponseState(elapsed)
                    recordDiagnostic(SettingsRepository(this@AppVpnService), "handover_tun",
                        "window_ms=$elapsed; tcp=" + when {
                            state > 0 -> "reply"
                            state < 0 -> "unanswered"
                            else -> "unknown"
                        })
                    if (state < 0 && !recoveryMeasurementPending()) requestReboundHealthCheck()
                }
            }
        }
    }

    private fun cancelReboundEntryCheck() {
        delayedTaskScheduler.cancel(tunSampleOwner)
        reboundEntryCheck.getAndSet(null)?.cancel()
    }

    private fun recoveryCandidate(): UnderlyingNetworkSnapshot? = underlyingNetworkSource.currentObservation().let {
        it.candidate.takeIf { _ -> it.availability == UnderlyingNetworkAvailability.Validated ||
            it.availability == UnderlyingNetworkAvailability.Unvalidated }
    }

    private fun requireRecoveryNetwork(expected: UnderlyingNetworkSnapshot): android.net.Network {
        val selected = recoveryCandidate()
        check(selected?.signature == expected.signature) { "underlay_interface_changed" }
        return checkNotNull(selected?.network) { "underlay_unavailable" }
    }

    private fun reconnectAfterUnderlayFailure(routeTimedOut: Boolean = false) {
        if (connectionOrchestrator.transitionSnapshot().active) return
        val active = connectionOrchestrator.snapshot()
        val settings = active.activeSettings
        val activeTunnel = tunnel?.takeIf { it.isAvailable() }
        val route = ruRoute
        val underlay = recoveryCandidate() ?: return
        val revision = underlayLossRevision.get()
        val initiallyValidated = underlyingNetworkSource.currentSnapshot()?.signature == underlay.signature
        val repository = SettingsRepository(this)
        if (currentRuntimeMode == VpnRuntimeMode.AUTH_TEMP) {
            if (initiallyValidated) restartTemporaryVpn()
            else launchConnectionTransition(repository) { generationId ->
                connectionOrchestrator.withLifecycleLock {
                    if (!isCurrentService() || !connectionOrchestrator.isCurrent(generationId) ||
                        connectionOrchestrator.snapshot().owner != active.owner || currentRuntimeMode != VpnRuntimeMode.AUTH_TEMP ||
                        underlayLossRevision.get() != revision || recoveryCandidate()?.signature != underlay.signature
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
                    if (!isCurrentService() || !connectionOrchestrator.isCurrent(generationId) ||
                        connectionOrchestrator.snapshot().owner != active.owner || currentRuntimeMode != VpnRuntimeMode.ACCOUNT ||
                        underlayLossRevision.get() != revision || recoveryCandidate()?.signature != underlay.signature
                    ) return@withLifecycleLock
                    failClosedAfterReplacementFailure(repository, settingsStore.load(), "underlay_recovery_exhausted")
                }
            }
            return
        }
        fun canReplace(): Boolean = isCurrentService() && tunnel === activeTunnel &&
            runtimeAccountUnchanged(settings, settingsStore.load()) && currentRouteMatches(route) &&
            underlayLossRevision.get() == revision && recoveryCandidate()?.signature == underlay.signature
        launchConnectionTransition(repository) { generationId ->
            if (connectionOrchestrator.snapshot().owner != active.owner || !canReplace()) return@launchConnectionTransition
            // The same direct route already failed two independent checks. Ask
            // for a fresh selection while the old TUN still captures traffic.
            if (routeTimedOut && initiallyValidated && route == null && !settings.advancedSettings.ruRelayEnabled) {
                if (restoreOnCandidate(repository, settings, underlay, generationId, revision, excludeFailedNode = true)) {
                    return@launchConnectionTransition
                }
                if (!connectionOrchestrator.isCurrent(generationId) || !isCurrentService()) return@launchConnectionTransition
                if (!canReplace() || connectionOrchestrator.snapshot().owner != active.owner) {
                    if (underlayLossRevision.get() == revision && recoveryCandidate()?.signature == underlay.signature &&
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
            if (restored || !connectionOrchestrator.isCurrent(generationId) || !isCurrentService()) return@launchConnectionTransition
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
                if (!connectionOrchestrator.isCurrent(generationId) || !isCurrentService() ||
                    connectionOrchestrator.snapshot().owner?.let { it != active.owner } == true
                ) return@withLifecycleLock
                failClosedAfterReplacementFailure(repository, settingsStore.load(), "underlay_recovery_exhausted")
            }
        }
    }

    // FAILED may outlive Android's probe even when the carrier can reach our API.
    // One fresh, bound attempt per backoff. RU enrollment still requires VALIDATED.
    private fun retryFailedUnderlay(settings: StoredSettings, underlay: UnderlyingNetworkSnapshot) {
        val revision = underlayLossRevision.get()
        val repository = SettingsRepository(this)
        launchConnectionTransition(repository) { generationId ->
            if (restoreOnCandidate(repository, settings, underlay, generationId, revision, excludeFailedNode = false)) {
                return@launchConnectionTransition
            }
            connectionOrchestrator.withLifecycleLock {
                if (!isCurrentService() || !connectionOrchestrator.isCurrent(generationId) ||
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
        fun admitted() = isCurrentService() && connectionOrchestrator.isCurrent(generationId) &&
            currentRuntimeMode == VpnRuntimeMode.ACCOUNT && !settings.advancedSettings.ruRelayEnabled &&
            ruRoute == null && underlay.network != null && underlayLossRevision.get() == revision &&
            recoveryCandidate()?.signature == underlay.signature && runtimeAccountUnchanged(settings, settingsStore.load())
        if (!admitted()) return false
        val excluded = if (excludeFailedNode && !settings.advancedSettings.multiHop.enabled &&
            settings.userProfile.serverSelectionMode != com.noki.vpn.data.ServerSelectionMode.SERVER
        ) settings.endpointOptions.firstOrNull { it.code == settings.profile.endpointCode }?.nodeId else null
        val selection = VpnSessionSelection(countryCode = settings.userProfile.selectedCountryCode,
            excludedNodeIds = setOfNotNull(excluded?.takeIf(String::isNotBlank)))
        recoveryPreparationUnderlay.set(underlay)
        val outcome = try {
            connectionPreparer.prepare(VpnPreparationStrategy.FreshOnly, sessionSelection = selection)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            VpnConnectionPreparer.Outcome.Failure(error)
        } finally {
            recoveryPreparationUnderlay.compareAndSet(underlay, null)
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
                existing.allowedPackages == requested.allowedPackages &&
                existing.disallowedPackages == requested.disallowedPackages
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

    private fun stopNetworkChangeMonitor() {
        networkMonitor.stop()
        wifiReturn.remainingMillis(null, SystemClock.elapsedRealtime())
        delayedTaskScheduler.cancel(wifiReturn)
        delayedTaskScheduler.cancel(metadataRetryOwner)
        cancelRebindRetry()
        delayedTaskScheduler.cancel(underlayOutageOwner)
        nextUnvalidatedCheckAt.set(0L)
        lastUnderlyingAvailability = null
    }

    private fun isTerminalAccessDenial(reason: String?): Boolean =
        reason == "client_update_required" || reason == "traffic_limit"

    private fun prepareFailureReason(error: Throwable): String {
        return when {
            error is PinnedServerUnavailableException -> PinnedServerUnavailableException.CODE
            error is BackendException && error.statusCode == 426 &&
                error.message == "client_update_required" -> "client_update_required"
            error.message == "entry_route_unavailable" -> "entry_route_unavailable"
            error is BackendException && error.statusCode in 400..499 && !BackendRetryPolicy.isTransient(error) &&
                error.message.contains("traffic", ignoreCase = true) -> "traffic_limit"
            error is BackendException && error.message.contains("device", ignoreCase = true) -> "device_limit"
            error.message?.contains("auth", ignoreCase = true) == true -> "auth_required"
            else -> "profile_prepare_error"
        }
    }

    private fun incidentDetails(incidentId: String?, details: String?): String? =
        when {
            incidentId.isNullOrBlank() -> details
            details.isNullOrBlank() -> "incident_id=$incidentId"
            else -> "incident_id=$incidentId; $details"
        }

    private fun failStart(
        repository: SettingsRepository,
        reason: String,
        error: Throwable? = null,
        category: String = "vpn",
        endpointRating: String? = null,
        retryBlockedTunnel: Boolean = true,
    ) {
        youtubeConnection.stop()
        delayedTaskScheduler.cancel(youtubeRoutingOwner)
        ruRoute = null
        cancelDelayedVpnCallbacks()
        stopNetworkChangeMonitor()
        recordDiagnostic(
            repository = repository,
            message = "connection_failed",
            details = buildString {
                append("reason=").append(reason)
                append("; error=").append(error?.javaClass?.name.orEmpty())
                append(":").append(error?.message.orEmpty())
                append("; runtime_mode=").append(currentRuntimeMode.name.lowercase(Locale.ROOT))
                append("; state=").append(currentState.name.lowercase(Locale.ROOT))
                append("; endpoint=").append(activeSettings?.profile?.endpointCode.orEmpty())
                append("; network_kind=").append(activeEndpointNetworkKind.name.lowercase(Locale.ROOT))
                append("; underlay=").append(underlyingNetworkSource.currentSnapshot()?.details.orEmpty())
            },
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
            fun ownsFailure() = isCurrentService() && connectionOrchestrator.isCurrent(failedGeneration) &&
                currentRuntimeMode == VpnRuntimeMode.AUTH_TEMP && currentState == VpnConnectionState.FAILED
            destroyCleanupScope.launch {
                val pending = try {
                    temporaryVpnCoordinator.stageStoredLeaseForRevoke(::ownsFailure)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (stageError: Exception) {
                    repository.recordAppLog(
                        category = "vpn",
                        level = "error",
                        message = "temporary_vpn_revoke_stage_failed",
                        details = stageError.message,
                        errorType = "temporary_vpn_revoke_stage_failed",
                    )
                    null
                }
                notificationHandler.post {
                    if (!ownsFailure()) return@post
                    stopOwnedForeground(STOP_FOREGROUND_REMOVE)
                    stopOwnedService(lastServiceStartId.takeIf { it > 0 })
                }
                if (pending != null) {
                    try {
                        temporaryVpnCoordinator.retryPendingRevoke()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        Unit
                    }
                }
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
        delayedTaskScheduler.cancel(youtubeRoutingOwner)
        ruRoute = null
        val isLockdown = tunnel?.isAvailable() == true && shouldBlockDirectTraffic()
        val retryUnvalidated = reason == "underlay_recovery_exhausted" && !settings.advancedSettings.ruRelayEnabled
        when (ConnectedWatchdogPolicy.exhaustedRecoveryDecision(isLockdown)) {
            ConnectedWatchdogPolicy.ExhaustedRecoveryDecision.ReportLockdownBlockedAndRetry -> {
                connectionOrchestrator.stopCore()
                if (retryUnvalidated) {
                    enterTruthfulLockdownFailure(repository, reason, retryDelayMillis = null, retryOnCandidate = settings)
                } else enterTruthfulLockdownFailure(repository, reason)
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
                    endpointRating = endpointRatingSnapshot(repository, settings),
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

    private fun revokeTemporaryLeaseWithoutStoppingAccount(startId: Int) {
        backgroundScope.launch {
            try {
                temporaryVpnCoordinator.revokeStoredLease()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                Unit
            }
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
                if (!isCurrentService() || !connectionOrchestrator.isCurrent(generationId)) return@withLifecycleLock
                val entryForRelease = repository.ruEntryForStop()
                failStart(repository, "traffic_limit", retryBlockedTunnel = false)
                if (tunnel == null) publishIfCurrentService { repository.setVpnRunRequested(false) }
                if (entryForRelease != null) {
                    try {
                        repository.stageRuEntryReleaseAfterStop(entryForRelease)
                        PendingRuWireGuardRevokeWorker.enqueue(applicationContext)
                    } catch (error: Exception) {
                        // Failed lease cleanup must not start a new transport after access was denied.
                        SafeLog.w(TAG, "Cannot queue RU entry release after traffic limit", error)
                    }
                }
            }
        }
    }

    private fun stopVpn(
        startId: Int,
        revokeTemporaryLease: Boolean = currentRuntimeMode == VpnRuntimeMode.AUTH_TEMP,
        releaseRuEntry: Boolean = true,
    ) {
        val repository = SettingsRepository(this)
        val stoppedRuntimeMode = currentRuntimeMode
        publishIfCurrentService { repository.setVpnRunRequested(false) }
        repository.recordAppLog("vpn", message = "service_disconnect")
        pendingStartOptions = null
        cancelDelayedVpnCallbacks()
        connectionOrchestrator.launchTransition(
            scope = backgroundScope,
            operation = VpnConnectionOperation.STOP,
            awaitPrevious = true,
            onOwnedCompletion = { generationId ->
                if (releaseRuEntry && repository.loadPendingRuEntryReleases().isNotEmpty()) {
                    PendingRuWireGuardRevokeWorker.enqueue(applicationContext)
                }
                if (revokeTemporaryLease) {
                    backgroundScope.launch { temporaryVpnCoordinator.retryPendingRevoke() }
                }
                notificationHandler.post {
                    // START/STOP delivery and pending consumption share the main
                    // thread. A newer command or destroy invalidates this cleanup.
                    if (!connectionOrchestrator.isCurrent(generationId)) return@post
                    val pending = pendingStartOptions.also { pendingStartOptions = null }
                    if (pending != null) {
                        if (pending.runtimeMode == VpnRuntimeMode.AUTH_TEMP) {
                            startTemporaryVpn()
                        } else {
                            startVpn(
                                strategy = pending.strategy,
                            )
                        }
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
                if (releaseRuEntry) repository.stageRuEntryReleaseAfterStop(entryForRelease)
            }
            if (revokeTemporaryLease) {
                temporaryVpnCoordinator.stageStoredLeaseForRevoke()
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
        youtubeConnection.stop()
        delayedTaskScheduler.cancel(youtubeRoutingOwner)
        ruRoute = null
        cancelDelayedVpnCallbacks()
        stopNetworkChangeMonitor()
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
        restartVpn(strategy = VpnPreparationStrategy.FreshWithCachedFallback,)
    }

    private fun reconnectFailedClosedVpn(allowCachedFallback: Boolean) {
        if ((loadDesiredRuntimeSettings() ?: return).advancedSettings.ruRelayEnabled) {
            restartVpn(VpnPreparationStrategy.FreshOnly)
            return
        }
        val activeTunnel = tunnel
        if (activeTunnel?.isAvailable() != true || currentState != VpnConnectionState.FAILED) {
            restartVpn(strategy = if (allowCachedFallback) VpnPreparationStrategy.CachedFirst else VpnPreparationStrategy.CachedFirstWithoutFallback,)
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
            ) ?: return@launchConnectionTransition
            val rules = installedPackageRules(prepared.candidateSettings)
            val settings = normalizeInstalledPackages(prepared.candidateSettings, rules)
            if (!connectionOrchestrator.isCurrent(generationId) || tunnel !== activeTunnel ||
                currentState != VpnConnectionState.FAILED) return@launchConnectionTransition
            // Android fixes application routing when the TUN is established.
            val retained = activeTunnel.routingRules
            if (rules !is AppVpnRoutingRules.Ready || retained == null ||
                retained.allowedPackages != rules.allowedPackages || retained.disallowedPackages != rules.disallowedPackages
            ) {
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

        val config = VpnConfigFactory.build(
            settings.profile,
            settings.advancedSettings,
            GeositeAsset.readSnapshot(applicationContext),
            youtubeConnection = youtubeConnection.configFor(settings),
        )
        val started = connectionOrchestrator.startCore(config)
        var readinessCompleted = false
        val readinessLatencyMs = try {
            (if (started) confirmRuntimeReadiness(repository, settings) else null)
                .also { readinessCompleted = true }
        } finally {
            if (!readinessCompleted) connectionOrchestrator.stopCore()
        }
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

        val failedHealth = repository.recordEndpointResult(
            endpointCode = settings.profile.endpointCode,
            success = false,
            networkKind = activeEndpointNetworkKind,
        )
        recordEndpointHealthEvent(
            repository = repository,
            settings = settings,
            endpointCode = settings.profile.endpointCode,
            networkKind = activeEndpointNetworkKind,
            eventType = EndpointHealthEventType.CONNECT_FAIL,
            success = false,
            slow = false,
            health = failedHealth,
        )
        if (ConnectedWatchdogPolicy.retryFailureDecision(
                isLockdown = isActiveLockdownRecovery(),
            ) == ConnectedWatchdogPolicy.RetryFailureDecision.KeepTruthfulFailedAndReschedule
        ) {
            connectionOrchestrator.stopCore()
            enterTruthfulLockdownFailure(
                repository,
                failureReason,
            )
            return@withLifecycleLock
        }
        failClosedAfterReplacementFailure(
            repository = repository,
            settings = settings,
            reason = failureReason,
        )
    }

    private fun restartVpn(
        strategy: VpnPreparationStrategy,
    ) {
        val repository = SettingsRepository(this)
        pendingStartOptions = null
        connectionOrchestrator.launchTransition(
            scope = backgroundScope,
            operation = VpnConnectionOperation.RESTART,
            awaitPrevious = true,
            onError = { generationId, error ->
                handleTransitionException(repository, generationId, error)
            },
        ) { generationId ->
            connectionOrchestrator.withLifecycleLock {
                val previousRu = ruRoute?.credential
                val previousSettings = activeSettings ?: repository.load()
                val endedRuEntry = previousRu?.let { credential ->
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
                    repository.stageRuEntryReleaseAfterStop(endedRuEntry)
                    if (repository.loadPendingRuEntryReleases().isNotEmpty()) {
                        PendingRuWireGuardRevokeWorker.enqueue(applicationContext)
                    }
                }
            }
            if (!connectionOrchestrator.isCurrent(generationId) || !currentCoroutineContext().isActive) {
                return@launchTransition
            }
            announceConnecting()
            repository.recordAppLog("vpn", message = "service_restart_start")
            performFreshStart(
                repository = repository,
                strategy = strategy,
                generationId = generationId,
            )
        }
    }

    private fun restartTemporaryVpn() {
        val repository = SettingsRepository(this)
        pendingStartOptions = null
        connectionOrchestrator.launchTransition(
            scope = backgroundScope,
            operation = VpnConnectionOperation.RESTART,
            awaitPrevious = true,
            onError = { generationId, error ->
                handleTransitionException(repository, generationId, error)
            },
        ) { generationId ->
            connectionOrchestrator.withLifecycleLock {
                releaseVpnResources(
                    repository = repository,
                    finalState = null,
                    stopService = false,
                    removeForeground = false,
                )
            }
            if (!connectionOrchestrator.isCurrent(generationId) || !currentCoroutineContext().isActive) {
                return@launchTransition
            }
            announceConnecting(VpnRuntimeMode.AUTH_TEMP)
            repository.recordAppLog("vpn", message = "temporary_vpn_restart_start")
            performTemporaryStart(repository, generationId)
        }
    }

    private fun createActiveNotification(): Notification {
        return notificationFactory.createActive(notificationServerLabel)
    }

    private fun runtimeServerLabel(settings: StoredSettings): String =
        if (ruRoute != null) notificationServerLabel else VpnServiceLogContext.serverLabel(settings)

    private fun updateActiveNotification() {
        if (currentState != VpnConnectionState.CONNECTED) return
        if (connectionOrchestrator.nokiNvCarrier() != liveRuntimeState().nokiNvCarrier) broadcastState(currentState)
        publishIfCurrentService { notificationFactory.updateActive(notificationServerLabel) }
    }

    private fun startNotificationTicker() {
        notificationController.start()
    }

    private fun stopNotificationTicker() {
        notificationController.stop()
    }

    private fun pollAppNotifications(): CancelableTask? {
        if (currentState != VpnConnectionState.CONNECTED || currentRuntimeMode != VpnRuntimeMode.ACCOUNT) return null
        val job = backgroundScope.launch {
            val repository = SettingsRepository(this@AppVpnService)
            val generation = repository.appLogGeneration()
            try {
                checkEntryRouteAuthorization()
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

    // Publishing the upstream to Android is separate from binding the core sockets.
    // A framework rejection must not trigger another destructive rebind.
    private fun publishUnderlyingNetwork(owner: RuntimeOwner?, snapshot: UnderlyingNetworkSnapshot?, attempt: Int = 0) {
        delayedTaskScheduler.cancel(publishNetworkOwner)
        val network = snapshot?.network ?: return
        if (runCatching { setUnderlyingNetworks(arrayOf(network)) }.getOrDefault(false)) return
        if (attempt >= 2) {
            recordDiagnostic(SettingsRepository(this), "underlay_publish_failed", "attempts=${attempt + 1}", level = "warn")
            return
        }
        delayedTaskScheduler.schedule(publishNetworkOwner, REBIND_RETRY_MS) {
            backgroundScope.launch {
                connectionOrchestrator.withLifecycleLock {
                    if (isCurrentService() && connectionOrchestrator.snapshot().owner == owner &&
                        canMaintainUnderlay() && activeUnderlyingNetworkSignature == snapshot.signature &&
                        currentRuntimeUnderlay()?.signature == snapshot.signature
                    ) publishUnderlyingNetwork(owner, snapshot, attempt + 1)
                }
            }
        }
    }

    private fun startConnectedSidecars(owner: RuntimeOwner, settings: StoredSettings) {
        reboundLossRevision = underlayLossRevision.get()
        // Activation follows a successful readiness probe. Preserve that evidence for the same
        // current unvalidated network; a later loss or different candidate still invalidates it.
        val observation = underlyingNetworkSource.currentObservation()
        confirmedUnvalidatedUnderlay = connectionOrchestrator.currentUnderlaySignature()?.takeIf {
            observation.availability == UnderlyingNetworkAvailability.Unvalidated && observation.candidate?.signature == it
        }
        nextRuEntryRenewalAt = 0L
        publishUnderlyingNetwork(owner, connectionOrchestrator.currentUnderlay())
        if (currentRuntimeMode == VpnRuntimeMode.AUTH_TEMP) {
            startNotificationTicker()
            startNetworkChangeMonitor(activeEndpointNetworkKind)
            scheduleTemporaryLeaseExpiry()
            return
        }
        scheduleEntryRouteExpiry(owner, settings)
        val repository = SettingsRepository(this)
        observeYoutubeUnderlay(connectionOrchestrator.currentUnderlay())
        youtubeConnection.start(settings)
        statsCoordinator.start(settings, owner, checkNotNull(tunnel))
        publishIfCurrentService {
            DeviceTrafficMonitor.stop()
            DeviceTrafficMonitor.start(sessionId = checkNotNull(connectedAtMillis))
        }
        startNotificationTicker()
        if (settings.advancedSettings.ruRelayEnabled && networkMonitor.isStarted) networkMonitor.refresh()
        else {
            startNetworkChangeMonitor(activeEndpointNetworkKind)
            if (settings.advancedSettings.ruRelayEnabled) networkMonitor.refresh()
        }
        if (ruRoute != null) {
            startConnectedWatchdog(settings, owner)
            return
        }
        endpointHealthController.start(owner, settings)
        startConnectedWatchdog(settings, owner)
        warmupController.start(owner) { session ->
            launchBackgroundEndpointWarmup(
                repository = repository,
                session = session,
                settings = settings,
                owner = owner,
            )
        }
    }

    private fun scheduleEntryRouteExpiry(owner: RuntimeOwner, settings: StoredSettings) {
        val route = ruRoute
        val credential = route?.credential
        val expiresAt = credential?.expiresAtEpochMillis ?: settings.profile.entryRouteExpiresAt ?: return
        val expiresIn = (expiresAt - entryRouteNowMillis()).coerceAtLeast(0L)
        val renewable = credential?.leaseGeneration != null && credential.publicKeyId != null
        val elapsedNow = SystemClock.elapsedRealtime()
        val delayMillis = if (renewable) {
            val retryIn = nextRuEntryRenewalAt - elapsedNow
            minOf(expiresIn, maxOf(0L, expiresIn - RU_ENTRY_RENEW_BEFORE_MS, retryIn))
        } else expiresIn
        fun checkAuthorization(fromAlarm: Boolean) {
            backgroundScope.launch {
                if (isCurrentService() && connectionOrchestrator.snapshot().owner == owner && ruRoute === route) {
                    checkEntryRouteAuthorization(fromAlarm)
                }
            }
        }
        delayedTaskScheduler.schedule(entryRouteExpiryOwner, delayMillis) { checkAuthorization(fromAlarm = false) }
        val earlyRenewalDelay = expiresIn - RU_ENTRY_RENEW_WAKEUP_BEFORE_MS
        if (credential != null && renewable && earlyRenewalDelay > 0) {
            ruEntryRenewalAlarm.schedule(owner to credential, elapsedNow + earlyRenewalDelay) {
                checkAuthorization(fromAlarm = true)
            }
        } else {
            ruEntryRenewalAlarm.cancel()
        }
    }

    private fun cancelEntryRouteExpiry() {
        delayedTaskScheduler.cancel(entryRouteExpiryOwner)
        ruEntryRenewalAlarm.cancel()
    }

    private suspend fun checkEntryRouteAuthorization(fromAlarm: Boolean = false) {
        if (!canMaintainUnderlay() || currentRuntimeMode != VpnRuntimeMode.ACCOUNT || tunnel == null) return
        val active = connectionOrchestrator.snapshot()
        val settings = active.activeSettings ?: return
        val session = ruRoute
        if (session != null) {
            val expiresIn = session.credential.expiresAtEpochMillis - entryRouteNowMillis()
            if (expiresIn <= 0L) {
                endRuAuthorization(session, active.owner)
                return
            }
            try {
                val latest = settingsStore.load()
                val renewBefore = if (fromAlarm) RU_ENTRY_RENEW_WAKEUP_BEFORE_MS else RU_ENTRY_RENEW_BEFORE_MS
                if (!latest.advancedSettings.ruRelayEnabled || !runtimeAccountUnchanged(settings, latest)) {
                    endRuAuthorization(session, active.owner)
                } else if (active.owner != null && expiresIn <= renewBefore &&
                    session.credential.publicKeyId != null && session.credential.leaseGeneration != null
                ) renewRuAuthorization(session, active.owner, settings)
            } catch (_: SettingsUnavailableException) {
                // A failed early renewal must not consume the lease's hard expiry timer.
                connectionOrchestrator.withLifecycleLock {
                    if (isCurrentService() && ruRoute === session && active.owner != null &&
                        connectionOrchestrator.snapshot().owner == active.owner && canMaintainUnderlay()
                    ) {
                        nextRuEntryRenewalAt = SystemClock.elapsedRealtime() + RU_ENTRY_RENEW_RETRY_MS
                        scheduleEntryRouteExpiry(active.owner, settings)
                    }
                }
            }
            return
        }
        if (settings.profile.entryRouteExpiresAt?.let { it <= entryRouteNowMillis() } == true) {
            notificationHandler.post {
                if (isCurrentService() && connectionOrchestrator.snapshot().owner == active.owner &&
                    currentState == VpnConnectionState.CONNECTED && ruRoute == null &&
                    !connectionOrchestrator.transitionSnapshot().active
                ) restartVpn(VpnPreparationStrategy.FreshOnly)
            }
        }
    }

    private suspend fun renewRuAuthorization(session: ActiveRuRoute, owner: RuntimeOwner, settings: StoredSettings) {
        fun admitted(): Boolean = isCurrentService() && ruRoute === session && canMaintainUnderlay() &&
            connectionOrchestrator.snapshot().owner == owner &&
            !connectionOrchestrator.transitionSnapshot().active &&
            runtimeAccountUnchanged(settings, settingsStore.load())
        val network = connectionOrchestrator.withLifecycleLock {
            val now = SystemClock.elapsedRealtime()
            if (!admitted() || now < nextRuEntryRenewalAt) return@withLifecycleLock null
            nextRuEntryRenewalAt = now + RU_ENTRY_RENEW_RETRY_MS
            scheduleEntryRouteExpiry(owner, settings)
            currentRuntimeUnderlay()
        } ?: return
        val physical = network.network ?: return
        val repository = SettingsRepository(this)
        val api = backendApi.onNetwork(physical)
        val coordinator = RuWireGuardConnectionCoordinator(applicationContext, repository, api)
        val renewed = try {
            withTimeoutOrNull(30_000L) {
                val latest = settingsStore.load()
                if (!runtimeAccountUnchanged(settings, latest)) return@withTimeoutOrNull null
                try {
                    coordinator.renew(latest, session.credential)
                } catch (unauthorized: BackendException) {
                    if (unauthorized.statusCode != 401) throw unauthorized
                    val token = AuthTokenRefresher(repository, api,
                        onRevocationPending = { PendingLogoutRevocationWorker.enqueue(applicationContext) },
                    ).refreshStoredTokens() ?: throw unauthorized
                    val refreshed = settingsStore.load()
                    if (!runtimeAccountUnchanged(settings, refreshed) || refreshed.backendAccessToken != token.accessToken) {
                        return@withTimeoutOrNull null
                    }
                    coordinator.renew(refreshed, session.credential)
                }
            } ?: return
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            connectionOrchestrator.withLifecycleLock {
                if (admitted() && isRuAuthorizationRefusal(error)) {
                    val reason = prepareFailureReason(error).takeIf(::isTerminalAccessDenial)
                        ?: "ru_wireguard_authorization_revoked"
                    failStart(repository, reason, error, retryBlockedTunnel = false)
                }
            }
            return
        }
        connectionOrchestrator.withLifecycleLock {
            // The grant belongs to the active peer, independent of the physical
            // network used for the HTTP exchange. Keep its exact release identity.
            if (!admitted()) return@withLifecycleLock
            if (renewed.expiresAtEpochMillis <= entryRouteNowMillis()) {
                failStart(repository, "ru_wireguard_authorization_revoked", retryBlockedTunnel = false)
                return@withLifecycleLock
            }
            repository.updateRenewedRuEntry(settings.userProfile.backendUserId, settings.backendDeviceId, session.credential, renewed)
            val renewedRoute = session.copy(credential = renewed)
            ruRoute = renewedRoute
            scheduleEntryRouteExpiry(owner, settings)
            if (!renewedRoute.sameTransportAs(session)) {
                notificationHandler.post {
                    if (isCurrentService() && ruRoute === renewedRoute && connectionOrchestrator.snapshot().owner == owner &&
                        !connectionOrchestrator.transitionSnapshot().active
                    ) restartVpn(VpnPreparationStrategy.FreshOnly)
                }
            }
        }
    }

    private suspend fun confirmRuntimeReadiness(repository: SettingsRepository, settings: StoredSettings, fastStartup: Boolean = false): Long? {
        if (settings.advancedSettings.ruRelayEnabled) {
            val route = ruRoute ?: return null
            return probeRuRoute(repository, route.exitNodeId, route.credential.expiresAtEpochMillis,
                enrollment = false, deadline = null)?.delayMs
        }
        val exit = settings.profile.entryRouteExit()
        if (settings.profile.entryRouteExpiresAt?.let { it <= entryRouteNowMillis() } == true) return null
        return if (exit == null) measureRuntimeReadiness(recovery = true, fastStartup = fastStartup)
            else selectEntryRoute(repository, exit)
    }

    private suspend fun probeRuRoute(
        repository: SettingsRepository, exitNodeId: String, expiresAt: Long, enrollment: Boolean, deadline: Long?,
        hasStandby: Boolean = false,
    ): VpnProbeResult? {
        val network = currentRuntimeUnderlay()?.signature ?: return null
        fun valid() = expiresAt > entryRouteNowMillis() && currentRuntimeUnderlay()?.signature == network
        if (!valid()) return null
        val ackStarted = SystemClock.elapsedRealtime()
        val ack = probeEntryRoute(repository, exitNodeId, enrollment, deadline, hasStandby)
        val ackAt = SystemClock.elapsedRealtime()
        if (deadline != null) recordDiagnostic(repository, "ru_route_ack",
            "elapsed_ms=${ackAt - ackStarted} accepted=${VpnReadinessPolicy.accept(ack?.delayMs)} " +
                "standby=$hasStandby issue=${ack?.issue?.logMessage.orEmpty()}")
        if (!VpnReadinessPolicy.accept(ack?.delayMs)) return ack
        // The gateway can acknowledge the route before the exit has received the new authorization.
        // Retry only the external check, keeping the same route generation and startup deadline.
        val remaining = deadline?.minus(SystemClock.elapsedRealtime()) ?: VpnProbePlanPolicy.WATCHDOG_TOTAL_TIMEOUT_MILLIS
        return withTimeoutOrNull(remaining) {
            var failedChecks = 0
            while (valid()) {
                val latency = measureRuntimeReadiness(recovery = true, fastStartup = true)
                if (!valid()) return@withTimeoutOrNull null
                if (latency != null) return@withTimeoutOrNull VpnProbeResult(latency)
                if (!enrollment) break
                val wait = VpnProbePlanPolicy.exitRetryDelayMs(++failedChecks, SystemClock.elapsedRealtime() - ackAt)
                    ?: break
                delay(wait)
            }
            null
        }
    }

    private suspend fun selectEntryRoute(repository: SettingsRepository, exitNodeId: String?, enrollment: Boolean = false,
                                        deadline: Long? = null): Long? =
        probeEntryRoute(repository, exitNodeId, enrollment, deadline)?.delayMs

    private suspend fun probeEntryRoute(repository: SettingsRepository, exitNodeId: String?, enrollment: Boolean,
                                        deadline: Long? = null, hasStandby: Boolean = false): VpnProbeResult? = if (deadline != null) {
        withTimeoutOrNull((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(1L)) {
            probeEntryRoute(repository, exitNodeId, enrollment, hasStandby = hasStandby)
        }
    } else readinessMutex.withLock {
        if (exitNodeId == null) return@withLock null
        val network = currentRuntimeUnderlay()?.signature ?: return@withLock null
        val probe = connectionOrchestrator.prepareEntryRoute(exitNodeId, repository.nextEntryRouteGeneration(), enrollment)
        val result = if (hasStandby) runTimedProbe(probe, VpnProbePlanPolicy.FIRST_RELAY_ACK_MILLIS)
        else try {
            EndpointProbeRunner.awaitNativeProbe(probe.measure, probe.cancel)
        } finally {
            probe.cancel()
        }
        result.takeIf { currentRuntimeUnderlay()?.signature == network }
    }

    private fun sameRuntimeIdentity(baseline: StoredSettings, latest: StoredSettings): Boolean =
        latest.isAuthenticated && baseline.isAuthenticated &&
            latest.userProfile.backendUserId == baseline.userProfile.backendUserId &&
            latest.backendDeviceId == baseline.backendDeviceId && latest.backendDeviceKey == baseline.backendDeviceKey

    private fun runtimeAccountUnchanged(baseline: StoredSettings, latest: StoredSettings): Boolean =
        sameRuntimeIdentity(baseline, latest) && !VpnSettingsTransactionPolicy.candidateBecameStale(baseline, latest)

    private fun isRuAuthorizationRefusal(error: Throwable): Boolean = when (error) {
        is BackendException -> error.statusCode in setOf(401, 402, 403, 426)
        is com.noki.vpn.data.AuthRefreshRejectedException -> true
        else -> error.message == "auth_required"
    }

    private suspend fun endRuAuthorization(session: ActiveRuRoute, owner: RuntimeOwner?) {
        connectionOrchestrator.withLifecycleLock {
            if (!isCurrentService() || ruRoute !== session || connectionOrchestrator.snapshot().owner != owner ||
                !canMaintainUnderlay() ||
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
        delayedTaskScheduler.cancel(publishNetworkOwner)
        delayedTaskScheduler.cancel(temporaryLeaseExpiryOwner)
        cancelEntryRouteExpiry()
        cancelReboundEntryCheck()
        if (currentRuntimeMode == VpnRuntimeMode.AUTH_TEMP) {
            stopNetworkChangeMonitor()
            stopNotificationTicker()
            return
        }
        if (!statsCoordinator.acceptsStop(owner)) return
        statsCoordinator.stop(owner)
        stopNetworkChangeMonitor()
        endpointHealthController.stop(owner)
        stopConnectedWatchdog()
        stopNotificationTicker()
        publishIfCurrentService { DeviceTrafficMonitor.stop() }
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
                    publishIfCurrentService { startService(stopIntent(this)) }
                }
            },
        )
    }

    private fun endpointRatingSnapshot(
        repository: SettingsRepository,
        settings: StoredSettings,
    ): String {
        val codes = settings.endpointOptions.map { it.code }.ifEmpty { listOf(settings.profile.endpointCode) }
        return repository.endpointRatingSnapshot(codes, activeEndpointNetworkKind)
    }

    private fun createNotification(
        title: String,
        text: String,
        showActions: Boolean,
    ): Notification = notificationFactory.create(title, text, showActions)

    private fun broadcastCurrentState() {
        if (tunnel == null && currentState == VpnConnectionState.DISCONNECTED &&
            transientRecoveryAttempt == 0 &&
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
        val carrier = connectionOrchestrator.nokiNvCarrier()
        publishIfCurrentService {
            updateLiveRuntimeState(publicState, publicConnectedAtMillis, currentRuntimeMode,
                null, latencyMs, carrier, reason, publicState == VpnConnectionState.FAILED && tunPresent,
                tunPresent = tunPresent)
            val intent = Intent(ACTION_STATE_CHANGED)
                .setPackage(packageName)
                .putExtra(EXTRA_PUBLICATION_REVISION, liveRuntimeState().revision)
                .putExtra(EXTRA_STATE, publicState.name)
                .putExtra(EXTRA_REASON, reason.orEmpty())
                .putExtra(EXTRA_CONNECTED_AT, publicConnectedAtMillis ?: 0L)
                .putExtra(EXTRA_RUNTIME_MODE, currentRuntimeMode.name)
                .putExtra(EXTRA_NOKINV_CARRIER, liveRuntimeState().nokiNvCarrier)
                .putExtra(EXTRA_TUN_PRESENT, liveRuntimeState().tunPresent)
                .putExtra(EXTRA_BLOCKING_TUNNEL, liveRuntimeState().blockingTunnel)
            latencyLocationCode?.takeIf { it.isNotBlank() }?.let { code ->
                intent.putExtra(EXTRA_LATENCY_LOCATION_CODE, code)
            }
            liveRuntimeState().latencyMs?.let { value ->
                intent.putExtra(EXTRA_LATENCY_MS, value)
            }
            sendBroadcast(
                intent,
            )
            NokiQuickSettingsTileService.requestTileRefresh(this)
        }
    }

    private fun isCurrentService(): Boolean = publicStateSequence.get() == publicStateOwner

    private fun publishIfCurrentService(action: () -> Unit) {
        synchronized(publicStateLock) { if (isCurrentService()) action() }
    }

    private fun clearPublishedRuntimeState(repository: SettingsRepository) =
        publishIfCurrentService { repository.clearVpnRuntimeState() }

    private fun startOwnedForeground(id: Int, notification: Notification) =
        publishIfCurrentService { startForeground(id, notification) }

    private fun stopOwnedForeground(flags: Int) = publishIfCurrentService { stopForeground(flags) }

    private fun stopOwnedService(startId: Int? = null) = publishIfCurrentService {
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
        private val publicStateLock = Any()
        private val publicStateSequence = AtomicLong()
        private const val TAG = "NokiVpnService"
        private const val ACTION_START = "com.noki.vpn.START"
        private const val ACTION_START_TEMPORARY = "com.noki.vpn.START_TEMPORARY"
        private const val ACTION_STOP = "com.noki.vpn.STOP"
        private const val ACTION_TRAFFIC_LIMIT = "com.noki.vpn.TRAFFIC_LIMIT"
        private const val EXTRA_LIMIT_ACCOUNT = "limit_account"
        private const val EXTRA_RELEASE_RU_ENTRY = "release_ru_entry"
        private const val ACTION_STOP_AND_REVOKE_TEMPORARY =
            "com.noki.vpn.STOP_AND_REVOKE_AUTH_TEMP"
        private const val ACTION_RESTART = "com.noki.vpn.RESTART"
        private const val ACTION_QUERY_STATE = "com.noki.vpn.QUERY_STATE"
        private const val EXTRA_REFRESH_LATENCY = "refresh_latency"
        private const val ACTION_APPLY_SETTINGS = "com.noki.vpn.APPLY_SETTINGS"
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
        private const val EXTRA_REFRESH_SESSION = "refresh_session"
        private const val NOTIFICATION_ID = 1001
        private const val NOTIFICATION_SPEED_UPDATE_INTERVAL_MS = 1_000L
        private const val DATA_PATH_EVIDENCE_FRESH_MS = 5 * 60_000L
        private const val APP_NOTIFICATION_POLL_INTERVAL_MS = 60_000L
        private const val STARTUP_TCP_PRECHECK_TIMEOUT_MS = 800
        private const val BACKGROUND_ENDPOINT_WARMUP_DELAY_MS = 18_000L
        private const val NETWORK_CHANGE_DEBOUNCE_MS = 250L
        private const val UNDERLAY_OUTAGE_GRACE_MS = 2_000L
        private const val UID_BLOCKED_GRACE_MS = 30_000L
        private const val UNVALIDATED_RECHECK_MS = 5_000L
        private const val RU_ENTRY_RENEW_WAKEUP_BEFORE_MS = 90 * 60_000L
        private const val RU_ENTRY_RENEW_BEFORE_MS = 30 * 60_000L
        private const val RU_ENTRY_RENEW_RETRY_MS = 5 * 60_000L
        private const val EXISTING_PATH_CHECK_MS = 2_000L
        private const val REBIND_RETRY_MS = 1_000L
        private const val RUNTIME_SETTINGS_RETRY_DELAY_MS = 500L
        private const val FRESH_SESSION_RETRY_COUNT = 2
        private const val FRESH_SESSION_DEADLINE_MS = 20_000L
        @Volatile
        private var liveRuntimeState = LiveRuntimeState(
            VpnConnectionState.DISCONNECTED,
            null,
            VpnRuntimeMode.ACCOUNT,
        )

        fun liveRuntimeState(): LiveRuntimeState = liveRuntimeState

        private fun updateLiveRuntimeState(
            state: VpnConnectionState,
            connectedAtMillis: Long?,
            runtimeMode: VpnRuntimeMode = VpnRuntimeMode.ACCOUNT,
            ruSessionId: String? = null,
            latencyMs: Int? = null,
            nokiNvCarrier: String = "",
            reason: String? = null,
            blockingTunnel: Boolean = false,
            tunPresent: Boolean = false,
        ) {
            val previous = liveRuntimeState
            liveRuntimeState = LiveRuntimeState(
                revision = previous.revision + 1,
                state = state,
                connectedAtMillis = connectedAtMillis.takeIf { state == VpnConnectionState.CONNECTED },
                runtimeMode = runtimeMode,
                ruSessionId = ruSessionId.takeIf { state == VpnConnectionState.CONNECTED },
                nokiNvCarrier = nokiNvCarrier.takeIf { state == VpnConnectionState.CONNECTED }.orEmpty(),
                reason = (reason ?: previous.reason.takeIf { previous.state == state })?.takeIf(String::isNotEmpty),
                blockingTunnel = blockingTunnel,
                tunPresent = tunPresent,
                latencyMs = if (state == VpnConnectionState.CONNECTED) {
                    latencyMs?.takeIf { it > 0 } ?: previous.latencyMs.takeIf {
                        previous.state == state && previous.connectedAtMillis == connectedAtMillis &&
                            previous.runtimeMode == runtimeMode && previous.ruSessionId == ruSessionId
                    }
                } else null,
            )
        }

        fun startIntent(
            context: Context,
            refreshSession: Boolean = false,
        ): Intent = Intent(context, AppVpnService::class.java).apply {
            action = ACTION_START
            putExtra(EXTRA_REFRESH_SESSION, refreshSession)
        }

        fun temporaryStartIntent(context: Context): Intent = Intent(context, AppVpnService::class.java).apply {
            action = ACTION_START_TEMPORARY
        }

        fun stopIntent(context: Context): Intent = Intent(context, AppVpnService::class.java).apply {
            action = ACTION_STOP
        }

        fun trafficLimitIntent(context: Context, accountId: String): Intent =
            Intent(context, AppVpnService::class.java).apply {
                action = ACTION_TRAFFIC_LIMIT
                putExtra(EXTRA_LIMIT_ACCOUNT, accountId)
            }

        fun stopAndRevokeTemporaryIntent(context: Context): Intent =
            Intent(context, AppVpnService::class.java).apply {
                action = ACTION_STOP_AND_REVOKE_TEMPORARY
            }

        fun restartIntent(context: Context): Intent = Intent(context, AppVpnService::class.java).apply {
            action = ACTION_RESTART
        }

        fun queryStateIntent(context: Context, refreshLatency: Boolean = false): Intent = Intent(context, AppVpnService::class.java).apply {
            action = ACTION_QUERY_STATE
            putExtra(EXTRA_REFRESH_LATENCY, refreshLatency)
        }

        fun applySettingsIntent(context: Context): Intent = Intent(context, AppVpnService::class.java).apply {
            action = ACTION_APPLY_SETTINGS
        }
    }
}

private class VpnWakeupAlarm<Key : Any>(private val context: Context, private val purpose: String) {
    private data class Registration<Key>(
        val key: Key,
        val operation: PendingIntent,
        val receiver: BroadcastReceiver,
    )

    private var registration: Registration<Key>? = null

    @Synchronized
    fun schedule(key: Key, triggerAt: Long, onDue: () -> Unit) {
        if (registration?.key == key) return
        cancel()
        val manager = context.getSystemService(AlarmManager::class.java) ?: return
        val action = "${context.packageName}.$purpose.${UUID.randomUUID()}"
        val operation = PendingIntent.getBroadcast(
            context, 0, Intent(action).setPackage(context.packageName), PendingIntent.FLAG_IMMUTABLE,
        )
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != action) return
                synchronized(this@VpnWakeupAlarm) {
                    if (registration?.receiver !== this) return
                    cancel()
                }
                onDue()
            }
        }
        runCatching {
            ContextCompat.registerReceiver(context, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
            registration = Registration(key, operation, receiver)
            manager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, operation)
        }.onFailure { error ->
            cancel()
            operation.cancel()
            SafeLog.w("AppVpnService", "Could not schedule VPN alarm $purpose", error)
        }
    }

    @Synchronized
    fun cancel() {
        val active = registration ?: return
        registration = null
        runCatching { context.getSystemService(AlarmManager::class.java)?.cancel(active.operation) }
        active.operation.cancel()
        runCatching { context.unregisterReceiver(active.receiver) }
    }
}
