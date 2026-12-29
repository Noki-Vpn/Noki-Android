package com.noki.vpn

import com.noki.vpn.data.DeviceSession
import com.noki.vpn.data.PlanSummary
import com.noki.vpn.data.ServerLocation
import com.noki.vpn.data.RuForeignNode
import com.noki.vpn.data.StoredSettings
import com.noki.vpn.data.UserProfile
import com.noki.vpn.data.VlessProfile
import com.noki.vpn.data.VpnConnectionState

internal data class BackendSyncPatch(
    val userProfile: UserProfile,
    val devices: List<DeviceSession>,
    val locations: List<ServerLocation>,
    val plans: List<PlanSummary>,
    val profile: VlessProfile,
    val currentDeviceAccessRole: String,
    val androidUpdate: AndroidUpdateUiState,
    val ruForeignNodes: List<RuForeignNode> = emptyList(),
)

internal data class BackendSyncOwner(
    val requestId: Long,
    val authEpoch: Long,
)

internal enum class BackendRefreshTrigger {
    Initial,
    UserRefresh,
    Stats,
}

internal object BackendRefreshArbitrationPolicy {
    fun shouldStart(
        active: BackendRefreshTrigger?,
        requested: BackendRefreshTrigger,
    ): Boolean = when (requested) {
        BackendRefreshTrigger.UserRefresh -> true
        BackendRefreshTrigger.Initial -> active == null || active == BackendRefreshTrigger.Stats
        BackendRefreshTrigger.Stats -> active == null
    }
}

internal object BackendSyncOwnershipPolicy {
    fun isCurrent(
        owner: BackendSyncOwner,
        currentRequestId: Long,
        currentAuthEpoch: Long,
    ): Boolean = owner.requestId == currentRequestId && owner.authEpoch == currentAuthEpoch
}

internal class BackendSyncRequestTracker {
    private var currentRequestId: Long = 0L

    fun next(authEpoch: Long): BackendSyncOwner {
        currentRequestId += 1L
        return BackendSyncOwner(currentRequestId, authEpoch)
    }

    fun invalidate() {
        currentRequestId += 1L
    }

    fun isCurrent(
        owner: BackendSyncOwner,
        currentAuthEpoch: Long,
    ): Boolean = BackendSyncOwnershipPolicy.isCurrent(owner, currentRequestId, currentAuthEpoch)
}

internal object BackendSyncStateReducer {
    private fun UserProfile.withRouteFrom(current: UserProfile): UserProfile = copy(
        selectedCountryCode = current.selectedCountryCode,
        serverSelectionMode = current.serverSelectionMode,
        selectedNodeId = current.selectedNodeId,
        selectedServerCode = current.selectedServerCode,
        actualCountryCode = current.actualCountryCode,
    )

    fun mergeAccount(latest: StoredSettings, state: AppUiState, deviceId: String): StoredSettings {
        if (latest.backendDeviceId != deviceId ||
            (latest.userProfile.backendUserId.isNotBlank() &&
                latest.userProfile.backendUserId != state.userProfile.backendUserId)
        ) return latest
        // The service can commit a new route before its CONNECTED event reaches the UI.
        return latest.copy(
            userProfile = state.userProfile.withRouteFrom(latest.userProfile),
            backendDeviceAccessRole = state.currentDeviceAccessRole.ifBlank { latest.backendDeviceAccessRole },
        )
    }

    fun apply(
        latest: AppUiState,
        patch: BackendSyncPatch,
        preserveAndroidUpdate: Boolean = false,
        requested: AppUiState = latest,
    ): AppUiState {
        val current = latest.androidUpdate
        val checked = patch.androidUpdate
        val active = current.update?.takeIf { current.isDownloading || current.isReadyToInstall }
        val offered = checked.update
        val androidUpdate = when {
            preserveAndroidUpdate || (current.requiresUpdate && !requested.androidUpdate.requiresUpdate) -> current
            current.isChecking -> current.retainRequirement(checked)
            active == null || offered == null -> checked
            active.copy(releaseNotes = offered.releaseNotes, isForced = offered.isForced) == offered ->
                current.copy(update = offered, isRequired = checked.isRequired)
            offered.versionCode < active.versionCode && !current.requiresUpdate && !checked.requiresUpdate -> current
            else -> checked
        }
        val preserveRoute = latest.connectionState == VpnConnectionState.CONNECTED ||
            latest.connectionState == VpnConnectionState.CONNECTING ||
            runtimeSettingsSyncKey(requested) != runtimeSettingsSyncKey(latest)
        return latest.copy(
            isAuthenticated = true,
            userProfile = if (preserveRoute) patch.userProfile.withRouteFrom(latest.userProfile) else patch.userProfile,
            devices = patch.devices,
            locations = patch.locations,
            ruForeignNodes = patch.ruForeignNodes,
            plans = patch.plans,
            profile = if (preserveRoute) latest.profile else patch.profile,
            currentDeviceAccessRole = patch.currentDeviceAccessRole,
            isAndroidUpdateAvailable = androidUpdate.update != null,
            androidUpdate = androidUpdate,
        )
    }
}
