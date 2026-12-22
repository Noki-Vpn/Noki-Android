package com.noki.vpn.ui

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Text
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.styropyr0.prismal.sources.PrismalGlassLayer
import com.noki.vpn.IncyDevicesUiState
import com.noki.vpn.data.AppLanguage
import com.noki.vpn.data.BackendIncyDevice
import java.util.concurrent.atomic.AtomicLong
import java.util.UUID

private const val INCY_CLIP_LABEL = "INCY"
private const val INCY_CLIP_OWNER_MARKER_KEY = "com.noki.vpn.INCY_CLIP_OWNER_MARKER"
internal const val INCY_CLIPBOARD_CLEAR_DELAY_MILLIS = 60_000L
private val incyClipboardGeneration = AtomicLong()

@Composable
internal fun IncyDevicesSection(
    state: IncyDevicesUiState,
    language: AppLanguage,
    scale: Float,
    backdrop: PrismalGlassLayer?,
    liveGlassEnabled: Boolean,
    onAddClick: () -> Unit,
    onDeviceClick: (String) -> Unit,
    onRetryClick: () -> Unit,
    showAddAction: Boolean = true,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(devicesDp(15f, scale)),
    ) {
        DevicesText(
            text = "INCY",
            fontSize = 14f,
            lineHeight = 18f,
            color = DevicesTextSecondary,
            scale = scale,
            modifier = Modifier.fillMaxWidth(),
        )
        if (showAddAction) IncyAddDeviceCard(
            language = language,
            scale = scale,
            backdrop = backdrop,
            liveGlassEnabled = liveGlassEnabled,
            onClick = onAddClick,
        )
        state.devices.forEach { device ->
            IncyDeviceRow(device, backdrop, liveGlassEnabled, scale) { onDeviceClick(device.id) }
        }
        if (state.isLoading && state.devices.isEmpty()) {
            DevicesText(
                text = tr(language, "Загрузка…", "Loading…"),
                fontSize = 11f,
                lineHeight = 13f,
                color = DevicesTextMuted,
                scale = scale,
                modifier = Modifier.fillMaxWidth(),
                textAlign = TextAlign.Center,
            )
        }
        if (!state.error.isNullOrBlank() && !state.isCreateDialogVisible && !state.isManageDialogVisible) {
            DevicesText(
                text = state.error,
                fontSize = 11f,
                lineHeight = 13f,
                color = DevicesError,
                scale = scale,
                modifier = Modifier.fillMaxWidth(),
            )
            AuthSecondaryButton(
                text = tr(language, "Повторить", "Retry"),
                enabled = !state.isLoading,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(devicesDp(42f, scale)),
                backdrop = backdrop,
                liveGlassEnabled = liveGlassEnabled,
                onClick = onRetryClick,
            )
        }
    }
}

@Composable
private fun IncyAddDeviceCard(
    language: AppLanguage,
    scale: Float,
    backdrop: PrismalGlassLayer?,
    liveGlassEnabled: Boolean,
    onClick: () -> Unit,
) {
    DeviceActionCardSurface(
        enabled = true,
        scale = scale,
        backdrop = backdrop,
        liveGlassEnabled = liveGlassEnabled,
        onClick = onClick,
    ) {
        DevicesText(
            tr(language, "Добавить устройство в сторонний клиент", "Add device to a third-party client"),
            16f, 20f, DevicesTextPrimary, scale, Modifier,
            maxLines = 2,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun IncyDeviceRow(
    device: BackendIncyDevice,
    backdrop: PrismalGlassLayer?,
    liveGlassEnabled: Boolean,
    scale: Float,
    onClick: () -> Unit,
) {
    val subtitle = device.deviceModel
        ?: device.deviceOs
        ?: if (device.status.equals("waiting", true)) "INCY · ожидает подключения" else "INCY"
    val shape = RoundedCornerShape(devicesDp(24f, scale))
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(devicesDp(72f, scale))
            .nokiGlassSurface(
                shape = shape,
                backdrop = backdrop,
                liveGlassEnabled = liveGlassEnabled,
                scale = scale,
                elevationDp = 8f,
                shadowAlpha = if (liveGlassEnabled) 0.05f else NokiUiKitPolicy.simpleSurfaceShadowAlpha,
                backdropShadowsEnabled = false,
                dropShadowRadiusDp = 4f,
                surfaceColor = NokiGlassTint,
            )
            .nokiClick(shape = shape, onClick = onClick)
            .padding(horizontal = devicesDp(20f, scale)),
        horizontalArrangement = Arrangement.spacedBy(devicesDp(15f, scale)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DeviceIconTile(platformHint = device.deviceOs ?: "INCY", scale = scale)
        DeviceInfo(
            title = device.name,
            subtitle = subtitle,
            titleFontSize = 16f,
            scale = scale,
            modifier = Modifier.weight(1f),
        )
        NokiChevron()
    }
}

@Composable
internal fun IncyDeviceDialogs(
    state: IncyDevicesUiState,
    language: AppLanguage,
    onNameChanged: (String) -> Unit,
    onMove: () -> Unit,
    onCreate: () -> Unit,
    onRename: () -> Unit,
    onReissue: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var selectedLinkIndex by remember(state.selectedDeviceId, state.v2raynSubscriptionUrl) {
        mutableIntStateOf(0)
    }
    val activeConnectionLink = when (selectedLinkIndex) {
        1 -> state.v2raynSubscriptionUrl?.value
        else -> state.importLink?.value
    }
    val enabled = !state.isLoading
    if (state.isCreateDialogVisible) {
        DevicesDialog(
            title = tr(language, "Новое устройство INCY", "New INCY device"),
            language = language, confirmText = tr(language, "Создать", "Create"),
            confirmEnabled = state.nameInput.isNotBlank(), isLoading = state.isLoading,
            error = state.error, onDismiss = onDismiss, onConfirm = onCreate,
        ) {
            DeviceNameField(language, state.nameInput, onNameChanged, enabled = enabled)
        }
    } else if (state.isManageDialogVisible) {
        val device = state.devices.firstOrNull { it.id == state.selectedDeviceId }
        var confirmingRemoval by remember(device?.id) { mutableStateOf(false) }
        if (confirmingRemoval && device != null && enabled) {
            ConfirmDeviceRemoval(device.name, language, onDismiss = { confirmingRemoval = false },
                onConfirm = { confirmingRemoval = false; onDelete() })
            return
        }
        val shape = NokiUiKitPolicy.actionShape
        NokiSheet(tr(language, "Устройство INCY", "INCY device"), language, onDismiss) {
            DeviceNameField(language, state.nameInput, onNameChanged, enabled = enabled, onSave = onRename)
            SettingsDialogButton(
                text = if (device?.trafficPool == "shared") tr(language, "В основные устройства", "Move to primary devices")
                    else tr(language, "В доп. устройства", "Move to additional devices"),
                scale = 1f, isDanger = false, enabled = enabled && device != null,
                modifier = Modifier.fillMaxWidth(), shape = shape, onClick = onMove,
            )
            if (state.v2raynSubscriptionUrl != null) {
                GlassSegmentedControl(
                    labels = listOf("INCY", "v2rayN"), selectedIndex = selectedLinkIndex,
                    onSelectedIndexChanged = { selectedLinkIndex = it }, modifier = Modifier.fillMaxWidth(),
                    enabled = enabled, containerHeight = 48.dp, capsulePadding = 4.dp, cornerRadius = 16.dp,
                    accented = true, liveGlassEnabled = false,
                    labelFontSize = 14.sp, labelLineHeight = 19.sp,
                )
            }
            activeConnectionLink?.let { link ->
                val label = if (selectedLinkIndex == 1) tr(language, "Ссылка подписки v2rayN", "v2rayN subscription link")
                    else tr(language, "Ссылка подключения INCY", "INCY connection link")
                Text(label, Modifier.fillMaxWidth(), color = NokiTextPrimary, fontSize = 15.sp,
                    textAlign = TextAlign.Center)
                DeviceQrCode(link, label, language)
            }
            state.error?.takeIf { it.isNotBlank() }?.let { Text(it, color = DevicesError, fontSize = 13.sp) }
            NokiActionButton(
                text = tr(language, "Копировать", "Copy"), enabled = enabled && activeConnectionLink != null,
                onClick = { activeConnectionLink?.let { copyIncy(context, it) } },
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                SettingsDialogButton(tr(language, "Перевыпустить", "Reissue"), 1f, isDanger = false,
                    modifier = Modifier.weight(1f), enabled = enabled, shape = shape, onClick = onReissue)
                SettingsDialogButton(tr(language, "Удалить", "Delete"), 1f, isDanger = true,
                    modifier = Modifier.weight(1f), enabled = enabled && device != null, shape = shape,
                    onClick = { confirmingRemoval = true })
            }
        }
    }
}

private fun copyIncy(context: Context, link: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    val clip = ClipData.newPlainText(INCY_CLIP_LABEL, link)
    val ownerMarker = UUID.randomUUID().toString()
    clip.description.extras = PersistableBundle().apply {
        putString(INCY_CLIP_OWNER_MARKER_KEY, ownerMarker)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
    }
    clipboard.setPrimaryClip(clip)

    val generation = incyClipboardGeneration.incrementAndGet()
    scheduleIncyClipboardCleanup(
        context = context,
        clipboard = clipboard,
        expectedLink = link,
        expectedOwnerMarker = ownerMarker,
        generation = generation,
    )
}

internal fun shouldClearIncyClipboard(
    expectedLink: String,
    expectedOwnerMarker: String,
    itemCount: Int,
    label: CharSequence?,
    text: CharSequence?,
    ownerMarker: String?,
): Boolean =
    itemCount == 1 &&
        label?.toString() == INCY_CLIP_LABEL &&
        text?.toString() == expectedLink &&
        ownerMarker == expectedOwnerMarker

private fun scheduleIncyClipboardCleanup(
    context: Context,
    clipboard: ClipboardManager,
    expectedLink: String,
    expectedOwnerMarker: String,
    generation: Long,
) {
    val lifecycle = context.findComponentActivity()?.lifecycle
    var expired = false
    val observer = object : DefaultLifecycleObserver {
        override fun onResume(owner: LifecycleOwner) {
            if (expired && tryClearIncyClipboard(
                    clipboard = clipboard,
                    expectedLink = expectedLink,
                    expectedOwnerMarker = expectedOwnerMarker,
                    generation = generation,
                    clipboardReadIsReliable = true,
                )
            ) {
                owner.lifecycle.removeObserver(this)
            }
        }

        override fun onDestroy(owner: LifecycleOwner) {
            owner.lifecycle.removeObserver(this)
        }
    }
    lifecycle?.addObserver(observer)

    Handler(Looper.getMainLooper()).postDelayed({
        expired = true
        val clipboardReadIsReliable = lifecycle
            ?.currentState
            ?.isAtLeast(Lifecycle.State.RESUMED) == true
        if (tryClearIncyClipboard(
                clipboard = clipboard,
                expectedLink = expectedLink,
                expectedOwnerMarker = expectedOwnerMarker,
                generation = generation,
                clipboardReadIsReliable = clipboardReadIsReliable,
            )
        ) {
            lifecycle?.removeObserver(observer)
        }
    }, INCY_CLIPBOARD_CLEAR_DELAY_MILLIS)
}

private fun tryClearIncyClipboard(
    clipboard: ClipboardManager,
    expectedLink: String,
    expectedOwnerMarker: String,
    generation: Long,
    clipboardReadIsReliable: Boolean,
): Boolean {
    if (incyClipboardGeneration.get() != generation) return true
    val current = runCatching { clipboard.primaryClip }.getOrNull()
        ?: return clipboardReadIsReliable
    if (!shouldClearIncyClipboard(
            expectedLink = expectedLink,
            expectedOwnerMarker = expectedOwnerMarker,
            itemCount = current.itemCount,
            label = current.description.label,
            text = current.takeIf { it.itemCount == 1 }?.getItemAt(0)?.text,
            ownerMarker = current.description.extras?.getString(INCY_CLIP_OWNER_MARKER_KEY),
        )
    ) {
        return true
    }
    val cleared = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            clipboard.clearPrimaryClip()
        } else {
            clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
        }
    }.isSuccess
    if (cleared) incyClipboardGeneration.incrementAndGet()
    return cleared
}

private tailrec fun Context.findComponentActivity(): ComponentActivity? = when (this) {
    is ComponentActivity -> this
    is ContextWrapper -> baseContext.findComponentActivity()
    else -> null
}
