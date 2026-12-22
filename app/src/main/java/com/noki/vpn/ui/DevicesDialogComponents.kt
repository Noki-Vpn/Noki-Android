package com.noki.vpn.ui

import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.TextButton
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.Image
import androidx.compose.material3.Text
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.sp
import com.noki.vpn.R
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.noki.vpn.data.AppLanguage
import com.styropyr0.prismal.sources.PrismalGlassLayer

@Composable
internal fun RemoveAllDevicesButton(
    language: AppLanguage,
    scale: Float,
    backdrop: PrismalGlassLayer?,
    liveGlassEnabled: Boolean,
    onClick: () -> Unit,
) {
    DeviceActionCardSurface(
        enabled = true, scale = scale, backdrop = backdrop, liveGlassEnabled = liveGlassEnabled,
        contentAlignment = Alignment.CenterStart, onClick = onClick,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(devicesDp(10f, scale)),
            verticalAlignment = Alignment.CenterVertically) {
            Image(painterResource(R.drawable.devices_remove_all_icon), null,
                Modifier.size(devicesDp(18f, scale), devicesDp(20f, scale)))
            BasicText(
                text = tr(language, "Выйти на всех устройствах, кроме текущего", "Sign out on all other devices"),
                style = DevicesNoFontPaddingTextStyle.copy(
                    fontFamily = ManropeFontFamily, color = DevicesError, lineHeight = devicesSp(17f, scale),
                ),
                autoSize = if (isTelevision) TextAutoSize.StepBased(13.sp, 16.sp, .25.sp)
                    else TextAutoSize.StepBased(devicesSp(10f, scale), devicesSp(12f, scale), .25.sp),
                modifier = Modifier.weight(1f), maxLines = 1, softWrap = false,
            )
        }
    }
}

@Composable
internal fun DevicesDialog(
    title: String,
    language: AppLanguage,
    confirmText: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    danger: Boolean = false,
    confirmEnabled: Boolean = true,
    isLoading: Boolean = false,
    error: String? = null,
    content: @Composable () -> Unit,
) {
    NokiDialog(title, onDismiss) {
        content()
        if (!error.isNullOrBlank()) Text(error, color = DevicesError, fontSize = 13.sp)
        NokiDialogActions(tr(language, "Отмена", "Cancel"), confirmText, onDismiss, onConfirm,
            danger = danger, enabled = confirmEnabled && !isLoading, dismissEnabled = !isLoading)
    }
}

@Composable
internal fun ConfirmDeviceRemoval(
    name: String,
    language: AppLanguage,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    SettingsConfirmDialog(
        title = tr(language, "Удалить устройство?", "Remove device?"),
        message = tr(language, "«$name» потеряет доступ к VPN через этот аккаунт.",
            "“$name” will lose VPN access through this account."),
        dismissText = tr(language, "Отмена", "Cancel"),
        confirmText = tr(language, "Удалить", "Delete"),
        confirmIsDanger = true,
        onDismiss = onDismiss,
        onConfirm = onConfirm,
    )
}

@Composable
internal fun DeviceNameField(
    language: AppLanguage,
    value: String,
    onValueChange: (String) -> Unit,
    label: String = tr(language, "Название устройства", "Device name"),
    enabled: Boolean = true,
    onSave: (() -> Unit)? = null,
) {
    val shape = NokiUiKitPolicy.fieldShape
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, color = DevicesTextSecondary, fontSize = 13.sp)
        val field = Modifier.nokiPanelSurface(shape)
        Row(Modifier.fillMaxWidth().then(field), verticalAlignment = Alignment.CenterVertically) {
            SettingsCompactInputField(
                value = value, onValueChange = onValueChange, maxLength = 80, enabled = enabled,
                placeholder = tr(language, "Название устройства", "Device name"),
                scale = 1f, backgroundColor = Color.Transparent, modifier = Modifier.weight(1f),
            )
            if (onSave != null) {
                TextButton(onClick = onSave, enabled = enabled && value.isNotBlank()) {
                    Text(tr(language, "Сохранить", "Save"), fontSize = 13.sp,
                        color = if (enabled && value.isNotBlank()) NokiAccentPrimary else NokiTextMuted)
                }
            }
        }
    }
}
