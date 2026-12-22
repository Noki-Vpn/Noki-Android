package com.noki.vpn.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noki.vpn.MainViewModel
import com.noki.vpn.data.AppCampaign
import com.noki.vpn.data.AppLanguage
import com.noki.vpn.data.BackendAppNotification
import com.noki.vpn.data.BackendException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.Instant

private fun AppCampaign.heading(language: AppLanguage) = title.ifBlank {
    if (kind == "email") tr(language, "Привяжите почту", "Link your email") else ""
}

internal fun AppCampaign.historyItem(language: AppLanguage): BackendAppNotification {
    val name = heading(language).ifBlank {
        message.lineSequence().first().take(100).ifBlank { tr(language, "Изображение от Noki", "Image from Noki") }
    }
    return BackendAppNotification(historyId, name, message.ifBlank { name }, Instant.now().toString(), claimId)
}

@Composable
internal fun CampaignHost(
    userId: String, viewModel: MainViewModel, language: AppLanguage, resumed: Boolean, blocked: Boolean,
    history: BackendAppNotification?, onCloseHistory: () -> Unit,
) {
    var current by remember { mutableStateOf<AppCampaign?>(null) }
    var failure by remember(history) { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    val active = resumed && !blocked
    LaunchedEffect(active, history, retry) {
        if (!active) return@LaunchedEffect
        if (history != null) {
            if (current?.historyId == history.id) return@LaunchedEffect
            failure = false
            try {
                current = viewModel.loadCampaign(userId, history)
                failure = current == null
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { failure = true }
            return@LaunchedEffect
        }
        // Poll while visible only. Do not fetch a queue of images or replace an open modal.
        while (isActive) {
            if (current == null) {
                try { current = viewModel.loadCampaign(userId, null) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { /* Network unavailable or server not updated. Retry on the next tick. */ }
            }
            delay(30_000)
        }
    }

    val close = {
        current = null
        onCloseHistory()
    }
    // Keep an open poll (and the current choice) across ordinary pause/resume.
    if (blocked) return
    val item = current
    if (item == null) {
        if (active && history != null) NokiDialog(history.title, close) {
            if (failure) {
                if (history.message != history.title) Text(history.message, color = NokiTextPrimary)
                Text(tr(language, "Не удалось открыть уведомление", "Could not load notification"), color = NokiTextSecondary)
                NokiActionButton(tr(language, "Повторить", "Retry"), { retry++ })
            } else Text(tr(language, "Загрузка…", "Loading…"), color = NokiTextSecondary)
            NokiActionButton(tr(language, "Закрыть", "Close"), close, primary = false)
        }
        return
    }
    key(item.id, item.claimId) {
        CampaignDialog(item, language, onClose = close,
            onShown = { viewModel.campaignShown(userId, item.historyItem(language)) },
            onVote = { viewModel.voteCampaign(userId, item, it) },
            onLink = { close(); viewModel.openAccountEmailChange() },
            onDelete = history?.let { { viewModel.deleteAppNotification(it.id); close() } })
    }
}

@Composable
internal fun CampaignDialog(
    item: AppCampaign, language: AppLanguage, onClose: () -> Unit, onShown: suspend () -> Unit,
    onVote: suspend (Int) -> Int, onLink: () -> Unit, onDelete: (() -> Unit)? = null,
) {
    var selected by remember { mutableStateOf(item.answer) }
    var saved by remember { mutableStateOf(item.answer) }
    var closed by remember { mutableStateOf(!item.active) }
    var sending by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var confirmed by remember { mutableStateOf(item.claimId == null) }
    var confirmFailed by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    NokiDialog(item.heading(language), onClose, maxWidth = 440.dp) {
        // This content is composed only when it is the frontmost Noki overlay.
        LaunchedEffect(retry) {
            if (!confirmed) {
                confirmFailed = false
                try { onShown(); confirmed = true }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { confirmFailed = true }
            }
        }
        item.image?.let { image ->
            Image(image.asImageBitmap(), item.title.ifBlank { tr(language, "Изображение от Noki", "Image from Noki") },
                Modifier.fillMaxWidth().heightIn(max = if (isTelevision) 205.dp else 360.dp)
                    .clip(RoundedCornerShape(16.dp)))
        }
        if (item.message.isNotBlank()) Text(item.message, fontSize = 16.sp, lineHeight = 23.sp, color = NokiTextPrimary)
        if (confirmFailed) {
            Text(tr(language, "Нет связи с сервером", "Server unavailable"), color = NokiError)
            NokiActionButton(tr(language, "Повторить", "Retry"), { retry++ }, primary = false)
        }
        if (item.kind == "poll") {
            NokiPanel(backdrop = null) {
                item.options.forEachIndexed { index, text ->
                    NokiChoiceRow(title = text, selected = selected == index, onClick = { selected = index; failed = false },
                        enabled = !closed && saved == null && !sending)
                }
            }
            if (failed) Text(tr(language, "Ответ не отправлен. Попробуйте ещё раз.", "Could not send. Please retry."), color = NokiError)
            when {
                saved != null -> Text(tr(language, "Ваш ответ", "Your answer") + ": " + item.options[requireNotNull(saved)], color = NokiAccentPrimary)
                closed -> Text(tr(language, "Опрос завершён", "Poll closed"), color = NokiTextSecondary)
                else -> NokiActionButton(tr(language, "Ответить", "Vote"), {
                    val choice = selected
                    if (!sending && choice != null) {
                        sending = true
                        failed = false
                        scope.launch {
                            try {
                                saved = onVote(choice)
                                selected = saved
                            } catch (e: CancellationException) { throw e }
                            catch (e: Exception) {
                                if (e is BackendException && e.statusCode == 409) closed = true else failed = true
                            } finally { sending = false }
                        }
                    }
                }, enabled = selected != null && !sending && confirmed)
            }
        } else if (item.kind == "email") {
            val days = item.bonusDays
            val duration = tr(language, "$days " + when {
                days % 100 in 11..14 -> "дней"
                days % 10 == 1 -> "день"
                days % 10 in 2..4 -> "дня"
                else -> "дней"
            }, if (days == 1) "1 day" else "$days days")
            when {
                item.rewarded -> Text(tr(language, "Бонус получен · +$duration", "Bonus applied · +$duration"), color = NokiAccentPrimary)
                closed -> Text(tr(language, "Предложение завершено", "Offer ended"), color = NokiTextSecondary)
                else -> {
                    Text(tr(language, "Подтвердите почту и получите ещё $duration подписки. Если платной подписки нет, подключим Plus на тот же срок.",
                        "Verify your email to extend your plan by $duration. If you don’t have a paid plan, you’ll get Plus for $duration."),
                        fontSize = 16.sp, lineHeight = 23.sp, color = NokiTextPrimary)
                    NokiActionButton(tr(language, "Привязать почту", "Link email"), onLink, enabled = confirmed)
                }
            }
        }
        NokiActionButton(tr(language, "Закрыть", "Close"), onClose, primary = item.kind == "banner")
        if (onDelete != null) NokiActionButton(tr(language, "Удалить уведомление", "Delete notification"), onDelete, primary = false)
    }
}
