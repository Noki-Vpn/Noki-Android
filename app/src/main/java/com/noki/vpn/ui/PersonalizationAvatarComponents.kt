package com.noki.vpn.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noki.vpn.R
import com.noki.vpn.data.AppLanguage
import com.styropyr0.prismal.sources.prismalGlassLayer
import com.styropyr0.prismal.sources.rememberPrismalGlassLayer

@Composable
internal fun PersonalizationAvatarBlock(
    avatarUri: String?,
    size: Dp,
    language: AppLanguage,
    liveGlassEnabled: Boolean,
    avatarEditingEnabled: Boolean,
    isUploadingAvatar: Boolean,
    onClick: () -> Unit,
) {
    // Sample only the photo. The pencil must never appear in its own blur source.
    val photo = if (liveGlassEnabled) rememberPrismalGlassLayer() else null
    val editLabel = tr(language, "Изменить аватарку", "Change avatar")
    Box(Modifier.size(size).nokiClick(enabled = !isUploadingAvatar, shape = CircleShape, onClick = onClick)) {
        Box(Modifier.matchParentSize().then(if (photo != null) Modifier.prismalGlassLayer(photo) else Modifier)) {
            Avatar(avatarUri = avatarUri, size = size)
        }
        Box(
            Modifier.align(Alignment.BottomEnd)
                .size(PersonalizationAvatarLayoutPolicy.editButtonSizeDp.dp)
                .alpha(if (avatarEditingEnabled && !isUploadingAvatar) 1f else .45f)
                .nokiPanelSurface(CircleShape, backdrop = photo, overPanorama = true),
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(R.drawable.personalization_avatar_edit_icon), editLabel,
                tint = NokiTextPrimary, modifier = Modifier.size(PersonalizationAvatarLayoutPolicy.editIconSizeDp.dp))
        }
    }
}

@Composable
internal fun PersonalizationAvatarMenu(
    language: AppLanguage,
    enabled: Boolean,
    onPickAvatarClicked: () -> Unit,
    onDeleteAvatarClicked: () -> Unit,
) {
    NokiPanel {
        NokiRow(
            tr(language, "Выбрать из галереи", "Choose from gallery"),
            onClick = onPickAvatarClicked, enabled = enabled, modifier = Modifier.heightIn(min = 68.dp),
            leading = {
                Box(Modifier.size(38.dp).background(NokiGlassTint, RoundedCornerShape(13.dp)), contentAlignment = Alignment.Center) {
                    Icon(painterResource(R.drawable.personalization_avatar_gallery_icon), null,
                        tint = NokiTextPrimary, modifier = Modifier.size(21.dp))
                }
            },
        )
    }
    Row(
        Modifier.fillMaxWidth().nokiPanelSurface(RoundedCornerShape(18.dp), tint = NokiError.copy(alpha = .12f))
            .heightIn(min = 54.dp).nokiClick(enabled = enabled, onClick = onDeleteAvatarClicked),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(R.drawable.personalization_avatar_delete_icon), null, tint = NokiError, modifier = Modifier.size(20.dp))
        Text(tr(language, "Удалить", "Delete"), color = NokiError, fontSize = 16.sp)
    }
}
