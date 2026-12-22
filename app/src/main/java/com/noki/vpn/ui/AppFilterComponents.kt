package com.noki.vpn.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Search
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import com.styropyr0.prismal.sources.PrismalGlassLayer
import com.noki.vpn.data.AppInfo

@Composable
internal fun AppSearchField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    backdrop: PrismalGlassLayer?,
    liveGlassEnabled: Boolean,
) {
    val metrics = nokiAdaptiveMetrics(LocalConfiguration.current.screenWidthDp.dp)
    val shape = NokiUiKitPolicy.fieldShape
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp)
            .nokiPanelSurface(shape, backdrop.takeIf { liveGlassEnabled })
            .padding(start = metrics.dp(17f), end = metrics.dp(14f)),
        singleLine = true,
        cursorBrush = SolidColor(AppFilterAccentPrimary),
        textStyle = TextStyle(
            color = AppFilterTextPrimary,
            fontSize = 15.sp,
            lineHeight = 20.sp,
            fontFamily = ManropeFontFamily,
            fontWeight = FontWeight.Normal,
            platformStyle = PlatformTextStyle(includeFontPadding = false),
        ),
        decorationBox = { innerTextField ->
            Row(
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(metrics.dp(8f)),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Search,
                    contentDescription = null,
                    tint = NokiTextMuted,
                    modifier = Modifier.size(metrics.dp(16f)),
                )
                Box(
                    modifier = Modifier.weight(1f),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (value.isBlank()) {
                        AppFilterText(
                            text = placeholder,
                            fontSize = 15f,
                            lineHeight = 20f,
                            color = NokiTextMuted,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    innerTextField()
                }
            }
        },
    )
}

@Composable
internal fun AppFilterRow(
    app: AppInfo,
    selected: Boolean,
    onClick: () -> Unit,
) {
    NokiChoiceRow(app.appName, selected, onClick, modifier = Modifier.heightIn(min = 60.dp),
        multiple = true, leading = { AppIcon(packageName = app.packageName, appName = app.appName) })
}

@Composable
internal fun AppIcon(
    packageName: String,
    appName: String,
) {
    val metrics = nokiAdaptiveMetrics(LocalConfiguration.current.screenWidthDp.dp)
    val context = LocalContext.current
    val density = LocalDensity.current
    val iconSize = metrics.dp(36f)
    val iconSizePx = with(density) { iconSize.roundToPx() }
    val icon = remember(packageName, iconSizePx) {
        runCatching {
            context.packageManager
                .getApplicationIcon(packageName)
                .toBitmap(width = iconSizePx, height = iconSizePx)
                .asImageBitmap()
        }.getOrNull()
    }
    val shape = RoundedCornerShape(metrics.dp(12f))
    Box(
        modifier = Modifier
            .size(iconSize)
            .clip(shape)
            .background(NokiGlassTint),
        contentAlignment = Alignment.Center,
    ) {
        if (icon != null) {
            Image(
                bitmap = icon,
                contentDescription = appName,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Fit,
            )
        } else {
            AppFilterText(
                text = appName.firstOrNull()?.uppercaseChar()?.toString().orEmpty(),
                fontSize = 16f,
                lineHeight = 19.2f,
                color = AppFilterTextPrimary,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier,
            )
        }
    }
}

@Composable
internal fun AppSystemAppsToggle(
    checked: Boolean,
    language: com.noki.vpn.data.AppLanguage,
    backdrop: PrismalGlassLayer?,
    liveGlassEnabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val metrics = nokiAdaptiveMetrics(LocalConfiguration.current.screenWidthDp.dp)
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppFilterText(
            text = tr(language, "Скрывать системные приложения", "Hide system apps"),
            fontSize = 14f,
            lineHeight = 18f,
            color = AppFilterTextPrimary,
            maxLines = 1,
            modifier = Modifier
                .weight(1f)
                .padding(end = metrics.dp(12f)),
        )
        NokiLiquidToggle(
            sizeFactor = 1f,
            selected = checked,
            onSelectedChange = onCheckedChange,
            backdrop = backdrop,
            liveGlassEnabled = liveGlassEnabled,
        )
    }
}

@Composable
internal fun AppFilterEmptyState(
    text: String,
) {
    val metrics = nokiAdaptiveMetrics(LocalConfiguration.current.screenWidthDp.dp)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(metrics.dp(52f)),
        contentAlignment = Alignment.Center,
    ) {
        AppFilterText(
            text = text,
            fontSize = 13f,
            lineHeight = 15.6f,
            color = AppFilterTextSecondary,
            modifier = Modifier,
        )
    }
}

@Composable
internal fun AppFilterText(
    text: String,
    fontSize: Float,
    lineHeight: Float,
    color: Color,
    modifier: Modifier,
    fontWeight: FontWeight = FontWeight.Normal,
    maxLines: Int = 1,
    textAlign: TextAlign = TextAlign.Start,
) {
    val configuration = LocalConfiguration.current
    val density = LocalDensity.current
    val contentScale = nokiAdaptiveMetrics(configuration.screenWidthDp.dp).contentScale
    Text(
        text = text,
        color = color,
        fontFamily = ManropeFontFamily,
        fontWeight = fontWeight,
        fontSize = (fontSize * contentScale / density.fontScale).sp,
        lineHeight = (lineHeight * contentScale / density.fontScale).sp,
        textAlign = textAlign,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
        style = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = false)),
        modifier = modifier,
    )
}
