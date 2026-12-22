package com.noki.vpn.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noki.vpn.data.AppLanguage
import com.noki.vpn.data.GlassMode
import com.styropyr0.prismal.sources.PrismalGlassLayer

internal fun fullGlassEnabled(mode: GlassMode): Boolean = mode == GlassMode.FULL

internal fun glassModeForFullGlassEnabled(enabled: Boolean): GlassMode =
    if (enabled) GlassMode.FULL else GlassMode.SIMPLE

@Composable
internal fun PersonalizationPreferences(
    language: AppLanguage,
    glassMode: GlassMode,
    backdrop: PrismalGlassLayer?,
    onLanguageChanged: (AppLanguage) -> Unit,
    onOpenNotifications: () -> Unit,
    onGlassModeChanged: (GlassMode) -> Unit,
) {
    val live = backdrop != null
    val enabled = fullGlassEnabled(glassMode)
    val setGlass: (Boolean) -> Unit = { onGlassModeChanged(glassModeForFullGlassEnabled(it)) }
    val systemSettings = tr(language, "Системные настройки", "System settings")
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        NokiPanel(backdrop = backdrop) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(tr(language, "Язык приложения", "App language"), color = NokiTextPrimary,
                    fontSize = 16.sp, lineHeight = 22.sp)
                GlassSegmentedControl(
                    labels = listOf("Русский", "English"),
                    selectedIndex = if (language == AppLanguage.RU) 0 else 1,
                    onSelectedIndexChanged = { onLanguageChanged(if (it == 0) AppLanguage.RU else AppLanguage.EN) },
                    modifier = Modifier.fillMaxWidth(),
                    liveGlassEnabled = live, depthEffectEnabled = false,
                    accented = true,
                    containerHeight = 48.dp, capsulePadding = 4.dp,
                    labelFontSize = 14.sp, labelLineHeight = 20.sp,
                    chromaticAberration = false,
                )
            }
        }
        NokiPanel(backdrop = backdrop) {
            NokiRow(
                title = tr(language, "Статус в уведомлении", "Notification status"),
                subtitle = systemSettings,
                onClick = onOpenNotifications,
                modifier = Modifier.heightIn(min = 80.dp).semantics { contentDescription = systemSettings },
            )
        }
        NokiPanel(backdrop = backdrop) {
            NokiRow("Full Glass", onClick = { setGlass(!enabled) }, modifier = Modifier.heightIn(min = 70.dp),
                trailing = { NokiLiquidToggle(enabled, setGlass, backdrop, live) })
        }
    }
}
