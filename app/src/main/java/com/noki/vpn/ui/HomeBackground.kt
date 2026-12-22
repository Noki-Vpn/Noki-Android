package com.noki.vpn.ui

import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import com.noki.vpn.R
import com.styropyr0.prismal.sources.PrismalGlassLayer

@Composable
internal fun HomeVector(
    resId: Int,
    modifier: Modifier,
) {
    androidx.compose.foundation.Image(
        painter = painterResource(resId),
        contentDescription = null,
        modifier = modifier,
        contentScale = androidx.compose.ui.layout.ContentScale.FillBounds,
    )
}

@Composable
internal fun HomeQuickSettingsPill(
    text: String,
    modifier: Modifier,
    scale: Float,
    backdrop: PrismalGlassLayer?,
    liveGlassEnabled: Boolean,
    onClick: () -> Unit,
) {
    HomeSettingsGlassSurface(modifier, backdrop, liveGlassEnabled, onClick) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = designDp(16f, scale)),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(designDp(12f, scale)),
        ) {
            HomeVector(R.drawable.home_nav_settings_icon_vector, Modifier.size(designDp(20f, scale)))
            Text(text, color = HomeTextPrimary, fontSize = designSp(16f, scale), maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            NokiChevron()
        }
    }
}

@Composable
internal fun HomeSettingsGlassSurface(
    modifier: Modifier,
    backdrop: PrismalGlassLayer?,
    liveGlassEnabled: Boolean,
    onClick: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.985f else 1f,
        animationSpec = spring(
            dampingRatio = 0.72f,
            stiffness = 520f,
        ),
        label = "homeSettingsGlassPress",
    )
    val layerBlock: (GraphicsLayerScope.() -> Unit)? = if (onClick != null) {
        {
            scaleX = pressScale
            scaleY = pressScale
        }
    } else null
    val panel = modifier.nokiPanoramaCard(backdrop, liveGlassEnabled, layerBlock = layerBlock)
    Box(
        modifier = panel.then(
            if (onClick != null) {
                Modifier.nokiFocus(NokiUiKitPolicy.panoramaShape).clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    onClick = onClick,
                )
            } else {
                Modifier
            },
        ),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}
