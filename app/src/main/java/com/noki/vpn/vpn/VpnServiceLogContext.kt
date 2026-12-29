package com.noki.vpn.vpn

import com.noki.vpn.data.AppLanguage
import com.noki.vpn.data.EndpointRankingPolicy
import com.noki.vpn.data.SettingsRepository
import com.noki.vpn.data.StoredSettings
import com.noki.vpn.data.VpnConnectionState
import java.util.Locale

internal object VpnServiceLogContext {
    fun serverLabel(settings: StoredSettings): String {
        if (settings.advancedSettings.multiHop.enabled) return "MultiHop"
        return serverLabel(
            selectedServerCode = settings.userProfile.selectedServerCode,
            remark = settings.profile.remark,
            language = settings.personalizationSettings.language,
        )
    }

    fun serverLabel(
        selectedServerCode: String,
        remark: String,
        language: AppLanguage,
    ): String {
        val serverName = remark.trim().removePrefix("Noki ").replace("_", " ").trim()
        if (serverName.isNotBlank() && serverName != "VPN") return serverName
        val code = selectedServerCode.trim().lowercase()
        return when (code) {
            "lv", "latvia" -> if (language == AppLanguage.RU) "Латвия" else "Latvia"
            "de", "germany" -> if (language == AppLanguage.RU) "Германия" else "Germany"
            "nl", "netherlands" -> if (language == AppLanguage.RU) "Нидерланды" else "Netherlands"
            "fi", "finland" -> if (language == AppLanguage.RU) "Финляндия" else "Finland"
            "pl", "poland" -> if (language == AppLanguage.RU) "Польша" else "Poland"
            "us", "usa", "united-states" -> if (language == AppLanguage.RU) "США" else "USA"
            else -> selectedServerCode.uppercase()
        }
    }

    fun startDetails(
        generationId: Long,
        runtimeMode: VpnRuntimeMode,
        settings: StoredSettings,
        networkKind: EndpointRankingPolicy.NetworkKind,
        underlay: UnderlyingNetworkSnapshot?,
    ): String = buildString {
        append("generation=").append(generationId)
        append("; runtime_mode=").append(runtimeMode.name.lowercase(Locale.ROOT))
        append("; endpoint=").append(settings.profile.endpointCode)
        append("; proxy_type=").append(settings.profile.proxyType)
        append("; transport=").append(settings.profile.transport)
        append("; transport_mode=").append(settings.profile.transportMode)
        append("; security=").append(settings.profile.security)
        append("; port=").append(settings.profile.port)
        append("; network_kind=").append(networkKind.name.lowercase(Locale.ROOT))
        append("; underlay=").append(underlay?.details.orEmpty())
    }

    fun failureDetails(
        reason: String,
        error: Throwable?,
        runtimeMode: VpnRuntimeMode,
        state: VpnConnectionState,
        settings: StoredSettings?,
        networkKind: EndpointRankingPolicy.NetworkKind,
        underlay: UnderlyingNetworkSnapshot?,
    ): String = buildString {
        append("reason=").append(reason)
        append("; error=").append(error?.javaClass?.name.orEmpty())
        append(":").append(error?.message.orEmpty())
        append("; runtime_mode=").append(runtimeMode.name.lowercase(Locale.ROOT))
        append("; state=").append(state.name.lowercase(Locale.ROOT))
        append("; endpoint=").append(settings?.profile?.endpointCode.orEmpty())
        append("; network_kind=").append(networkKind.name.lowercase(Locale.ROOT))
        append("; underlay=").append(underlay?.details.orEmpty())
    }

    fun logNetworkChange(
        repository: SettingsRepository,
        serverLabel: String,
        previousKind: EndpointRankingPolicy.NetworkKind,
        next: UnderlyingNetworkSnapshot,
    ) {
        repository.recordAppLog(
            category = "vpn",
            level = "info",
            message = "endpoint_network_changed",
            details = buildString {
                append("from=${previousKind.name.lowercase(Locale.ROOT)}; ")
                append("to=${next.kind.name.lowercase(Locale.ROOT)}")
                append("; underlying_changed=true")
                append("; vpn_metered=${next.vpnShouldBeMetered}")
                append("; underlay=${next.details}")
            },
            serverCountry = serverLabel,
        )
    }
}
