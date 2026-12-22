package com.noki.vpn.ui

import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noki.vpn.data.AppLanguage
import com.noki.vpn.data.EndpointGroupPolicy
import com.noki.vpn.data.VpnEndpointOption
import com.styropyr0.prismal.sources.PrismalGlassLayer
import com.styropyr0.prismal.sources.rememberPrismalGlassLayer

@Composable
internal fun AdvancedToggleCard(
    enabled: Boolean,
    title: String,
    backdrop: PrismalGlassLayer?,
    liveGlassEnabled: Boolean,
    modifier: Modifier,
    onEnabledChanged: (Boolean) -> Unit,
) {
    val metrics = nokiAdaptiveMetrics(LocalConfiguration.current.screenWidthDp.dp)
    val panelBackdrop = rememberPrismalGlassLayer()
    AdvancedPanelSurface(
        nestedGlassSource = panelBackdrop,
        backdrop = backdrop,
        liveGlassEnabled = liveGlassEnabled,
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = metrics.dp(20f)),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AdvancedText(
                text = title,
                fontSize = 16f,
                lineHeight = 20f,
                color = AdvancedTextPrimary,
                modifier = Modifier.weight(1f),
            )
            NokiLiquidToggle(
                sizeFactor = metrics.contentScale,
                selected = enabled,
                onSelectedChange = onEnabledChanged,
                backdrop = panelBackdrop,
                liveGlassEnabled = liveGlassEnabled,
                modifier = Modifier.padding(start = metrics.dp(14f)),
            )
        }
    }
}

@Composable
internal fun AdvancedProtocolSheet(
    automatic: Boolean,
    endpointOptions: List<VpnEndpointOption>,
    selectedEndpointGroupKey: String,
    language: AppLanguage,
    onDismiss: () -> Unit,
    onProtocolSelected: (VpnEndpointOption?) -> Unit,
) {
    NokiSheet(tr(language, "Выберите протокол", "Choose protocol"), language, onDismiss) {
        Text(tr(language, "При смене протокола VPN переподключится автоматически.",
            "Changing the protocol reconnects the VPN."), color = NokiTextSecondary, fontSize = 14.sp)
        Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            NokiPanel(tint = if (automatic) NokiControlSelected else NokiGlassTint) {
                NokiChoiceRow("Auto", automatic, { onProtocolSelected(null) },
                    subtitle = tr(language, "Подобрать автоматически", "Select automatically"))
            }
            if (endpointOptions.isNotEmpty()) NokiPanel {
                endpointOptions.forEachIndexed { index, endpoint ->
                    if (index > 0) NokiRule()
                    val selected = !automatic && EndpointGroupPolicy.groupKey(endpoint) == selectedEndpointGroupKey
                    NokiChoiceRow(endpointDisplayName(endpoint), selected, { onProtocolSelected(endpoint) })
                }
            }
        }
    }
}
