package com.noki.vpn.vpn

import android.content.Context
import android.net.Network
import android.os.SystemClock
import com.noki.vpn.data.AdvancedSettings
import com.noki.vpn.data.AndroidDeviceInfo
import com.noki.vpn.data.AtomicStoredSettingsStore
import com.noki.vpn.data.AuthTokenRefresher
import com.noki.vpn.data.BackendApiClient
import com.noki.vpn.data.BackendException
import com.noki.vpn.data.BackendRetryPolicy
import com.noki.vpn.data.DeviceIdentity
import com.noki.vpn.data.EndpointGroupPolicy
import com.noki.vpn.data.EndpointRankingPolicy
import com.noki.vpn.data.EndpointSelectionMode
import com.noki.vpn.data.EndpointSelector
import com.noki.vpn.data.PendingLogoutRevocationWorker
import com.noki.vpn.data.PinnedServerUnavailableException
import com.noki.vpn.data.RuntimeProfilePolicy
import com.noki.vpn.data.ServerSelectionMode
import com.noki.vpn.data.SettingsRepository
import com.noki.vpn.data.StoredSettings
import com.noki.vpn.data.TemporaryVpnSessionCoordinator
import com.noki.vpn.data.VpnProfileValidator
import com.noki.vpn.data.VpnProtocol
import com.noki.vpn.data.VpnSessionSelection
import com.noki.vpn.data.VpnStartCoordinator
import java.net.SocketTimeoutException
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

enum class VpnPreparationStrategy(val forceRefreshSession: Boolean, val allowCachedFallback: Boolean) {
    CachedFirst(false, true),
    CachedFirstWithoutFallback(false, false),
    FreshOnly(true, false),
    FreshWithCachedFallback(true, true),
}

internal data class PreparedVpnSession(
    val preparationBaseline: StoredSettings,
    val candidateSettings: StoredSettings,
    val selectedNetworkKind: EndpointRankingPolicy.NetworkKind,
    val pendingWarmupSession: VpnStartCoordinator.Result?,
)

private data class TokenRefreshResult(val token: String?)

internal class VpnConnectionPreparer(
    private val store: AtomicStoredSettingsStore,
    private val currentNetworkKind: () -> EndpointRankingPolicy.NetworkKind,
    private val resolveStart: suspend (
        String,
        StoredSettings,
        Boolean,
        VpnSessionSelection,
    ) -> VpnStartCoordinator.StartDecision,
    private val refreshAccessToken: suspend () -> String?,
    private val retryCount: Int = 2,
    private val deadlineMillis: Long = 20_000L,
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val retryJitter: (Long) -> Long = { base ->
        val spread = (base / 4L).coerceAtLeast(1L)
        base - Random.nextLong(0L, spread + 1L)
    },
    private val onRetry: (Int, Throwable) -> Unit = { _, _ -> },
    private val onCachedFallback: (Throwable) -> Unit = {},
) {
    companion object {
        fun temporary(
            context: Context,
            repository: SettingsRepository,
            api: BackendApiClient,
        ) = TemporaryVpnSessionCoordinator(
            store = repository,
            api = api,
            publicKeyProvider = DeviceIdentity::publicKeyBase64,
            deviceKeyProvider = { DeviceIdentity.stableDeviceKey(context) },
            deviceNameProvider = AndroidDeviceInfo::deviceName,
            platformProvider = { "android" },
            challengeSigner = DeviceIdentity::signChallenge,
            profileSelector = { session ->
                EndpointSelector.profileForSession(
                    context = context,
                    session = session,
                    settings = AdvancedSettings(),
                    directOnly = false,
                )
            },
        )

        fun android(
            context: Context,
            repository: SettingsRepository,
            api: BackendApiClient,
            recovery: UnderlyingNetworkSnapshot?,
            requireNetwork: (UnderlyingNetworkSnapshot) -> Network,
            currentNetworkKind: () -> EndpointRankingPolicy.NetworkKind,
        ): VpnConnectionPreparer {
            // Resolve and validate the same physical network again on every retry, including auth.
            val boundNetwork = recovery?.let { expected -> { requireNetwork(expected) } }
            val coordinator = VpnStartCoordinator(
                context = context,
                repository = repository,
                backendApi = api,
                startupTcpPrecheckTimeoutMs = 800,
                recoveryNetwork = boundNetwork,
                recoveryNetworkKind = recovery?.kind,
                onDiagnostic = { details ->
                    repository.recordAppLog("vpn", message = "profile_prepare_diagnostic", details = details)
                },
            )
            return VpnConnectionPreparer(
                store = repository,
                currentNetworkKind = { recovery?.kind ?: currentNetworkKind() },
                resolveStart = { token, settings, fallback, selection ->
                    coordinator.resolveStart(token, settings, emptyList(), fallback, selection)
                },
                refreshAccessToken = {
                    try {
                        AuthTokenRefresher(
                            repository,
                            boundNetwork?.invoke()?.let(api::onNetwork) ?: api,
                            onRevocationPending = { PendingLogoutRevocationWorker.enqueue(context) },
                        ).refreshStoredTokens()?.accessToken
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                },
                nowMillis = SystemClock::elapsedRealtime,
            )
        }
    }

    sealed interface Outcome {
        data class Success(val session: PreparedVpnSession) : Outcome

        data class Failure(val error: Throwable) : Outcome
    }

    suspend fun prepareForStartup(
        repository: SettingsRepository,
        strategy: VpnPreparationStrategy,
        sessionSelection: VpnSessionSelection?,
        incidentId: String?,
        cachedRating: () -> String,
        ensureOwner: () -> Unit,
    ): Outcome {
        val startedAtMs = nowMillis()
        fun elapsedMs() = (nowMillis() - startedAtMs).coerceAtLeast(0L)
        fun logPreparationFailure(error: Throwable) {
            repository.recordAppLog(
                category = "vpn",
                level = "error",
                message = "connect_fail",
                details = incidentDetails(incidentId, error.message),
                errorType = prepareFailureReason(error),
                apiResponseTimeMs = elapsedMs(),
                connectionSuccess = false,
            )
        }
        val outcome = prepare(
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
                logPreparationFailure(error)
                repository.recordAppLog(
                    category = "vpn",
                    message = "cached_profile_start",
                    details = "fresh_session_error=${prepareFailureReason(error)}",
                    endpointRating = cachedRating(),
                )
            },
        )
        ensureOwner()
        when (outcome) {
            is Outcome.Success -> outcome.session.pendingWarmupSession?.let { result ->
                repository.recordAppLog(
                    category = "vpn",
                    message = "endpoint_selected",
                    details = "endpoint=${result.selection.endpointCode}",
                    endpointRating = result.selection.endpointRating,
                )
                repository.recordAppLog(
                    category = "vpn",
                    message = "vpn_session_created",
                    apiResponseTimeMs = elapsedMs(),
                    endpointRating = repository.endpointRatingSnapshot(
                        result.settings.endpointOptions.map { it.code },
                        result.selection.networkKind,
                    ),
                )
            }
            is Outcome.Failure -> {
                val error = outcome.error
                if (error.message != "auth_required" && error.message != "unusable_profile") {
                    logPreparationFailure(error)
                }
            }
        }
        return outcome
    }

    suspend fun prepare(
        strategy: VpnPreparationStrategy,
        sessionSelection: VpnSessionSelection? = null,
        onRetry: (Int, Throwable) -> Unit = this.onRetry,
        onCachedFallback: (Throwable) -> Unit = this.onCachedFallback,
    ): Outcome {
        var localSettings = store.load()
        if (localSettings.advancedSettings.ruRelayEnabled) {
            return Outcome.Failure(IllegalStateException("ru_wireguard_session_unavailable"))
        }
        val prepareAutoCandidates = localSettings.advancedSettings.effectiveProtocol == VpnProtocol.AUTO &&
            localSettings.endpointOptions.any { it.proxyType == "nokinv" }
        val automaticNode = localSettings.userProfile.serverSelectionMode != ServerSelectionMode.SERVER
        if (!strategy.forceRefreshSession && !prepareAutoCandidates && !automaticNode &&
            RuntimeProfilePolicy.isCachedProfileUsable(localSettings) &&
            RuntimeProfilePolicy.hasFreshIpv6Capability(localSettings.profile)) {
            return Outcome.Success(
                PreparedVpnSession(
                    preparationBaseline = localSettings,
                    candidateSettings = localSettings,
                    selectedNetworkKind = currentNetworkKind(),
                    pendingWarmupSession = null,
                ),
            )
        }

        val token = localSettings.backendAccessToken?.takeIf(String::isNotBlank)
            ?: return Outcome.Failure(IllegalStateException("auth_required"))
        val requestedSelection = sessionSelection ?: VpnSessionSelection(
            countryCode = localSettings.userProfile.selectedCountryCode,
        )
        val deadlineAtMillis = nowMillis() + deadlineMillis.coerceAtLeast(1L)
        var decision = resolveWithRetries(
            token,
            localSettings,
            strategy.allowCachedFallback,
            requestedSelection,
            onRetry,
            deadlineAtMillis,
        )
        if (decision is VpnStartCoordinator.StartDecision.Failure &&
            decision.error is BackendException &&
            decision.error.statusCode == 401
        ) {
            if (VpnSettingsTransactionPolicy.candidateBecameStale(localSettings, store.load())) {
                return Outcome.Failure(IllegalStateException("selection_changed"))
            }
            val remainingMillis = deadlineAtMillis - nowMillis()
            val refreshResult = if (remainingMillis > 0L) {
                withTimeoutOrNull(remainingMillis) {
                    TokenRefreshResult(refreshAccessToken())
                }
            } else {
                null
            }
            if (refreshResult == null) {
                decision = preparationTimeout()
            } else if (refreshResult.token != null) {
                val refreshed = store.load()
                if (refreshResult.token != refreshed.backendAccessToken ||
                    VpnSettingsTransactionPolicy.candidateBecameStale(localSettings, refreshed)
                ) return Outcome.Failure(IllegalStateException("selection_changed"))
                localSettings = refreshed
                decision = resolveWithRetries(
                    refreshResult.token,
                    localSettings,
                    strategy.allowCachedFallback,
                    requestedSelection,
                    onRetry,
                    deadlineAtMillis,
                )
            }
        }

        val prepared = when (decision) {
            is VpnStartCoordinator.StartDecision.FreshSession -> {
                PreparedVpnSession(
                    preparationBaseline = localSettings,
                    candidateSettings = decision.result.settings,
                    selectedNetworkKind = decision.result.selection.networkKind,
                    pendingWarmupSession = decision.result,
                )
            }
            is VpnStartCoordinator.StartDecision.CachedFallback -> {
                onCachedFallback(decision.error)
                PreparedVpnSession(
                    preparationBaseline = localSettings,
                    candidateSettings = RuntimeProfilePolicy.withSafeCachedCapability(localSettings),
                    selectedNetworkKind = currentNetworkKind(),
                    pendingWarmupSession = null,
                )
            }
            is VpnStartCoordinator.StartDecision.Failure -> return Outcome.Failure(decision.error)
        }
        if (!VpnProfileValidator.isUsable(prepared.candidateSettings)) {
            return Outcome.Failure(IllegalStateException("unusable_profile"))
        }
        return Outcome.Success(prepared)
    }

    private suspend fun resolveWithRetries(
        token: String,
        settings: StoredSettings,
        allowCachedFallback: Boolean,
        sessionSelection: VpnSessionSelection,
        onRetry: (Int, Throwable) -> Unit,
        deadlineAtMillis: Long,
    ): VpnStartCoordinator.StartDecision {
        var attempt = 0
        while (true) {
            val remainingMillis = deadlineAtMillis - nowMillis()
            if (remainingMillis <= 0L) return preparationTimeout()
            val decision = withTimeoutOrNull(remainingMillis) {
                resolveStart(token, settings, allowCachedFallback, sessionSelection)
            } ?: return preparationTimeout()
            if (allowCachedFallback || decision !is VpnStartCoordinator.StartDecision.Failure) {
                return decision
            }
            val error = decision.error
            if (!BackendRetryPolicy.isTransient(error) || attempt >= retryCount) return decision
            val retryDelayMillis = BackendRetryPolicy.delayMillis(
                error = error,
                attempt = attempt,
                jitter = retryJitter,
            )
            if (nowMillis() + retryDelayMillis > deadlineAtMillis) return decision
            attempt += 1
            onRetry(attempt, error)
            sleep(retryDelayMillis)
        }
    }

    private fun preparationTimeout(): VpnStartCoordinator.StartDecision.Failure =
        VpnStartCoordinator.StartDecision.Failure(SocketTimeoutException("vpn_preparation_timeout"))
}

internal class VpnStartupAlternatives(
    settings: StoredSettings,
    warmup: VpnStartCoordinator.Result?,
) {
    // Resolve legacy pins against the full catalog, before excluding the failed port.
    private val pinnedGroup = settings.advancedSettings.takeIf {
        it.endpointSelectionMode == EndpointSelectionMode.MANUAL && !it.gamingModeEnabled
    }?.let { manual ->
        if (manual.manualEndpointGroupKey.isBlank() && manual.manualEndpointCode.isBlank()) ""
        else EndpointGroupPolicy.resolveManualGroupKey(manual, settings.endpointOptions, settings.profile)
    }
    private var session = warmup?.session?.takeUnless { pinnedGroup?.isBlank() == true }
    private val excludedCodes = warmup?.selection?.precheckFailedEndpointCodes.orEmpty().toMutableSet()
    private val excludedNodeIds = mutableSetOf<String>()
    private val attemptedTransportGroups = mutableSetOf<String>()
    private var excludeNokiNv = false

    fun nextEndpoint(
        context: Context,
        repository: SettingsRepository,
        current: StoredSettings,
        kind: EndpointRankingPolicy.NetworkKind,
    ): StoredSettings? {
        val live = session ?: return null
        excludedCodes += current.profile.endpointCode
        attemptedTransportGroups += EndpointGroupPolicy.groupKey(current.profile)
        if (current.advancedSettings.effectiveProtocol == VpnProtocol.AUTO &&
            current.profile.proxyType.equals("nokinv", true)) excludeNokiNv = true
        val remaining = live.endpointCandidates.filterNot {
            it.code in excludedCodes || excludeNokiNv && it.proxyType.equals("nokinv", true)
        }
        val retrySettings = if (pinnedGroup == null) current.advancedSettings
            else current.advancedSettings.copy(manualEndpointGroupKey = pinnedGroup)
        val alternatives = EndpointGroupPolicy.startupAlternatives(remaining, retrySettings, attemptedTransportGroups)
        if (alternatives.isEmpty()) return null
        val selection = EndpointSelector.selectionForSession(
            context = context,
            session = live.copy(endpointCandidates = alternatives),
            settings = retrySettings,
            endpointHealth = repository.loadEndpointHealth(kind),
            rotationIndex = repository::nextEndpointRotationIndex,
            networkKind = kind,
        )
        val next = current.copy(profile = selection.profile)
        if (next.profile.endpointCode in excludedCodes || !VpnProfileValidator.isUsable(next)) return null
        return next.copy(advancedSettings = EndpointGroupPolicy.settingsAfterSelection(
            next.advancedSettings, next.profile.endpointCode, next.endpointOptions,
        ))
    }

    fun nextNode(current: StoredSettings): VpnSessionSelection? {
        if (current.advancedSettings.multiHop.enabled ||
            current.userProfile.serverSelectionMode == ServerSelectionMode.SERVER) return null
        val node = session?.endpointCandidates?.firstOrNull { it.code == current.profile.endpointCode }?.nodeId
        if (node.isNullOrBlank() || !excludedNodeIds.add(node)) return null
        return VpnSessionSelection(
            countryCode = current.userProfile.selectedCountryCode,
            excludedNodeIds = excludedNodeIds.toSet(),
            excludeNokiNv = excludeNokiNv,
        )
    }

    fun accepts(candidate: PreparedVpnSession): Boolean {
        val next = candidate.candidateSettings
        return next.endpointOptions.none {
            it.code == next.profile.endpointCode && it.nodeId.orEmpty() in excludedNodeIds
        } && (pinnedGroup == null || EndpointGroupPolicy.groupKey(next.profile) == pinnedGroup)
    }

    fun advance(candidate: PreparedVpnSession) {
        session = candidate.pendingWarmupSession?.session
        excludedCodes.clear()
        attemptedTransportGroups.clear()
        excludedCodes += candidate.pendingWarmupSession?.selection?.precheckFailedEndpointCodes.orEmpty()
    }
}

internal fun isTerminalAccessDenial(reason: String?): Boolean =
    reason == "client_update_required" || reason == "traffic_limit"

internal fun prepareFailureReason(error: Throwable): String {
    return when {
        error is PinnedServerUnavailableException -> PinnedServerUnavailableException.CODE
        error is BackendException && error.statusCode == 426 &&
            error.message == "client_update_required" -> "client_update_required"
        error.message == "entry_route_unavailable" -> "entry_route_unavailable"
        error.message == "selection_changed" -> "selection_changed"
        error is BackendException && error.statusCode in 400..499 && !BackendRetryPolicy.isTransient(error) &&
            error.message.contains("traffic", ignoreCase = true) -> "traffic_limit"
        error is BackendException && error.message.contains("device", ignoreCase = true) -> "device_limit"
        error.message?.contains("auth", ignoreCase = true) == true -> "auth_required"
        else -> "profile_prepare_error"
    }
}

internal fun incidentDetails(incidentId: String?, details: String?): String? =
    when {
        incidentId.isNullOrBlank() -> details
        details.isNullOrBlank() -> "incident_id=$incidentId"
        else -> "incident_id=$incidentId; $details"
    }
