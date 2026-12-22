package com.noki.vpn.ui

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.noki.vpn.AppDialog
import com.noki.vpn.AppUiState
import com.noki.vpn.AndroidUpdateUiState
import com.noki.vpn.MainViewModel
import com.noki.vpn.data.AppLanguage
import com.noki.vpn.showsInstallAppearanceDialog

@Composable
internal fun AppDialogHost(
    state: AppUiState,
    viewModel: MainViewModel,
    onOpenVpnSettings: () -> Unit,
) {
    if (state.isAuthenticated && state.androidUpdate.requiresUpdate) {
        MandatoryAndroidUpdateDialog(
            updateState = state.androidUpdate,
            language = state.personalizationSettings.language,
            onUpdate = viewModel::installAndroidUpdate,
        )
        return
    }
    if (showsInstallAppearanceDialog(state)) {
        InstallAppearanceDialog(state, viewModel)
        return
    }
    state.inviteDeviceForm.pairingReview?.let { review ->
        DevicePairingDialog(review, state.personalizationSettings.language,
            onDismiss = viewModel::dismissDevicePairing, onApprove = viewModel::approveDevicePairing)
        return
    }
    when (state.dialog) {
        AppDialog.FreeTrafficLimitReached -> LimitNoticeDialog(
            title = tr(state.personalizationSettings.language, "Пробный трафик закончился", "Trial traffic used up"),
            message = tr(
                state.personalizationSettings.language,
                "Вы использовали пробный трафик. Можно остаться на Free или выбрать подписку с полным доступом.",
                "You have used your trial traffic. You can stay on Free or choose a subscription with full access.",
            ),
            primaryText = tr(state.personalizationSettings.language, "Выбрать подписку", "Choose subscription"),
            secondaryText = tr(state.personalizationSettings.language, "Остаться на Free", "Stay on Free"),
            onDismiss = viewModel::dismissDialog,
            onPrimary = viewModel::confirmDialog,
        )
        AppDialog.DeviceLimitReached -> LimitNoticeDialog(
            title = tr(state.personalizationSettings.language, "Устройство вне лимита", "Device outside limit"),
            message = tr(
                state.personalizationSettings.language,
                "Это устройство не входит в лимит текущего тарифа. Проверьте подключенные устройства или освободите место.",
                "This device is outside the current plan limit. Check connected devices or free a slot.",
            ),
            primaryText = tr(state.personalizationSettings.language, "Устройства", "Devices"),
            onDismiss = viewModel::dismissDialog,
            onPrimary = viewModel::confirmDialog,
        )
        AppDialog.EmptySelectedApps -> LimitNoticeDialog(
            title = tr(state.personalizationSettings.language, "Не выбраны приложения", "No apps selected"),
            message = tr(
                state.personalizationSettings.language,
                "Для режима «Только отмеченные» выберите приложения, которые должны идти через VPN.",
                "Choose apps that should use the VPN in Selected only mode.",
            ),
            primaryText = tr(state.personalizationSettings.language, "Выбор приложений", "Choose apps"),
            onDismiss = viewModel::dismissDialog,
            onPrimary = viewModel::confirmDialog,
        )
        AppDialog.VpnConflict -> LimitNoticeDialog(
            title = tr(state.personalizationSettings.language, "Другой VPN уже работает", "Another VPN is active"),
            message = tr(
                state.personalizationSettings.language,
                "Отключите другой VPN или постоянное VPN-подключение, чтобы запустить Noki.",
                "Disable the other VPN or always-on VPN connection before starting Noki.",
            ),
            primaryText = tr(state.personalizationSettings.language, "Открыть настройки VPN", "Open VPN settings"),
            onDismiss = viewModel::dismissDialog,
            onPrimary = onOpenVpnSettings,
        )
        AppDialog.AccessDenied -> LimitNoticeDialog(
            title = tr(state.personalizationSettings.language, "Нет доступа", "No access"),
            message = tr(state.personalizationSettings.language,
                "На данном устройстве нет доступа к этому действию.",
                "This device does not have access to this action."),
            primaryText = tr(state.personalizationSettings.language, "Понятно", "OK"),
            onDismiss = viewModel::dismissDialog,
            onPrimary = viewModel::dismissDialog,
        )
        else -> Unit
    }
}

@Composable
internal fun MandatoryAndroidUpdateDialog(
    updateState: AndroidUpdateUiState,
    language: AppLanguage,
    onUpdate: () -> Unit,
) {
    Dialog(
        onDismissRequest = {},
        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
    ) {
        // Keep the non-dismissible system window above all optional notices.
        val shape = NokiUiKitPolicy.dialogShape
        SecurityAndroidVersionBlock(
            updateState = updateState,
            language = language,
            backdrop = null,
            liveGlassEnabled = false,
            modifier = Modifier.fillMaxWidth()
                .nokiModalSurface(shape, backdrop = null)
                .padding(20.dp),
            required = true,
            onClick = onUpdate,
        )
    }
}

@Composable
private fun InstallAppearanceDialog(state: AppUiState, viewModel: MainViewModel) {
    val language = state.personalizationSettings.language
    NokiModal(viewModel::advanceInstallOnboarding, visibleFraction = { .24f }) {
        BoxWithConstraints(Modifier.align(Alignment.BottomCenter).navigationBarsPadding()) {
            val metrics = nokiAdaptiveMetrics(maxWidth)
            val reserve = if (maxHeight > 420.dp) metrics.dp(110f) else 12.dp
            Column(
                modifier = Modifier.padding(bottom = reserve)
                    .width(metrics.contentWidth)
                    .nokiModalSurface(NokiUiKitPolicy.dialogShape, LocalNokiBackdrop.current)
                    .pointerInput(Unit) { detectTapGestures {} }
                    .verticalScroll(rememberScrollState()).padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text(
                    tr(language, "Ваш интерфейс", "Your interface"),
                    color = NokiTextPrimary,
                    fontFamily = ManropeFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = metrics.sp(20f),
                    textAlign = TextAlign.Center,
                )
                GlassSegmentedControl(
                    labelFontSize = metrics.sp(14f),
                    labelLineHeight = metrics.sp(17f),
                    capsulePadding = metrics.dp(5f),
                    labels = listOf("Full Glass", "Simple"),
                    selectedIndex = if (fullGlassEnabled(state.personalizationSettings.glassMode)) 0 else 1,
                    onSelectedIndexChanged = { viewModel.setGlassMode(glassModeForFullGlassEnabled(it == 0)) },
                    modifier = Modifier.fillMaxWidth(),
                    containerHeight = metrics.dp(60f),
                    activeBlur = 0.dp,
                    lensRefractionHeight = metrics.dp(24f),
                    lensRefractionAmount = metrics.dp(24f),
                    depthEffectEnabled = true,
                    maxPressedScaleX = 1.1f,
                    liveGlassEnabled = fullGlassEnabled(state.personalizationSettings.glassMode),
                )
                Text(
                    tr(language, "Оцените оформление на главном экране. Позже его можно изменить в настройках.",
                        "Try the look on your home screen. You can change it later in settings."),
                    color = NokiTextSecondary,
                    fontFamily = ManropeFontFamily,
                    fontSize = metrics.sp(12f),
                    lineHeight = metrics.sp(18f),
                    textAlign = TextAlign.Center,
                )
                AuthInlineError(error = state.inlineMessage)
                AuthPrimaryButton(
                    text = tr(language, "Готово", "Done"),
                    loading = false,
                    modifier = Modifier.fillMaxWidth().height(metrics.dp(48f)),
                    onClick = viewModel::advanceInstallOnboarding,
                )
            }
        }
    }
}

@Composable
private fun LimitNoticeDialog(
    title: String,
    message: String,
    primaryText: String,
    secondaryText: String? = null,
    onDismiss: () -> Unit,
    onPrimary: () -> Unit,
) {
    NokiDialog(title, onDismiss) {
        Text(message, color = NokiTextSecondary, fontSize = 14.sp, lineHeight = 20.sp)
        NokiActionButton(primaryText, onPrimary)
        if (secondaryText != null) NokiActionButton(secondaryText, onDismiss, primary = false)
    }
}
