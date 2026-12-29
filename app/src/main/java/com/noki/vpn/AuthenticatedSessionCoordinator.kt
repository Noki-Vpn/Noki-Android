package com.noki.vpn

import com.noki.vpn.data.BackendAuthTokens
import com.noki.vpn.data.BackendDevice
import com.noki.vpn.data.BackendException
import com.noki.vpn.data.AuthRefreshRejectedException
import com.noki.vpn.data.VpnConnectionState
import com.noki.vpn.vpn.VpnRuntimeMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

internal class AuthenticatedSessionCoordinator(
    private val authSessionCoordinator: AuthSessionCoordinator,
    private val registerCurrentDevice: suspend (String) -> BackendDevice,
    private val bindTokensToRegisteredDevice: suspend (BackendAuthTokens, BackendDevice) -> BackendAuthTokens =
        { tokens, device -> authSessionCoordinator.bindToDevice(tokens, device.id) },
    private val stageTemporaryVpnForRevoke: suspend () -> Unit,
    private val stopTemporaryVpn: () -> Unit,
    private val syncBootstrap: suspend (String, AppUiState) -> AppUiState,
    private val publishAuthenticatedState: (AppUiState) -> Unit,
    private val onBootstrapDeferred: (Throwable) -> Unit = {},
) {
    data class Result(
        val tokens: BackendAuthTokens,
        val device: BackendDevice,
        val state: AppUiState,
    )

    suspend fun complete(
        tokens: BackendAuthTokens,
        preparedState: AppUiState,
    ): Result {
        val (device, boundTokens) = try {
            val registeredDevice = registerCurrentDevice(tokens.accessToken)
            registeredDevice to bindTokensToRegisteredDevice(tokens, registeredDevice)
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                runCatching { authSessionCoordinator.revokeProvisional(tokens) }
            }
            throw error
        }

        val sessionTokens = boundTokens.copy(credentialsSetupRequired = tokens.credentialsSetupRequired || boundTokens.credentialsSetupRequired)
        try {
            authSessionCoordinator.commit(sessionTokens)
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                runCatching { authSessionCoordinator.revokeProvisional(sessionTokens) }
            }
            throw error
        }
        val attempt = checkNotNull(authSessionCoordinator.attempt())
        var bootstrapDeferred: Throwable? = null
        val state = try {
            stageTemporaryVpnForRevoke()
            stopTemporaryVpn()

            val fallbackState = AuthStepReducer.requireCredentialsSetup(preparedState.copy(
                userProfile = preparedState.userProfile.copy(credentialsSetupRequired = sessionTokens.credentialsSetupRequired),
                connectionState = VpnConnectionState.DISCONNECTED,
                connectedAtMillis = null,
                vpnRuntimeMode = VpnRuntimeMode.ACCOUNT,
            ))
            val syncedState = try {
                syncBootstrap(boundTokens.accessToken, fallbackState)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // Device binding already succeeded. Ordinary bootstrap errors
                // (including invalid response bodies) must not pretend login failed.
                if (error is CurrentDeviceAccessRevokedException || error is AuthRefreshRejectedException ||
                    (error is BackendException && error.statusCode in setOf(401, 403))
                ) throw error
                bootstrapDeferred = error
                fallbackState
            }
            val resolved = AuthStepReducer.requireCredentialsSetup(syncedState, fallbackState)
            if (!authSessionCoordinator.isCurrent(attempt)) throw CancellationException("Auth session replaced")
            publishAuthenticatedState(resolved)
            resolved
        } catch (error: Throwable) {
            // A cancellation or a failure before publication must not leave the
            // login form with a committed but unpublished account.
            authSessionCoordinator.clearIfCurrent(attempt)
            throw error
        }
        bootstrapDeferred?.let { runCatching { onBootstrapDeferred(it) } }
        return Result(sessionTokens, device, state)
    }
}
