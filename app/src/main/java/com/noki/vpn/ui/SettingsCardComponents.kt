package com.noki.vpn.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.styropyr0.prismal.sources.PrismalGlassLayer

@Composable
internal fun SettingsTrafficCardAdaptive(
    presentation: SettingsTrafficPresentation,
    backdrop: PrismalGlassLayer?,
    onStatsClicked: () -> Unit,
) {
    NokiPanel(backdrop = backdrop, modifier = Modifier
        .nokiClick(shape = NokiUiKitPolicy.panelShape, onClick = onStatsClicked)) {
        if (isTelevision) {
            Column(Modifier.fillMaxWidth().height(310.dp).padding(22.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(presentation.title, Modifier.weight(1f), color = NokiTextPrimary, fontSize = 18.sp)
                    NokiChevron()
                }
                Spacer(Modifier.height(26.dp))
                Text(presentation.lastThirtyDaysCaption, color = NokiTextSecondary, fontSize = 15.sp)
                Text(presentation.lastThirtyDaysLabel, color = NokiTextPrimary, fontSize = 36.sp)
                Spacer(Modifier.weight(1f))
                TrafficBars(presentation, Modifier.fillMaxWidth().height(100.dp))
            }
        } else Column(Modifier.fillMaxWidth().padding(17.dp, 18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(presentation.title, modifier = Modifier.weight(1f), color = NokiTextPrimary, fontSize = 16.sp)
                NokiChevron()
            }
            Row(
                Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Column {
                    Text(presentation.lastThirtyDaysCaption, color = NokiTextSecondary, fontSize = 13.sp)
                    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text(presentation.lastThirtyDaysLabel.substringBeforeLast(' '), fontSize = 27.sp,
                            color = NokiTextPrimary, modifier = Modifier.alignByBaseline())
                        Text(presentation.lastThirtyDaysLabel.substringAfterLast(' '), color = NokiTextSecondary,
                            fontSize = 14.sp, modifier = Modifier.alignByBaseline())
                    }
                }
                TrafficBars(presentation, Modifier.weight(1f).height(48.dp))
            }
        }
    }
}

@Composable
private fun TrafficBars(presentation: SettingsTrafficPresentation, modifier: Modifier) {
    val series = presentation.dailyBytes
    Canvas(modifier) {
        val peak = (series.maxOrNull() ?: 0L).coerceAtLeast(1L).toFloat()
        val step = size.width / series.size
        series.forEachIndexed { index, bytes ->
            val h = maxOf(2.dp.toPx(), bytes / peak * size.height)
            val alpha = when {
                bytes == 0L -> .15f
                index == series.lastIndex -> 1f
                else -> .56f
            }
            drawRoundRect(NokiAccentPrimary.copy(alpha = alpha), Offset(index * step, size.height - h),
                Size(step * .64f, h), CornerRadius(1.dp.toPx()))
        }
    }
}

@Composable
internal fun SettingsMenuRowAdaptive(
    icon: Int, title: String, showBadge: Boolean,
    backdrop: PrismalGlassLayer?, scale: Float, compact: Boolean, onClick: () -> Unit,
) {
    NokiPanel(
        modifier = Modifier.nokiClick(shape = NokiUiKitPolicy.panelShape, onClick = onClick),
        backdrop = backdrop,
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = if (isTelevision) 54.dp else if (compact) 60.dp else settingsDp(76f, scale)).padding(horizontal = 20.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(13.dp),
        ) {
            Icon(painterResource(icon), null, modifier = Modifier.size(19.dp),
                tint = NokiTextPrimary)
            Text(title, fontSize = (16f * scale).sp, lineHeight = (21f * scale).sp,
                color = NokiTextPrimary, maxLines = 2, modifier = Modifier.weight(1f))
            if (showBadge) Box(Modifier.size(7.dp).background(NokiAccentPrimary, CircleShape))
            NokiChevron()
        }
    }
}
