package com.noki.vpn.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noki.vpn.AppDestination
import com.noki.vpn.AppUiState
import com.noki.vpn.MainViewModel
import com.noki.vpn.data.InstallOnboardingStep
import com.styropyr0.prismal.sources.rememberPrismalGlassLayer

@Composable
internal fun InstallOnboardingScreen(state: AppUiState, viewModel: MainViewModel) {
    val language = state.personalizationSettings.language
    val step = state.installOnboardingStep
    if (step != InstallOnboardingStep.CONSENT && step != InstallOnboardingStep.ROUTING) return
    val consent = step == InstallOnboardingStep.CONSENT
    val liveGlassEnabled = state.personalizationSettings.glassMode.liveGlassEnabled
    val backdrop = LocalNokiBackdrop.current ?: rememberPrismalGlassLayer()
    val uriHandler = LocalUriHandler.current

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val metrics = primaryMetrics(maxWidth)
        val wide = useWideHome(maxWidth, maxHeight)
        val compact = wide && !consent
        val height = maxHeight
        Column(
            Modifier.align(Alignment.TopCenter)
                .width(if (wide) 450.dp else metrics.contentWidth)
                .verticalScroll(rememberScrollState()).heightIn(min = height)
                .safeDrawingPadding().padding(vertical = if (compact) 0.dp else 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            if (!wide) Spacer(Modifier.weight(.36f))
            AuthLogo(when {
                compact -> 90.dp
                wide -> 108.dp
                else -> 132.dp
            })
            Spacer(Modifier.height(when {
                compact -> 14.dp
                wide -> 24.dp
                else -> 52.dp
            }))
            NokiPanel(backdrop = backdrop.takeIf { liveGlassEnabled }) {
                Column(
                    Modifier.padding(if (compact) 16.dp else 20.dp),
                    verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 14.dp),
                ) {
                    Text(if (consent) tr(language, "Добро пожаловать в Noki", "Welcome to Noki")
                        else tr(language, "Выберите приложения", "Choose your apps"),
                        color = NokiTextPrimary, fontSize = 23.sp, lineHeight = 30.sp, fontWeight = FontWeight.Medium)
                    Text(if (consent) tr(language,
                        "Для начала работы примите условия использования и политику конфиденциальности.",
                        "To get started, accept the terms of use and privacy policy.")
                        else tr(language, "Решите, какие приложения будут использовать VPN. Настройки можно изменить позже.",
                        "Decide which apps will use VPN. You can change this later in settings."),
                        style = if (wide) LocalTextStyle.current.copy(lineBreak = LineBreak.Heading) else LocalTextStyle.current,
                        color = NokiTextSecondary, fontSize = 15.sp, lineHeight = 21.sp)
                }
                if (consent) {
                    listOf(
                        tr(language, "Условия использования", "Terms of use") to NokiTermsUrl,
                        tr(language, "Политика конфиденциальности", "Privacy policy") to NokiPrivacyUrl,
                    ).forEach { (label, url) ->
                        NokiRule()
                        NokiRow(label, { uriHandler.openUri(url) }, modifier = Modifier.heightIn(min = 76.dp))
                    }
                }
            }
            if (!consent) {
                Spacer(Modifier.height(14.dp))
                AdvancedFilterCard(
                    mode = state.filterMode, language = language, selectedCount = state.selectedPackages.size,
                    backdrop = backdrop.takeIf { liveGlassEnabled },
                    onModeChanged = viewModel::updateFilterMode,
                    onConfigure = { viewModel.openScreen(AppDestination.APP_FILTER) },
                )
            }
            Spacer(Modifier.height(if (compact) 12.dp else 20.dp))
            if (!wide) Spacer(Modifier.weight(1f))
            AuthInlineError(error = state.inlineMessage)
            AuthPrimaryButton(
                text = if (consent) tr(language, "Принять и продолжить", "Accept and continue")
                    else tr(language, "Продолжить", "Continue"),
                loading = false, modifier = Modifier.fillMaxWidth().height(54.dp),
                backdrop = backdrop, liveGlassEnabled = liveGlassEnabled,
                onClick = viewModel::advanceInstallOnboarding,
            )
        }
    }
}
