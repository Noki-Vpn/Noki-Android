package com.noki.vpn.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import com.noki.vpn.AuthStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class AdaptiveAuthLayoutTest : AdaptiveScreenLayoutFixture() {
    @Test
    fun emailLoginFieldsScaleWithTheirWidth() {
        val viewModel = layoutViewModel()
        render {
            LoginScreen(russianState().copy(authStep = AuthStep.EMAIL_LOGIN), viewModel, false, {}, {}, {}, {})
        }.use {
            val button = compose.onNode(hasText("Войти") and hasClickAction()).fetchSemanticsNode().boundsInRoot
            assertTrue("Login button must keep its design aspect ratio", button.height / button.width > 0.145f)
            saveImage("login-wide")
        }
    }

    private fun dispatchIme(bottom: Int) = compose.runOnIdle {
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(activity.window, false)
        androidx.core.view.ViewCompat.dispatchApplyWindowInsets(
            activity.window.decorView,
            androidx.core.view.WindowInsetsCompat.Builder()
                .setInsets(androidx.core.view.WindowInsetsCompat.Type.ime(), androidx.core.graphics.Insets.of(0, 0, 0, bottom))
                .setVisible(androidx.core.view.WindowInsetsCompat.Type.ime(), bottom > 0)
                .build(),
        )
    }

    @Test
    @Config(qualifiers = "w390dp-h844dp-mdpi")
    fun recoveryKeepsBackProgressCellsAndActionAboveKeyboard() {
        val model = layoutViewModel()
        val runtime = org.robolectric.util.ReflectionHelpers.getField<com.noki.vpn.AppUiRuntime>(model, "runtime")
        runtime.uiState = russianState().copy(passwordRecoveryForm = com.noki.vpn.PasswordRecoveryFormState(
            email = "test@example.com", codeSent = true, showCodeField = true, codeCooldownSeconds = 28,
        ))
        render { PasswordRecoveryScreen(model.uiState, model, false) }.use {
            checkEmailCodeForm("test@example.com", "Шаг 2 из 3", "Далее")
            assertEquals("034178", model.uiState.passwordRecoveryForm.verificationCode)
        }
    }

    @Test
    @Config(qualifiers = "w390dp-h844dp-mdpi")
    fun registrationUsesTheSameEmailCodeFormAboveKeyboard() {
        val model = layoutViewModel()
        val runtime = org.robolectric.util.ReflectionHelpers.getField<com.noki.vpn.AppUiRuntime>(model, "runtime")
        runtime.uiState = russianState().copy(
            authStep = AuthStep.REGISTRATION_CODE,
            registrationForm = com.noki.vpn.RegistrationFormState(
                email = "register@example.com", codeSent = true, codeCooldownSeconds = 28,
            ),
        )
        render { RegistrationScreen(model.uiState, model, false) }.use {
            checkEmailCodeForm("register@example.com", "Шаг 2 из 4", "Продолжить")
            assertEquals("034178", model.uiState.registrationForm.verificationCode)
        }
    }

    @Test
    @Config(qualifiers = "w390dp-h844dp-mdpi")
    fun accountUsesTheSameCodeFormForCurrentNewAndFirstEmail() {
        val model = layoutViewModel()
        val runtime = org.robolectric.util.ReflectionHelpers.getField<com.noki.vpn.AppUiRuntime>(model, "runtime")
        fun checkEmail(email: String, hasEmail: Boolean, current: Boolean, progress: String, submit: String) {
            val state = russianState()
            val action = com.noki.vpn.AccountSecurityActionState.Email(
                email = email, verifyingCurrentEmail = current, codeSent = true, cooldownSeconds = 28,
            )
            runtime.uiState = state.copy(
                userProfile = state.userProfile.copy(hasRealEmail = hasEmail),
                accountSecurityState = com.noki.vpn.AccountSecurityUiState(action),
            )
            render { AccountCredentialChangeScreen(model.uiState, model, false) }.use {
                checkEmailCodeForm(email, progress, submit)
                val updated = model.uiState.accountSecurityState.action as com.noki.vpn.AccountSecurityActionState.Email
                assertEquals("034178", updated.verificationCode)
            }
        }
        checkEmail("current@example.com", true, true, "Шаг 2 из 4", "Далее")
        checkEmail("new@example.com", true, false, "Шаг 4 из 4", "Сменить e-mail")
        checkEmail("first@example.com", false, false, "Шаг 2 из 2", "Привязать e-mail")
    }

    private fun checkEmailCodeForm(email: String, progress: String, submit: String) {
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        dispatchIme(300)
        val cells = compose.onNode(hasSetTextAction()).assertIsDisplayed()
        val back = compose.onNodeWithContentDescription("Назад").assertIsDisplayed().fetchSemanticsNode()
        val field = cells.fetchSemanticsNode().boundsInRoot
        compose.onNodeWithText(progress).assertIsDisplayed()
        compose.onNodeWithText("Код подтверждения").assertIsDisplayed()
        compose.onNodeWithText("Введите код, который мы отправили на\n$email").assertIsDisplayed()
        val resend = compose.onNodeWithText("Отправить повторно через 28 с").assertIsDisplayed().assertIsNotEnabled()
        val next = compose.onNodeWithText(submit).assertIsDisplayed().assertIsNotEnabled()
        assertTrue(back.boundsInRoot.bottom < field.top)
        assertTrue(field.bottom <= resend.fetchSemanticsNode().boundsInRoot.top)
        assertTrue(next.fetchSemanticsNode().boundsInRoot.bottom <= root.bottom - 300)
        cells.performTextReplacement("5372")
        next.assertIsNotEnabled()
        cells.performTextReplacement("03 41-78")
        next.assertIsEnabled()
    }

    @Test
    @Config(qualifiers = "w412dp-h800dp-xxhdpi")
    fun loginKeepsFieldsAndBothActionsAboveKeyboard() {
        val viewModel = layoutViewModel()
        render {
            LoginScreen(russianState().copy(authStep = AuthStep.EMAIL_LOGIN), viewModel, false, {}, {}, {}, {})
        }.use {
            val email = compose.onNode(hasSetTextAction() and hasText("E-mail", substring = true))
            val action = compose.onNode(hasText("Войти") and hasClickAction())
            val emailBefore = email.fetchSemanticsNode().boundsInRoot
            val actionBefore = action.fetchSemanticsNode().boundsInRoot
            val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
            val imeHeight = 900
            dispatchIme(imeHeight)
            compose.waitForIdle()
            val emailAfter = email.fetchSemanticsNode().boundsInRoot
            val actionAfter = action.fetchSemanticsNode().boundsInRoot
            val back = compose.onNodeWithText("Назад").assertIsDisplayed().fetchSemanticsNode()
            assertTrue(back.boundsInRoot.top >= actionAfter.bottom)
            assertTrue(back.boundsInRoot.bottom <= root.bottom - imeHeight)
            assertTrue(actionAfter.top < actionBefore.top && emailAfter.bottom < actionAfter.top)
            assertTrue("Login action must clear the keyboard", actionAfter.bottom < root.bottom - imeHeight)
            saveImage("login-keyboard")
            dispatchIme(0)
            compose.waitForIdle()
            assertEquals(emailBefore.top, email.fetchSemanticsNode().boundsInRoot.top, 1f)
        }
    }

    @Test
    @Config(qualifiers = "w412dp-h917dp-xxhdpi")
    fun welcomeUsesOriginalButtonBounds() {
        val viewModel = layoutViewModel()
        render {
            LoginScreen(russianState().copy(authStep = AuthStep.WELCOME), viewModel, false, {}, {}, {}, {})
        }.use {
            val density = activity.resources.displayMetrics.density
            fun bounds(text: String) = compose.onNode(hasText(text) and hasClickAction())
                .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val signIn = bounds("Войти")
            val create = bounds("Создать аккаунт")
            val telegram = bounds("Войти с Telegram")
            val google = bounds("Войти с Google")
            assertEquals(370f * density, signIn.width, 1f)
            assertEquals(60f * density, signIn.height, 1f)
            assertEquals(45f * density, create.height, 1f)
            assertEquals(15f * density, create.top - signIn.bottom, 1f)
            assertEquals(30f * density, telegram.top - create.bottom, 1f)
            assertEquals(180f * density, telegram.width, 1f)
            assertEquals(55f * density, telegram.height, 1f)
            assertEquals(telegram.width, google.width, 1f)
            assertEquals(telegram.top, google.top, 1f)
            assertTrue(bounds("Поддержка").bottom < signIn.top)
        }
    }

    @Test fun registrationEmailScales() = checkRegistration(AuthStep.REGISTRATION_EMAIL, "Получить код", "registration-email")
    @Test fun registrationCodeScales() = checkRegistration(AuthStep.REGISTRATION_CODE, "Продолжить", "registration-code")
    @Test fun registrationProfileScales() = checkRegistration(AuthStep.REGISTRATION_PROFILE, "Продолжить", "registration-profile")
    @Test fun registrationPasswordScales() = checkRegistration(AuthStep.REGISTRATION_PASSWORD, "Создать аккаунт", "registration-password")

    private fun checkRegistration(step: AuthStep, button: String, image: String) {
        val viewModel = layoutViewModel()
        render { RegistrationScreen(russianState().copy(authStep = step), viewModel, false) }.use {
            checkActionAspect(button)
            saveImage(image)
        }
    }

    @Test fun inviteCodeScales() {
        val viewModel = layoutViewModel()
        render { InviteDeviceScreen(russianState(), viewModel, false) }.use {
            checkActionAspect("Подключить")
            saveImage("invite-code-wide")
        }
    }

    @Test fun changeEmailScales() = checkCredential(com.noki.vpn.AccountSecurityActionState.Email(codeSent = true), "Сменить e-mail", "change-email-wide")
    @Test fun changePasswordScales() = checkCredential(com.noki.vpn.AccountSecurityActionState.Password(), "Задать пароль", "change-password-wide")

    private fun checkCredential(action: com.noki.vpn.AccountSecurityActionState, button: String, image: String) {
        val viewModel = layoutViewModel()
        val state = russianState().copy(accountSecurityState = com.noki.vpn.AccountSecurityUiState(action))
        render { AccountCredentialChangeScreen(state, viewModel, false) }.use {
            checkActionAspect(button)
            saveImage(image)
        }
    }

    @Test
    @Config(qualifiers = "w512dp-h500dp-xxhdpi")
    fun shortPasswordChangeCanScrollToAction() {
        val state = russianState().copy(accountSecurityState = com.noki.vpn.AccountSecurityUiState(
            com.noki.vpn.AccountSecurityActionState.Password()))
        val viewModel = layoutViewModel()
        render { AccountCredentialChangeScreen(state, viewModel, false) }.use {
            compose.onNodeWithText("Задать пароль").performScrollTo().assertIsDisplayed()
            saveImage("change-password-short")
        }
    }

    @Test
    @Config(qualifiers = "w512dp-h500dp-xxhdpi")
    fun shortRecoveryCanScrollToAction() {
        val state = russianState().let { it.copy(passwordRecoveryForm = it.passwordRecoveryForm.copy(passwordStepVisible = true)) }
        val viewModel = layoutViewModel()
        render { PasswordRecoveryScreen(state, viewModel, false) }.use {
            compose.onNodeWithText("Изменить пароль").performScrollTo().assertIsDisplayed()
            saveImage("recovery-short")
        }
    }

    @Test
    @Config(qualifiers = "w512dp-h500dp-xxhdpi")
    fun shortRegistrationCanScrollToBack() {
        val viewModel = layoutViewModel()
        render { RegistrationScreen(russianState().copy(authStep = AuthStep.REGISTRATION_PASSWORD), viewModel, false) }.use {
            compose.onNodeWithText("Назад").performScrollTo().assertIsDisplayed()
            saveImage("registration-short")
        }
    }

    @Test
    @Config(qualifiers = "w512dp-h500dp-xxhdpi")
    fun shortLoginCanScrollToCodeLogin() {
        val viewModel = layoutViewModel()
        render { LoginScreen(russianState().copy(authStep = AuthStep.EMAIL_LOGIN), viewModel, false, {}, {}, {}, {}) }.use {
            compose.onNodeWithText("Войти по QR-коду или приглашению").performScrollTo().assertIsDisplayed()
            saveImage("login-short")
        }
    }
}
