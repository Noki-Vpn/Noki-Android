package com.noki.vpn.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.noki.vpn.AppUiState
import com.noki.vpn.data.AppLanguage
import com.noki.vpn.data.GlassMode
import com.noki.vpn.vpn.VpnNotificationContract
import com.styropyr0.prismal.sources.PrismalGlassLayer
import com.styropyr0.prismal.sources.prismalGlassLayer

internal class BackgroundEasterEggTaps {
    private var count = 0
    private var startedAt = 0L
    fun tap(now: Long): Boolean {
        if (count == 0 || now < startedAt || now - startedAt > 5_000) {
            startedAt = now
            count = 0
        }
        count++
        return (count == 10).also { if (it) count = 0 }
    }
}

@Composable
fun PersonalizationScreen(
    state: AppUiState,
    onLanguageChanged: (AppLanguage) -> Unit,
    onGlassModeChanged: (GlassMode) -> Unit,
    onVpnStatusNotificationChanged: (Boolean) -> Unit,
    onPickAvatarClicked: () -> Unit,
    onDeleteAvatarClicked: () -> Unit,
    onAvatarEditDenied: () -> Unit,
    sharedBackdrop: PrismalGlassLayer,
    liveGlassEnabled: Boolean = true,
    showBackground: Boolean = true,
    onCustomBackgroundRequested: () -> Unit = {},
) {
    val context = LocalContext.current
    val backgroundTaps = remember { BackgroundEasterEggTaps() }
    val onNotificationChanged by rememberUpdatedState(onVpnStatusNotificationChanged)
    LifecycleResumeEffect(context) {
        onNotificationChanged(VpnNotificationContract.isVisible(context))
        onPauseOrDispose { }
    }
    var avatarMenuExpanded by rememberSaveable { mutableStateOf(false) }
    var deleteAvatarConfirmVisible by rememberSaveable { mutableStateOf(false) }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val backdrop = sharedBackdrop.takeIf { liveGlassEnabled }
        val metrics = primaryMetrics(maxWidth)
        val language = state.personalizationSettings.language
        val preparedProfile = state.settingsPreparedState
        val avatarEditingEnabled = !preparedProfile.isInvitedDevice
        val tv = isTelevision
        val wide = useTwoPaneMenu(maxWidth, maxHeight)
        val compact = !wide && maxHeight < 660.dp

        Box(Modifier.fillMaxSize()) {
            if (showBackground) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .then(if (backdrop != null) Modifier.prismalGlassLayer(backdrop) else Modifier),
                ) {
                    HomeBackground(liveGlassEnabled = liveGlassEnabled)
                }
            }

            @Composable fun Header() {
                NokiHeader(tr(language, "Персонализация", "Personalization"),
                    titleModifier = Modifier.nokiFocus().clickable(
                        interactionSource = remember { MutableInteractionSource() }, indication = null,
                    ) {
                        if (backgroundTaps.tap(android.os.SystemClock.uptimeMillis())) onCustomBackgroundRequested()
                    },
                )
            }

            @Composable fun AvatarHeader() {
                if (!tv) {
                    Header()
                    Spacer(Modifier.height(if (compact) 12.dp else 38.dp))
                }
                PersonalizationAvatarBlock(
                    avatarUri = preparedProfile.avatarUri,
                    size = if (compact) 96.dp else metrics.dp(PersonalizationAvatarLayoutPolicy.avatarSizeDp).coerceIn(108.dp, 144.dp),
                    language = language,
                    isUploadingAvatar = state.isUploadingAvatar,
                    liveGlassEnabled = liveGlassEnabled,
                    avatarEditingEnabled = avatarEditingEnabled,
                    onClick = {
                        if (avatarEditingEnabled) avatarMenuExpanded = true else onAvatarEditDenied()
                    },
                )
            }

            @Composable fun Preferences() {
                PersonalizationPreferences(
                    language = language,
                    glassMode = state.personalizationSettings.glassMode,
                    backdrop = backdrop,
                    onLanguageChanged = onLanguageChanged,
                    onOpenNotifications = {
                        VpnNotificationContract.ensureChannel(context)
                        context.startActivity(VpnNotificationContract.settingsIntent(context))
                    },
                    onGlassModeChanged = onGlassModeChanged,
                )
            }

            val layout = Modifier.align(Alignment.TopCenter).statusBarsPadding()
                .verticalScroll(rememberScrollState()).navigationBarsPadding()
                .padding(top = 8.dp, bottom = metrics.bottomNavigationSpace + 20.dp)
            if (tv) {
                Column(layout.fillMaxWidth()) {
                    Header()
                    Spacer(Modifier.height(18.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(28.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(.76f), horizontalAlignment = Alignment.CenterHorizontally) { AvatarHeader() }
                        Column(Modifier.weight(1f)) { Preferences() }
                    }
                }
            } else if (wide) {
                Row(layout.widthIn(max = 1024.dp).fillMaxWidth(.90f),
                    horizontalArrangement = Arrangement.spacedBy(28.dp)) {
                    Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                        AvatarHeader()
                    }
                    Column(Modifier.weight(1.16f)) { Preferences() }
                }
            } else {
                Column(layout.width(metrics.contentWidth), horizontalAlignment = Alignment.CenterHorizontally) {
                    AvatarHeader()
                    Spacer(Modifier.height(if (compact) 20.dp else PersonalizationAvatarLayoutPolicy.avatarToSettingsGapDp.dp))
                    Preferences()
                }
            }
        }

        if (avatarMenuExpanded) {
            NokiSheet(tr(language, "Изменить аватарку", "Change avatar"), language, { avatarMenuExpanded = false }) {
                PersonalizationAvatarMenu(
                    language, enabled = !state.isUploadingAvatar,
                    onPickAvatarClicked = {
                        avatarMenuExpanded = false
                        onPickAvatarClicked()
                    },
                    onDeleteAvatarClicked = {
                        avatarMenuExpanded = false
                        deleteAvatarConfirmVisible = true
                    },
                )
            }
        }
        if (deleteAvatarConfirmVisible) {
            SettingsConfirmDialog(
                title = tr(language, "Удалить аватарку?", "Delete avatar?"),
                message = tr(
                    language,
                    "Аватарка будет удалена из профиля на всех устройствах.",
                    "The avatar will be removed from the profile on all devices.",
                ),
                dismissText = tr(language, "Отмена", "Cancel"),
                confirmText = tr(language, "Удалить", "Delete"),
                confirmIsDanger = true,
                onDismiss = { deleteAvatarConfirmVisible = false },
                onConfirm = {
                    deleteAvatarConfirmVisible = false
                    onDeleteAvatarClicked()
                },
            )
        }
    }
}
