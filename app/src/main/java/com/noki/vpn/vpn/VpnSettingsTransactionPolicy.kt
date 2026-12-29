package com.noki.vpn.vpn

import com.noki.vpn.data.StoredSettings
import com.noki.vpn.data.EndpointSelectionMode
import com.noki.vpn.data.PlanCode
import com.noki.vpn.data.ServerSelectionMode
import com.noki.vpn.data.MultiHopSettings
import com.noki.vpn.data.RuRelaySelection
import com.noki.vpn.data.VpnProtocol

object VpnSettingsTransactionPolicy {
    private data class SelectionKey(
        val effectiveProtocol: VpnProtocol,
        val endpointSelectionMode: EndpointSelectionMode,
        val manualEndpointCode: String,
        val manualEndpointGroupKey: String,
        val planCode: PlanCode,
        val planCodeRaw: String,
        val countryCode: String,
        val serverSelectionMode: ServerSelectionMode,
        val nodeId: String,
        val multiHop: MultiHopSettings,
        val ruRelaySelection: RuRelaySelection,
        val ruRelaySelectionRevision: Long,
        val gamingModeEnabled: Boolean,
    )

    private fun StoredSettings.selectionKey() = SelectionKey(
        advancedSettings.effectiveProtocol,
        advancedSettings.endpointSelectionMode,
        advancedSettings.manualEndpointCode,
        advancedSettings.manualEndpointGroupKey,
        userProfile.selectedPlanCode,
        userProfile.selectedPlanCodeRaw,
        userProfile.selectedCountryCode,
        userProfile.serverSelectionMode,
        userProfile.selectedNodeId,
        advancedSettings.multiHop,
        advancedSettings.ruRelaySelection,
        ruRelaySelectionRevision,
        advancedSettings.gamingModeEnabled,
    )

    enum class Result { Accepted, RolledBack }

    data class RuntimeCommitOutcome(
        val persisted: StoredSettings,
        val runtime: StoredSettings,
        val result: Result,
        val desiredSelectionChanged: Boolean,
    ) {
        val acceptedForActivation: Boolean
            get() = result == Result.Accepted && !desiredSelectionChanged
        val requiresFreshPrepare: Boolean
            get() = desiredSelectionChanged && sameRuntimeOwner(runtime, persisted)
        val requiresDomainReapply: Boolean
            get() = acceptedForActivation && !sameRuntimeDomains(runtime, persisted)
    }

    fun commitRuntimeCandidate(
        preparationBaseline: StoredSettings,
        previousRuntime: StoredSettings,
        candidate: StoredSettings,
        result: Result,
        persisted: StoredSettings,
    ): RuntimeCommitOutcome {
        val accepted = result == Result.Accepted
        val desiredSelectionChanged = candidateBecameStale(preparationBaseline, persisted) ||
            (!accepted && !sameRuntimeOwner(previousRuntime, persisted))
        val merged = if (desiredSelectionChanged) persisted else mergeRuntimeOwnedFields(
            selected = if (accepted) candidate else previousRuntime,
            persisted = persisted,
            acceptSession = accepted,
        )
        return RuntimeCommitOutcome(
            persisted = merged,
            runtime = if (accepted && !desiredSelectionChanged) withAppliedRouting(merged, candidate) else previousRuntime,
            result = result,
            desiredSelectionChanged = desiredSelectionChanged,
        )
    }

    data class RuntimeDomainOutcome(
        val persisted: StoredSettings,
        val runtime: StoredSettings,
        val requiresReapply: Boolean,
    )

    fun rollbackRuntimeDomains(
        previous: StoredSettings,
        candidate: StoredSettings,
        persisted: StoredSettings,
    ): RuntimeDomainOutcome {
        val candidateStillOwned = sameRuntimeOwner(previous, persisted) && sameRuntimeDomains(persisted, candidate)
        val restoredPersisted = if (candidateStillOwned) {
            withRuntimeDomains(persisted, previous)
        } else {
            persisted
        }
        return acceptRuntimeDomains(previous, restoredPersisted)
    }

    fun acceptRuntimeDomains(
        candidate: StoredSettings,
        persisted: StoredSettings,
    ): RuntimeDomainOutcome {
        val sameOwner = sameRuntimeOwner(candidate, persisted)
        return RuntimeDomainOutcome(
            persisted = persisted,
            runtime = if (sameOwner) withAppliedRouting(persisted, candidate) else candidate,
            requiresReapply = sameOwner && !sameRuntimeDomains(persisted, candidate),
        )
    }

    // Domain rules belong to the running core. Android fixes the application list at TUN creation.
    private fun withAppliedRouting(base: StoredSettings, source: StoredSettings): StoredSettings =
        withRuntimeApplications(withRuntimeDomains(base, source), source)

    fun withRuntimeApplications(base: StoredSettings, source: StoredSettings): StoredSettings =
        base.copy(filterMode = source.filterMode, selectedPackages = source.selectedPackages)

    fun sameRuntimeDomains(first: StoredSettings, second: StoredSettings): Boolean {
        return first.advancedSettings.alwaysOnDomains == second.advancedSettings.alwaysOnDomains &&
            first.advancedSettings.bypassDomains == second.advancedSettings.bypassDomains
    }

    fun withRuntimeDomains(base: StoredSettings, source: StoredSettings): StoredSettings {
        return base.copy(
            advancedSettings = base.advancedSettings.copy(
                alwaysOnDomains = source.advancedSettings.alwaysOnDomains,
                bypassDomains = source.advancedSettings.bypassDomains,
            ),
        )
    }

    // Token rotation does not change the owner. Compare the stored snapshots, not the
    // candidate, because a successful challenge may have registered a new device.
    fun sameRuntimeOwner(first: StoredSettings, second: StoredSettings): Boolean =
        first.isAuthenticated == second.isAuthenticated &&
            first.userProfile.backendUserId == second.userProfile.backendUserId &&
            first.backendDeviceId == second.backendDeviceId && first.backendDeviceKey == second.backendDeviceKey

    fun candidateBecameStale(
        previous: StoredSettings,
        persisted: StoredSettings,
    ): Boolean {
        return !sameRuntimeOwner(previous, persisted) || persisted.selectionKey() != previous.selectionKey()
    }

    private fun mergeRuntimeOwnedFields(
        selected: StoredSettings,
        persisted: StoredSettings,
        acceptSession: Boolean,
    ): StoredSettings {
        // Keep the latest account data when restoring an older route.
        val session = if (acceptSession) selected else persisted
        val sameDevice = persisted.backendDeviceId.isNotBlank() && session.backendDeviceId == persisted.backendDeviceId
        return persisted.copy(
            profile = selected.profile,
            endpointOptions = selected.endpointOptions,
            userProfile = persisted.userProfile.copy(
                selectedPlanCode = session.userProfile.selectedPlanCode,
                selectedPlanCodeRaw = session.userProfile.selectedPlanCodeRaw,
                selectedServerCode = selected.userProfile.selectedServerCode,
                actualCountryCode = selected.userProfile.actualCountryCode,
            ),
            advancedSettings = persisted.advancedSettings.copy(
                manualEndpointCode = selected.advancedSettings.manualEndpointCode,
                manualEndpointGroupKey = selected.advancedSettings.manualEndpointGroupKey,
            ),
            backendDeviceKey = session.backendDeviceKey,
            backendDeviceId = session.backendDeviceId,
            // Existing-device sessions can carry the cached role from before a bootstrap refresh.
            backendDeviceAccessRole = if (sameDevice) persisted.backendDeviceAccessRole else session.backendDeviceAccessRole,
        )
    }
}

internal fun sameRuntimeIdentity(baseline: StoredSettings, latest: StoredSettings): Boolean =
    baseline.isAuthenticated && VpnSettingsTransactionPolicy.sameRuntimeOwner(baseline, latest)

internal fun runtimeAccountUnchanged(baseline: StoredSettings, latest: StoredSettings): Boolean =
    baseline.isAuthenticated && !VpnSettingsTransactionPolicy.candidateBecameStale(baseline, latest)
