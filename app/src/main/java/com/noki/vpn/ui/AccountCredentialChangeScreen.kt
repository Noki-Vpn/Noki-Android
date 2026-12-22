package com.noki.vpn.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import com.noki.vpn.AccountSecurityActionState
import com.noki.vpn.AppUiState
import com.noki.vpn.MainViewModel

@Composable
internal fun AccountCredentialChangeScreen(
    state: AppUiState,
    viewModel: MainViewModel,
    liveGlassEnabled: Boolean = true,
) {
    val language = state.personalizationSettings.language
    val action = state.accountSecurityState.action

    if (action == null) {
        LaunchedEffect(Unit) {
            viewModel.closeAccountSecurityAction()
        }
    }

    val emailStep = action as? AccountSecurityActionState.Email
    val count = if (emailStep == null) 0 else if (state.userProfile.hasRealEmail) 4 else 2
    val step = if (emailStep == null) 0 else if (emailStep.verifyingCurrentEmail) 1 else count - 1
    if (emailStep != null && emailStep.codeSent) {
        AuthVerificationCodeForm(
            email = emailStep.email, language = language,
            value = emailStep.verificationCode, onValueChange = viewModel::updateAccountEmailCode,
            cooldownSeconds = emailStep.cooldownSeconds, busy = emailStep.isLoading,
            onResend = viewModel::requestAccountEmailCode, error = emailStep.error,
            step = step + 1, count = count, liveGlassEnabled = liveGlassEnabled,
            onBack = viewModel::closeAccountSecurityAction,
            submitText = when {
                emailStep.verifyingCurrentEmail -> tr(language, "Далее", "Next")
                state.userProfile.hasRealEmail -> tr(language, "Сменить e-mail", "Change email")
                else -> tr(language, "Привязать e-mail", "Link email")
            },
            onSubmit = viewModel::submitAccountEmail,
        )
        return
    }

    val title = when {
        emailStep == null -> tr(language, "Новый пароль", "New password")
        emailStep.verifyingCurrentEmail -> tr(language, "Текущая почта", "Current email")
        state.userProfile.hasRealEmail -> tr(language, "Новая почта", "New email")
        else -> tr(language, "Привязать почту", "Link email")
    }
    AuthForm(title, language, liveGlassEnabled, viewModel::closeAccountSecurityAction, step, count) { authBackdrop ->
        when (action) {
            is AccountSecurityActionState.Email -> {
                AuthFieldLabel(
                    text = if (action.verifyingCurrentEmail) tr(language, "Введите текущий e-mail", "Enter your current email")
                    else tr(language, "Введите новый e-mail", "Enter a new email"),
                    modifier = Modifier.fillMaxWidth(),
                )
                AuthInputField(
                    value = action.email,
                    onValueChange = viewModel::updateAccountEmail,
                    placeholder = "E-mail",
                    keyboardType = KeyboardType.Email,
                    enabled = !action.isLoading,
                    textFontSize = authSp(18f),
                    modifier = Modifier.authField(),
                )

                AuthInlineError(
                    error = action.error,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.weight(1f))
                AuthPrimaryButton(
                    text = tr(language, "Далее", "Next"),
                    loading = action.isLoading,
                    modifier = Modifier.authField(),
                    backdrop = authBackdrop,
                    liveGlassEnabled = liveGlassEnabled,
                    onClick = viewModel::requestAccountEmailCode,
                )
            }

            is AccountSecurityActionState.Password -> {
                AuthFieldLabel(
                    text = tr(language, "Создайте пароль", "Create a password"),
                    modifier = Modifier.fillMaxWidth(),
                )
                AuthInputField(
                    value = action.newPassword,
                    onValueChange = viewModel::updateAccountNewPassword,
                    placeholder = tr(language, "Введите новый пароль", "Enter a new password"),
                    keyboardType = KeyboardType.Password,
                    isPassword = true,
                    enabled = !action.isLoading,
                    modifier = Modifier.authField(),
                )
                AuthInputField(
                    value = action.confirmation,
                    onValueChange = viewModel::updateAccountPasswordConfirmation,
                    placeholder = tr(language, "Повторите новый пароль", "Please enter a new password again"),
                    keyboardType = KeyboardType.Password,
                    isPassword = true,
                    enabled = !action.isLoading,
                    modifier = Modifier.authField(),
                )
                AuthRequirementText(
                    text = tr(language, "Не менее 8 символов", "At least 8 characters"),
                    modifier = Modifier.fillMaxWidth(),
                )
                AuthInlineError(
                    error = action.error,
                    modifier = Modifier.fillMaxWidth(),
                )
                val canSubmit = action.newPassword.length >= 8 &&
                    action.newPassword == action.confirmation
                Spacer(Modifier.weight(1f))
                AuthPrimaryButton(
                    text = tr(language, "Задать пароль", "Set password"),
                    loading = action.isLoading,
                    enabled = canSubmit,
                    modifier = Modifier.authField(),
                    backdrop = authBackdrop,
                    liveGlassEnabled = liveGlassEnabled,
                    onClick = viewModel::submitAccountPassword,
                )
            }

            else -> Unit
        }
    }
}
