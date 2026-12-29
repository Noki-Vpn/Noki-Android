package com.noki.vpn.vpn

import android.content.Context
import com.noki.vpn.data.AppFilterMode
import com.noki.vpn.data.StoredSettings

internal sealed interface AppVpnRoutingRules {
    val removedPackages: Set<String>

    data class Ready(
        val allowedPackages: Set<String> = emptySet(),
        val disallowedPackages: Set<String> = emptySet(),
        override val removedPackages: Set<String> = emptySet(),
    ) : AppVpnRoutingRules {
        val requiresOwnerCheck: Boolean
            get() = allowedPackages.isNotEmpty() || disallowedPackages.size > 1

        fun capturesSameAppsAs(other: AppVpnRoutingRules): Boolean =
            other is Ready && allowedPackages == other.allowedPackages &&
                disallowedPackages == other.disallowedPackages
    }

    data class Rejected(
        val failureReason: String,
        override val removedPackages: Set<String>,
    ) : AppVpnRoutingRules
}

internal object AppVpnRoutingPolicy {
    const val EMPTY_ONLY_SELECTED_REASON = "empty_selected_apps"
    const val OWNER_CHECK_UNAVAILABLE_REASON = "app_owner_check_unavailable"

    fun rules(
        appPackageName: String,
        filterMode: AppFilterMode,
        selectedPackages: Set<String>,
        isInstalled: (String) -> Boolean = { true },
    ): AppVpnRoutingRules {
        val normalized = selectedPackages
            .asSequence()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .filterNot { it == appPackageName }
            .toSet()
        val selected = normalized.filter(isInstalled).toSet()
        val removed = normalized - selected

        return when (filterMode) {
            AppFilterMode.ALL_APPS -> AppVpnRoutingRules.Ready(
                disallowedPackages = setOf(appPackageName),
                removedPackages = removed,
            )

            AppFilterMode.ONLY_SELECTED -> {
                if (selected.isEmpty()) {
                    AppVpnRoutingRules.Rejected(
                        failureReason = EMPTY_ONLY_SELECTED_REASON,
                        removedPackages = removed,
                    )
                } else {
                    AppVpnRoutingRules.Ready(
                        allowedPackages = selected,
                        removedPackages = removed,
                    )
                }
            }

            AppFilterMode.ALL_EXCEPT_SELECTED -> AppVpnRoutingRules.Ready(
                disallowedPackages = setOf(appPackageName) + selected,
                removedPackages = removed,
            )
        }
    }
}

internal fun Context.installedPackageRules(settings: StoredSettings): AppVpnRoutingRules =
    AppVpnRoutingPolicy.rules(
        appPackageName = packageName,
        filterMode = settings.filterMode,
        selectedPackages = settings.selectedPackages,
        isInstalled = { candidate ->
            runCatching { packageManager.getApplicationInfo(candidate, 0) }.isSuccess
        },
    )

internal fun Context.normalizeInstalledPackages(
    settings: StoredSettings,
    routingRules: AppVpnRoutingRules = installedPackageRules(settings),
): StoredSettings {
    return if (routingRules.removedPackages.isEmpty()) {
        settings
    } else {
        settings.copy(selectedPackages = settings.selectedPackages - routingRules.removedPackages)
    }
}
