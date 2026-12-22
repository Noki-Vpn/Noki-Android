package com.noki.vpn.ui

import com.noki.vpn.AppUiState
import com.noki.vpn.SettingsPreparedStatePolicy
import com.noki.vpn.data.AppLanguage
import com.noki.vpn.data.DailyStats
import com.noki.vpn.data.TrafficFormat
import com.noki.vpn.data.UserProfile
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

internal enum class AccountPlanTitleStyle {
    BackendColor,
    BackendMetallic,
    PremiumMetallic,
}

internal data class AccountPresentation(
    val username: String,
    val email: String,
    val avatarUri: String?,
    val isInvitedDevice: Boolean,
    val planTitle: String,
    val planColorArgb: Long,
    val planTitleStyle: AccountPlanTitleStyle,
    val isFree: Boolean,
    val expirationDateLabel: String,
    val usageLabel: String,
    val remainingPercent: Int,
    val remainingFraction: Float,
    val remainingExplanation: String,
    val usedExplanation: String,
    val settingsTraffic: SettingsTrafficPresentation,
    val shared: SharedTraffic,
)

internal data class SettingsTrafficPresentation(
    val title: String,
    val dailyBytes: List<Long>,
    val lastThirtyDaysLabel: String,
    val lastThirtyDaysCaption: String,
)

internal data class SharedTraffic(
    val used: TrafficFormat.Amount?,
    val limit: String,
    val remaining: TrafficFormat.Amount?,
    val remainingFraction: Float?,
    val remainingPercent: String?,
) {
    val summary: String get() = remaining?.let { "${it.label} · $remainingPercent" } ?: used?.label ?: "—"

    companion object {
        fun from(profile: UserProfile, language: AppLanguage): SharedTraffic {
            val used = profile.sharedTrafficUsedGb?.takeIf { it.isFinite() && it >= 0.0 }
            val limit = profile.sharedTrafficLimitGb?.takeIf { it.isFinite() && it > 0.0 }
            val unit = if (language == AppLanguage.RU) "ГБ" else "GB"
            fun amount(value: Double): String {
                val n = value.formatMetricValue()
                return if (language == AppLanguage.RU) n.replace('.', ',') else n
            }
            val remaining = if (used != null && limit != null) (limit - used).coerceAtLeast(0.0) else null
            val fraction = if (remaining != null && limit != null) remaining / limit else null
            return SharedTraffic(
                used = used?.let { TrafficFormat.Amount(amount(it), unit) },
                limit = limit?.let { "${amount(it)} $unit" } ?: "∞",
                remaining = remaining?.let { TrafficFormat.Amount(amount(it), unit) },
                remainingFraction = fraction?.toFloat(),
                remainingPercent = fraction?.let { "${amount(it * 100.0)}%" },
            )
        }
    }
}

internal object AccountPresentationPolicy {
    fun prepare(
        state: AppUiState,
        today: LocalDate = LocalDate.now(),
    ): AccountPresentation {
        val language = state.personalizationSettings.language
        val settings = SettingsPreparedStatePolicy.prepare(state)
        val isFree = SettingsPreparedStatePolicy.isFreePlan(state)
        val used = validTraffic(state.userProfile.trafficUsedGb)
        val limit = validTraffic(state.userProfile.trafficLimitGb)
        val unlimited = !isFree && limit == null
        val remainingFraction = when {
            unlimited -> 1f
            limit == null || limit <= 0.0 -> 0f
            used == null -> 1f
            else -> (1.0 - used / limit).coerceIn(0.0, 1.0).toFloat()
        }
        val remainingPercent = (remainingFraction * 100f).roundToInt().coerceIn(0, 100)
        val usedAmount = TrafficFormat.gigabytes(used, language)
        val limitAmount = if (unlimited) TrafficFormat.Amount("∞", usedAmount.unit)
            else TrafficFormat.gigabytes(limit, language)
        val usageLabel = if (usedAmount.unit == limitAmount.unit) {
            "${usedAmount.value} / ${limitAmount.label}"
        } else {
            "${usedAmount.label} / ${limitAmount.label}"
        }
        val dailyBytes = thirtyDays(state.dailyStats, today)

        return AccountPresentation(
            username = settings.username,
            email = settings.email,
            avatarUri = settings.avatarUri,
            isInvitedDevice = settings.isInvitedDevice,
            planTitle = settings.planTitle,
            planColorArgb = settings.profileGradientColorArgb,
            planTitleStyle = planTitleStyle(state),
            isFree = isFree,
            expirationDateLabel = expirationDateLabel(
                state.userProfile.subscriptionExpiresAt,
                isFree, language,
            ),
            usageLabel = usageLabel,
            remainingPercent = remainingPercent,
            remainingFraction = remainingFraction,
            remainingExplanation = if (state.userProfile.freeLocationsOnly) tr(language, "Доступны только Free-локации", "Only Free locations are available") else tr(
                language,
                "Осталось: $remainingPercent% трафика",
                "Remaining: $remainingPercent% traffic",
            ),
            usedExplanation = tr(
                language,
                "Израсходовано: ${usedAmount.label} из ${limitAmount.label}",
                "Used: ${usedAmount.label} of ${limitAmount.label}",
            ),
            settingsTraffic = SettingsTrafficPresentation(
                title = tr(language, "Статистика использования", "Usage statistics"),
                dailyBytes = dailyBytes,
                lastThirtyDaysLabel = TrafficFormat.gigabytes(dailyBytes.sum() / TrafficFormat.BYTES_PER_GB, language).label,
                lastThirtyDaysCaption = tr(language, "За 30 дней", "Last 30 days"),
            ),
            shared = SharedTraffic.from(state.userProfile, language),
        )
    }

    internal fun thirtyDays(stats: List<DailyStats>, today: LocalDate): List<Long> {
        val days = LongArray(30)
        val start = today.toEpochDay() - days.lastIndex
        for (day in stats) {
            val date = runCatching { LocalDate.parse(day.date) }.getOrNull() ?: continue
            val index = date.toEpochDay() - start
            if (index in 0L..days.lastIndex.toLong()) days[index.toInt()] += day.totalBytes.coerceAtLeast(0L)
        }
        return days.asList()
    }

    private fun planTitleStyle(state: AppUiState): AccountPlanTitleStyle {
        return if (SettingsPreparedStatePolicy.isFreePlan(state)) {
            AccountPlanTitleStyle.BackendColor
        } else if (SettingsPreparedStatePolicy.currentPlanTier(state) == "premium") {
            AccountPlanTitleStyle.PremiumMetallic
        } else {
            AccountPlanTitleStyle.BackendMetallic
        }
    }

    internal fun expirationDateLabel(expiresAt: String?, isFree: Boolean, language: AppLanguage): String {
        if (isFree) return "--"
        return historyDate(expiresAt, language).ifBlank { "--" }
    }

    internal fun historyDate(value: String?, language: AppLanguage, pattern: String = "d MMMM yyyy"): String {
        val date = parseInstant(value)?.atZone(ZoneId.systemDefault()) ?: return ""
        val locale = if (language == AppLanguage.RU) java.util.Locale.forLanguageTag("ru") else java.util.Locale.ENGLISH
        return date.format(DateTimeFormatter.ofPattern(pattern, locale))
    }

    private fun parseInstant(value: String?): Instant? {
        if (value.isNullOrBlank()) return null
        return runCatching { OffsetDateTime.parse(value).toInstant() }
            .getOrElse { runCatching { Instant.parse(value) }.getOrNull() }
    }

    private fun validTraffic(value: Double?): Double? =
        value?.takeIf { it.isFinite() && it >= 0.0 }

    private fun tr(language: AppLanguage, russian: String, english: String): String =
        if (language == AppLanguage.RU) russian else english

}
