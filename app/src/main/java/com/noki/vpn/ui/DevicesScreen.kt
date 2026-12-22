package com.noki.vpn.ui

import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noki.vpn.AppDestination
import com.noki.vpn.AppDialog
import com.noki.vpn.AppUiState
import com.noki.vpn.MainViewModel
import com.noki.vpn.R
import com.noki.vpn.data.AppLanguage
import com.noki.vpn.data.DeviceSession
import com.styropyr0.prismal.sources.PrismalGlassLayer
import com.styropyr0.prismal.sources.prismalGlassLayer

internal val DevicesBgBase = NokiBgBase
internal val DevicesTextPrimary = NokiTextPrimary
internal val DevicesTextSecondary = NokiTextSecondary
internal val DevicesTextMuted = NokiTextMuted
internal val DevicesStroke = NokiStroke
internal val DevicesError = NokiError
internal val DevicesNoFontPaddingTextStyle = TextStyle(
    platformStyle = PlatformTextStyle(includeFontPadding = false),
)

@Composable
fun DevicesScreen(
    state: AppUiState,
    viewModel: MainViewModel,
    showBackground: Boolean = true,
    showAdditional: Boolean = false,
    sharedBackdrop: PrismalGlassLayer,
    deviceRowsBackdrop: PrismalGlassLayer? = null,
    liveGlassEnabled: Boolean = true,
) {
    val effectiveLiveGlassEnabled = liveGlassEnabled &&
        LocalSharedDestinationVisibility.current != SharedDestinationVisibility.Precomposing
    CompositionLocalProvider(LocalTextStyle provides DevicesNoFontPaddingTextStyle) {
        val backdrop = if (showBackground || effectiveLiveGlassEnabled) sharedBackdrop else null
        val cardBackdrop = deviceRowsBackdrop ?: backdrop
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .then(if (showBackground) Modifier.background(DevicesBgBase) else Modifier)
                .then(
                    if (showBackground && backdrop != null) {
                        Modifier.prismalGlassLayer(backdrop)
                    } else {
                        Modifier
                    },
                ),
        ) {
            val metrics = primaryMetrics(maxWidth)
            val tv = isTelevision
            val scale = if (tv) 1f else metrics.contentScale
            val language = state.personalizationSettings.language
            val deviceLimit = deviceLimit(state)
            val devices = state.devices
            val currentDevice = devices.firstOrNull { it.isCurrent } ?: devices.firstOrNull()
            val otherDevices = devices.filterNot { currentDevice != null && it.id == currentDevice.id }
            val connectedCount = primaryDeviceCount(state)

            val context = LocalContext.current
            val cameraAvailable = remember(context) {
                context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_CAMERA_ANY)
            }
            var showInviteMethods by rememberSaveable { mutableStateOf(false) }
            val reviewing = state.inviteDeviceForm.pairingReview != null
            LaunchedEffect(state.isAuthenticated, reviewing) {
                if (state.isAuthenticated && !reviewing) viewModel.refreshIncyDevices()
            }

            if (showBackground) {
                HomeBackground(liveGlassEnabled = effectiveLiveGlassEnabled)
            }

            val bottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
            LazyColumn(
                modifier = Modifier.fillMaxSize().statusBarsPadding().padding(horizontal = if (tv) 0.dp else metrics.contentStart),
                contentPadding = PaddingValues(
                    top = 8.dp,
                    bottom = bottomInset + metrics.bottomNavigationSpace + 16.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(15.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                item {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                        horizontalAlignment = Alignment.Start,
                    ) {
                        if (showAdditional) {
                            val sharedDevices = devices.filter { it.trafficPool == "shared" }
                            val sharedIncy = state.incyDevices.devices.filter { it.trafficPool == "shared" }
                            NokiHeader(tr(language, "Доп. устройства", "Additional devices"))
                            @Composable fun Explanation() {
                                Text(tr(language,
                                    "Дополнительные устройства используют общий пакет трафика. На основных устройствах трафик безлимитный.",
                                    "Additional devices share this allowance. Data is unlimited on primary devices."),
                                    color = NokiTextSecondary, fontSize = 13.sp, lineHeight = 19.sp)
                            }
                            NokiSections(14.dp, first = {
                                Text(tr(language, "Устройств: ${sharedDevices.size + sharedIncy.size}",
                                    "Devices: ${sharedDevices.size + sharedIncy.size}"), color = NokiTextSecondary, fontSize = 14.sp)
                                SharedDeviceTraffic(SharedTraffic.from(state.userProfile, language), language, cardBackdrop.takeIf { effectiveLiveGlassEnabled })
                                if (tv) Explanation()
                            }, second = {
                                OtherDevicesSection(
                                    devices = sharedDevices,
                                    inviteIsLoading = false,
                                    inviteError = null,
                                    language = language,
                                    scale = scale,
                                    onInviteClick = {},
                                    backdrop = cardBackdrop,
                                    liveGlassEnabled = effectiveLiveGlassEnabled,
                                    onDeviceClick = { id ->
                                        if (sharedDevices.firstOrNull { it.id == id }?.isCurrent == true) {
                                            viewModel.requestRenameDevice(id)
                                        } else viewModel.requestRemoveDevice(id)
                                    },
                                    showAddAction = false,
                                )
                                IncyDevicesSection(
                                    state = state.incyDevices.copy(devices = sharedIncy),
                                    language = language,
                                    scale = scale,
                                    backdrop = cardBackdrop,
                                    liveGlassEnabled = effectiveLiveGlassEnabled,
                                    onAddClick = {},
                                    onDeviceClick = viewModel::openIncyDevice,
                                    onRetryClick = viewModel::refreshIncyDevices,
                                    showAddAction = false,
                                )
                            })
                            if (!tv) Explanation()
                        } else {
                            NokiHeader(tr(language, "Устройства", "Devices"))
                            @Composable fun Additional() {
                                val usage = SharedTraffic.from(state.userProfile, language)
                                NokiPanel(
                                    modifier = Modifier.padding(top = 18.dp),
                                    backdrop = cardBackdrop.takeIf { effectiveLiveGlassEnabled },
                                    tint = NokiAccentPrimary.copy(alpha = .14f),
                                ) {
                                    NokiRow(tr(language, "Доп. устройства", "Additional devices"),
                                        { viewModel.openScreen(AppDestination.EXTRA_DEVICES) },
                                        subtitle = usage.summary,
                                        leading = { Icon(painterResource(R.drawable.settings_devices_icon), null,
                                            Modifier.size(20.dp), tint = NokiTextPrimary) })
                                }
                                if (connectedCount >= deviceLimit) {
                                    Text(tr(language, "Лимит основных устройств исчерпан. Новые устройства попадут в дополнительные.",
                                        "Your primary device limit is reached. New devices will be added as additional devices."),
                                        color = NokiTextSecondary, fontSize = 13.sp, lineHeight = 19.sp)
                                }
                            }
                            NokiSections(14.dp, first = {
                                DevicesHeader(connectedCount, deviceLimit, language, currentDevice, scale,
                                    cardBackdrop.takeIf { effectiveLiveGlassEnabled }) {
                                    currentDevice?.id?.let(viewModel::requestRenameDevice)
                                }
                                RemoveAllDevicesButton(
                                    language = language, scale = scale, backdrop = cardBackdrop,
                                    liveGlassEnabled = effectiveLiveGlassEnabled, onClick = viewModel::requestLogoutOthers,
                                )
                                if (tv) Additional()
                            }, second = {
                                OtherDevicesSection(
                                    devices = otherDevices.filter { it.trafficPool != "shared" },
                                    inviteIsLoading = state.inviteDeviceForm.isLoading,
                                    inviteError = state.inviteDeviceForm.error,
                                    language = language,
                                    scale = scale,
                                    onInviteClick = {
                                        if (cameraAvailable) showInviteMethods = true
                                        else viewModel.createDeviceInvite()
                                    },
                                    backdrop = cardBackdrop,
                                    liveGlassEnabled = effectiveLiveGlassEnabled,
                                    onDeviceClick = viewModel::requestRemoveDevice,
                                )

                                IncyDevicesSection(
                                    state = state.incyDevices.copy(devices = state.incyDevices.devices.filter { it.trafficPool != "shared" }),
                                    language = language,
                                    scale = scale,
                                    backdrop = cardBackdrop,
                                    liveGlassEnabled = effectiveLiveGlassEnabled,
                                    onAddClick = viewModel::showCreateIncyDevice,
                                    onDeviceClick = viewModel::openIncyDevice,
                                    onRetryClick = viewModel::refreshIncyDevices,
                                )
                            })
                            if (!tv) Additional()
                        }
                    }
                }
            }

            if (state.dialog == AppDialog.LogoutOthers) {
                DevicesDialog(
                    title = tr(language, "Выйти на других устройствах?", "Sign out on other devices?"),
                    language = language,
                    confirmText = tr(language, "Выйти", "Sign out"),
                    danger = true,
                    onDismiss = viewModel::dismissDialog,
                    onConfirm = viewModel::confirmDialog,
                ) {
                    Text(tr(language,
                        "Текущее устройство останется в аккаунте.",
                        "This device will stay signed in."),
                        color = DevicesTextSecondary, fontSize = 14.sp, lineHeight = 20.sp)
                }
            }

            val actionId = (state.dialog as? AppDialog.RemoveDevice)?.deviceId
            val renameId = (state.dialog as? AppDialog.RenameDevice)?.deviceId
            (actionId ?: renameId)?.let { id ->
                val device = devices.firstOrNull { it.id == id }
                // The current phone enters through RenameDevice, never through removal.
                var editingCurrent by rememberSaveable(id) { mutableStateOf(false) }
                if (actionId != null || (device?.isCurrent == true && !editingCurrent)) {
                    DeviceActionsSheet(
                        device = device,
                        language = language,
                        onDismiss = viewModel::dismissDialog,
                        onFullAccessChanged = viewModel::setDeviceFullAccess,
                        onMove = { viewModel.requestDeviceTrafficPoolChange(id) },
                        onRename = {
                            if (device?.isCurrent == true) editingCurrent = true
                            else viewModel.requestRenameDevice(id)
                        },
                        onConfirm = viewModel::confirmDialog,
                    )
                } else {
                    var name by rememberSaveable(id) { mutableStateOf(device?.title.orEmpty()) }
                    DevicesDialog(
                        title = tr(language, "Название устройства", "Device name"),
                        language = language,
                        confirmText = tr(language, "Сохранить", "Save"),
                        confirmEnabled = name.isNotBlank(),
                        onDismiss = viewModel::dismissDialog,
                        onConfirm = { viewModel.renameDevice(id, name) },
                    ) {
                        DeviceNameField(language, name, { name = it }, label = tr(language, "Имя", "Name"))
                    }
                }
            }

            if (showInviteMethods) {
                DeviceInviteMethods(language,
                    onScan = {
                        showInviteMethods = false
                        viewModel.openScreen(AppDestination.INVITE_QR_SCANNER)
                    },
                    onCode = {
                        showInviteMethods = false
                        viewModel.createDeviceInvite()
                    },
                    onDismiss = { showInviteMethods = false },
                )
            }
            state.inviteDeviceForm.generatedInviteCode?.takeIf { it.isNotBlank() }?.let { inviteCode ->
                DeviceInviteSheet(
                    inviteCode = inviteCode,
                    expiresAt = state.inviteDeviceForm.generatedInviteExpiresAt,
                    language = language,
                    onDismiss = viewModel::dismissGeneratedDeviceInvite,
                )
            }

            IncyDeviceDialogs(
                state = state.incyDevices.copy(isManageDialogVisible = state.incyDevices.isManageDialogVisible && state.dialog !is AppDialog.MoveDevice),
                language = language,
                onNameChanged = viewModel::updateIncyDeviceName,
                onMove = { state.incyDevices.selectedDeviceId?.let { viewModel.requestDeviceTrafficPoolChange(it, isIncy = true) } },
                onCreate = viewModel::createIncyDevice,
                onRename = viewModel::renameIncyDevice,
                onReissue = viewModel::reissueIncyDevice,
                onDelete = viewModel::deleteIncyDevice,
                onDismiss = viewModel::dismissIncyDeviceDialog,
            )

            (state.dialog as? AppDialog.MoveDevice)?.let { dialog ->
                val title = if (dialog.isIncy) state.incyDevices.devices.firstOrNull { it.id == dialog.deviceId }?.name
                    else devices.firstOrNull { it.id == dialog.deviceId }?.title
                DevicesDialog(
                    title = tr(language, "Перенести устройство?", "Move device?"),
                    language = language,
                    confirmText = tr(language, if (dialog.isLoading) "Перенос…" else "Перенести",
                        if (dialog.isLoading) "Moving…" else "Move"),
                    isLoading = dialog.isLoading,
                    error = dialog.error,
                    onDismiss = viewModel::dismissDialog,
                    onConfirm = viewModel::confirmDialog,
                ) {
                    val available = (deviceLimit - connectedCount).coerceAtLeast(0)
                    val message = if (dialog.trafficPool == "shared") tr(language,
                        "«${title.orEmpty()}» будет использовать общий пакет трафика дополнительных устройств.",
                        "“${title.orEmpty()}” will use the shared data allowance for additional devices.")
                    else tr(language,
                        "«${title.orEmpty()}» займёт одно место в основном тарифе. Доступно $available из $deviceLimit мест.",
                        "“${title.orEmpty()}” will use one primary slot. $available of $deviceLimit available.")
                    Text(message, color = DevicesTextSecondary, fontSize = 14.sp, lineHeight = 20.sp)
                }
            }
        }
    }
}

@Composable
internal fun SharedDeviceTraffic(
    traffic: SharedTraffic,
    language: AppLanguage,
    backdrop: PrismalGlassLayer? = null,
) {
    NokiPanel(backdrop = backdrop) {
        Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(tr(language, "Общий трафик", "Shared traffic"), color = NokiTextPrimary, fontSize = 15.sp)
                traffic.remainingPercent?.let { Text(it, color = NokiAccentPrimary) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                Text(traffic.remaining?.value ?: traffic.used?.value ?: "—",
                    Modifier.alignByBaseline(), fontSize = 30.sp, color = NokiTextPrimary)
                Text(tr(language, "из ", "of ") + traffic.limit, Modifier.alignByBaseline(), color = NokiTextSecondary)
            }
            SharedTrafficBar(traffic)
            if (traffic.remaining != null && traffic.used != null) {
                Text(tr(language, "Использовано ${traffic.used.label}", "${traffic.used.label} used"),
                    color = NokiTextSecondary, fontSize = 13.sp)
            }
        }
    }
}

@Composable
internal fun SharedTrafficBar(traffic: SharedTraffic) {
    val fraction = traffic.remainingFraction ?: return
    Box(Modifier.fillMaxWidth().height(5.dp).progressSemantics(fraction)
        .clip(CircleShape).background(NokiAccentPrimary.copy(alpha = .19f))) {
        Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().background(NokiAccentPrimary, CircleShape))
    }
}

@Composable
private fun DevicesHeader(
    connectedCount: Int, deviceLimit: Int, language: AppLanguage, device: DeviceSession?,
    scale: Float, backdrop: PrismalGlassLayer?, onManage: () -> Unit,
) {
    NokiPanel(backdrop = backdrop) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tr(language, "Основные устройства", "Primary devices"), Modifier.weight(1f),
                    color = DevicesTextPrimary, fontSize = 16.sp)
                Text(tr(language, "$connectedCount из $deviceLimit", "$connectedCount of $deviceLimit"),
                    color = NokiAccentPrimary, fontSize = 14.sp)
            }
            if (deviceLimit in 1..16) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    repeat(deviceLimit) { index ->
                        val fill = if (index < connectedCount) NokiAccentPrimary else NokiAccentPrimary.copy(alpha = .18f)
                        Box(Modifier.weight(1f).height(5.dp).background(fill, CircleShape))
                    }
                }
            }
        }
        NokiRule()
        val manage = tr(language, "Управление устройством", "Manage device")
        NokiRow(
            title = device?.title ?: tr(language, "Android устройство", "Android device"),
            subtitle = tr(language, "Текущее устройство", "Current device"),
            enabled = device != null, onClick = onManage,
            modifier = Modifier.heightIn(min = 80.dp).semantics { contentDescription = manage },
            leading = { DeviceIconTile(device?.subtitle.orEmpty(), scale) },
        )
    }
}
