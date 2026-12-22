package com.noki.vpn.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noki.vpn.AppDestination
import com.noki.vpn.AppUiState
import com.noki.vpn.MainViewModel
import com.noki.vpn.R
import com.styropyr0.prismal.sources.PrismalGlassLayer
import com.styropyr0.prismal.sources.prismalGlassLayer

private data class SettingsMenuRowSpec(
    val iconRes: Int,
    val title: String,
    val showBadge: Boolean = false,
    val onClick: () -> Unit,
)

internal val SettingsBgBase = NokiBgBase
internal val SettingsBgLighter = NokiBgLighter
internal val SettingsBgSoft = NokiBgSoft
internal val SettingsTextPrimary = NokiTextPrimary
internal val SettingsTextSecondary = NokiTextSecondary
internal val SettingsTextMuted = NokiTextMuted
internal val SettingsAccentPrimary = NokiAccentPrimary
internal val SettingsAccentSecondary = NokiAccentPrimary
internal val SettingsStroke = NokiStroke
internal val SettingsError = NokiError
internal val SettingsNoFontPaddingTextStyle = TextStyle(
    platformStyle = PlatformTextStyle(includeFontPadding = false),
)

@Composable
fun SettingsScreen(
    state: AppUiState,
    viewModel: MainViewModel,
    sharedBackdrop: PrismalGlassLayer,
    menuRowsBackdrop: PrismalGlassLayer? = null,
    liveGlassEnabled: Boolean = true,
    showBackground: Boolean = true,
    showBottomNavigation: Boolean = true,
    onDevicesClicked: () -> Unit = { viewModel.openScreen(AppDestination.DEVICES) },
    onSecurityClicked: () -> Unit = { viewModel.openScreen(AppDestination.SECURITY) },
    onAdvancedClicked: () -> Unit = { viewModel.openScreen(AppDestination.ADVANCED_SETTINGS) },
    onPersonalizationClicked: () -> Unit = { viewModel.openScreen(AppDestination.PERSONALIZATION) },
    onSupportClicked: () -> Unit = { viewModel.openScreen(AppDestination.SUPPORT) },
    onStatsClicked: () -> Unit = { viewModel.openScreen(AppDestination.STATS) },
) {
    CompositionLocalProvider(LocalTextStyle provides SettingsNoFontPaddingTextStyle) {
        val destinationVisibility = LocalSharedDestinationVisibility.current
        val isSharedPrecomposing = destinationVisibility == SharedDestinationVisibility.Precomposing
        val effectiveLiveGlassEnabled = liveGlassEnabled && !isSharedPrecomposing
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .then(if (showBackground) Modifier.background(SettingsBgBase) else Modifier),
        ) {
            val backdrop = if (showBackground || effectiveLiveGlassEnabled) sharedBackdrop else null
            val menuBackdrop = menuRowsBackdrop ?: backdrop
            val preparedSettings = state.settingsPreparedState
            val trafficPresentation = remember(state) {
                AccountPresentationPolicy.prepare(state).settingsTraffic
            }
            val tv = isTelevision
            val rail = LocalNavigationRail.current
            val wide = useTwoPaneMenu(maxWidth, maxHeight)
            val metrics = primaryMetrics(if (wide) maxWidth * .5f else maxWidth)
            val scale = metrics.contentScale
            val compact = wide && maxHeight < 600.dp
            val menuScale = if (compact) 1f else scale.coerceIn(1f, 1.12f)
            val density = LocalDensity.current
            val navigationBottomInset = with(density) {
                WindowInsets.navigationBars.getBottom(this).toDp()
            }
            val contentBottomReserve = if (tv) 0.dp else navigationBottomInset +
                metrics.bottomNavigationSpace +
                metrics.dp(NokiUiKitPolicy.primaryNavigationContentGapDp)
            val language = preparedSettings.language
            val isInvitedDevice = preparedSettings.isInvitedDevice
            val denyCurrentDeviceAccess = { viewModel.showCurrentDeviceAccessDenied() }
            val settingsMenuRows = listOf(
                SettingsMenuRowSpec(
                    iconRes = R.drawable.settings_devices_icon,
                    title = preparedSettings.devicesTitle,
                    onClick = if (isInvitedDevice) denyCurrentDeviceAccess else onDevicesClicked,
                ),
                SettingsMenuRowSpec(
                    iconRes = R.drawable.settings_advanced_icon,
                    title = preparedSettings.advancedTitle,
                    onClick = onAdvancedClicked,
                ),
                SettingsMenuRowSpec(
                    iconRes = R.drawable.settings_security_icon,
                    title = preparedSettings.securityTitle,
                    showBadge = preparedSettings.showSecurityUpdateBadge,
                    onClick = onSecurityClicked,
                ),
                SettingsMenuRowSpec(
                    iconRes = R.drawable.settings_personalization_icon,
                    title = preparedSettings.personalizationTitle,
                    onClick = onPersonalizationClicked,
                ),
                SettingsMenuRowSpec(
                    iconRes = R.drawable.settings_support_icon,
                    title = preparedSettings.supportTitle,
                    onClick = onSupportClicked,
                ),
            )

            if (showBackground) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .then(
                            if (backdrop != null) {
                                Modifier.prismalGlassLayer(backdrop)
                            } else {
                                Modifier
                            },
                        ),
                ) {
                    HomeBackground(liveGlassEnabled = liveGlassEnabled)
                }
            }

            Box(Modifier.fillMaxSize()) {
                @Composable fun Summary() {
                    SettingsTrafficCardAdaptive(trafficPresentation, menuBackdrop.takeIf { effectiveLiveGlassEnabled },
                        onStatsClicked)
                }
                val spacing = if (compact) 10.dp else 12.dp
                @Composable fun Menu(rows: List<SettingsMenuRowSpec>) {
                    rows.forEach { row ->
                        SettingsMenuRowAdaptive(
                            row.iconRes, row.title, row.showBadge,
                            menuBackdrop.takeIf { effectiveLiveGlassEnabled }, menuScale, compact, row.onClick,
                        )
                    }
                }
                val frame = when {
                    tv -> Modifier.fillMaxWidth().padding(horizontal = 12.dp)
                    rail != null -> Modifier.widthIn(max = 1040.dp).fillMaxWidth()
                    wide -> Modifier.widthIn(max = 1024.dp).fillMaxWidth(.90f)
                    else -> Modifier.width(metrics.contentWidth)
                }
                val top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
                val room = (this@BoxWithConstraints.maxHeight - top - contentBottomReserve).coerceAtLeast(0.dp)
                Column(Modifier.align(Alignment.TopCenter).statusBarsPadding().then(frame)
                    .verticalScroll(rememberScrollState()).padding(bottom = contentBottomReserve)
                    .heightIn(min = if (tv) this@BoxWithConstraints.maxHeight else if (rail != null) room else 0.dp)
                    .padding(top = if (tv) 0.dp else 16.dp), verticalArrangement = Arrangement.Center) {
                    Text(tr(language, "Настройки", "Settings"), fontSize = if (tv) 27.sp else 24.sp, lineHeight = 34.sp,
                        fontWeight = FontWeight.Medium, color = NokiTextPrimary)
                    Spacer(Modifier.height(if (compact) 16.dp else 20.dp))
                    if (tv) {
                        Row(horizontalArrangement = Arrangement.spacedBy(32.dp)) {
                            Column(Modifier.weight(384f)) { Summary() }
                            Column(Modifier.weight(424f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Menu(settingsMenuRows)
                            }
                        }
                    } else if (wide) {
                        Row(horizontalArrangement = Arrangement.spacedBy(rail?.columnGap ?: 28.dp)) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(spacing)) {
                                Summary()
                                Menu(settingsMenuRows.takeLast(2))
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(spacing)) {
                                Menu(settingsMenuRows.take(3))
                            }
                        }
                    } else {
                        Summary()
                        Spacer(Modifier.height(20.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(spacing)) { Menu(settingsMenuRows) }
                    }
                }
            }

            if (showBottomNavigation && !tv) {
                HomeBottomNavigation(
                    modifier = Modifier.align(Alignment.BottomCenter)
                        .padding(bottom = navigationBottomInset + metrics.navigationGap)
                        .width(metrics.contentWidth).height(metrics.navigationHeight),
                    scale = metrics.navigationScale,
                    backdrop = backdrop,
                    liveGlassEnabled = effectiveLiveGlassEnabled,
                    language = language,
                    selectedTabIndex = 2,
                    hasUnreadAppNotifications = state.hasUnreadAppNotifications,
                    isAndroidUpdateAvailable = state.isAndroidUpdateAvailable,
                    onTabSelected = { index ->
                        viewModel.openTopLevelScreen(
                            PrimaryNavigationPolicy.destinationForTab(index),
                        )
                    },
                )
            }
        }
    }
}
