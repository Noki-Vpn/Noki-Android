package com.noki.vpn.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.asImage
import coil3.decode.DataSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.request.Options
import com.styropyr0.prismal.sources.rememberPrismalGlassLayer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class AdaptiveSupportLayoutTest : AdaptiveScreenLayoutFixture() {
    @Test
    @Config(qualifiers = "w412dp-h915dp-420dpi")
    fun supportOffersExactlyThreeChannelsAndOpensNativeChat() {
        var opened = false
        render {
            SupportScreen(russianState().copy(isAuthenticated = true), rememberPrismalGlassLayer(),
                liveGlassEnabled = false, showBackground = false, onOpenChat = { opened = true })
        }.use {
            compose.onNodeWithText("Онлайн-чат").assertIsDisplayed()
            compose.onNodeWithText("@NokiSupport").assertIsDisplayed()
            compose.onNodeWithText("noki_support@ykino.tech").assertIsDisplayed()
            compose.onNodeWithText("Поддержка").assertIsDisplayed()
            compose.onNodeWithText("Давайте поможем").assertDoesNotExist()
            compose.onNodeWithText("Напишите прямо здесь. История — в вашем аккаунте.").assertDoesNotExist()
            assertEquals(4, compose.onAllNodes(hasClickAction()).fetchSemanticsNodes().size)
            val first = compose.onNodeWithText("Онлайн-чат").fetchSemanticsNode().boundsInRoot
            val last = compose.onNodeWithText("noki_support@ykino.tech").fetchSemanticsNode().boundsInRoot
            val screen = compose.onRoot().fetchSemanticsNode().boundsInRoot
            assertTrue((first.top + last.bottom) / 2f in screen.height * 0.4f..screen.height * 0.6f)
            compose.onNodeWithText("Онлайн-чат").performClick()
            assertTrue(opened)
            saveImage("support-phone")
        }
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp-420dpi")
    fun supportChatShowsHistoryComposerAndRetryWithoutOperatorPresenceClaim() {
        var sent = false
        var retried = false
        val messages = listOf(
            com.noki.vpn.data.BackendSupportMessage(1, "Не удаётся подключиться", "incoming", 1790000000),
            com.noki.vpn.data.BackendSupportMessage(2, "Здравствуйте! Уточните, пожалуйста, что происходит при подключении.", "outgoing", 1790000060),
            com.noki.vpn.data.BackendSupportMessage(3, "Да", "outgoing", 1790000120),
        )
        render {
            SupportScreen(russianState().copy(isAuthenticated = true,
                supportChat = com.noki.vpn.SupportChatState(isOpen = true, hasLoaded = true,
                    messages = messages, draft = "Подключение останавливается", error = "Нет соединения с сервером")),
                rememberPrismalGlassLayer(), liveGlassEnabled = false, showBackground = false,
                onRefreshChat = { if (!it) retried = true }, onSendMessage = { sent = true })
        }.use {
            compose.onNodeWithText("Поддержка Noki").assertIsDisplayed()
            compose.onNodeWithText(messages.last().content).assertIsDisplayed()
            compose.onNodeWithText("Подключение останавливается").assertIsDisplayed()
            compose.onNodeWithText("Повторить").performClick()
            assertTrue(retried)
            compose.onNodeWithContentDescription("Отправить сообщение").performClick()
            assertTrue(sent)
            compose.onNodeWithText("Онлайн").assertDoesNotExist()
            compose.onNodeWithText("Команда Noki").assertDoesNotExist()
            compose.onNodeWithText("История сохранена в аккаунте").assertDoesNotExist()
            assertEquals(2, compose.onAllNodesWithText("Noki").fetchSemanticsNodes().size)
            saveImage("support-chat-phone")
        }
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp-420dpi")
    fun supportChatOpensAtLatestMessageAndCopyMenuDismisses() {
        val messages = (1L..40L).map { com.noki.vpn.data.BackendSupportMessage(it, "Message $it", "incoming", 1790000000 + it,
            status = if (it == 40L) "read" else "sent") }
        render {
            SupportScreen(russianState().copy(isAuthenticated = true,
                supportChat = com.noki.vpn.SupportChatState(isOpen = true, hasLoaded = true, messages = messages)),
                rememberPrismalGlassLayer(), liveGlassEnabled = false, showBackground = false)
        }.use {
            compose.onNodeWithText("Message 40").assertIsDisplayed()
            compose.onNodeWithText("Message 1").assertDoesNotExist()
            compose.onNodeWithContentDescription("Прочитано поддержкой").assertIsDisplayed()
            compose.onNodeWithText("Message 40").performTouchInput { longClick() }
            compose.onNodeWithText("Копировать").assertIsDisplayed().performClick()
            compose.onNodeWithText("Копировать").assertDoesNotExist()
            saveImage("support-chat-compact-latest")
        }
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp-420dpi", shadows = [com.noki.vpn.SupportFileProviderFixture::class])
    @OptIn(coil3.annotation.DelicateCoilApi::class)
    fun supportChatDisplaysMediaAndFilesAndAllowsSendingWithoutCaption() {
        val picks = mutableListOf<Boolean>()
        var sent = false
        var removed = false
        var opened: Long? = null
        var saved: Long? = null
        val image = com.noki.vpn.SupportChatFiles.destination(RuntimeEnvironment.getApplication())
        val bitmap = android.graphics.Bitmap.createBitmap(180, 120, android.graphics.Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.rgb(58, 112, 103))
        image.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        // Test-only fetcher bypasses Android/Linux descriptor paths on the Windows Robolectric host.
        SingletonImageLoader.setUnsafe {
            ImageLoader.Builder(RuntimeEnvironment.getApplication()).components {
                add(object : Fetcher.Factory<coil3.Uri> {
                    override fun create(data: coil3.Uri, options: Options, imageLoader: ImageLoader): Fetcher? =
                        if (data.scheme != "content") null else object : Fetcher {
                            override suspend fun fetch(): FetchResult = ImageFetchResult(bitmap.asImage(), false, DataSource.DISK)
                        }
                })
            }.build()
        }
        val photo = com.noki.vpn.data.BackendSupportAttachment(10, 2, "image", "photo.png", image.length(), "image/png")
        val file = com.noki.vpn.data.BackendSupportAttachment(11, 3, "file", "instructions.pdf", 2048, "application/pdf")
        val messages = listOf(com.noki.vpn.data.BackendSupportMessage(2, "Проверьте настройки", "outgoing", 1790000060, listOf(photo)),
            com.noki.vpn.data.BackendSupportMessage(3, "", "incoming", 1790000120, listOf(file)))
        render {
            SupportScreen(russianState().copy(isAuthenticated = true, supportChat = com.noki.vpn.SupportChatState(isOpen = true,
                hasLoaded = true, messages = messages, attachmentFiles = mapOf(10L to image.path),
                pendingAttachments = listOf(com.noki.vpn.data.SupportAttachmentDraft(image.path, "diagnostic.txt", "text/plain", 0)))),
                rememberPrismalGlassLayer(), liveGlassEnabled = false, showBackground = false,
                onPickAttachment = { picks.add(it) }, onRemoveAttachment = { removed = true }, onSendMessage = { sent = true },
                onOpenAttachment = { opened = it.id }, onSaveAttachment = { saved = it.id })
        }.use {
            compose.onNodeWithText("instructions.pdf").assertIsDisplayed()
            saveImage("support-chat-media-phone")
            compose.onNodeWithContentDescription("photo.png").assertIsDisplayed()
            compose.onNodeWithContentDescription("Сохранить instructions.pdf").performClick()
            assertEquals(11L, saved)
            compose.onAllNodesWithText("Открыть")[0].performClick()
            assertEquals(11L, opened)
            val attach = compose.onNodeWithContentDescription("Прикрепить медиа или файл")
            attach.performClick()
            compose.onNodeWithText("Фото и видео").assertIsDisplayed()
            saveImage("support-attachment-chooser")
            compose.onNodeWithContentDescription("Закрыть").performClick()
            assertTrue(picks.isEmpty())
            attach.performClick()
            compose.onNodeWithText("Фото и видео").performClick()
            attach.performClick()
            compose.onNodeWithText("Файлы").performClick()
            assertEquals(listOf(true, false), picks)
            compose.onNodeWithContentDescription("Отправить сообщение").performClick(); assertTrue(sent)
            compose.onNodeWithContentDescription("Убрать вложение").performClick(); assertTrue(removed)
            saveImage("support-chat-media-phone")
        }
    }
}
