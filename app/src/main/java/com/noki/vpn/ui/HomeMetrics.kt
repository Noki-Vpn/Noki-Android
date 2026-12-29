package com.noki.vpn.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.noki.vpn.R
import com.noki.vpn.data.AppLanguage
import com.noki.vpn.data.DeviceTrafficMonitor
import com.noki.vpn.data.VpnConnectionState
import com.noki.vpn.observedVpnState
import com.styropyr0.prismal.sources.PrismalGlassLayer
import java.util.Locale
import kotlinx.coroutines.delay

@Composable
internal fun HomeMetricsPanel(
    modifier: Modifier,
    scale: Float,
    language: AppLanguage,
    metrics: HomeMetricsSnapshot,
) {
    val speedUnit = tr(language, "МБ/с", "MB/s")
    val amount = com.noki.vpn.data.TrafficFormat.bytes(metrics.sessionBytes ?: 0L, language)
    val unitColor = Color(0xFFBDCCC3)
    val tv = isTelevision
    @Composable
    fun RowScope.Reading(label: String, raw: String?, unit: String) {
        val value = raw?.let { if (language == AppLanguage.RU) it.replace('.', ',') else it } ?: "—"
        Column(Modifier.weight(1f), horizontalAlignment = if (tv) Alignment.Start else Alignment.CenterHorizontally) {
            Text(label, color = unitColor, fontSize = if (tv) 13.sp else designSp(10f, scale), maxLines = 1)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(value, fontFamily = FontFamily.SansSerif, color = HomeTextPrimary,
                    fontSize = if (tv) (if (value.length > 4) 15.sp else 19.sp) else designSp(if (value.length > 5) 14f else 17f, scale),
                    modifier = Modifier.alignByBaseline(), maxLines = 1)
                Text(unit, color = unitColor, fontSize = if (tv) 13.sp else designSp(10f, scale),
                    modifier = Modifier.padding(start = designDp(4f, scale)).alignByBaseline(), maxLines = 1)
            }
        }
    }
    @Composable fun RowScope.Speeds() {
        Reading(tr(language, "Загрузка", "Download"), metrics.download, speedUnit)
        Reading(tr(language, "Отдача", "Upload"), metrics.upload, speedUnit)
    }
    @Composable fun RowScope.Session() {
        Reading(tr(language, "Задержка", "Latency"), metrics.latency, tr(language, "мс", "ms"))
        Reading(tr(language, "За сессию", "Session"), amount.value.takeIf { metrics.sessionBytes != null }, amount.unit)
    }
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Speeds()
        Session()
    }
}

@Composable
internal fun TvConnectionStatus(status: String, statusColor: Color, time: String?) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(10.dp).background(statusColor, RoundedCornerShape(50)))
        Text(status, Modifier.weight(1f), fontSize = 30.sp, lineHeight = 42.sp, color = HomeTextPrimary,
            fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (time != null) Text(time, color = HomeTextSecondary, fontSize = 21.sp)
    }
}

@Composable
internal fun HomePowerButton(
    modifier: Modifier,
    scale: Float,
    connectionState: VpnConnectionState,
    language: AppLanguage,
    tunPresent: Boolean = connectionState == VpnConnectionState.CONNECTED,
    onClick: () -> Unit,
) {
    val label = when {
        connectionState == VpnConnectionState.CONNECTING -> tr(language, "Отменить подключение", "Cancel connection")
        tunPresent || connectionState == VpnConnectionState.CONNECTED -> tr(language, "Отключить VPN", "Disconnect VPN")
        else -> tr(language, "Подключить VPN", "Connect VPN")
    }
    val buttonColor = if (tunPresent || connectionState == VpnConnectionState.CONNECTED ||
        connectionState == VpnConnectionState.CONNECTING) HomeAccentPrimary else HomePowerIdle
    if (isTelevision) {
        val shape = RoundedCornerShape(16.dp)
        Row(modifier.nokiActionBackground(buttonColor, shape)
            .semantics { contentDescription = label }.nokiClick(shape = shape, onClick = onClick),
            horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically) {
            HomeVector(R.drawable.home_power_icon_vector, Modifier.size(20.dp, 22.dp))
            Text(label, color = NokiOnAccent, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
        }
        return
    }
    val shape = RoundedCornerShape(designDp(20f, scale))
    val interactionSource = remember { MutableInteractionSource() }

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier.semantics {
            contentDescription = label
        }.nokiActionBackground(buttonColor, shape)
            .clip(shape)
            .nokiFocus(shape).clickable(
                interactionSource = interactionSource,
                indication = ripple(color = Color.White),
                onClick = onClick,
            ),
    ) {
        HomeVector(
            resId = R.drawable.home_power_icon_vector,
            modifier = Modifier.width(designDp(28f, scale))
                .height(designDp(30f, scale)),
        )
    }
}

@Composable
internal fun HomeStatusCard(
    modifier: Modifier,
    scale: Float,
    backdrop: PrismalGlassLayer?,
    liveGlassEnabled: Boolean,
    timeLabel: String?,
    statusLabel: String,
    statusColor: Color,
) {
    HomeSettingsGlassSurface(
        modifier = modifier,
        backdrop = backdrop,
        liveGlassEnabled = liveGlassEnabled,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (timeLabel == null) {
                Box(Modifier.height(designDp(26f, scale)), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(designDp(17f, scale)), color = statusColor,
                        trackColor = statusColor.copy(alpha = 0.24f), strokeWidth = 2.dp)
                }
            } else Text(
                text = timeLabel,
                color = HomeTextPrimary,
                fontFamily = ManropeFontFamily,
                fontWeight = FontWeight.Normal,
                fontSize = designSp(18f, scale),
                letterSpacing = 0.18.sp,
                textAlign = TextAlign.Center,
                maxLines = 1,
                softWrap = false,
                style = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = true)),
                modifier = Modifier.fillMaxWidth(),
            )
            Box(modifier = Modifier.height(1.dp))
            Text(
                text = statusLabel,
                color = statusColor,
                fontFamily = ManropeFontFamily,
                fontWeight = FontWeight.Normal,
                fontSize = designSp(12f, scale),
                letterSpacing = 0.11.sp,
                textAlign = TextAlign.Center,
                maxLines = 2,
                softWrap = true,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = true)),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

internal fun currentMetrics(
    state: com.noki.vpn.AppUiState,
    deviceTraffic: HomeDeviceTrafficSnapshot,
): HomeMetricsSnapshot {
    val isConnected = state.isVpnConnected
    val selectedLocation = homeSelectedLocation(state.locations, state.userProfile)
    val ruRelay = state.advancedSettings.ruRelayEnabled
    if (!isConnected && !ruRelay && (selectedLocation == null || !selectedLocation.isOnline)) {
        return HomeMetricsSnapshot(download = null, upload = null, latency = null, sessionBytes = null)
    }

    val servers = state.locations.flatMap { it.servers }
    val serverLatency = when {
        ruRelay -> {
            val exitId = when {
                isConnected -> state.userProfile.selectedServerCode
                state.advancedSettings.multiHop.enabled -> state.advancedSettings.multiHop.exit?.nodeId
                state.userProfile.serverSelectionMode == com.noki.vpn.data.ServerSelectionMode.SERVER ->
                    state.userProfile.selectedNodeId
                else -> null
            }
            if (exitId != null) state.ruForeignNodes.firstOrNull { it.id == exitId }?.latencyMs
            else if (state.ruForeignNodes.isNotEmpty() &&
                state.userProfile.serverSelectionMode == com.noki.vpn.data.ServerSelectionMode.COUNTRY) {
                serverMenuLocations(state.locations, state.ruForeignNodes, true).firstOrNull {
                    it.countryCode.equals(state.userProfile.selectedCountryCode, true)
                }?.latencyMs
            } else null
        }
        isConnected -> {
            val nodeId = state.profile.multiHop?.exitNodeId
                ?: state.endpointOptions.firstOrNull { it.code == state.profile.endpointCode }?.nodeId
            if (nodeId != null) servers.firstOrNull { it.id == nodeId }?.latencyMs
            else servers.singleOrNull {
                it.locationCode.equals(state.userProfile.selectedServerCode, true)
            }?.latencyMs ?: selectedLocation?.takeIf {
                it.servers.isEmpty() && it.code.equals(state.userProfile.selectedServerCode, true)
            }?.latencyMs
        }
        state.userProfile.serverSelectionMode == com.noki.vpn.data.ServerSelectionMode.SERVER ->
            servers.firstOrNull { it.id == state.userProfile.selectedNodeId }?.latencyMs
        else -> selectedLocation?.latencyMs
    }
    return HomeMetricsSnapshot(
        download = deviceTraffic.downloadMegabytesPerSecond.takeIf { isConnected },
        upload = deviceTraffic.uploadMegabytesPerSecond.takeIf { isConnected },
        latency = serverLatency?.takeIf { it > 0 }?.toString(),
        sessionBytes = deviceTraffic.sessionBytes.takeIf { isConnected },
    )
}

@Composable
internal fun rememberDeviceTrafficSnapshot(
    connectionState: VpnConnectionState,
    enabled: Boolean,
): HomeDeviceTrafficSnapshot {
    if (!enabled || connectionState != VpnConnectionState.CONNECTED) {
        return HomeDeviceTrafficSnapshot()
    }
    val snapshot by DeviceTrafficMonitor.snapshot.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)
    return HomeDeviceTrafficSnapshot(
        downloadMegabytesPerSecond = snapshot.downloadMbps?.let { (it / 8.0).formatMetricValue() },
        uploadMegabytesPerSecond = snapshot.uploadMbps?.let { (it / 8.0).formatMetricValue() },
        sessionBytes = snapshot.sessionBytes,
    )
}

@Composable
internal fun rememberConnectionTimeLabel(
    connectionState: VpnConnectionState,
    connectedAtMillis: Long?,
    enabled: Boolean,
): String {
    var label by remember { mutableStateOf("--:--") }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(connectionState, connectedAtMillis, enabled, lifecycle) {
        if (!enabled || connectionState != VpnConnectionState.CONNECTED || connectedAtMillis == null) {
            label = "--:--"
            return@LaunchedEffect
        }

        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                label = formatConnectionDuration(System.currentTimeMillis() - connectedAtMillis)
                kotlinx.coroutines.delay(1_000)
            }
        }
    }

    return label
}

internal fun formatConnectionDuration(durationMillis: Long): String {
    val totalSeconds = durationMillis.coerceAtLeast(0L) / 1_000L
    val totalMinutes = totalSeconds / 60L
    val totalHours = totalMinutes / 60L
    val seconds = totalSeconds % 60L
    val minutes = totalMinutes % 60L
    if (totalHours >= 24L) {
        val days = totalHours / 24L
        val hours = totalHours % 24L
        return "%02d:%02d:%02d:%02d".format(Locale.US, days, hours, minutes, seconds)
    }
    if (totalHours >= 1L) {
        return "%02d:%02d:%02d".format(Locale.US, totalHours, minutes, seconds)
    }
    return "%02d:%02d".format(Locale.US, minutes, seconds)
}

internal fun Double.formatMetricValue(): String {
    return if (this < 10.0) {
        String.format(Locale.US, "%.2f", this).trimEnd('0').trimEnd('.')
    } else {
        String.format(Locale.US, "%.1f", this).trimEnd('0').trimEnd('.')
    }
}

internal fun designPx(value: Float, scale: Float): Float = value * scale

internal fun designDp(value: Float, scale: Float): Dp = designPx(value, scale).dp

internal fun homeConnectionStatusLabel(
    language: AppLanguage,
    state: VpnConnectionState,
    failureReason: String,
    tunPresent: Boolean = state == VpnConnectionState.CONNECTED,
    blockingTunnel: Boolean = false,
): String {
    if (tunPresent && blockingTunnel) return tr(language, "Трафик заблокирован", "Traffic blocked")
    if (tunPresent && state == VpnConnectionState.DISCONNECTED) {
        return tr(language, "Отключение", "Disconnecting")
    }
    return when (observedVpnState(state, tunPresent)) {
        VpnConnectionState.DISCONNECTED -> tr(language, "Не подключено", "Not connected")
        VpnConnectionState.CONNECTING -> tr(language, "Подключение", "Connecting")
        VpnConnectionState.CONNECTED -> tr(language, "Подключено", "Connected")
        VpnConnectionState.FAILED -> failureReason.ifBlank {
            tr(language, "Ошибка подключения", "Connection failed")
        }
    }
}

@Composable
internal fun designSp(value: Float, scale: Float) = (value * scale).sp
