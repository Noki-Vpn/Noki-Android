package com.noki.vpn.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
internal val HomeBgBase = NokiBgBase
internal val HomeSimpleBg = Color(0xFF080B10)
internal val HomeBgLighter = NokiBgLighter
internal val HomeTextPrimary = NokiTextPrimary
internal val HomeTextSecondary = NokiTextSecondary
internal val HomeAccentPrimary = NokiAccentPrimary
internal val HomeConnected = Color(0xFF7AE7C7)
internal val HomePowerIdle = NokiBgSoft
internal val HomeWarning = Color(0xFFFF6B6B)
internal val HomeStroke = NokiStroke
internal val HomeNoFontPaddingTextStyle = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = true))
internal const val HOME_SERVER_DROPDOWN_EXIT_DURATION_MS = 220
internal const val HOME_SERVER_DROPDOWN_FIRST_ITEM_TOP_DP = 68f
internal const val HOME_SERVER_DROPDOWN_HANDLE_VISIBLE_ALPHA = 0.96f
internal const val HOME_SERVER_DROPDOWN_HANDLE_FADE_START_FRACTION = 0.5f

internal fun homeBackgroundColor(liveGlassEnabled: Boolean): Color =
    if (liveGlassEnabled) HomeBgBase else HomeSimpleBg

internal data class HomeMetricsSnapshot(
    val download: String?,
    val upload: String?,
    val latency: String?,
    val sessionBytes: Long?,
)

internal data class HomeDeviceTrafficSnapshot(
    val downloadMegabytesPerSecond: String? = null,
    val uploadMegabytesPerSecond: String? = null,
    val sessionBytes: Long? = null,
)
