package com.noki.vpn.ui

import androidx.compose.foundation.clickable
import android.view.KeyEvent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noki.vpn.data.AppLanguage
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun SettingsLogoutConfirmDialog(
    language: AppLanguage,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    SettingsConfirmDialog(
        title = tr(language, "Выйти из аккаунта?", "Sign out?"),
        message = tr(
            language,
            "Текущее устройство будет отвязано от аккаунта. Продолжить?",
            "The current device will be unlinked from the account. Continue?",
        ),
        dismissText = tr(language, "Отмена", "Cancel"),
        confirmText = tr(language, "Выйти", "Logout"),
        confirmIsDanger = true,
        onDismiss = onDismiss,
        onConfirm = onConfirm,
    )
}

@Composable
internal fun SettingsConfirmDialog(
    title: String,
    message: String,
    dismissText: String,
    confirmText: String,
    confirmIsDanger: Boolean,
    confirmHoldDurationMillis: Int = 0,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    NokiDialog(title, onDismiss) {
        Text(message, color = NokiTextSecondary, fontSize = 14.sp, lineHeight = 20.sp)
        NokiDialogActions(dismissText, confirmText, onDismiss, onConfirm,
            danger = confirmIsDanger, holdDurationMillis = confirmHoldDurationMillis)
    }
}

@Composable
internal fun NokiDialogActions(
    dismissText: String,
    confirmText: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    danger: Boolean = false,
    holdDurationMillis: Int = 0,
    enabled: Boolean = true,
    loading: Boolean = false,
    dismissEnabled: Boolean = true,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        SettingsDialogButton(dismissText, 1f, isDanger = false,
            modifier = Modifier.weight(1f), enabled = dismissEnabled, onClick = onDismiss)
        SettingsDialogButton(confirmText, 1f, isDanger = danger, primary = !danger,
            holdDurationMillis = holdDurationMillis, modifier = Modifier.weight(1f),
            enabled = enabled && !loading, showProgress = loading, onClick = onConfirm)
    }
}

@Composable
internal fun SettingsCompactInputDialog(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    dismissText: String,
    confirmText: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    error: String? = null,
    isLoading: Boolean = false,
) {
    NokiDialog(placeholder, onDismiss) {
        SettingsCompactInputField(
            value = value, onValueChange = onValueChange, placeholder = placeholder,
            scale = 1f, enabled = !isLoading,
        )
        if (!error.isNullOrBlank()) Text(error, color = NokiError, fontSize = 13.sp)
        NokiDialogActions(dismissText, confirmText, onDismiss, onConfirm,
            loading = isLoading, dismissEnabled = !isLoading)
    }
}

@Composable
internal fun SettingsCompactInputField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    scale: Float,
    modifier: Modifier = Modifier,
    backgroundColor: Color = nokiPanelColor(SettingsBgSoft),
    enabled: Boolean = true,
    maxLength: Int = 64,
) {
    BasicTextField(
        value = value,
        onValueChange = { onValueChange(it.take(maxLength)) },
        enabled = enabled,
        singleLine = true,
        textStyle = TextStyle(
            color = SettingsTextPrimary,
            fontFamily = ManropeFontFamily,
            fontSize = (14f * scale).sp,
            platformStyle = PlatformTextStyle(includeFontPadding = false),
        ),
        cursorBrush = SolidColor(NokiAccentPrimary),
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = NokiUiKitPolicy.fieldHeight)
            .clip(NokiUiKitPolicy.fieldShape)
            .background(backgroundColor)
            .padding(
                horizontal = settingsDp(14f, scale),
                vertical = settingsDp(14f, scale),
            ),
        decorationBox = { inner ->
            Box {
                if (value.isBlank()) {
                    Text(
                        text = placeholder,
                        color = SettingsTextSecondary,
                        fontFamily = ManropeFontFamily,
                        fontSize = (14f * scale).sp,
                        style = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = false)),
                    )
                }
                inner()
            }
        },
    )
}

@Composable
internal fun SettingsDialogButton(
    text: String,
    scale: Float,
    isDanger: Boolean,
    modifier: Modifier = Modifier,
    textColor: Color? = null,
    enabled: Boolean = true,
    showProgress: Boolean = false,
    holdDurationMillis: Int = 0,
    primary: Boolean = false,
    shape: RoundedCornerShape = NokiUiKitPolicy.actionShape,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val holdProgress = remember { Animatable(0f) }
    var holding by remember { mutableStateOf(false) }
    val currentOnClick by rememberUpdatedState(onClick)
    val buttonScale by animateFloatAsState(
        targetValue = if (pressed || holding) 0.985f else 1f,
        animationSpec = spring(
            dampingRatio = 0.72f,
            stiffness = 520f,
        ),
        label = "SettingsDialogButtonScale",
    )
    val active = enabled || showProgress
    val fill = nokiActionFill(primary, active, isDanger)
    val background = if (!primary && !isDanger && active) nokiPanelColor(fill) else fill
    val border = if (isDanger && active) NokiError.copy(alpha = .45f) else NokiGlassStroke
    val resolvedTextColor = if (active && textColor != null) textColor else nokiActionText(primary, active, isDanger)
    val isHoldAction = holdDurationMillis > 0
    val interactionModifier = if (isHoldAction) {
        // A remote must hold the centre key for the same duration as a touch.
        LaunchedEffect(holding, enabled, holdDurationMillis) {
            if (holding && enabled) {
                holdProgress.snapTo(0f)
                coroutineScope {
                    val progress = launch {
                        holdProgress.animateTo(1f, tween(holdDurationMillis, easing = LinearEasing))
                    }
                    delay(holdDurationMillis.toLong())
                    progress.cancel()
                    currentOnClick()
                }
            } else {
                holdProgress.animateTo(0f, tween(180))
            }
        }
        Modifier.nokiFocus(shape)
            .semantics(mergeDescendants = true) { role = Role.Button }
            .onFocusChanged { if (!it.hasFocus) holding = false }
            .onPreviewKeyEvent { event ->
                val key = event.nativeKeyEvent
                if (!enabled) return@onPreviewKeyEvent false
                when (key.keyCode) {
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
                    KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_SPACE -> Unit
                    else -> return@onPreviewKeyEvent false
                }
                if (key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0) holding = true
                if (key.action == KeyEvent.ACTION_UP) holding = false
                true
            }
            .focusable(enabled)
            .pointerInput(enabled, holdDurationMillis) {
                if (!enabled) return@pointerInput
                detectTapGestures(onPress = {
                    holding = true
                    try { tryAwaitRelease() } finally { holding = false }
                })
            }
    } else {
        Modifier.nokiFocus(shape).clickable(
            enabled = enabled,
            interactionSource = interactionSource,
            indication = null,
            onClick = onClick,
        )
    }
    Box(
        modifier = modifier
            .height(settingsDp(50f, scale).coerceIn(48.dp, 62.dp))
            .graphicsLayer {
                scaleX = buttonScale
                scaleY = buttonScale
            }
            .clip(shape)
            .nokiActionBackground(background, shape, alpha = if (!isHoldAction && (pressed || holding)) .9f else 1f)
            .then(if (primary && !isDanger) Modifier else Modifier.border(BorderStroke(1.dp, border), shape))
            .then(interactionModifier),
        contentAlignment = Alignment.Center,
    ) {
        if (holdDurationMillis > 0 && !showProgress) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = holdProgress.value
                        transformOrigin = TransformOrigin(0f, 0.5f)
                    }
                    .background(SettingsError.copy(alpha = 0.34f)),
            )
        }
        if (showProgress) {
            CircularProgressIndicator(
                modifier = Modifier.size(settingsDp(18f, scale)),
                strokeWidth = settingsDp(2f, scale),
                color = resolvedTextColor,
            )
        } else {
            SettingsText(
                text = text,
                fontSize = 14f,
                lineHeight = 16.8f,
                letterSpacing = 0.14f,
                color = resolvedTextColor,
                fontWeight = FontWeight.Medium,
                scale = scale,
                modifier = Modifier.fillMaxWidth(),
                textAlign = TextAlign.Center,
            )
        }
    }
}
