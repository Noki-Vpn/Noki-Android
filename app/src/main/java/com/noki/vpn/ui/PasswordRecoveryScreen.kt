package com.noki.vpn.ui

import androidx.compose.material3.Text
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import com.noki.vpn.AppUiState
import com.noki.vpn.MainViewModel

@Composable
fun PasswordRecoveryScreen(
    state: AppUiState,
    viewModel: MainViewModel,
    liveGlassEnabled: Boolean = true,
) {
    val language = state.personalizationSettings.language
    val form = state.passwordRecoveryForm
    val isPasswordStep = form.passwordStepVisible
    if (!isPasswordStep && form.showCodeField) {
        AuthVerificationCodeForm(
            email = form.email, language = language,
            value = form.verificationCode, onValueChange = viewModel::updatePasswordRecoveryCode,
            cooldownSeconds = form.codeCooldownSeconds, busy = form.isSubmitting || form.isCodeSending,
            onResend = viewModel::requestPasswordRecoveryCode, error = form.error,
            step = 2, count = 3, liveGlassEnabled = liveGlassEnabled,
            onBack = viewModel::goBack,
            submitText = tr(language, "Далее", "Next"), onSubmit = viewModel::submitPasswordRecovery,
        )
        return
    }

    val canSubmitNewPassword = form.password.length >= 8 && form.password == form.passwordRepeat
    val current = if (isPasswordStep) 3 else 1
    val title = if (isPasswordStep) tr(language, "Новый пароль", "New password")
        else tr(language, "Восстановить пароль", "Reset password")
    AuthForm(title, language, liveGlassEnabled, viewModel::goBack, current, 3) { authBackdrop ->
        if (!isPasswordStep) {
            Text(tr(language, "Введите адрес, связанный с аккаунтом.", "Enter the email linked to your account."),
                color = NokiTextSecondary, fontSize = 14.sp, lineHeight = 20.sp)
            Spacer(Modifier.height(8.dp))
            AuthFieldLabel("E-mail")

            AuthInputField(
                value = form.email,
                onValueChange = viewModel::updatePasswordRecoveryEmail,
                placeholder = "E-mail",
                keyboardType = KeyboardType.Email,
                enabled = !form.isCodeSending,
                textFontSize = authSp(18f),
                modifier = Modifier.authField(),
            )

            AuthInlineError(
                error = form.error,
                modifier = Modifier.fillMaxWidth(),
            )

            Spacer(Modifier.weight(1f))
            AuthPrimaryButton(
                text = tr(language, "Отправить код", "Send code"),
                loading = form.isSubmitting || form.isCodeSending,
                modifier = Modifier.authField(),
                backdrop = authBackdrop,
                liveGlassEnabled = liveGlassEnabled,
                onClick = viewModel::submitPasswordRecovery,
            )
        } else {
            Spacer(Modifier.height(8.dp))
            AuthFieldLabel(tr(language, "Пароль", "Password"))

            AuthInputField(
                value = form.password,
                onValueChange = viewModel::updatePasswordRecoveryPassword,
                placeholder = tr(language, "Введите новый пароль", "Enter a new password"),
                keyboardType = KeyboardType.Password,
                isPassword = true,
                enabled = !form.isSubmitting,
                modifier = Modifier.authField(),
            )

            AuthFieldLabel(tr(language, "Повторите пароль", "Repeat password"))
            AuthInputField(
                value = form.passwordRepeat,
                onValueChange = viewModel::updatePasswordRecoveryPasswordRepeat,
                placeholder = tr(language, "Повторите новый пароль", "Please enter a new password again"),
                keyboardType = KeyboardType.Password,
                isPassword = true,
                enabled = !form.isSubmitting,
                modifier = Modifier.authField(),
            )

            AuthRequirementText(
                text = tr(language, "Не менее 8 символов", "At least 8 characters"),
                modifier = Modifier.fillMaxWidth(),
            )

            AuthInlineError(
                error = form.error,
                modifier = Modifier.fillMaxWidth(),
            )

            Spacer(Modifier.weight(1f))
            AuthPrimaryButton(
                text = tr(language, "Изменить пароль", "Change password"),
                loading = form.isSubmitting,
                enabled = canSubmitNewPassword,
                modifier = Modifier.authField(),
                backdrop = authBackdrop,
                liveGlassEnabled = liveGlassEnabled,
                onClick = viewModel::submitPasswordRecovery,
            )
        }
    }
}
