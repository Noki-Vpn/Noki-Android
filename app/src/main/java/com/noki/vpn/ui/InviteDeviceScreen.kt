package com.noki.vpn.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.noki.vpn.AppDestination
import com.noki.vpn.AppUiState
import com.noki.vpn.DevicePairingLink
import com.noki.vpn.InviteCodeFormatter
import com.noki.vpn.MainViewModel
import com.noki.vpn.data.AppLanguage
import com.styropyr0.prismal.sources.rememberPrismalGlassLayer

private enum class InviteInputMode {
    Code,
    Qr,
}

@Composable
fun InviteDeviceScreen(
    state: AppUiState,
    viewModel: MainViewModel,
    liveGlassEnabled: Boolean = true,
) = InviteDeviceContent(
    state, liveGlassEnabled, viewModel::updateInviteDeviceCode,
    viewModel::acceptDeviceInvite, viewModel::goBack, viewModel::waitForDevicePairing,
)

@Composable
internal fun InviteDeviceContent(
    state: AppUiState,
    liveGlassEnabled: Boolean,
    onCodeChange: (String) -> Unit,
    onConnect: () -> Unit,
    onBack: () -> Unit,
    waitForPairing: suspend ((String) -> Unit) -> String?,
) {
    val language = state.personalizationSettings.language
    val form = state.inviteDeviceForm
    val tv = isTelevision
    var mode by rememberSaveable { mutableStateOf(if (tv) InviteInputMode.Qr else InviteInputMode.Code) }
    val authBackdrop = LocalNokiBackdrop.current ?: rememberPrismalGlassLayer()
    val showQr = mode == InviteInputMode.Qr
    BoxWithConstraints(Modifier.fillMaxSize().imePadding()) {
        val sideBySide = showQr && maxWidth >= 620.dp && maxWidth > maxHeight
        val qrSize = if (sideBySide) minOf(maxWidth * .34f, maxHeight * .65f, 304.dp)
            else minOf(maxWidth * .64f, maxHeight * .36f, 274.dp).coerceAtLeast(160.dp)
        val controlsWidth = if (sideBySide) maxWidth - qrSize - 40.dp else maxWidth
        val metrics = nokiAdaptiveMetrics(controlsWidth, maxContentWidth = if (tv) 410.dp else 480.dp)
        val pairing: @Composable () -> Unit = {
            PairingQrPanel(
                language = language,
                size = qrSize,
                active = state.currentDestination == AppDestination.INVITE_DEVICE && !state.isAuthenticated,
                waitForPairing = waitForPairing,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .heightIn(min = maxHeight).padding(vertical = if (tv) 24.dp else metrics.dp(20f)),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(40.dp, Alignment.CenterHorizontally),
        ) {
            Column(
                modifier = Modifier.width(metrics.contentWidth),
                verticalArrangement = Arrangement.spacedBy(if (tv) 14.dp else metrics.dp(14f)),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = tr(language, "Подключить устройство", "Connect device"),
                    color = NokiTextPrimary,
                    style = MaterialTheme.typography.headlineSmall,
                    fontSize = metrics.sp(24f),
                    lineHeight = metrics.sp(29f),
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                )
                InviteModeSelector(
                    metrics = metrics,
                    mode = mode,
                    enabled = !form.isLoading,
                    language = language,
                    liveGlassEnabled = liveGlassEnabled,
                    onModeChanged = { mode = it },
                )
                Text(
                    text = if (showQr) tr(language,
                        "Отсканируйте QR-код камерой телефона или в Noki через «Устройства» → «Добавить устройство» и подтвердите вход на телефоне.",
                        "Scan with your phone camera or in Noki under Devices → Add device and confirm sign-in on your phone.")
                    else tr(language, "Введите код приглашения от владельца подписки.",
                        "Enter the invitation code from the subscription owner."),
                    color = NokiTextSecondary,
                    fontSize = metrics.sp(14f),
                    lineHeight = metrics.sp(20f),
                    textAlign = TextAlign.Center,
                )
                if (!showQr) {
                    InviteCodeInputField(
                        metrics = metrics,
                        value = form.inviteCode,
                        enabled = !form.isLoading,
                        onValueChange = onCodeChange,
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = tr(language, "Код приглашения", "Invite code"),
                    )
                    AuthInlineError(form.error, Modifier.fillMaxWidth())
                    AuthPrimaryButton(
                        text = tr(language, "Подключить", "Connect"),
                        loading = form.isLoading,
                        modifier = Modifier.fillMaxWidth().height(metrics.dp(56f)),
                        backdrop = authBackdrop,
                        liveGlassEnabled = liveGlassEnabled,
                        onClick = onConnect,
                    )
                } else if (!sideBySide) {
                    pairing()
                }
                AuthSecondaryButton(
                    text = tr(language, "Назад ко входу", "Back"),
                    enabled = !form.isLoading,
                    modifier = Modifier.fillMaxWidth().height(metrics.dp(42f).coerceAtLeast(44.dp)),
                    backdrop = authBackdrop,
                    liveGlassEnabled = liveGlassEnabled,
                    onClick = onBack,
                )
            }
            if (sideBySide) pairing()
        }
    }
}

@Composable
internal fun PairingQrPanel(
    language: AppLanguage,
    size: Dp,
    active: Boolean,
    waitForPairing: suspend ((String) -> Unit) -> String?,
) {
    var retry by remember { mutableIntStateOf(0) }
    var pairingId by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, active, retry) {
        if (active) lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            pairingId = null
            error = null
            try {
                error = waitForPairing { pairingId = it }
            } finally {
                pairingId = null
            }
        }
    }
    Column(
        Modifier.width(size).heightIn(min = size),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
    ) {
        val id = pairingId
        val problem = error
        when {
            problem != null -> {
                Text(problem, color = NokiTextSecondary, textAlign = TextAlign.Center, fontSize = 14.sp)
                NokiActionButton(tr(language, "Обновить QR-код", "Refresh QR code"), { retry++ })
            }
            id != null -> DeviceQrCode(DevicePairingLink.payload(id),
                tr(language, "QR-код для входа", "Sign-in QR code"), language, size)
            else -> Text(tr(language, "Создаём QR-код…", "Creating QR code…"), color = NokiTextSecondary)
        }
    }
}

@Composable
private fun InviteCodeInputField(
    metrics: NokiAdaptiveMetrics,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val shape = NokiUiKitPolicy.fieldShape
    var textFieldValue by remember {
        mutableStateOf(
            TextFieldValue(
                text = value,
                selection = TextRange(value.length),
            ),
        )
    }

    LaunchedEffect(value) {
        if (textFieldValue.text != value) {
            textFieldValue = TextFieldValue(
                text = value,
                selection = TextRange(value.length),
            )
        }
    }

    BasicTextField(
        value = textFieldValue,
        enabled = enabled,
        onValueChange = { editedValue ->
            if (editedValue.text == textFieldValue.text) {
                textFieldValue = editedValue
                return@BasicTextField
            }

            val previousText = textFieldValue.text
            val formattedText = InviteCodeFormatter.format(editedValue.text)
            fun mapSelectionOffset(offset: Int): Int {
                val rawPrefix = editedValue.text.take(offset)
                var rawValidCharacterCount = 0
                var fifthValidCharacterIndex = -1
                rawPrefix.forEachIndexed { index, character ->
                    val isValidCharacter = character in 'A'..'Z' ||
                        character in 'a'..'z' ||
                        character in '0'..'9'
                    if (isValidCharacter) {
                        rawValidCharacterCount += 1
                        if (rawValidCharacterCount == 5) {
                            fifthValidCharacterIndex = index
                        }
                    }
                }
                val validCharacterCount = rawValidCharacterCount.coerceAtMost(10)
                val isAfterFormatHyphen = validCharacterCount > 5 ||
                    (
                        validCharacterCount == 5 &&
                            formattedText.length > 6 &&
                            fifthValidCharacterIndex < rawPrefix.lastIndex
                    )
                return (
                    validCharacterCount + if (isAfterFormatHyphen) 1 else 0
                ).coerceAtMost(formattedText.length)
            }

            textFieldValue = TextFieldValue(
                text = formattedText,
                selection = TextRange(
                    start = mapSelectionOffset(editedValue.selection.start),
                    end = mapSelectionOffset(editedValue.selection.end),
                ),
            )
            if (formattedText != previousText) {
                onValueChange(formattedText)
            }
        },
        modifier = modifier
            .height(metrics.dp(56f).coerceAtLeast(48.dp))
            .nokiPanelSurface(shape)
            .then(if (isTelevision) Modifier.nokiFocus(shape) else Modifier)
            .padding(horizontal = metrics.dp(19f)),
        singleLine = true,
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Text,
            capitalization = KeyboardCapitalization.Characters,
        ),
        cursorBrush = SolidColor(NokiAccentPrimary),
        textStyle = TextStyle(
            color = NokiTextPrimary,
            fontSize = metrics.sp(14f),
            lineHeight = metrics.sp(12f),
            fontFamily = ManropeFontFamily,
            fontWeight = FontWeight.Normal,
            letterSpacing = metrics.sp(0.14f),
            platformStyle = PlatformTextStyle(includeFontPadding = false),
        ),
        decorationBox = { innerTextField ->
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (textFieldValue.text.isEmpty()) {
                    Text(
                        text = placeholder,
                        color = NokiTextMuted,
                        fontSize = metrics.sp(14f),
                        lineHeight = metrics.sp(12f),
                        fontFamily = ManropeFontFamily,
                        fontWeight = FontWeight.Normal,
                        letterSpacing = metrics.sp(0.14f),
                        maxLines = 1,
                        overflow = TextOverflow.Clip,
                    )
                }
                innerTextField()
            }
        },
    )
}

@Composable
private fun InviteModeSelector(
    metrics: NokiAdaptiveMetrics,
    mode: InviteInputMode,
    enabled: Boolean,
    language: AppLanguage,
    liveGlassEnabled: Boolean,
    onModeChanged: (InviteInputMode) -> Unit,
) {
    GlassSegmentedControl(
        labelFontSize = metrics.sp(14f),
        labelLineHeight = metrics.sp(17f),
        capsulePadding = metrics.dp(5f),
        labels = listOf(
            tr(language, "Ввести код", "Enter code"),
            tr(language, "QR-код", "QR code"),
        ),
        selectedIndex = when (mode) {
            InviteInputMode.Code -> 0
            InviteInputMode.Qr -> 1
        },
        enabled = enabled,
        onSelectedIndexChanged = { index ->
            onModeChanged(
                when (index) {
                    0 -> InviteInputMode.Code
                    else -> InviteInputMode.Qr
                },
            )
        },
        modifier = Modifier.fillMaxWidth(),
        containerHeight = if (isTelevision) 54.dp else metrics.dp(60f),
        activeBlur = 0.dp,
        lensRefractionHeight = metrics.dp(24f),
        lensRefractionAmount = metrics.dp(24f),
        maxPressedScaleX = 1.1f,
        liveGlassEnabled = liveGlassEnabled,
        depthEffectEnabled = true,
    )
}
