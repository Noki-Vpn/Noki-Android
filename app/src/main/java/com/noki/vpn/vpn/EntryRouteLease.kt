package com.noki.vpn.vpn

import android.content.Context
import android.os.Handler
import android.os.SystemClock
import com.noki.vpn.data.BackendApiClient
import com.noki.vpn.data.BackendException
import com.noki.vpn.data.RuEntryCredential
import com.noki.vpn.data.SettingsRepository
import com.noki.vpn.data.SettingsUnavailableException
import com.noki.vpn.data.StoredSettings
import com.noki.vpn.data.VpnConnectionState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal data class ActiveRuRoute(val credential: RuEntryCredential, val exitNodeId: String, val ipv6EgressAvailable: Boolean) {
    fun sameTransportAs(other: ActiveRuRoute): Boolean = exitNodeId == other.exitNodeId &&
        credential.relayNodeId == other.credential.relayNodeId && credential.publicKeyId == other.credential.publicKeyId &&
        credential.wireguard == other.credential.wireguard && credential.routeGateway == other.credential.routeGateway
}

internal fun isRuAuthorizationRefusal(error: Throwable): Boolean = when (error) {
    is BackendException -> error.statusCode in setOf(401, 402, 403, 426)
    is com.noki.vpn.data.AuthRefreshRejectedException -> true
    else -> error.message == "auth_required"
}

/** Wall time determines lease expiry. Backoff and Android alarms use elapsed time. */
internal class EntryRouteLease(
    private val context: Context,
    private val scheduler: DelayedTaskScheduler,
    private val runtime: VpnConnectionOrchestrator,
    private val scope: CoroutineScope,
    private val handler: Handler,
    private val nowMillis: () -> Long,
    private val loadSettings: () -> StoredSettings,
    private val isActive: () -> Boolean,
    private val currentApi: () -> BackendApiClient?,
    private val onExpired: suspend (ActiveRuRoute, RuntimeOwner?) -> Unit,
    private val onRefused: (String, Throwable?) -> Unit,
    private val onRestart: () -> Unit,
) {
    @Volatile var route: ActiveRuRoute? = null
    private val alarm = VpnWakeupAlarm<Pair<RuntimeOwner, RuEntryCredential>>(context, "RU_ENTRY_RENEW")
    private var nextRenewalAt = 0L

    fun schedule(owner: RuntimeOwner, settings: StoredSettings) {
        val expected = route
        arm(owner, expected?.credential, settings.profile.entryRouteExpiresAt) { fromAlarm ->
            scope.launch {
                if (isActive() && runtime.snapshot().owner == owner && route === expected) {
                    checkAuthorization(fromAlarm)
                }
            }
        }
    }

    suspend fun checkAuthorization(fromAlarm: Boolean = false) {
        if (!isActive()) return
        val active = runtime.snapshot()
        val settings = active.activeSettings ?: return
        val session = route
        if (session != null) {
            val expiresIn = session.credential.expiresAtEpochMillis - nowMillis()
            if (expiresIn <= 0L) {
                onExpired(session, active.owner)
                return
            }
            try {
                val latest = loadSettings()
                if (!latest.advancedSettings.ruRelayEnabled || !runtimeAccountUnchanged(settings, latest)) {
                    onExpired(session, active.owner)
                } else if (active.owner != null && renewalDue(session.credential, expiresIn, fromAlarm)) {
                    renewRuAuthorization(session, active.owner, settings)
                }
            } catch (_: SettingsUnavailableException) {
                // A failed early renewal must not consume the lease's hard expiry timer.
                runtime.withLifecycleLock {
                    if (isActive() && route === session && active.owner != null &&
                        runtime.snapshot().owner == active.owner
                    ) {
                        deferRenewal()
                        schedule(active.owner, settings)
                    }
                }
            }
            return
        }
        if (settings.profile.entryRouteExpiresAt?.let { it <= nowMillis() } == true) {
            handler.post {
                if (isActive() && runtime.snapshot().owner == active.owner &&
                    runtime.currentState() == VpnConnectionState.CONNECTED && route == null &&
                    !runtime.transitionSnapshot().active
                ) onRestart()
            }
        }
    }

    private suspend fun renewRuAuthorization(session: ActiveRuRoute, owner: RuntimeOwner, settings: StoredSettings) {
        fun admitted(): Boolean = isActive() && route === session &&
            runtime.snapshot().owner == owner &&
            !runtime.transitionSnapshot().active &&
            runtimeAccountUnchanged(settings, loadSettings())
        val api = runtime.withLifecycleLock {
            if (!admitted() || !beginRenewal()) return@withLifecycleLock null
            schedule(owner, settings)
            currentApi()
        } ?: return
        val repository = SettingsRepository(context)
        val coordinator = RuWireGuardConnectionCoordinator(context.applicationContext, repository, api, stillCurrent = ::admitted)
        val renewed = try {
            withTimeoutOrNull(30_000L) {
                val latest = loadSettings()
                if (!runtimeAccountUnchanged(settings, latest)) return@withTimeoutOrNull null
                coordinator.renew(latest, session.credential)
            } ?: return
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            runtime.withLifecycleLock {
                if (admitted() && isRuAuthorizationRefusal(error)) {
                    val reason = prepareFailureReason(error).takeIf(::isTerminalAccessDenial)
                        ?: "ru_wireguard_authorization_revoked"
                    onRefused(reason, error)
                }
            }
            return
        }
        runtime.withLifecycleLock {
            // The grant belongs to the active peer, independent of the physical
            // network used for the HTTP exchange. Keep its exact release identity.
            if (!admitted()) return@withLifecycleLock
            if (renewed.expiresAtEpochMillis <= nowMillis()) {
                onRefused("ru_wireguard_authorization_revoked", null)
                return@withLifecycleLock
            }
            repository.updateRenewedRuEntry(settings.userProfile.backendUserId, settings.backendDeviceId, session.credential, renewed)
            val renewedRoute = session.copy(credential = renewed)
            route = renewedRoute
            schedule(owner, settings)
            if (!renewedRoute.sameTransportAs(session)) {
                handler.post {
                    if (isActive() && route === renewedRoute && runtime.snapshot().owner == owner &&
                        !runtime.transitionSnapshot().active
                    ) onRestart()
                }
            }
        }
    }

    private fun RuEntryCredential.renewable() = leaseGeneration != null && publicKeyId != null

    private fun renewalDue(credential: RuEntryCredential, expiresIn: Long, fromAlarm: Boolean): Boolean {
        val window = if (fromAlarm) WAKEUP_BEFORE_MS else RENEW_BEFORE_MS
        return credential.renewable() && expiresIn <= window
    }

    private fun beginRenewal(): Boolean {
        if (SystemClock.elapsedRealtime() < nextRenewalAt) return false
        deferRenewal()
        return true
    }

    private fun deferRenewal() {
        nextRenewalAt = SystemClock.elapsedRealtime() + RETRY_MS
    }

    private fun arm(
        owner: RuntimeOwner,
        credential: RuEntryCredential?,
        profileExpiry: Long?,
        checkAuthorization: (fromAlarm: Boolean) -> Unit,
    ) {
        val expiresAt = credential?.expiresAtEpochMillis ?: profileExpiry ?: return cancel()
        val expiresIn = (expiresAt - nowMillis()).coerceAtLeast(0L)
        val renewable = credential?.renewable() == true
        val elapsedNow = SystemClock.elapsedRealtime()
        val delayMillis = if (renewable) {
            val retryIn = nextRenewalAt - elapsedNow
            minOf(expiresIn, maxOf(0L, expiresIn - RENEW_BEFORE_MS, retryIn))
        } else expiresIn
        scheduler.schedule(this, delayMillis) { checkAuthorization(false) }
        val earlyRenewalDelay = expiresIn - WAKEUP_BEFORE_MS
        if (credential != null && renewable && earlyRenewalDelay > 0) {
            alarm.schedule(owner to credential, elapsedNow + earlyRenewalDelay) { checkAuthorization(true) }
        } else {
            alarm.cancel()
        }
    }

    fun runDue() = scheduler.runDue(this)

    fun cancel() {
        scheduler.cancel(this)
        alarm.cancel()
        nextRenewalAt = 0L
    }

    private companion object {
        const val WAKEUP_BEFORE_MS = 90 * 60_000L
        const val RENEW_BEFORE_MS = 30 * 60_000L
        const val RETRY_MS = 5 * 60_000L
    }
}
