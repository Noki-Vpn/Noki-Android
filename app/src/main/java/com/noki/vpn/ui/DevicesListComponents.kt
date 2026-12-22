package com.noki.vpn.ui

import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.sp
import com.noki.vpn.R
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import com.noki.vpn.data.AppLanguage
import com.noki.vpn.data.DeviceSession
import com.styropyr0.prismal.sources.PrismalGlassLayer

@Composable
internal fun OtherDevicesSection(
    devices: List<DeviceSession>,
    inviteIsLoading: Boolean,
    inviteError: String?,
    language: AppLanguage,
    scale: Float,
    onInviteClick: () -> Unit,
    backdrop: PrismalGlassLayer?,
    liveGlassEnabled: Boolean,
    onDeviceClick: (String) -> Unit,
    showAddAction: Boolean = true,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(devicesDp(15f, scale)),
        horizontalAlignment = Alignment.Start,
    ) {
        DevicesText(
            text = tr(language, "Noki устройства", "Noki devices"),
            fontSize = 14f,
            lineHeight = 18f,
            color = DevicesTextSecondary,
            scale = scale,
            modifier = Modifier.fillMaxWidth(),
        )
        if (showAddAction) DeviceInviteCard(
            isLoading = inviteIsLoading,
            language = language,
            scale = scale,
            backdrop = backdrop,
            liveGlassEnabled = liveGlassEnabled,
            onClick = onInviteClick,
        )
        if (showAddAction && !inviteError.isNullOrBlank()) {
            DevicesText(
                text = inviteError,
                fontSize = 11f,
                lineHeight = 13f,
                color = DevicesError,
                scale = scale,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (devices.isEmpty()) {
            EmptyDevicesCard(
                language = language,
                scale = scale,
                backdrop = backdrop,
                liveGlassEnabled = liveGlassEnabled,
            )
        } else {
            devices.forEach { device ->
                DeviceRow(
                    device = device,
                    backdrop = backdrop,
                    liveGlassEnabled = liveGlassEnabled,
                    scale = scale,
                    onClick = { onDeviceClick(device.id) },
                )
            }
        }
    }
}

@Composable
internal fun DeviceRow(
    device: DeviceSession,
    backdrop: PrismalGlassLayer?,
    liveGlassEnabled: Boolean,
    scale: Float,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(devicesDp(24f, scale))
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val rowScale by animateFloatAsState(
        targetValue = if (pressed) 0.985f else 1f,
        animationSpec = spring(
            dampingRatio = 0.72f,
            stiffness = 520f,
        ),
        label = "DeviceRowPressScale",
    )
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(devicesDp(72f, scale))
            .then(
                if (!device.isActive) {
                    Modifier
                        .graphicsLayer {
                            scaleX = rowScale
                            scaleY = rowScale
                        }
                        .clip(shape)
                        .background(DevicesTextMuted.copy(alpha = 0.5f), shape)
                } else {
                    Modifier.nokiGlassSurface(
                        shape = shape,
                        backdrop = backdrop,
                        liveGlassEnabled = liveGlassEnabled,
                        scale = scale,
                        elevationDp = 8f,
                        shadowAlpha = if (liveGlassEnabled) 0.05f else NokiUiKitPolicy.simpleSurfaceShadowAlpha,
                        backdropShadowsEnabled = false,
                        dropShadowRadiusDp = 4f,
                        surfaceColor = NokiGlassTint,
                        layerBlock = {
                            scaleX = rowScale
                            scaleY = rowScale
                        },
                    )
                },
            )
            .nokiFocus(shape).clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = devicesDp(16f, scale)),
        contentAlignment = Alignment.CenterStart,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(devicesDp(15f, scale)),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DeviceIconTile(
                platformHint = device.subtitle,
                scale = scale,
            )
            DeviceInfo(
                title = device.title,
                subtitle = devicePlatformLabel(device.subtitle),
                titleFontSize = 16f,
                scale = scale,
                modifier = Modifier.weight(1f),
            )
            NokiChevron()
        }
    }
}

@Composable
internal fun DeviceActionsSheet(
    device: DeviceSession?,
    language: AppLanguage,
    onDismiss: () -> Unit,
    onFullAccessChanged: (String, Boolean) -> Unit,
    onMove: () -> Unit,
    onRename: () -> Unit,
    onConfirm: () -> Unit,
) {
    val title = device?.title ?: tr(language, "Устройство", "Device")
    var confirmingRemoval by remember(device?.id) { mutableStateOf(false) }
    if (confirmingRemoval && device != null && !device.isCurrent) {
        ConfirmDeviceRemoval(title, language, onDismiss = { confirmingRemoval = false }, onConfirm = onConfirm)
        return
    }
    val shared = device?.trafficPool == "shared"
    val fullAccess = device?.accessRole.equals("owner", ignoreCase = true)
    NokiSheet(title, language, onDismiss) {
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            DeviceIconTile(device?.subtitle.orEmpty(), scale = 1f, size = 44f)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                devicePlatformLabel(device?.subtitle)?.let { Text(it, color = NokiTextPrimary, fontSize = 16.sp) }
                Text(if (shared) tr(language, "Дополнительное устройство", "Additional device")
                    else tr(language, "Основное устройство", "Primary device"),
                    color = NokiTextSecondary, fontSize = 13.sp)
            }
        }
        if (device != null && !device.isCurrent) {
            NokiChoiceRow(tr(language, "Дать полный доступ", "Grant full access"), fullAccess,
                onClick = { onFullAccessChanged(device.id, !fullAccess) },
                modifier = Modifier.heightIn(min = 60.dp), multiple = true, inset = 0.dp)
        }
        NokiPanel {
            NokiRow(tr(language, "Переименовать", "Rename"), onRename, enabled = device != null,
                modifier = Modifier.heightIn(min = 64.dp), leading = {
                    Box(Modifier.size(38.dp).background(NokiGlassTint, RoundedCornerShape(13.dp)),
                        contentAlignment = Alignment.Center) {
                        Icon(painterResource(R.drawable.personalization_avatar_edit_icon), null,
                            Modifier.size(21.dp), tint = NokiTextPrimary)
                    }
                })
            NokiRule()
            NokiRow(if (shared) tr(language, "В основные устройства", "Move to primary devices")
                else tr(language, "В доп. устройства", "Move to additional devices"), onMove, enabled = device != null,
                modifier = Modifier.heightIn(min = 64.dp), leading = { DeviceIconTile(device?.subtitle.orEmpty(), 1f) })
        }
        if (device != null && !device.isCurrent) {
            val backdrop = LocalNokiBackdrop.current
            DeviceActionCardSurface(true, 1f, backdrop, backdrop != null,
                tint = NokiError.copy(alpha = .14f), onClick = { confirmingRemoval = true }) {
                Text(tr(language, "Удалить устройство", "Delete device"), color = NokiError, fontSize = 16.sp)
            }
        }
    }
}
@Composable
internal fun EmptyDevicesCard(
    language: AppLanguage,
    scale: Float,
    backdrop: PrismalGlassLayer?,
    liveGlassEnabled: Boolean,
) {
    val shape = RoundedCornerShape(devicesDp(24f, scale))
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(devicesDp(72f, scale))
            .nokiGlassSurface(
                shape = shape,
                backdrop = backdrop,
                liveGlassEnabled = liveGlassEnabled,
                scale = scale,
                elevationDp = 8f,
                shadowAlpha = if (liveGlassEnabled) 0.05f else NokiUiKitPolicy.simpleSurfaceShadowAlpha,
                        backdropShadowsEnabled = false,
                        dropShadowRadiusDp = 4f,
                surfaceColor = NokiGlassTint,
            )
            .padding(horizontal = devicesDp(20f, scale)),
        contentAlignment = Alignment.CenterStart,
    ) {
        DevicesText(
            text = tr(language, "Других устройств пока нет", "No other devices yet"),
            fontSize = 14f,
            lineHeight = 16.8f,
            color = DevicesTextSecondary,
            scale = scale,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
