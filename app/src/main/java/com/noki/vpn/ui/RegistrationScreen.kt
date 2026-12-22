package com.noki.vpn.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import com.noki.vpn.AppUiState
import com.noki.vpn.AuthStep
import com.noki.vpn.MainViewModel

@Composable
fun RegistrationScreen(
    state: AppUiState,
    viewModel: MainViewModel,
    liveGlassEnabled: Boolean = true,
) {
    val language = state.personalizationSettings.language

    val form = state.registrationForm
    if (state.authStep == AuthStep.REGISTRATION_CODE) {
        AuthVerificationCodeForm(
            email = form.email, language = language,
            value = form.verificationCode, onValueChange = viewModel::updateRegistrationVerificationCode,
            cooldownSeconds = form.codeCooldownSeconds, busy = form.isLoading || form.isCodeSending,
            onResend = viewModel::requestRegistrationCode, error = form.error,
            step = 2, count = 4, liveGlassEnabled = liveGlassEnabled,
            onBack = viewModel::previousRegistrationStep,
            submitText = tr(language, "Продолжить", "Continue"), onSubmit = viewModel::nextRegistrationStep,
        )
        return
    }

    val leave = state.userProfile.credentialsSetupRequired && state.authStep == AuthStep.REGISTRATION_PROFILE
    AuthEntryColumn(state.authStep) { grid ->
        val field = Modifier.fillMaxWidth().height(grid.dp(48f))
        val fieldShape = RoundedCornerShape(grid.dp(20f))
        when (state.authStep) {
            AuthStep.REGISTRATION_PROFILE -> {
                AuthFieldLabel(
                    text = tr(language, "Выберите имя пользователя", "Choose a username"),
                    modifier = Modifier.fillMaxWidth().height(grid.dp(27f)),
                )
                AuthInputField(
                    value = form.username,
                    onValueChange = viewModel::updateRegistrationUsername,
                    placeholder = "username",
                    keyboardType = KeyboardType.Text,
                    modifier = field, shape = fieldShape,
                )

                Spacer(Modifier.height(grid.dp(8f)))
                AuthRequirementText(
                    text = tr(language, "Не менее 3 символов, только латиница", "At least 3 characters, Latin letters only"),
                    modifier = Modifier.fillMaxWidth().heightIn(min = grid.dp(18f)),
                )
            }
            AuthStep.REGISTRATION_PASSWORD -> {
                AuthFieldLabel(
                    text = tr(language, "Создайте пароль", "Create a password"),
                    modifier = Modifier.fillMaxWidth().height(grid.dp(27f)),
                )
                AuthInputField(
                    value = form.password,
                    onValueChange = viewModel::updateRegistrationPassword,
                    placeholder = tr(language, "Пароль", "Password"),
                    keyboardType = KeyboardType.Password,
                    isPassword = true,
                    enabled = !form.isLoading,
                    modifier = field, shape = fieldShape,
                )
                Spacer(Modifier.height(grid.dp(17f)))
                AuthInputField(
                    value = form.passwordRepeat,
                    onValueChange = viewModel::updateRegistrationPasswordRepeat,
                    placeholder = tr(language, "Повторите пароль", "Repeat password"),
                    keyboardType = KeyboardType.Password,
                    isPassword = true,
                    enabled = !form.isLoading,
                    modifier = field, shape = fieldShape,
                )

                Spacer(Modifier.height(grid.dp(8f)))
                AuthRequirementText(
                    text = tr(language, "Не менее 8 символов", "At least 8 characters"),
                    modifier = Modifier.fillMaxWidth().heightIn(min = grid.dp(18f)),
                )
            }
            else -> {
                AuthFieldLabel(
                    text = tr(language, "Введите ваш e-mail", "Enter your email"),
                    modifier = Modifier.fillMaxWidth().height(grid.dp(27f)),
                )
                AuthInputField(
                    value = form.email,
                    onValueChange = viewModel::updateRegistrationEmail,
                    placeholder = "E-mail",
                    keyboardType = KeyboardType.Email,
                    modifier = field, shape = fieldShape,
                )
            }
        }

        AuthInlineError(form.error, Modifier.fillMaxWidth().padding(top = grid.dp(8f)))
        Spacer(Modifier.height(grid.dp(30f)))
        AuthEntryActions(
            metrics = grid,
            submit = when (state.authStep) {
                AuthStep.REGISTRATION_EMAIL -> tr(language, "Получить код", "Get code")
                AuthStep.REGISTRATION_PASSWORD -> if (state.userProfile.credentialsSetupRequired) {
                    tr(language, "Завершить регистрацию", "Finish registration")
                } else tr(language, "Создать аккаунт", "Create account")
                else -> tr(language, "Продолжить", "Continue")
            },
            back = if (leave) tr(language, "Выйти из аккаунта", "Sign out") else tr(language, "Назад", "Back"),
            loading = form.isLoading || form.isCodeSending,
            liveGlassEnabled = liveGlassEnabled,
            onSubmit = if (state.authStep == AuthStep.REGISTRATION_EMAIL) {
                viewModel::requestRegistrationCode
            } else {
                viewModel::nextRegistrationStep
            },
            onBack = viewModel::previousRegistrationStep,
        )
    }
}
