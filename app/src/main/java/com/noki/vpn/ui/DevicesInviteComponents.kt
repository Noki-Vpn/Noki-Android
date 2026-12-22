package com.noki.vpn.ui

import androidx.compose.foundation.clickable
import androidx.compose.runtime.key
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.ImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.google.zxing.WriterException
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.noki.vpn.DevicePairingLink
import com.noki.vpn.DevicePairingReview
import com.noki.vpn.data.AppLanguage
import com.styropyr0.prismal.sources.PrismalGlassLayer
import kotlinx.coroutines.delay

@Composable
internal fun DeviceActionCardSurface(
    enabled: Boolean,
    scale: Float,
    backdrop: PrismalGlassLayer?,
    liveGlassEnabled: Boolean,
    tint: Color = NokiGlassTint,
    contentAlignment: Alignment = Alignment.Center,
    onClick: () -> Unit,
    content: @Composable BoxScope.() -> Unit,
) {
    val shape = RoundedCornerShape(devicesDp(18f, scale))
    val interactionSource = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(devicesDp(54f, scale).coerceIn(48.dp, 66.dp))
            .nokiPanelSurface(shape, backdrop.takeIf { liveGlassEnabled }, tint)
            .nokiFocus(shape).clickable(
                enabled = enabled,
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = devicesDp(20f, scale)),
        contentAlignment = contentAlignment,
        content = content,
    )
}

@Composable
internal fun DeviceInviteCard(
    isLoading: Boolean,
    language: AppLanguage,
    scale: Float,
    backdrop: PrismalGlassLayer?,
    liveGlassEnabled: Boolean,
    onClick: () -> Unit,
) {
    DeviceActionCardSurface(
        enabled = !isLoading,
        scale = scale,
        backdrop = backdrop,
        liveGlassEnabled = liveGlassEnabled,
        tint = NokiAccentPrimary,
        contentAlignment = Alignment.CenterStart,
        onClick = onClick,
    ) {
        DevicesText(
            text = if (isLoading) tr(language, "Создаём код…", "Creating code…")
                else tr(language, "Добавить устройство", "Add device"),
            fontSize = 15f, lineHeight = 20f, color = NokiOnAccent,
            scale = scale, modifier = Modifier,
        )
    }
}

@Composable
internal fun ColumnScope.DeviceQrCode(qrPayload: String, label: String, language: AppLanguage, size: Dp = 174.dp) {
    val pairing = remember(qrPayload) { DevicePairingLink.parse(qrPayload) != null }
    val result by key(qrPayload) {
        produceState<Result<ImageBitmap>?>(null) {
            value = withContext(Dispatchers.Default) {
                try { Result.success(qrPayloadBitmap(qrPayload, pairing)) }
                catch (error: WriterException) { Result.failure(error) }
            }
        }
    }
    Box(Modifier.align(Alignment.CenterHorizontally).size(size).clip(RoundedCornerShape(18.dp))
        .background(Color.White).padding(if (pairing) 0.dp else size * .075f),
        contentAlignment = Alignment.Center) {
        result?.fold(
            onSuccess = { Image(bitmap = it, contentDescription = label, contentScale = ContentScale.Fit,
                filterQuality = FilterQuality.None, modifier = Modifier.fillMaxSize()) },
            onFailure = { Text(tr(language, "Не удалось создать QR-код", "Could not create QR code"),
                color = NokiBgBase, textAlign = TextAlign.Center) },
        )
    }
}

@Composable
internal fun DeviceInviteMethods(
    language: AppLanguage,
    onScan: () -> Unit,
    onCode: () -> Unit,
    onDismiss: () -> Unit,
) {
    NokiSheet(tr(language, "Добавить устройство", "Add device"), language, onDismiss) {
        NokiPanel {
            NokiRow(tr(language, "Сканировать QR-код", "Scan QR code"), onScan,
                subtitle = tr(language, "Откройте QR-код на экране входа нового устройства.",
                    "Open the QR code on the new device’s sign-in screen."))
            NokiRule()
            NokiRow(tr(language, "Создать код приглашения", "Create invite code"), onCode,
                subtitle = tr(language, "Передайте код другому человеку для доступа к VPN.",
                    "Share a code to let someone else use your VPN."))
        }
    }
}

@Composable
internal fun DevicePairingDialog(
    review: DevicePairingReview,
    language: AppLanguage,
    onDismiss: () -> Unit,
    onApprove: () -> Unit,
) {
    val title = when (review) {
        DevicePairingReview.Approved -> tr(language, "Вход разрешён", "Sign-in approved")
        is DevicePairingReview.Confirm -> tr(language, "Разрешить вход?", "Allow sign-in?")
        else -> tr(language, "Подключение устройства", "Connect device")
    }
    NokiDialog(title, onDismiss) {
        when (review) {
            is DevicePairingReview.Confirm -> {
                Text(review.deviceName, color = NokiTextPrimary, fontSize = 18.sp, lineHeight = 24.sp)
                Text(if (review.fullAccess) tr(language, "Устройство получит полный доступ к аккаунту.",
                    "This device will have full access to your account.")
                else tr(language, "Устройство получит доступ к VPN без управления аккаунтом.",
                    "This device can use the VPN but cannot manage your account."),
                    color = NokiTextSecondary, fontSize = 14.sp, lineHeight = 20.sp)
                NokiDialogActions(tr(language, "Отмена", "Cancel"), tr(language, "Разрешить", "Allow"),
                    onDismiss, onApprove, loading = review.submitting, dismissEnabled = !review.submitting)
            }
            DevicePairingReview.Loading -> {
                Text(tr(language, "Проверяем QR-код…", "Checking QR code…"), color = NokiTextSecondary)
                NokiActionButton(tr(language, "Отмена", "Cancel"), onDismiss, primary = false)
            }
            is DevicePairingReview.Error -> {
                Text(review.message, color = NokiTextSecondary, fontSize = 15.sp, lineHeight = 21.sp)
                NokiActionButton(tr(language, "Закрыть", "Close"), onDismiss)
            }
            DevicePairingReview.Approved -> {
                Text(tr(language, "Оставьте Noki открытым на новом устройстве до завершения входа.",
                    "Keep Noki open on the new device until sign-in finishes."),
                    color = NokiTextSecondary, fontSize = 15.sp, lineHeight = 21.sp)
                NokiActionButton(tr(language, "Готово", "Done"), onDismiss)
            }
        }
    }
}

@Composable
internal fun DeviceInviteSheet(
    inviteCode: String,
    expiresAt: String?,
    language: AppLanguage,
    onDismiss: () -> Unit,
) {
    val clipboardManager = LocalClipboardManager.current
    var copyNoticeVisible by remember(inviteCode) { mutableStateOf(false) }
    var copyNoticeVersion by remember(inviteCode) { mutableIntStateOf(0) }

    LaunchedEffect(copyNoticeVersion, inviteCode) {
        if (copyNoticeVersion > 0) {
            copyNoticeVisible = true
            delay(1300)
            copyNoticeVisible = false
        }
    }

    fun copyCode() {
        clipboardManager.setText(AnnotatedString(inviteCode))
        copyNoticeVersion += 1
    }
    NokiSheet(tr(language, "Код приглашения", "Invite code"), language, onDismiss) {
        Text(tr(language, "Введите код на другом устройстве. Он даёт доступ к VPN без управления аккаунтом.",
            "Enter the code on the other device. It allows VPN access without account management."),
            color = NokiTextSecondary, fontSize = 14.sp, lineHeight = 20.sp)
        Column(Modifier.fillMaxWidth().nokiClick(onClick = ::copyCode).padding(vertical = 3.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(inviteCode, color = NokiTextPrimary, fontSize = 24.sp, fontWeight = FontWeight.Medium,
                textAlign = TextAlign.Center)
            Text(inviteExpiresText(expiresAt, language), color = NokiTextSecondary, fontSize = 13.sp,
                textAlign = TextAlign.Center)
        }
        NokiActionButton(
            if (copyNoticeVisible) tr(language, "Скопировано", "Copied") else tr(language, "Скопировать код", "Copy code"),
            ::copyCode,
        )
    }
}

internal fun inviteExpiresText(
    expiresAt: String?,
    language: AppLanguage,
): String {
    return if (expiresAt.isNullOrBlank()) {
        tr(language, "Код действует ограниченное время", "The code is valid for a limited time")
    } else {
        tr(language, "Код действует 30 минут", "The code is valid for 30 minutes")
    }
}
