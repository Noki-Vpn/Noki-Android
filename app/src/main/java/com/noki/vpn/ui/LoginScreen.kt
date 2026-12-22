package com.noki.vpn.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noki.vpn.AppDestination
import com.noki.vpn.AppUiState
import com.noki.vpn.AuthStep
import com.noki.vpn.MainViewModel
import com.noki.vpn.TelegramLoginStateReducer
import com.noki.vpn.data.VpnConnectionState
import com.noki.vpn.vpn.VpnRuntimeMode

@Composable
fun LoginScreen(
    state: AppUiState,
    viewModel: MainViewModel,
    liveGlassEnabled: Boolean = true,
    onGoogleClick: () -> Unit,
    onTelegramClick: () -> Unit,
    onTemporaryVpnClick: () -> Unit,
    onSupportClick: () -> Unit,
) {
    val language = state.personalizationSettings.language

    if (state.authStep != AuthStep.EMAIL_LOGIN) {
        val authBackdrop = LocalNokiBackdrop.current
        val temporaryVpnConnected = state.vpnRuntimeMode == VpnRuntimeMode.AUTH_TEMP &&
            state.connectionState == VpnConnectionState.CONNECTED
        val temporaryVpnConnecting = state.vpnRuntimeMode == VpnRuntimeMode.AUTH_TEMP &&
            state.connectionState == VpnConnectionState.CONNECTING
        WelcomeLoginScreen(
            inlineMessage = welcomeInlineMessageForDisplay(
                inlineMessage = state.inlineMessage,
                vpnRuntimeMode = state.vpnRuntimeMode,
            ),
            telegramErrorMessage = TelegramLoginStateReducer.errorMessage(
                state.telegramLoginState,
                com.noki.vpn.TelegramAuthPurpose.LOGIN,
            ),
            language = language,
            onLoginClick = viewModel::openEmailLogin,
            onRegistrationClick = viewModel::openRegistrationFlow,
            onTelegramClick = onTelegramClick,
            onTelegramErrorDismiss = viewModel::cancelTelegramLoginFlow,
            telegramLoginInProgress = TelegramLoginStateReducer.isActive(
                state.telegramLoginState,
            ),
            googleLoginInProgress = state.loginForm.isLoading,
            onGoogleClick = onGoogleClick,
            onInviteCodeClick = { viewModel.openScreen(AppDestination.INVITE_DEVICE) },
            temporaryVpnConnected = temporaryVpnConnected,
            temporaryVpnConnecting = temporaryVpnConnecting,
            temporaryVpnStatusMessage = state.inlineMessage.takeIf {
                state.vpnRuntimeMode == VpnRuntimeMode.AUTH_TEMP &&
                    state.connectionState == VpnConnectionState.FAILED
            },
            onTemporaryVpnClick = onTemporaryVpnClick,
            onSupportClick = onSupportClick,
            backdrop = authBackdrop,
            liveGlassEnabled = liveGlassEnabled,
        )
        return
    }

    AuthEntryColumn(AuthStep.EMAIL_LOGIN) { grid ->
        val field = Modifier.fillMaxWidth().height(grid.dp(48f))
        val shape = RoundedCornerShape(grid.dp(20f))
        AuthInputField(
            value = state.loginForm.email, onValueChange = viewModel::updateLoginEmail,
            placeholder = tr(language, "E-mail / Логин", "E-mail / Login"), keyboardType = KeyboardType.Text,
            autofillContentType = ContentType.Username, modifier = field, shape = shape,
        )
        Spacer(Modifier.height(grid.dp(17f)))
        AuthInputField(
            value = state.loginForm.password, onValueChange = viewModel::updateLoginPassword,
            placeholder = tr(language, "Пароль", "Password"), keyboardType = KeyboardType.Password,
            isPassword = true, autofillContentType = ContentType.Password, modifier = field, shape = shape,
        )
        val tv = isTelevision
        Box(Modifier.fillMaxWidth().height(if (tv) 56.dp else grid.dp(46f)),
            contentAlignment = if (tv) Alignment.CenterEnd else Alignment.TopEnd) {
            val link = Modifier.nokiClick(onClick = viewModel::openPasswordRecovery)
            Box(if (tv) link.height(44.dp).padding(horizontal = 16.dp)
                else link.padding(top = grid.dp(7f), bottom = grid.dp(18f)), contentAlignment = Alignment.Center) {
                Text(tr(language, "Восстановить пароль", "Reset password"), color = NokiTextSecondary,
                    fontSize = if (tv) 15.sp else grid.sp(11f), lineHeight = if (tv) 20.sp else grid.sp(12f))
            }
        }
        AuthInlineError(state.loginForm.error, Modifier.fillMaxWidth().padding(bottom = grid.dp(8f)))
        AuthEntryActions(grid, tr(language, "Войти", "Sign in"), tr(language, "Назад", "Back"),
            state.loginForm.isLoading, liveGlassEnabled, viewModel::submitLogin, viewModel::goBack)
        Spacer(Modifier.height(grid.dp(14f)))
        AuthCodeLink(language, Modifier.height(grid.dp(36f))) { viewModel.openScreen(AppDestination.INVITE_DEVICE) }
    }
}
