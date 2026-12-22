package com.noki.vpn.ui

import androidx.compose.material3.Icon
import com.noki.vpn.AuthStep
import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noki.vpn.R
import com.noki.vpn.data.AppLanguage
import com.styropyr0.prismal.sources.PrismalGlassLayer

internal fun handleTelegramErrorCancel(
    temporaryVpnActive: Boolean,
    onDismiss: () -> Unit,
    onDisconnectTemporaryVpn: () -> Unit,
) {
    onDismiss()
    if (temporaryVpnActive) {
        onDisconnectTemporaryVpn()
    }
}

internal fun retainTelegramRetryError(
    retainedMessage: String?,
    incomingMessage: String?,
): String? = incomingMessage?.takeIf { it.isNotBlank() } ?: retainedMessage

@Composable
internal fun WelcomeLoginScreen(
    inlineMessage: String?,
    telegramErrorMessage: String?,
    language: AppLanguage,
    backdrop: PrismalGlassLayer?,
    liveGlassEnabled: Boolean,
    onLoginClick: () -> Unit,
    onRegistrationClick: () -> Unit,
    onTelegramClick: () -> Unit,
    onTelegramErrorDismiss: () -> Unit,
    telegramLoginInProgress: Boolean,
    googleLoginInProgress: Boolean,
    onGoogleClick: () -> Unit,
    onInviteCodeClick: () -> Unit,
    temporaryVpnConnected: Boolean,
    temporaryVpnConnecting: Boolean,
    temporaryVpnStatusMessage: String?,
    onTemporaryVpnClick: () -> Unit,
    onSupportClick: () -> Unit,
) {
    var showTemporaryVpnInfo by rememberSaveable { mutableStateOf(false) }
    var waitingForTemporaryVpn by rememberSaveable { mutableStateOf(false) }
    var temporaryVpnConsentGranted by remember { mutableStateOf(false) }
    val requestTelegramLogin = {
        if (!temporaryVpnConsentGranted) {
            showTemporaryVpnInfo = true
        } else if (temporaryVpnConnected) {
            onTelegramClick()
        } else {
            waitingForTemporaryVpn = true
            if (!temporaryVpnConnecting) {
                onTemporaryVpnClick()
            }
        }
    }
    val incomingRetryErrorMessage = telegramErrorMessage ?: temporaryVpnStatusMessage.takeIf {
        temporaryVpnConsentGranted &&
            waitingForTemporaryVpn &&
            !showTemporaryVpnInfo &&
            !temporaryVpnConnecting &&
            !it.isNullOrBlank()
    }
    var retainedRetryErrorMessage by rememberSaveable { mutableStateOf<String?>(null) }
    SideEffect {
        val nextMessage = retainTelegramRetryError(
            retainedMessage = retainedRetryErrorMessage,
            incomingMessage = incomingRetryErrorMessage,
        )
        if (nextMessage != retainedRetryErrorMessage) {
            retainedRetryErrorMessage = nextMessage
        }
    }
    val retryErrorMessage = incomingRetryErrorMessage ?: retainedRetryErrorMessage
    val showBlockingProgress = telegramLoginInProgress ||
        (waitingForTemporaryVpn && !showTemporaryVpnInfo && retryErrorMessage == null)

    LaunchedEffect(waitingForTemporaryVpn, temporaryVpnConnected) {
        if (waitingForTemporaryVpn && temporaryVpnConnected) {
            waitingForTemporaryVpn = false
            showTemporaryVpnInfo = false
            onTelegramClick()
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        AuthEntryColumn(AuthStep.WELCOME, topAction = { grid ->
            WelcomeGlassButton(
                modifier = Modifier.size(grid.dp(140f), grid.dp(46f)),
                shape = RoundedCornerShape(grid.dp(15f)), backdrop = backdrop,
                liveGlassEnabled = liveGlassEnabled, onClick = onSupportClick,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(grid.dp(10f)), verticalAlignment = Alignment.CenterVertically) {
                    Icon(painterResource(R.drawable.settings_support_icon), null,
                        Modifier.size(grid.dp(22f), grid.dp(24f)), tint = NokiTextPrimary)
                    Text(tr(language, "Поддержка", "Support"), color = NokiTextPrimary,
                        fontSize = grid.sp(12f), lineHeight = grid.sp(14f))
                }
            }
        }) { grid ->
            val shape = RoundedCornerShape(grid.dp(20f))
            AuthPrimaryButton(tr(language, "Войти", "Sign in"), loading = false,
                modifier = Modifier.fillMaxWidth().height(grid.dp(60f)), shape = shape,
                textFontSize = grid.sp(20f), useCommonButtonTextStyle = false,
                backdrop = backdrop, liveGlassEnabled = liveGlassEnabled, onClick = onLoginClick)
            Spacer(Modifier.height(grid.dp(15f)))
            AuthSecondaryButton(tr(language, "Создать аккаунт", "Create account"),
                modifier = Modifier.fillMaxWidth().height(grid.dp(45f)), shape = shape,
                textFontSize = grid.sp(14f), backdrop = backdrop, liveGlassEnabled = liveGlassEnabled,
                onClick = onRegistrationClick)
            Spacer(Modifier.height(grid.dp(30f)))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(grid.dp(10f))) {
                val social = Modifier.weight(1f).height(grid.dp(55f))
                val enabled = !telegramLoginInProgress && !googleLoginInProgress
                WelcomeSocialButton(tr(language, "Войти с Telegram", "Telegram"), R.drawable.login_telegram_icon,
                    grid.dp(29f), grid.dp(24f), grid.sp(12f), grid.sp(.12f), social, backdrop,
                    liveGlassEnabled, enabled, requestTelegramLogin)
                WelcomeSocialButton(tr(language, "Войти с Google", "Google"), R.drawable.login_google_icon,
                    grid.dp(29f), grid.dp(29f), grid.sp(12f), grid.sp(.12f), social, backdrop,
                    liveGlassEnabled, enabled, onGoogleClick)
            }
            Spacer(Modifier.height(grid.dp(55f)))
            AuthCodeLink(language, Modifier.height(grid.dp(44f)), onInviteCodeClick)
            AuthInlineInfo(inlineMessage, Modifier.fillMaxWidth())
        }
        if (showTemporaryVpnInfo) {
            TemporaryVpnInfoModal(
                language = language,
                connecting = temporaryVpnConnecting,
                errorMessage = temporaryVpnStatusMessage.takeUnless {
                    temporaryVpnConnecting || temporaryVpnConnected
                },
                onDismiss = {
                    if (waitingForTemporaryVpn && temporaryVpnConnecting) {
                        onTemporaryVpnClick()
                    }
                    waitingForTemporaryVpn = false
                    showTemporaryVpnInfo = false
                },
                onConnect = {
                    temporaryVpnConsentGranted = true
                    waitingForTemporaryVpn = true
                    if (!temporaryVpnConnected && !temporaryVpnConnecting) {
                        onTemporaryVpnClick()
                    }
                },
            )
        }

        retryErrorMessage?.takeIf { it.isNotBlank() }?.let { message ->
            SettingsConfirmDialog(
                title = tr(language, "Не удалось войти", "Sign-in failed"),
                message = message,
                dismissText = tr(language, "Отмена", "Cancel"),
                confirmText = tr(language, "Повторить", "Retry"),
                confirmIsDanger = false,
                onDismiss = {
                    handleTelegramErrorCancel(
                        temporaryVpnActive = temporaryVpnConnected || temporaryVpnConnecting,
                        onDismiss = {
                            retainedRetryErrorMessage = null
                            waitingForTemporaryVpn = false
                            onTelegramErrorDismiss()
                        },
                        onDisconnectTemporaryVpn = onTemporaryVpnClick,
                    )
                },
                onConfirm = {
                    retainedRetryErrorMessage = null
                    waitingForTemporaryVpn = false
                    onTelegramErrorDismiss()
                    requestTelegramLogin()
                },
            )
        }

        if (showBlockingProgress) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.45f))
                    .nokiFocus().clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    ),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(color = NokiAccentPrimary)
            }
        }
    }
}

@Composable
internal fun TemporaryVpnInfoModal(
    language: AppLanguage,
    connecting: Boolean,
    errorMessage: String?,
    onDismiss: () -> Unit,
    onConnect: () -> Unit,
) {
    var retainedErrorMessage by rememberSaveable { mutableStateOf<String?>(null) }
    SideEffect {
        val nextMessage = retainTelegramRetryError(
            retainedMessage = retainedErrorMessage,
            incomingMessage = errorMessage,
        )
        if (nextMessage != retainedErrorMessage) {
            retainedErrorMessage = nextMessage
        }
    }
    val visibleErrorMessage = errorMessage?.takeIf { it.isNotBlank() } ?: retainedErrorMessage

    NokiDialog(tr(language, "Временное подключение", "Temporary connection"), onDismiss) {
        Text(
            text = tr(
                language,
                "Для входа через Telegram Noki временно подключит VPN. Лимит: 10 минут или 100 МБ, не более 7 подключений за 24 часа.",
                "Noki will temporarily connect VPN for Telegram sign-in. Limit: 10 minutes or 100 MB, up to 7 connections per 24 hours.",
            ),
            color = NokiTextSecondary, fontSize = 14.sp, lineHeight = 20.sp,
        )
        if (visibleErrorMessage != null) Text(visibleErrorMessage, color = NokiError, fontSize = 13.sp)
        NokiDialogActions(tr(language, "Отмена", "Cancel"), tr(language, "Подключиться", "Connect"),
            onDismiss, onConnect, loading = connecting)
    }
}

@Composable
internal fun WelcomeSocialButton(
    text: String,
    @DrawableRes iconRes: Int,
    iconWidth: Dp,
    iconHeight: Dp,
    textFontSize: TextUnit,
    textLetterSpacing: TextUnit,
    modifier: Modifier = Modifier,
    backdrop: PrismalGlassLayer?,
    liveGlassEnabled: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val metrics = nokiAdaptiveMetrics(LocalConfiguration.current.screenWidthDp.dp)
    val shape = RoundedCornerShape(50)
    WelcomeGlassButton(
        modifier = modifier,
        shape = shape,
        backdrop = backdrop,
        liveGlassEnabled = liveGlassEnabled,
        enabled = enabled,
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier,
            horizontalArrangement = Arrangement.spacedBy(metrics.dp(15f)),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Image(
                painter = painterResource(iconRes),
                contentDescription = null,
                modifier = Modifier
                    .width(iconWidth)
                    .height(iconHeight),
                contentScale = ContentScale.Fit,
            )
            Text(
                text = text,
                color = NokiTextPrimary,
                fontSize = textFontSize,
                lineHeight = textFontSize,
                fontFamily = ManropeFontFamily,
                fontWeight = FontWeight.Normal,
                letterSpacing = textLetterSpacing,
                maxLines = 1,
                overflow = TextOverflow.Clip,
                style = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = false)),
            )
        }
    }
}

@Composable
internal fun WelcomeGlassButton(
    modifier: Modifier,
    shape: Shape,
    backdrop: PrismalGlassLayer?,
    liveGlassEnabled: Boolean,
    enabled: Boolean = true,
    surfaceColor: Color = authButtonSurfaceColor(NokiBgLighter),
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val clickAnimator = rememberAuthButtonClickAnimator()

    Box(
        modifier = modifier
            .nokiGlassSurface(
                shape = shape,
                backdrop = backdrop,
                liveGlassEnabled = liveGlassEnabled,
                surfaceColor = surfaceColor,
                layerBlock = {
                    scaleX = clickAnimator.scale.value
                    scaleY = clickAnimator.scale.value
                },
            )
            .nokiFocus(shape).clickable(
                enabled = enabled,
                interactionSource = interactionSource,
                indication = null,
                onClick = {
                    clickAnimator.runClickAnimation(enabled = enabled, then = onClick)
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}
