package com.noki.vpn.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noki.vpn.data.AppLanguage

private const val EmailCodeLength = 6

@Composable
internal fun AuthVerificationCodeForm(
    email: String,
    language: AppLanguage,
    value: String,
    onValueChange: (String) -> Unit,
    cooldownSeconds: Int,
    busy: Boolean,
    onResend: () -> Unit,
    error: String?,
    step: Int,
    count: Int,
    liveGlassEnabled: Boolean,
    onBack: () -> Unit,
    submitText: String,
    onSubmit: () -> Unit,
) {
    val title = tr(language, "Код подтверждения", "Verification code")
    AuthForm(title, language, liveGlassEnabled, onBack, step, count) { backdrop ->
        Text(
            tr(language, "Введите код, который мы отправили на", "Enter the code we sent to") + "\n" + email.trim(),
            color = NokiTextSecondary, fontSize = 14.sp, lineHeight = 20.sp,
        )
        AuthVerificationCodeField(title, language, value, onValueChange, cooldownSeconds, busy, onResend)
        AuthInlineError(error, Modifier.fillMaxWidth())
        Spacer(Modifier.weight(1f))
        AuthPrimaryButton(
            text = submitText,
            loading = busy,
            enabled = value.length == EmailCodeLength,
            modifier = Modifier.authField(),
            backdrop = backdrop,
            liveGlassEnabled = liveGlassEnabled,
            onClick = onSubmit,
        )
    }
}

@Composable
private fun AuthVerificationCodeField(
    label: String,
    language: AppLanguage,
    value: String,
    onValueChange: (String) -> Unit,
    cooldownSeconds: Int,
    busy: Boolean,
    onResend: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val shape = NokiUiKitPolicy.fieldShape
    val canResend = cooldownSeconds == 0 && !busy
    fun update(input: String) {
        val code = input.filter { it in '0'..'9' }.take(EmailCodeLength)
        if (code != value) onValueChange(code)
    }
    Column(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        // Keep one editable node for paste, hardware keys and accessibility.
        // The native handle belongs to the hidden editor, not to the displayed cells.
        val selection = remember { TextSelectionColors(Color.Transparent, Color.Transparent) }
        CompositionLocalProvider(LocalTextSelectionColors provides selection) {
            BasicTextField(
                value = TextFieldValue(value, selection = TextRange(value.length)),
                onValueChange = { input -> update(input.text) },
                modifier = Modifier.fillMaxWidth().height(58.dp).semantics {
                    contentDescription = label
                },
                enabled = !busy, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                interactionSource = interaction,
                cursorBrush = SolidColor(Color.Transparent),
                decorationBox = { input ->
                    Box(Modifier.fillMaxSize()) {
                        Box(Modifier.matchParentSize().alpha(0f)) { input() }
                        Row(Modifier.matchParentSize().clearAndSetSemantics {},
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            repeat(EmailCodeLength) { index ->
                                val active = focused && index == value.length
                                Box(
                                    Modifier.weight(1f).fillMaxHeight()
                                        .background(nokiPanelColor(NokiGlassTint), shape),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (index < value.length) {
                                        Text(value[index].toString(), color = NokiTextPrimary, fontSize = 22.sp)
                                    } else if (active) {
                                        Box(Modifier.size(1.dp, 24.dp).background(NokiAccentPrimary))
                                    }
                                }
                            }
                        }
                    }
                },
            )
        }
        Box(
            Modifier.heightIn(min = 48.dp).nokiClick(enabled = canResend, role = Role.Button, onClick = onResend)
                .padding(horizontal = 10.dp), contentAlignment = Alignment.Center,
        ) {
            val resend = if (cooldownSeconds > 0) tr(language,
                "Отправить повторно через $cooldownSeconds с", "Resend in $cooldownSeconds s")
            else tr(language, "Отправить повторно", "Resend code")
            Text(resend, color = if (canResend) NokiAccentPrimary else NokiTextMuted,
                fontSize = 13.sp, textAlign = TextAlign.Center)
        }
    }
}
