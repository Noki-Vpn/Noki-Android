package com.noki.vpn.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noki.vpn.AppUiState
import com.noki.vpn.MainViewModel
import com.noki.vpn.R
import com.noki.vpn.data.AppLanguage
import com.noki.vpn.data.DomainRulePolicy
import com.styropyr0.prismal.sources.PrismalGlassLayer

enum class SiteRulesMode {
    ALWAYS_ON,
    BYPASS,
}

internal fun siteRuleValidationError(
    value: String,
    domains: List<String>,
    editingDomain: String?,
    language: AppLanguage,
): String? {
    if (value.isBlank()) {
        return tr(language, "Введите домен", "Enter a domain")
    }
    val normalized = DomainRulePolicy.normalize(value)
        ?: return tr(language, "Введите корректный домен", "Enter a valid domain")
    val editingNormalized = editingDomain?.let(DomainRulePolicy::normalize)
    val duplicate = normalized != editingNormalized &&
        domains.any { DomainRulePolicy.normalize(it) == normalized }
    return if (duplicate) {
        tr(language, "Этот домен уже добавлен в список", "This domain is already in the list")
    } else {
        null
    }
}

@Composable
fun SiteRulesScreen(
    state: AppUiState,
    viewModel: MainViewModel,
    mode: SiteRulesMode,
    sharedBackdrop: PrismalGlassLayer? = null,
    liveGlassEnabled: Boolean = true,
    showBackground: Boolean = true,
) {
    val language = state.personalizationSettings.language
    val domains = when (mode) {
        SiteRulesMode.ALWAYS_ON -> state.advancedSettings.alwaysOnDomains
        SiteRulesMode.BYPASS -> state.advancedSettings.bypassDomains
    }
    var input by rememberSaveable(mode) { mutableStateOf("") }
    var editingDomain by rememberSaveable(mode) { mutableStateOf<String?>(null) }
    var inputError by rememberSaveable(mode) { mutableStateOf<String?>(null) }
    val preset = DomainRulePolicy.RUSSIAN_RESOURCES_RULE
    val hasPreset = mode == SiteRulesMode.BYPASS
    val userRules = remember(domains, mode) { domains.filterNot { hasPreset && it == preset } }
    val backdrop = sharedBackdrop.takeIf { liveGlassEnabled }
    fun clearEditor() {
        input = ""
        editingDomain = null
        inputError = null
    }
    fun submit() {
        val oldDomain = editingDomain
        inputError = siteRuleValidationError(input, domains, oldDomain, language)
        if (inputError != null) return
        val saved = if (oldDomain == null) {
            when (mode) {
                SiteRulesMode.ALWAYS_ON -> viewModel.addAlwaysOnDomain(input)
                SiteRulesMode.BYPASS -> viewModel.addBypassDomain(input)
            }
        } else {
            when (mode) {
                SiteRulesMode.ALWAYS_ON -> viewModel.updateAlwaysOnDomain(oldDomain, input)
                SiteRulesMode.BYPASS -> viewModel.updateBypassDomain(oldDomain, input)
            }
        }
        if (!saved) {
            inputError = if (input.trim().startsWith("regexp:", ignoreCase = true)) {
                tr(language, "Проверьте синтаксис регулярного выражения RE2", "Check the RE2 expression syntax")
            } else {
                tr(language, "В базе GeoSite нет подходящих доменов", "No matching domains in the GeoSite database")
            }
            return
        }
        clearEditor()
    }

    BoxWithConstraints(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
        val tv = isTelevision && maxWidth >= 720.dp
        val metrics = primaryMetrics(if (tv) maxWidth / 2 else maxWidth)
        if (showBackground) HomeBackground(liveGlassEnabled)
        val add = tr(language, "Добавить домен", "Add domain")
        val placeholder = tr(language, "Введите домен", "Enter a domain")
        @Composable fun ColumnScope.Editor() {
            NokiHeader(titleForMode(language, mode), viewModel::goBack)
            Text(subtitleForMode(language, mode), color = NokiTextSecondary,
                fontSize = 14.sp, lineHeight = 20.sp)
            Text(tr(language, "Новый домен", "New domain"), color = NokiTextSecondary, fontSize = 13.sp)
            AuthInputField(if (editingDomain == null) input else "", { input = it; inputError = null },
                placeholder, KeyboardType.Uri, Modifier.fillMaxWidth().height(56.dp))
            if (editingDomain == null) inputError?.let {
                Text(it, Modifier.padding(top = 6.dp), color = NokiError, fontSize = 13.sp)
            }
            NokiActionButton(add, ::submit)
        }
        @Composable fun Rules(modifier: Modifier) {
            LazyColumn(
                modifier,
                contentPadding = PaddingValues(top = 8.dp, bottom = metrics.bottomNavigationSpace + 20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                if (!tv) item {
                    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) { Editor() }
                }
                if (userRules.isEmpty() && !hasPreset) {
                    item {
                        Column(Modifier.fillMaxWidth().padding(vertical = 72.dp),
                            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Icon(painterResource(R.drawable.settings_advanced_icon), null,
                                Modifier.size(48.dp).background(NokiAccentPrimary.copy(alpha = .14f), RoundedCornerShape(16.dp))
                                    .padding(12.dp), tint = NokiTextPrimary)
                            Text(tr(language, "Правил пока нет", "No rules yet"), color = NokiTextPrimary, fontSize = 18.sp)
                            Text(tr(language, "Добавьте домен в поле выше.", "Enter a domain above."),
                                color = NokiTextSecondary, fontSize = 14.sp)
                        }
                    }
                } else {
                    item {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp)) {
                            Text(tr(language, "Правила пользователя", "Custom rules"), Modifier.weight(1f),
                                color = NokiTextSecondary, fontSize = 14.sp)
                            Text("${userRules.size} ${domainLabel(language, userRules.size)}",
                                color = NokiAccentPrimary, fontSize = 13.sp)
                        }
                    }
                }
                if (hasPreset) item(key = preset) {
                    SiteRuleRow(preset, language, backdrop, liveGlassEnabled, preset in domains, {}, {
                        if (preset in domains) viewModel.removeBypassDomain(preset) else viewModel.addBypassDomain(preset)
                    })
                }
                items(userRules, key = { it }) { domain ->
                    SiteRuleRow(domain, language, backdrop, liveGlassEnabled,
                        onEdit = { editingDomain = domain; input = domain; inputError = null },
                        onDelete = {
                            when (mode) {
                                SiteRulesMode.ALWAYS_ON -> viewModel.removeAlwaysOnDomain(domain)
                                SiteRulesMode.BYPASS -> viewModel.removeBypassDomain(domain)
                            }
                            if (editingDomain == domain) clearEditor()
                        },
                    )
                }
            }
        }
        if (tv) {
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(top = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)) { Editor() }
                Rules(Modifier.weight(1f).padding(top = 58.dp))
            }
        } else {
            Rules(Modifier.align(Alignment.TopCenter).width(metrics.contentWidth))
        }
        if (editingDomain != null) {
            NokiSheet(tr(language, "Редактировать домен", "Edit domain"), language, ::clearEditor) {
                Text(tr(language, "Домен", "Domain"), color = NokiTextSecondary, fontSize = 13.sp)
                AuthInputField(input, { input = it; inputError = null }, placeholder, KeyboardType.Uri,
                    Modifier.fillMaxWidth().height(56.dp))
                inputError?.let { Text(it, color = NokiError, fontSize = 13.sp) }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    SettingsDialogButton(tr(language, "Отмена", "Cancel"), 1f, false, Modifier.weight(1f), onClick = ::clearEditor)
                    SettingsDialogButton(tr(language, "Сохранить", "Save"), 1f, false, Modifier.weight(1f),
                        primary = true, onClick = ::submit)
                }
            }
        }
    }
}

@Composable
internal fun SiteRuleRow(
    domain: String,
    language: AppLanguage,
    backdrop: PrismalGlassLayer?,
    liveGlassEnabled: Boolean,
    russianResourcesEnabled: Boolean? = null,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val builtin = russianResourcesEnabled != null && domain == DomainRulePolicy.RUSSIAN_RESOURCES_RULE
    NokiPanel(backdrop = backdrop.takeIf { liveGlassEnabled }) {
        Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(if (builtin) tr(language, "Российские ресурсы", "Russian resources") else domain,
                    color = NokiTextPrimary, fontSize = 16.sp, lineHeight = 21.sp)
                if (builtin && russianResourcesEnabled == true) {
                    Text(tr(language, "Всегда напрямую", "Always direct"), color = NokiTextSecondary, fontSize = 12.sp)
                }
            }
            if (builtin) {
                NokiLiquidToggle(russianResourcesEnabled == true, { onDelete() }, backdrop, liveGlassEnabled,
                    modifier = Modifier.padding(horizontal = 8.dp))
            } else {
                TextButton(onClick = onEdit) { Text(tr(language, "Изм.", "Edit"), color = NokiAccentPrimary) }
                IconButton(onClick = onDelete) {
                    Icon(painterResource(R.drawable.personalization_avatar_delete_icon),
                        tr(language, "Удалить", "Delete"), Modifier.size(20.dp), tint = NokiError)
                }
            }
        }
    }
}

private fun titleForMode(language: AppLanguage, mode: SiteRulesMode): String {
    return when (mode) {
        SiteRulesMode.ALWAYS_ON -> tr(language, "Всегда включать", "Always on")
        SiteRulesMode.BYPASS -> tr(language, "Всегда выключать", "Always off")
    }
}

private fun subtitleForMode(language: AppLanguage, mode: SiteRulesMode): String {
    return when (mode) {
        SiteRulesMode.ALWAYS_ON -> tr(language, "Эти домены всегда будут идти через VPN", "These domains always use VPN")
        SiteRulesMode.BYPASS -> tr(language, "Эти домены всегда будут идти без VPN", "These domains always bypass VPN")
    }
}
