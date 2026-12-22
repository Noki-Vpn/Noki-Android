package com.noki.vpn.ui

import com.noki.vpn.AuthStep
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noki.vpn.R
import com.noki.vpn.data.AppLanguage
import com.noki.vpn.vpn.VpnRuntimeMode
import com.styropyr0.prismal.sources.PrismalGlassLayer
import com.styropyr0.prismal.sources.rememberPrismalGlassLayer

internal fun welcomeInlineMessageForDisplay(
    inlineMessage: String?,
    vpnRuntimeMode: VpnRuntimeMode,
): String? {
    return inlineMessage.takeUnless { vpnRuntimeMode == VpnRuntimeMode.AUTH_TEMP }
}

@Composable
internal fun AuthLogo(width: Dp) {
    FigmaSvgAsset(R.raw.noki_logo, 197, 76, Modifier.size(width, width * (76f / 197f)))
}

// The original sign-in and registration artwork uses a 370 dp column. Measure the
// column against the safe viewport, then compress whitespace before allowing scroll.
@Composable
internal fun AuthEntryColumn(
    step: AuthStep,
    topAction: (@Composable (NokiAdaptiveMetrics) -> Unit)? = null,
    content: @Composable ColumnScope.(NokiAdaptiveMetrics) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))) {
        if (isTelevision) {
            val grid = nokiAdaptiveMetrics(maxWidth / 2, sidePadding = 0.dp, maxContentWidth = 394.dp)
            val actions = remember { FocusRequester() }
            Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { AuthLogo(184.dp) }
                Box(Modifier.weight(1f).fillMaxHeight().imePadding(), contentAlignment = Alignment.Center) {
                    Column(Modifier.width(grid.contentWidth).verticalScroll(rememberScrollState())
                        .padding(vertical = 12.dp).focusRequester(actions).focusGroup(),
                        horizontalAlignment = Alignment.CenterHorizontally) { content(grid) }
                }
            }
            if (topAction != null) {
                Box(Modifier.align(Alignment.TopStart).padding(12.dp)) { topAction(grid) }
                LaunchedEffect(actions) { actions.requestFocus() }
            }
            return@BoxWithConstraints
        }
        val metrics = nokiAdaptiveMetrics(maxWidth)
        val safe = WindowInsets.safeDrawing.asPaddingValues()
        val top = safe.calculateTopPadding()
        val bottom = safe.calculateBottomPadding()
        val available = (maxHeight - top - bottom).coerceAtLeast(0.dp)
        val welcome = step == AuthStep.WELCOME
        val designHeight = metrics.dp(when (step) {
            AuthStep.WELCOME -> 448f
            AuthStep.EMAIL_LOGIN -> 459f
            AuthStep.REGISTRATION_PROFILE -> 380f
            AuthStep.REGISTRATION_PASSWORD -> 424f
            else -> 385f
        })
        val compact = available < designHeight + 16.dp
        val origin = if (compact) 8.dp else {
            val center = (maxHeight - designHeight) / 2 - top
            center.coerceIn(8.dp, available - designHeight - 8.dp)
        }
        Column(
            Modifier.align(Alignment.TopCenter).width(metrics.contentWidth).fillMaxHeight()
                .padding(top = top, bottom = bottom).verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (topAction != null) {
                val supportTop = if (compact) 4.dp else (metrics.dp(68f) - top).coerceAtLeast(4.dp)
                Spacer(Modifier.height(supportTop))
                Box(Modifier.align(Alignment.End).offset(x = metrics.dp(5f))) { topAction(metrics) }
                Spacer(Modifier.height((origin - supportTop - metrics.dp(46f)).coerceAtLeast(12.dp)))
            } else {
                Spacer(Modifier.height(origin))
            }
            val markHeight = if (compact) 42.dp else metrics.dp(if (welcome) 89f else 78f)
            Image(painterResource(R.drawable.login_logo_mark_vector), null,
                Modifier.size(markHeight * (78f / 89f), markHeight), contentScale = ContentScale.Fit)
            val gap = when (step) {
                AuthStep.WELCOME -> 70f
                AuthStep.EMAIL_LOGIN -> 60f
                AuthStep.REGISTRATION_PASSWORD -> 41f
                else -> 63f
            }
            Spacer(Modifier.height(if (compact) 12.dp else metrics.dp(gap)))
            content(metrics)
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
internal fun AuthEntryActions(
    metrics: NokiAdaptiveMetrics, submit: String, back: String, loading: Boolean,
    liveGlassEnabled: Boolean, onSubmit: () -> Unit, onBack: () -> Unit,
) {
    val backdrop = LocalNokiBackdrop.current
    AuthPrimaryButton(submit, loading, Modifier.fillMaxWidth().height(metrics.dp(56f)),
        shape = RoundedCornerShape(metrics.dp(20f)), backdrop = backdrop,
        liveGlassEnabled = liveGlassEnabled, onClick = onSubmit)
    Spacer(Modifier.height(metrics.dp(14f)))
    AuthSecondaryButton(back, Modifier.fillMaxWidth().height(metrics.dp(42f)),
        shape = RoundedCornerShape(metrics.dp(16f)), backdrop = backdrop,
        liveGlassEnabled = liveGlassEnabled, onClick = onBack)
}

@Composable
internal fun AuthCodeLink(language: AppLanguage, modifier: Modifier, onClick: () -> Unit) {
    val link = if (isTelevision) modifier else modifier.fillMaxWidth()
    Box(link.nokiClick(onClick = onClick).padding(horizontal = 16.dp), contentAlignment = Alignment.Center) {
        Text(tr(language, "Войти по QR-коду или приглашению", "Sign in by QR or invite code"), color = NokiTextSecondary,
            fontSize = authSp(14f), lineHeight = authSp(14f), textDecoration = TextDecoration.Underline)
    }
}

@Composable
internal fun Modifier.authField(): Modifier {
    val config = LocalConfiguration.current
    val height = if (config.isNokiTv || config.screenHeightDp < 660) 50.dp else
        primaryMetrics(config.screenWidthDp.dp).dp(56f).coerceIn(50.dp, 72.dp)
    return fillMaxWidth().height(height)
}

@Composable
internal fun AuthForm(
    title: String, language: AppLanguage, liveGlassEnabled: Boolean, back: () -> Unit,
    step: Int = 0, count: Int = 0, backLabel: String? = null,
    content: @Composable ColumnScope.(PrismalGlassLayer) -> Unit,
) {
    val backdrop = LocalNokiBackdrop.current ?: rememberPrismalGlassLayer()
    // Measure against the space above the IME. Keep Back and progress in place
    // and let only the form scroll on short or landscape displays.
    BoxWithConstraints(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
        val metrics = primaryMetrics(maxWidth)
        val compact = maxHeight < 600.dp
        Column(
            Modifier.align(Alignment.TopCenter).width(metrics.contentWidth).fillMaxHeight()
                .padding(vertical = if (compact) 4.dp else 12.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.heightIn(min = 48.dp).widthIn(min = 48.dp).nokiClick(onClick = back)
                    .padding(horizontal = if (isTelevision) 12.dp else 0.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.AutoMirrored.Rounded.KeyboardArrowLeft, tr(language, "Назад", "Back"),
                        tint = NokiTextSecondary, modifier = Modifier.size(24.dp))
                    if (backLabel != null) Text(backLabel, color = NokiTextSecondary, fontSize = 14.sp)
                }
                Spacer(Modifier.weight(1f))
                if (count > 0) {
                    Text(tr(language, "Шаг $step из $count", "Step $step of $count"), color = NokiTextSecondary, fontSize = 12.sp)
                    Spacer(Modifier.width(10.dp))
                    repeat(count) { index ->
                        Box(Modifier.padding(start = 4.dp).size(14.dp, 4.dp)
                            .background(if (index < step) NokiAccentPrimary else NokiStroke, RoundedCornerShape(50)))
                    }
                }
            }
            BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
                val formHeight = maxHeight
                Column(
                    Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = formHeight),
                    verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 10.dp),
                ) {
                    if (formHeight >= 320.dp && !isTelevision) {
                        Spacer(Modifier.height(if (compact) 2.dp else 40.dp))
                        Box(Modifier.align(Alignment.CenterHorizontally)) { AuthLogo(if (compact) 78.dp else 104.dp) }
                        if (!compact) Spacer(Modifier.height(32.dp))
                    }
                    Text(title, fontSize = 24.sp, lineHeight = 32.sp, fontWeight = FontWeight.Medium, color = NokiTextPrimary)
                    content(backdrop)
                }
            }
        }
    }
}
