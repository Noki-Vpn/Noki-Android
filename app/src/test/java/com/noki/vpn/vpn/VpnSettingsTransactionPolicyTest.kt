package com.noki.vpn.vpn

import com.noki.vpn.data.AtomicStoredSettingsStore
import com.noki.vpn.data.StoredSettings
import com.noki.vpn.data.AppFilterMode
import com.noki.vpn.data.DefaultStoredSettingsFactory
import com.noki.vpn.data.SettingsAtomicUpdate
import com.noki.vpn.data.MultiHopSettings
import com.noki.vpn.data.EndpointSelectionMode
import com.noki.vpn.data.VpnProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnSettingsTransactionPolicyTest {
    @Test
    fun confirmedRuExitUpdatesRuntimeMetadataWithoutChangingTheDesiredSelection() {
        val baseline = DefaultStoredSettingsFactory.create().let { it.copy(
            advancedSettings = it.advancedSettings.copy(ruRelayEnabled = true),
            userProfile = it.userProfile.copy(serverSelectionMode = com.noki.vpn.data.ServerSelectionMode.AUTO,
                selectedCountryCode = "LV", selectedServerCode = "", actualCountryCode = ""),
        ) }
        val candidate = baseline.copy(userProfile = baseline.userProfile.copy(
            selectedServerCode = "confirmed-exit", actualCountryCode = "NL"))
        val latest = baseline.copy(selectedPackages = setOf("latest.user.edit"))
        val committed = VpnSettingsTransactionPolicy.commitRuntimeCandidate(
            baseline, baseline, candidate, VpnSettingsTransactionPolicy.Result.Accepted, latest)

        assertTrue(committed.acceptedForActivation)
        assertEquals("confirmed-exit", committed.persisted.userProfile.selectedServerCode)
        assertEquals("NL", committed.persisted.userProfile.actualCountryCode)
        assertEquals("LV", committed.persisted.userProfile.selectedCountryCode)
        assertEquals(baseline.userProfile.serverSelectionMode, committed.persisted.userProfile.serverSelectionMode)
        assertEquals(latest.selectedPackages, committed.persisted.selectedPackages)
        assertEquals(candidate.selectedPackages, committed.runtime.selectedPackages)
    }

    @Test
    fun ruModeAndExitSelectionMakeAnInFlightCandidateStale() {
        val baseline = DefaultStoredSettingsFactory.create().let {
            it.copy(advancedSettings = it.advancedSettings.copy(ruRelayEnabled = false))
        }
        val auto = baseline.copy(advancedSettings = baseline.advancedSettings.copy(ruRelayEnabled = true))
        val other = auto.copy(userProfile = auto.userProfile.copy(selectedNodeId = "exit-b"))
        assertTrue(VpnSettingsTransactionPolicy.candidateBecameStale(baseline, auto))
        assertTrue(VpnSettingsTransactionPolicy.candidateBecameStale(auto, other))
    }

    @Test
    fun staleRuCandidateCannotBeActivatedOrOverwriteTheDesiredRoute() {
        val baseline = DefaultStoredSettingsFactory.create().let {
            it.copy(advancedSettings = it.advancedSettings.copy(ruRelayEnabled = false))
        }
        val candidate = baseline.copy(profile = baseline.profile.copy(host = "old-xray.example"))
        val desired = baseline.copy(
            advancedSettings = baseline.advancedSettings.copy(ruRelayEnabled = true),
            ruRelaySelectionRevision = 1L,
        )

        val outcome = VpnSettingsTransactionPolicy.commitRuntimeCandidate(
            preparationBaseline = baseline,
            previousRuntime = baseline,
            candidate = candidate,
            result = VpnSettingsTransactionPolicy.Result.Accepted,
            persisted = desired,
        )

        assertEquals(false, outcome.acceptedForActivation)
        assertEquals(desired.advancedSettings, outcome.persisted.advancedSettings)
        assertEquals(desired.profile, outcome.persisted.profile)
    }
    @Test
    fun changingMultiHopIntentMakesInFlightDirectCandidateStale() {
        val baseline = DefaultStoredSettingsFactory.create().let {
            it.copy(advancedSettings = it.advancedSettings.copy(ruRelayEnabled = false))
        }
        val latest = baseline.copy(advancedSettings = baseline.advancedSettings.copy(
            multiHop = MultiHopSettings(enabled = true),
        ))
        val outcome = VpnSettingsTransactionPolicy.commitRuntimeCandidate(
            baseline, baseline, baseline, VpnSettingsTransactionPolicy.Result.Accepted, latest,
        )
        assertEquals(false, outcome.acceptedForActivation)
        assertTrue(outcome.requiresFreshPrepare)
        assertEquals(latest.advancedSettings.multiHop, outcome.persisted.advancedSettings.multiHop)
    }

    @Test
    fun `commit decides and writes against latest stored settings atomically`() {
        val baseline = DefaultStoredSettingsFactory.create()
        val previousRuntime = baseline.copy(profile = baseline.profile.copy(host = "working.example"))
        val candidate = baseline.copy(profile = baseline.profile.copy(host = "candidate.example"))
        val latest = baseline.copy(selectedPackages = setOf("latest.user.edit"))
        val store = RecordingStore(latest)

        val outcome = store.updateAndReturn { persisted ->
            VpnSettingsTransactionPolicy.commitRuntimeCandidate(
            previousRuntime = previousRuntime,
            preparationBaseline = baseline,
            candidate = candidate,
            result = VpnSettingsTransactionPolicy.Result.Accepted,
            persisted = persisted,
            ).let { it.persisted to it }
        }

        assertEquals("candidate.example", outcome.runtime.profile.host)
        assertEquals(setOf("latest.user.edit"), outcome.persisted.selectedPackages)
        assertEquals(outcome.persisted, store.current)
        assertEquals(1, store.updateCount)
    }

    @Test
    fun changedSelectionRequestsPreparationAfterCommitOrRollback() {
        val baseline = DefaultStoredSettingsFactory.create()
        for (result in VpnSettingsTransactionPolicy.Result.entries) {
            for (changed in listOf(false, true)) {
                val persisted = if (changed) baseline.copy(
                    userProfile = baseline.userProfile.copy(selectedCountryCode = "DE"),
                ) else baseline
                val outcome = VpnSettingsTransactionPolicy.commitRuntimeCandidate(
                    baseline, baseline, baseline, result, persisted,
                )
                assertEquals(!changed && result == VpnSettingsTransactionPolicy.Result.Accepted, outcome.acceptedForActivation)
                assertEquals(changed, outcome.requiresFreshPrepare)
            }
        }
    }

    @Test
    fun rolledBackCandidatePreservesNewDesiredSelectionAndRestoredRuntimeAndRequestsReprepare() {
        val baseline = DefaultStoredSettingsFactory.create()
        val previousRuntime = baseline.copy(profile = baseline.profile.copy(host = "working.example"))
        val failedCandidate = baseline.copy(profile = baseline.profile.copy(host = "failed.example"))
        val persistedDesired = baseline.copy(
            userProfile = baseline.userProfile.copy(selectedCountryCode = "DE"),
        )

        val outcome = VpnSettingsTransactionPolicy.commitRuntimeCandidate(
            preparationBaseline = baseline,
            previousRuntime = previousRuntime,
            candidate = failedCandidate,
            result = VpnSettingsTransactionPolicy.Result.RolledBack,
            persisted = persistedDesired,
        )

        assertTrue(outcome.desiredSelectionChanged)
        assertTrue(outcome.requiresFreshPrepare)
        assertEquals("DE", outcome.persisted.userProfile.selectedCountryCode)
        assertEquals(baseline.profile, outcome.persisted.profile)
        assertEquals(previousRuntime, outcome.runtime)
    }

    @Test
    fun firstFreshReprepareCommitsAgainstItsOwnPreparationBaseline() {
        val initial = DefaultStoredSettingsFactory.create()
        val firstCandidate = initial.copy(profile = initial.profile.copy(host = "first.example"))
        val desiredAfterFirstPrepare = initial.copy(
            userProfile = initial.userProfile.copy(selectedCountryCode = "DE"),
        )
        val firstCommit = VpnSettingsTransactionPolicy.commitRuntimeCandidate(
            preparationBaseline = initial,
            previousRuntime = initial,
            candidate = firstCandidate,
            result = VpnSettingsTransactionPolicy.Result.Accepted,
            persisted = desiredAfterFirstPrepare,
        )
        val secondCandidate = desiredAfterFirstPrepare.copy(
            profile = desiredAfterFirstPrepare.profile.copy(host = "germany.example"),
        )

        val secondCommit = VpnSettingsTransactionPolicy.commitRuntimeCandidate(
            preparationBaseline = desiredAfterFirstPrepare,
            previousRuntime = firstCommit.runtime,
            candidate = secondCandidate,
            result = VpnSettingsTransactionPolicy.Result.Accepted,
            persisted = desiredAfterFirstPrepare,
        )

        assertEquals(false, firstCommit.acceptedForActivation)
        assertEquals(initial.profile, firstCommit.persisted.profile)
        assertTrue(secondCommit.acceptedForActivation)
        assertEquals("germany.example", secondCommit.persisted.profile.host)
    }

    @Test
    fun settingsTransformRunsDecisionAndWriteInsideOneCriticalSection() {
        val lock = Any()
        var stored = 1
        var transformHeldLock = false
        var saveHeldLock = false

        val updated = SettingsAtomicUpdate.transform(
            lock = lock,
            load = { stored },
            transform = { current ->
                transformHeldLock = Thread.holdsLock(lock)
                (current + 1) to "committed"
            },
            save = { value ->
                saveHeldLock = Thread.holdsLock(lock)
                stored = value
            },
        )

        assertTrue(transformHeldLock)
        assertTrue(saveHeldLock)
        assertEquals("committed", updated)
        assertEquals(2, stored)
    }

    @Test
    fun runtimeDomainRollbackRestoresPreviousDomainsWhileCandidateIsStillPersisted() {
        val previous = DefaultStoredSettingsFactory.create()
        val candidate = previous.copy(
            advancedSettings = previous.advancedSettings.copy(
                alwaysOnDomains = listOf("candidate.example"),
            ),
        )

        val outcome = VpnSettingsTransactionPolicy.rollbackRuntimeDomains(previous, candidate, candidate)

        assertEquals(previous.advancedSettings.alwaysOnDomains, outcome.persisted.advancedSettings.alwaysOnDomains)
        assertEquals(false, outcome.requiresReapply)
    }

    @Test
    fun runtimeDomainRollbackPreservesSecondEditAndRequestsReapply() {
        val previous = DefaultStoredSettingsFactory.create()
        val candidate = previous.copy(
            advancedSettings = previous.advancedSettings.copy(alwaysOnDomains = listOf("candidate.example")),
        )
        val persisted = previous.copy(
            selectedPackages = setOf("pending.app"),
            advancedSettings = previous.advancedSettings.copy(alwaysOnDomains = listOf("newer.example")),
        )

        val outcome = VpnSettingsTransactionPolicy.rollbackRuntimeDomains(previous, candidate, persisted)

        assertEquals(listOf("newer.example"), outcome.persisted.advancedSettings.alwaysOnDomains)
        assertEquals(persisted.selectedPackages, outcome.persisted.selectedPackages)
        assertEquals(previous.selectedPackages, outcome.runtime.selectedPackages)
        assertEquals(previous.advancedSettings.alwaysOnDomains, outcome.runtime.advancedSettings.alwaysOnDomains)
        assertEquals(true, outcome.requiresReapply)
    }

    @Test
    fun domainCommitKeepsCapturedApplicationsAndReappliesNewerDomains() {
        val previous = DefaultStoredSettingsFactory.create()
        val candidate = previous.copy(
            advancedSettings = previous.advancedSettings.copy(
                bypassDomains = listOf("candidate.example"),
            ),
        )
        val persisted = previous.copy(
            filterMode = AppFilterMode.ONLY_SELECTED,
            selectedPackages = setOf("fresh.package"),
            advancedSettings = previous.advancedSettings.copy(bypassDomains = listOf("newer.example")),
        )

        val outcome = VpnSettingsTransactionPolicy.acceptRuntimeDomains(candidate, persisted)

        assertEquals(persisted, outcome.persisted)
        assertEquals(candidate.filterMode, outcome.runtime.filterMode)
        assertEquals(candidate.selectedPackages, outcome.runtime.selectedPackages)
        assertEquals(listOf("candidate.example"), outcome.runtime.advancedSettings.bypassDomains)
        assertEquals(listOf("newer.example"), outcome.persisted.advancedSettings.bypassDomains)
        assertEquals(true, outcome.requiresReapply)
    }

    @Test
    fun coreRefreshUsesNewProfileWithoutActivatingPendingAppEdits() {
        val active = DefaultStoredSettingsFactory.create().copy(
            filterMode = AppFilterMode.ALL_EXCEPT_SELECTED,
            selectedPackages = setOf("old.exclusion"),
        )
        val latest = active.copy(filterMode = AppFilterMode.ONLY_SELECTED, selectedPackages = setOf("new.app"))
        val prepared = latest.copy(profile = latest.profile.copy(host = "new.example"))
        val candidate = VpnSettingsTransactionPolicy.withRuntimeApplications(prepared, active)

        val outcome = VpnSettingsTransactionPolicy.commitRuntimeCandidate(
            latest, active, candidate, VpnSettingsTransactionPolicy.Result.Accepted, latest,
        )

        assertTrue(outcome.acceptedForActivation)
        assertEquals(prepared.profile, outcome.runtime.profile)
        assertEquals(active.filterMode, outcome.runtime.filterMode)
        assertEquals(active.selectedPackages, outcome.runtime.selectedPackages)
        assertEquals(latest.filterMode, outcome.persisted.filterMode)
        assertEquals(latest.selectedPackages, outcome.persisted.selectedPackages)
    }

    @Test
    fun newTunnelAppliesItsInstalledPackagesWithoutErasingTheSavedSelection() {
        val active = DefaultStoredSettingsFactory.create()
        val desired = active.copy(
            filterMode = AppFilterMode.ONLY_SELECTED,
            selectedPackages = setOf("installed.app", "gone.app"),
        )
        val candidate = desired.copy(selectedPackages = setOf("installed.app"))

        val outcome = VpnSettingsTransactionPolicy.commitRuntimeCandidate(
            desired, active, candidate, VpnSettingsTransactionPolicy.Result.Accepted, desired,
        )

        assertTrue(outcome.acceptedForActivation)
        assertEquals(candidate.filterMode, outcome.runtime.filterMode)
        assertEquals(candidate.selectedPackages, outcome.runtime.selectedPackages)
        assertEquals(desired.selectedPackages, outcome.persisted.selectedPackages)
    }

    @Test
    fun accountOrDeviceChangeRejectsInFlightCommitEvenWithIdenticalRouteAndPlan() {
        val original = DefaultStoredSettingsFactory.create().copy(
            isAuthenticated = true, backendDeviceId = "device", backendDeviceKey = "key",
        )
        val candidate = original.copy(profile = original.profile.copy(host = "stale.example"))
        for (latest in listOf(
            original.copy(isAuthenticated = false),
            original.copy(userProfile = original.userProfile.copy(backendUserId = "other")),
            original.copy(backendDeviceId = "other"),
            original.copy(backendDeviceKey = "other"),
        )) {
            val outcome = VpnSettingsTransactionPolicy.commitRuntimeCandidate(
                original, original, candidate, VpnSettingsTransactionPolicy.Result.Accepted, latest,
            )
            assertEquals(false, outcome.acceptedForActivation)
            assertEquals(false, outcome.requiresFreshPrepare)
            assertEquals(latest, outcome.persisted)
            assertEquals(original, outcome.runtime)
        }
    }

    @Test
    fun domainRollbackCannotRestoreAnotherAccountsRules() {
        val previous = DefaultStoredSettingsFactory.create()
        val candidate = previous.copy(
            advancedSettings = previous.advancedSettings.copy(bypassDomains = listOf("candidate.example")),
        )
        val latest = candidate.copy(userProfile = candidate.userProfile.copy(backendUserId = "other"))

        val outcome = VpnSettingsTransactionPolicy.rollbackRuntimeDomains(previous, candidate, latest)

        assertEquals(latest, outcome.persisted)
        assertEquals(previous, outcome.runtime)
        assertEquals(false, outcome.requiresReapply)
    }

    @Test
    fun changingManualProtocolWithoutAPinnedEndpointRejectsTheInFlightCandidate() {
        val previous = DefaultStoredSettingsFactory.create().let {
            it.copy(advancedSettings = it.advancedSettings.copy(
                ruRelayEnabled = false, gamingModeEnabled = false,
                protocol = VpnProtocol.REALITY, endpointSelectionMode = EndpointSelectionMode.MANUAL,
                manualEndpointCode = "", manualEndpointGroupKey = "",
            ))
        }
        val desired = previous.copy(advancedSettings = previous.advancedSettings.copy(protocol = VpnProtocol.NAIVE))
        val candidate = previous.copy(profile = previous.profile.copy(host = "stale.example"))
        val commit = VpnSettingsTransactionPolicy.commitRuntimeCandidate(
            previous, previous, candidate, VpnSettingsTransactionPolicy.Result.Accepted, desired,
        )
        assertEquals(false, commit.acceptedForActivation)
        assertTrue(commit.requiresFreshPrepare)
        assertEquals(desired, commit.persisted)
    }

    @Test
    fun manualSelectionChangeRejectsPreparedCandidateProfileAndRequestsFreshPrepare() {
        val previous = DefaultStoredSettingsFactory.create()
        val candidate = previous.copy(
            profile = previous.profile.copy(host = "stale-candidate.example"),
            advancedSettings = previous.advancedSettings.copy(manualEndpointCode = "old-manual"),
        )
        val persisted = previous.copy(
            advancedSettings = previous.advancedSettings.copy(manualEndpointCode = "new-manual"),
        )

        val committed = VpnSettingsTransactionPolicy.commitRuntimeCandidate(
            previous, previous, candidate, VpnSettingsTransactionPolicy.Result.Accepted, persisted,
        ).persisted

        assertEquals(previous.profile, committed.profile)
        assertEquals("new-manual", committed.advancedSettings.manualEndpointCode)
        assertEquals(true, VpnSettingsTransactionPolicy.candidateBecameStale(previous, persisted))
    }

    @Test
    fun planOrServerChangeRejectsPreparedCandidateProfileAndRequestsFreshPrepare() {
        val previous = DefaultStoredSettingsFactory.create()
        val candidate = previous.copy(profile = previous.profile.copy(host = "stale-candidate.example"))
        val persisted = previous.copy(
            userProfile = previous.userProfile.copy(selectedCountryCode = "DE"),
        )

        val committed = VpnSettingsTransactionPolicy.commitRuntimeCandidate(
            previous, previous, candidate, VpnSettingsTransactionPolicy.Result.Accepted, persisted,
        ).persisted

        assertEquals(previous.profile, committed.profile)
        assertEquals("DE", committed.userProfile.selectedCountryCode)
        assertEquals(true, VpnSettingsTransactionPolicy.candidateBecameStale(previous, persisted))
    }

    @Test
    fun sessionUsingCachedDeviceDoesNotOverwriteNewRoleDuringRecovery() {
        val previous = DefaultStoredSettingsFactory.create().copy(
            backendDeviceId = "device", backendDeviceAccessRole = "owner",
        )
        val selected = previous.copy(profile = previous.profile.copy(host = "new.example"))
        val persisted = previous.copy(backendDeviceAccessRole = "invited", backendAccessToken = "rotated")
        val merged = VpnSettingsTransactionPolicy.commitRuntimeCandidate(
            previous, previous, selected, VpnSettingsTransactionPolicy.Result.Accepted, persisted,
        ).persisted
        assertEquals("invited", merged.backendDeviceAccessRole)
        assertEquals(selected.profile, merged.profile)
        val differentDevice = selected.copy(backendDeviceId = "registered")
        val registered = VpnSettingsTransactionPolicy.commitRuntimeCandidate(
            previous, previous, differentDevice, VpnSettingsTransactionPolicy.Result.Accepted, persisted,
        ).persisted
        assertEquals("owner", registered.backendDeviceAccessRole)
        assertEquals("registered", registered.backendDeviceId)
        assertEquals("rotated", registered.backendAccessToken)
    }

    @Test
    fun rollbackCannotReplaceAnotherDevicesTransport() {
        val old = DefaultStoredSettingsFactory.create().copy(backendDeviceId = "old", backendDeviceAccessRole = "owner")
        val updated = old.copy(
            backendDeviceId = "active", backendDeviceAccessRole = "invited",
            profile = old.profile.copy(host = "active.example"),
            userProfile = old.userProfile.copy(selectedPlanCodeRaw = "free-new"),
        )
        val result = VpnSettingsTransactionPolicy.commitRuntimeCandidate(
            updated, old, updated, VpnSettingsTransactionPolicy.Result.RolledBack, updated,
        )
        assertEquals(updated, result.persisted)
    }

    @Test
    fun runtimeCommitPreservesUserSettingsSavedWhileCandidateWasPreparing() {
        val previous = DefaultStoredSettingsFactory.create()
        val candidate = previous.copy(
            profile = previous.profile.copy(host = "candidate.example"),
            selectedPackages = setOf("stale.package"),
            advancedSettings = previous.advancedSettings.copy(manualEndpointCode = "candidate-endpoint"),
        )
        val persisted = previous.copy(
            filterMode = AppFilterMode.ONLY_SELECTED,
            selectedPackages = setOf("fresh.package"),
            advancedSettings = previous.advancedSettings.copy(
                bypassDomains = listOf("lan.example"),
            ),
        )

        val committed = VpnSettingsTransactionPolicy.commitRuntimeCandidate(
            previous, previous, candidate, VpnSettingsTransactionPolicy.Result.Accepted, persisted,
        ).persisted

        assertEquals("candidate.example", committed.profile.host)
        assertEquals(AppFilterMode.ONLY_SELECTED, committed.filterMode)
        assertEquals(setOf("fresh.package"), committed.selectedPackages)
        assertEquals("candidate-endpoint", committed.advancedSettings.manualEndpointCode)
        assertEquals(listOf("lan.example"), committed.advancedSettings.bypassDomains)
    }

    @Test
    fun rollbackRestoresThePreviousTransportAndKeepsTheRefreshedAccount() {
        val previous = DefaultStoredSettingsFactory.create()
        val failed = previous.copy(profile = previous.profile.copy(host = "failed.example"))
        val latest = failed.copy(backendAccessToken = "rotated")

        val outcome = VpnSettingsTransactionPolicy.commitRuntimeCandidate(
            previous, previous, failed, VpnSettingsTransactionPolicy.Result.RolledBack, latest,
        )

        assertEquals(previous, outcome.runtime)
        assertEquals(previous.profile, outcome.persisted.profile)
        assertEquals("rotated", outcome.persisted.backendAccessToken)
    }
}

private class RecordingStore(
    var current: StoredSettings,
) : AtomicStoredSettingsStore {
    var updateCount: Int = 0

    override fun load(): StoredSettings = current

    override fun <R> updateAndReturn(transform: (StoredSettings) -> Pair<StoredSettings, R>): R {
        updateCount += 1
        val (updated, result) = transform(current)
        current = updated
        return result
    }
}
