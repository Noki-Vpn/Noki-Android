package com.noki.vpn.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material.icons.rounded.Search
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import com.styropyr0.prismal.sources.PrismalGlassLayer
import com.styropyr0.prismal.sources.prismalGlassLayer
import com.noki.vpn.AppDialog
import com.noki.vpn.AppUiState
import com.noki.vpn.MainViewModel
import com.noki.vpn.data.AppFilterPolicy
import kotlinx.coroutines.delay

private val AppFilterBgBase = NokiBgBase
internal val AppFilterTextPrimary = NokiTextPrimary
internal val AppFilterTextSecondary = NokiTextSecondary
internal val AppFilterAccentPrimary = NokiAccentPrimary
private val AppFilterNoFontPaddingTextStyle = TextStyle(
    platformStyle = PlatformTextStyle(includeFontPadding = false),
)

@Composable
fun AppFilterScreen(
    state: AppUiState,
    viewModel: MainViewModel,
    sharedBackdrop: PrismalGlassLayer,
    liveGlassEnabled: Boolean = true,
    showBackground: Boolean = true,
    onDone: (() -> Unit)? = null,
) {
    val language = state.personalizationSettings.language
    var query by rememberSaveable { mutableStateOf("") }
    var hideSystemApps by rememberSaveable { mutableStateOf(false) }
    var applyNoticeVersion by rememberSaveable { mutableIntStateOf(0) }
    var applyNoticeVisible by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(applyNoticeVersion) {
        if (applyNoticeVersion > 0) {
            applyNoticeVisible = true
            delay(1300)
            applyNoticeVisible = false
        }
    }

    CompositionLocalProvider(LocalTextStyle provides AppFilterNoFontPaddingTextStyle) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .then(if (showBackground) Modifier.background(AppFilterBgBase) else Modifier)
                .statusBarsPadding()
                .imePadding(),
        ) {
            val tv = isTelevision && maxWidth >= 720.dp
            val metrics = primaryMetrics(if (tv) maxWidth / 2 else maxWidth)
            val compact = maxHeight < 540.dp
            val editing = WindowInsets.ime.getBottom(LocalDensity.current) > 0
            val showFilters = !editing || maxHeight >= 380.dp
            val clearance = when {
                onDone != null || editing -> 12.dp
                compact -> metrics.bottomNavigationSpace + 8.dp
                else -> metrics.bottomNavigationSpace + 20.dp
            }
            val visibleApps = remember(state.installedApps, query, hideSystemApps) {
                AppFilterPolicy.visibleApps(
                    apps = state.installedApps,
                    query = query,
                    hideSystemApps = hideSystemApps,
                )
            }
            val backdrop = if (showBackground || liveGlassEnabled) sharedBackdrop else null

            if (showBackground) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .then(if (backdrop != null) Modifier.prismalGlassLayer(backdrop) else Modifier),
                ) {
                    HomeBackground(liveGlassEnabled = liveGlassEnabled)
                }
            }

            Column(
                Modifier.align(Alignment.TopCenter).width(if (tv) maxWidth else metrics.contentWidth)
                    .fillMaxHeight().navigationBarsPadding()
                    .padding(top = 8.dp, bottom = clearance),
                verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 14.dp),
            ) {
                if (onDone == null && (!compact || (tv && !editing))) {
                    NokiHeader(tr(language, "Выбор приложений", "Choose apps"), viewModel::goBack)
                }
                @Composable fun Filters() {
                    AppSearchField(query, { query = it }, tr(language, "Поиск приложений", "Search apps"),
                        backdrop, liveGlassEnabled)
                    if (showFilters) {
                        AppSystemAppsToggle(hideSystemApps, language, backdrop, liveGlassEnabled) { hideSystemApps = it }
                    }
                }
                @Composable fun ColumnScope.AppList() {
                    if (showFilters) {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
                            Text(tr(language, "Приложения", "Apps"), Modifier.weight(1f), color = NokiTextSecondary, fontSize = 14.sp)
                            Text(tr(language, "Выбрано ${state.selectedPackages.size}", "${state.selectedPackages.size} selected"),
                                color = NokiAccentPrimary, fontSize = 13.sp)
                        }
                    }
                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.TopCenter) {
                        when {
                            state.isLoadingInstalledApps -> CircularProgressIndicator(color = AppFilterAccentPrimary)
                            visibleApps.isEmpty() -> AppFilterEmptyState(tr(language, "Приложения не найдены", "No apps found"))
                            else -> NokiPanel(backdrop = backdrop.takeIf { liveGlassEnabled }) {
                                LazyColumn(Modifier.fillMaxWidth()) {
                                    itemsIndexed(visibleApps, key = { _, app -> app.packageName }) { index, app ->
                                        if (index > 0) NokiRule()
                                        AppFilterRow(app, app.packageName in state.selectedPackages) {
                                            viewModel.togglePackageSelection(app.packageName)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                @Composable fun Actions() {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        SettingsDialogButton(tr(language, "Сбросить выбор", "Clear selection"), metrics.contentScale, false,
                            modifier = Modifier.weight(1f), onClick = viewModel::requestAppFilterReset)
                        val action = when {
                            onDone != null -> tr(language, "Готово", "Done")
                            applyNoticeVisible -> tr(language, "Применено", "Applied")
                            else -> tr(language, "Применить", "Apply")
                        }
                        SettingsDialogButton(action, metrics.contentScale, false,
                            modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }, primary = true) {
                            viewModel.applyAppRoutingSettings()
                            if (onDone != null) onDone() else applyNoticeVersion += 1
                        }
                    }
                }
                if (tv) {
                    Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            Filters()
                            Actions()
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) { AppList() }
                    }
                } else {
                    Filters()
                    AppList()
                    Actions()
                }
            }

            if (state.dialog == AppDialog.ResetAppFilter) {
                SettingsConfirmDialog(
                    title = tr(language, "Сбросить выбор?", "Clear selection?"),
                    message = tr(
                        language,
                        "Список выбранных приложений очистится.",
                        "The selected apps list will be cleared.",
                    ),
                    dismissText = tr(language, "Отмена", "Cancel"),
                    confirmText = tr(language, "Сбросить", "Clear"),
                    confirmIsDanger = true,
                    onDismiss = viewModel::dismissDialog,
                    onConfirm = viewModel::confirmDialog,
                )
            }
        }
    }
}
