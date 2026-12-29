package com.noki.vpn.ui

import android.text.SpannableString
import android.text.style.URLSpan
import android.text.util.Linkify
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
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
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.TextUnit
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

@Composable
private fun CampaignText(text: String, language: AppLanguage, size: TextUnit = 16.sp, height: TextUnit = 23.sp) {
    val browser = LocalUriHandler.current
    val context = LocalContext.current
    val accent = NokiAccentPrimary
    val annotated = remember(text, language, browser, context, accent) {
        val spans = SpannableString(text)
        Linkify.addLinks(spans, Linkify.WEB_URLS)
        val styles = TextLinkStyles(SpanStyle(color = accent, textDecoration = TextDecoration.Underline))
        buildAnnotatedString {
            append(text)
            for (span in spans.getSpans(0, text.length, URLSpan::class.java)) {
                val url = span.url.trimEnd('.', ',', '!', '?', ';', ':', '»')
                if (!url.startsWith("https://", true) && !url.startsWith("http://", true)) continue
                val link = LinkAnnotation.Url(url, styles) {
                    try {
                        browser.openUri(url)
                    } catch (_: IllegalArgumentException) {
                        Toast.makeText(context, tr(language, "Не удалось открыть ссылку", "Could not open link"),
                            Toast.LENGTH_SHORT).show()
                    }
                }
                val start = spans.getSpanStart(span)
                val end = spans.getSpanEnd(span) - (span.url.length - url.length)
                if (start < end) addLink(link, start, end)
            }
        }
    }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    // Wrapped links can overlap neighbouring text in Compose's expanded touch bounds.
    // Hit-test actual glyphs for taps. Keyboard and accessibility use the link annotations.
    val taps = if (!annotated.hasLinkAnnotations(0, text.length)) Modifier else Modifier.pointerInput(annotated) {
        awaitEachGesture {
            val down = awaitFirstDown(pass = PointerEventPass.Initial)
            val up = waitForUpOrCancellation(PointerEventPass.Initial) ?: return@awaitEachGesture
            val result = layout ?: return@awaitEachGesture
            up.consume()
            val caret = result.getOffsetForPosition(down.position)
            val index = (caret downTo caret - 1).firstOrNull {
                it in text.indices && down.position in result.getBoundingBox(it)
            } ?: return@awaitEachGesture
            val link = annotated.getLinkAnnotations(index, index + 1).firstOrNull()?.item ?: return@awaitEachGesture
            link.linkInteractionListener?.onClick(link)
        }
    }
    Text(annotated, modifier = taps, fontSize = size, lineHeight = height, color = NokiTextPrimary,
        onTextLayout = { layout = it })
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
        if (active && history != null) NokiDialog(history.title, close,
            titleContent = { size, height -> CampaignText(history.title, language, size, height) }) {
            if (failure) {
                if (history.message != history.title) CampaignText(history.message, language)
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
    val title = item.heading(language)
    NokiDialog(title, onClose, maxWidth = 440.dp,
        titleContent = { size, height -> CampaignText(title, language, size, height) }) {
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
        if (item.message.isNotBlank()) CampaignText(item.message, language)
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
