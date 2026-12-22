package com.noki.vpn.ui

import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.noki.vpn.data.AppFilterMode
import com.noki.vpn.data.AppLanguage
import com.styropyr0.prismal.sources.PrismalGlassLayer

@Composable
internal fun AdvancedFilterCard(
    mode: AppFilterMode,
    language: AppLanguage,
    selectedCount: Int,
    backdrop: PrismalGlassLayer?,
    onModeChanged: (AppFilterMode) -> Unit,
    onConfigure: () -> Unit,
) {
    val options = listOf(
        AppFilterMode.ALL_APPS to tr(language, "Все приложения", "All apps"),
        AppFilterMode.ONLY_SELECTED to tr(language, "Только отмеченные", "Selected only"),
        AppFilterMode.ALL_EXCEPT_SELECTED to tr(language, "Кроме отмеченных", "Except selected"),
    )
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        NokiPanel(Modifier.selectableGroup(), backdrop) {
            options.forEachIndexed { index, (optionMode, label) ->
                if (index > 0) NokiRule()
                NokiChoiceRow(label, selected = mode == optionMode, onClick = { onModeChanged(optionMode) })
            }
        }
        NokiPanel(backdrop = backdrop, tint = NokiControlSelected) {
            NokiRow(tr(language, "Выбор приложений", "Choose apps"), onConfigure,
                value = tr(language, "Выбрано $selectedCount", "$selectedCount selected"),
                valueColor = NokiOnAccent)
        }
    }
}

@Composable
internal fun AdvancedDomainRuleWideCard(
    title: String, count: Int, language: AppLanguage, onConfigure: () -> Unit, summary: String? = null,
) {
    NokiRow(title, onConfigure, subtitle = summary, value = "$count ${domainLabel(language, count)}")
}

internal fun domainLabel(language: AppLanguage, count: Int): String {
    if (language != AppLanguage.RU) {
        return if (count == 1) "domain" else "domains"
    }
    val mod10 = count % 10
    val mod100 = count % 100
    return when {
        mod10 == 1 && mod100 != 11 -> "домен"
        mod10 in 2..4 && mod100 !in 12..14 -> "домена"
        else -> "доменов"
    }
}

internal fun customRuleSummary(language: AppLanguage, count: Int): String =
    tr(language, "Правила пользователя: $count", "Custom rules: $count")
