package com.noki.vpn.vpn

import com.noki.vpn.data.AtomicStoredSettingsStore
import com.noki.vpn.data.SettingsRepository
import com.noki.vpn.data.StoredSettings
import com.noki.vpn.data.VpnConnectionState
import kotlinx.coroutines.CancellationException

/** Persists changes only while the service that prepared them still owns the public state. */
internal class VpnRuntimeSettings(
    private val store: AtomicStoredSettingsStore,
    private val runtime: VpnConnectionOrchestrator,
    private val scheduler: DelayedTaskScheduler,
    private val publication: VpnServicePublication,
    private val refreshSelection: () -> Unit,
    private val reapplyDomains: () -> Unit,
) {
    private val selection = Any()
    private val domains = Any()

    fun cancel() {
        scheduler.cancel(selection)
        scheduler.cancel(domains)
    }

    private fun scheduleFreshSelectionPrepare() {
        scheduler.schedule(selection, RETRY_DELAY_MS) {
            if (!publication.isCurrent() || runtime.currentState() != VpnConnectionState.CONNECTED ||
                runtime.currentTunnel() == null
            ) return@schedule
            if (runtime.transitionSnapshot().active) scheduleFreshSelectionPrepare() else refreshSelection()
        }
    }

    fun scheduleDomainReapply() {
        scheduler.schedule(domains, RETRY_DELAY_MS) {
            if (publication.isCurrent() && runtime.currentTunnel() != null) reapplyDomains()
        }
    }

    fun commit(
        preparationBaseline: StoredSettings,
        candidate: StoredSettings,
        result: VpnSettingsTransactionPolicy.Result,
    ): VpnSettingsTransactionPolicy.RuntimeCommitOutcome {
        val previousRuntime = runtime.currentSettings() ?: preparationBaseline
        val outcome = publication.ifCurrent {
            store.updateAndReturn { persisted ->
                VpnSettingsTransactionPolicy.commitRuntimeCandidate(
                    previousRuntime = previousRuntime,
                    preparationBaseline = preparationBaseline,
                    candidate = candidate,
                    result = result,
                    persisted = persisted,
                ).let { it.persisted to it }
            }
        } ?: throw CancellationException("service_owner_changed")
        runtime.updateSettings(outcome.runtime)
        if (outcome.requiresFreshPrepare) scheduleFreshSelectionPrepare()
        if (outcome.requiresDomainReapply) scheduleDomainReapply()
        return outcome
    }

    fun acceptDomains(repository: SettingsRepository, candidate: StoredSettings): StoredSettings {
        val outcome = publication.ifCurrent {
            repository.updateAndReturn { persisted ->
                VpnSettingsTransactionPolicy.acceptRuntimeDomains(candidate, persisted).let { it.persisted to it }
            }
        } ?: throw CancellationException("service_owner_changed")
        applyDomains(outcome)
        return outcome.runtime
    }

    fun restoreDomains(repository: SettingsRepository, previous: StoredSettings, candidate: StoredSettings) {
        val outcome = publication.ifCurrent {
            repository.updateAndReturn { persisted ->
                VpnSettingsTransactionPolicy.rollbackRuntimeDomains(previous, candidate, persisted).let { it.persisted to it }
            }
        } ?: return
        applyDomains(outcome)
    }

    private fun applyDomains(outcome: VpnSettingsTransactionPolicy.RuntimeDomainOutcome) {
        runtime.updateSettings(outcome.runtime)
        if (outcome.requiresReapply) scheduleDomainReapply()
    }

    private companion object {
        const val RETRY_DELAY_MS = 500L
    }
}
