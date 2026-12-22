package com.noki.vpn.ui

import androidx.compose.foundation.clickable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.ui.unit.sp
import com.noki.vpn.BuildConfig
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.styropyr0.prismal.sources.PrismalGlassLayer

@Composable
internal fun SecurityAndroidVersionBlock(
    updateState: com.noki.vpn.AndroidUpdateUiState,
    language: com.noki.vpn.data.AppLanguage,
    backdrop: PrismalGlassLayer?,
    liveGlassEnabled: Boolean,
    modifier: Modifier,
    required: Boolean = false,
    onClick: () -> Unit,
) {
    val metrics = nokiAdaptiveMetrics(LocalConfiguration.current.screenWidthDp.dp)
    val update = updateState.update
    val isBusy = updateState.isChecking || updateState.isDownloading
    val currentVersion = updateState.currentVersionName.ifBlank { BuildConfig.VERSION_NAME }
    if (!required && !isBusy && update == null && updateState.error.isNullOrBlank()) {
        Row(modifier.heightIn(min = 40.dp).padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Noki $currentVersion", Modifier.weight(1f), color = NokiTextSecondary, fontSize = 14.sp)
            Text(tr(language, "Актуальная версия", "Up to date"), color = NokiAccentPrimary, fontSize = 13.sp)
        }
        return
    }
    val title = when {
        required -> tr(language, "Необходимо обновить приложение", "App update required")
        updateState.isDownloading -> tr(language, "Скачивание обновления", "Downloading update")
        updateState.isChecking -> tr(language, "Проверка обновлений", "Checking for updates")
        update != null -> tr(language, "Обновить приложение", "Update app")
        else -> tr(language, "Не удалось проверить обновления", "Couldn’t check for updates")
    }
    val subtitle = securityAndroidUpdateSubtitle(
        language = language,
        currentVersion = currentVersion,
        updateVersion = update?.versionName,
        error = updateState.error,
    )
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(metrics.dp(10f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = metrics.dp(48f))
                .padding(horizontal = if (required) 0.dp else metrics.dp(8f)),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = if (required) 0.dp else metrics.dp(12f)),
                verticalArrangement = Arrangement.spacedBy(metrics.dp(5f)),
            ) {
                SecurityText(
                    text = title,
                    fontSize = if (required) 16f else 18f,
                    lineHeight = if (required) 19.2f else 21.6f,
                    letterSpacing = 0f,
                    fontWeight = FontWeight.Normal,
                    maxLines = if (required) Int.MAX_VALUE else 1,
                    modifier = Modifier.fillMaxWidth(),
                )
                SecurityText(
                    text = subtitle,
                    color = NokiTextSecondary,
                    fontSize = 11.5f,
                    lineHeight = 13.8f,
                    letterSpacing = 0f,
                    fontWeight = FontWeight.Normal,
                    maxLines = 2,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (isBusy && update == null && !required) {
                CircularProgressIndicator(
                    modifier = Modifier.size(metrics.dp(24f)),
                    color = SecurityAccent,
                    strokeWidth = metrics.dp(2f),
                    trackColor = SecurityStroke.copy(alpha = 0.42f),
                )
            }
        }
        if (update != null || required) {
            val actionText = when {
                updateState.isReadyToInstall ->
                    tr(language, "Установить обновление", "Install update")
                required -> tr(language, "Обновить", "Update")
                updateState.isDownloading ->
                    tr(language, "Скачивание", "Downloading")
                else -> tr(language, "Обновить приложение", "Update app")
            }
            if (required) AuthPrimaryButton(
                text = actionText,
                loading = isBusy,
                modifier = Modifier.fillMaxWidth().height(metrics.dp(52f)).semantics {
                    role = Role.Button
                    if (isBusy) contentDescription = if (updateState.isDownloading)
                        tr(language, "Скачивание обновления", "Downloading update")
                    else tr(language, "Проверка обновлений", "Checking for updates")
                },
                useCommonButtonTextStyle = false,
                onClick = onClick,
            ) else SecurityGlassActionButton(
                text = actionText,
                enabled = !isBusy,
                showProgress = updateState.isDownloading,
                backdrop = backdrop,
                liveGlassEnabled = liveGlassEnabled,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(metrics.dp(60f)),
                onClick = onClick,
            )
        }
    }
}

internal fun securityAndroidUpdateSubtitle(
    language: com.noki.vpn.data.AppLanguage,
    currentVersion: String,
    updateVersion: String?,
    error: String?,
): String {
    val prefix = tr(language, "Текущая версия", "Current version") + " $currentVersion"
    return when {
        error != null -> "$prefix · $error"
        updateVersion != null -> "$prefix → $updateVersion"
        else -> prefix
    }
}

@Composable
internal fun SecurityTermsIcon(modifier: Modifier = Modifier) {
    val documentPath = remember { PathParser().parsePathString(SecurityTermsDocumentPath).toPath() }
    val checkPath = remember { PathParser().parsePathString(SecurityTermsCheckPath).toPath() }
    Canvas(modifier = modifier) {
        scale(
            scaleX = size.width / 25f,
            scaleY = size.height / 25f,
            pivot = Offset.Zero,
        ) {
            drawPath(path = documentPath, color = SecurityTextPrimary)
            drawPath(path = checkPath, color = SecurityTextPrimary)
        }
    }
}

@Composable
internal fun SecurityPasswordIcon(modifier: Modifier = Modifier) {
    val lockPath = remember { PathParser().parsePathString(SecurityPasswordLockPath).toPath() }
    Canvas(modifier = modifier) {
        scale(
            scaleX = size.width / 896f,
            scaleY = size.height / 896f,
            pivot = Offset.Zero,
        ) {
            translate(left = -64f, top = -64f) {
                drawPath(path = lockPath, color = SecurityTextPrimary)
            }
        }
    }
}

@Composable
internal fun SecurityRowIcon(content: @Composable () -> Unit) {
    Box(Modifier.size(38.dp).background(Color.White.copy(alpha = .08f), RoundedCornerShape(13.dp)),
        contentAlignment = Alignment.Center) { content() }
}

@Composable
internal fun SecurityGlassActionButton(
    text: String,
    enabled: Boolean,
    backdrop: PrismalGlassLayer?,
    liveGlassEnabled: Boolean,
    modifier: Modifier,
    showProgress: Boolean = false,
    onClick: () -> Unit,
) {
    val metrics = nokiAdaptiveMetrics(LocalConfiguration.current.screenWidthDp.dp)
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed && enabled) 0.985f else 1f,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = 520f),
        label = "SecurityGlassActionButtonScale",
    )
    val shape = RoundedCornerShape(metrics.dp(24f))
    Box(
        modifier = modifier
            .graphicsLayer {
                alpha = if (enabled || showProgress) 1f else 0.44f
            }
            .nokiSettingsActionGlassSurface(
                shape = shape, backdrop = backdrop, liveGlassEnabled = liveGlassEnabled,
                surfaceColor = NokiAccentPrimary,
                layerBlock = {
                    scaleX = pressScale
                    scaleY = pressScale
                },
            )
            .clip(shape).nokiFocus(shape).clickable(
                enabled = enabled, interactionSource = interactionSource, indication = null, onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = metrics.dp(20f)),
            horizontalArrangement = Arrangement.spacedBy(metrics.dp(10f)),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (showProgress) {
                CircularProgressIndicator(
                    modifier = Modifier.size(metrics.dp(18f)),
                    color = NokiOnAccent,
                    strokeWidth = metrics.dp(2f),
                    trackColor = SecurityStroke.copy(alpha = 0.42f),
                )
            }
            SecurityText(
                text = text,
                color = NokiOnAccent,
                fontSize = 16f,
                lineHeight = 19.2f,
                letterSpacing = 0f,
                fontWeight = FontWeight.Normal,
                textAlign = TextAlign.Start,
                maxLines = 1,
                modifier = Modifier.weight(1f),
            )
        }
    }
}
