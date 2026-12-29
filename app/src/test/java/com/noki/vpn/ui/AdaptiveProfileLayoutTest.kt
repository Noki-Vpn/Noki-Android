package com.noki.vpn.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import com.noki.vpn.data.AppLanguage
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class AdaptiveProfileLayoutTest : AdaptiveScreenLayoutFixture() {
    @Test
    fun profileFooterRequestsLogoutAndDoesNotDeleteAccount() {
        var requests = 0
        renderProfile(logout = { requests++ }).use {
            compose.onNodeWithText("Удалить аккаунт").assertDoesNotExist()
            val logout = compose.onNodeWithText("Выйти из аккаунта").performScrollTo().assertIsDisplayed()
            val button = logout.fetchSemanticsNode()
            val menu = compose.onNodeWithText("Пароль и почта").fetchSemanticsNode().boundsInRoot
            assertEquals(androidx.compose.ui.semantics.Role.Button,
                button.config[androidx.compose.ui.semantics.SemanticsProperties.Role])
            assertTrue(button.boundsInRoot.top > menu.bottom)
            logout.performClick()
            assertEquals(1, requests)
        }
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun avatarGalleryLabelFitsItsMenu() = render {
        PersonalizationAvatarMenu(AppLanguage.RU, true, {}, {})
    }.use {
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        compose.onNodeWithText("Выбрать из галереи", useUnmergedTree = true)
            .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(layouts) }
        saveImage("avatar-menu")
        val layout = layouts.single()
        assertTrue("Gallery label must not be ellipsized", !layout.isLineEllipsized(0))
        assertEquals("Every character must remain visible", layout.layoutInput.text.length, layout.getLineEnd(0, visibleEnd = true))
    }

    @Test fun avatarCropScalesAndKeepsRotationWorking() {
        val file = File(RuntimeEnvironment.getApplication().cacheDir, "layout-avatar.png")
        val bitmap = android.graphics.Bitmap.createBitmap(300, 400, android.graphics.Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.rgb(122, 231, 199))
        file.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        var quarterTurns = -1
        render {
            AvatarCropScreen(file.toURI().toString(), AppLanguage.RU, false, null, {},
                { _, _, _, _, _, _, rotation -> quarterTurns = rotation })
        }.use {
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasText("Загрузка...")).fetchSemanticsNodes().isEmpty()
            }
            compose.onNodeWithContentDescription("Повернуть вправо на 90°").performClick()
            val action = compose.onNode(hasText("Сохранить") and hasClickAction())
            assertTrue("Crop action must scale", action.fetchSemanticsNode().boundsInRoot.height > 150f)
            saveImage("avatar-crop-wide")
            action.performClick()
            assertEquals(1, quarterTurns)
        }
        file.delete()
    }

    @Test
    fun profileOpensHistoryOnSharedBackgroundAndReturnsToTheList() {
        val item = com.noki.vpn.data.BackendAppNotification("1", "Платёж получен", "Оплата прошла", "2026-12-10T12:15:00Z")
        var deleted: String? = null
        renderProfile(notifications = listOf(item), onDelete = { deleted = it }).use {
            compose.onNodeWithContentDescription("Уведомления").performClick()
            compose.onNodeWithText("Текущий тариф").assertDoesNotExist()
            compose.onNodeWithText("Декабрь 2026").assertIsDisplayed()
            compose.onNodeWithText(item.title).performClick()
            compose.onNodeWithText(item.message).assertIsDisplayed()
            compose.onNodeWithText("Удалить уведомление").performClick()
            assertEquals(item.id, deleted)
            compose.onNodeWithText("Уведомление").performClick()
            compose.onNodeWithText("Уведомления").performClick()
            compose.onNodeWithText("Текущий тариф").assertIsDisplayed()
        }
    }

    private val poll by lazy {
        com.noki.vpn.data.AppCampaign("afcbb359-792d-420b-99e9-e9765d6b10f1",
            "e0b0c19d-331b-4d12-8d0b-a38baee03b3e", "poll", "Где вы чаще включаете Noki?",
            "Выберите один вариант", null, listOf("На телефоне", "На компьютере", "На телевизоре"), null, 0, false, true)
    }

    @Test
    @Config(qualifiers = "w390dp-h844dp-mdpi")
    fun campaignBannerOpensOnlyTheTappedWebLinkAndKeepsTheDialog() {
        val opened = mutableListOf<String>()
        val handler = object : androidx.compose.ui.platform.UriHandler {
            override fun openUri(uri: String) { opened.add(uri) }
        }
        val banner = poll.copy(kind = "banner", title = "Сайт https://example.com",
            message = "Инструкция https://example.com/help?lang=ru&v=2, новости https://t.me/example.",
            options = emptyList())
        render {
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalUriHandler provides handler) {
                NokiModalHost { CampaignDialog(banner, AppLanguage.RU, {}, {}, { it }, {}) }
            }
        }.use {
            assertTrue(opened.isEmpty())
            fun tap(text: String, target: String) {
                val node = compose.onNodeWithText(text)
                val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                node.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(layouts) }
                val point = layouts.single().getBoundingBox(text.indexOf(target) + 1).center
                node.performTouchInput { click(point) }
                compose.waitForIdle()
            }
            saveImage("campaign-links", includeDialogs = true)
            tap(banner.message, "новости")
            assertEquals(emptyList<String>(), opened)
            tap(banner.message, "t.me")
            tap(banner.message, "help")
            tap(banner.title, "example")
            assertEquals(listOf("https://t.me/example", "https://example.com/help?lang=ru&v=2", "https://example.com"), opened)
            compose.onNodeWithText("Закрыть").assertIsDisplayed()
        }
    }

    @Test
    @Config(qualifiers = "w390dp-h844dp-mdpi")
    fun campaignPollAcknowledgesOnceAndShowsTheRecordedChoice() {
        var shown = 0
        val answers = mutableListOf<Int>()
        render {
            CampaignDialog(poll, AppLanguage.RU, {}, { shown++ }, { answers.add(it); it }, {})
        }.use {
            compose.onNodeWithText("Ответить").assertIsNotEnabled()
            compose.onNodeWithText("На телевизоре").performClick()
            saveImage("campaign-poll")
            compose.onNodeWithText("Ответить").performClick()
            compose.onNodeWithText("Ваш ответ: На телевизоре").assertIsDisplayed()
            compose.onNodeWithText("Ответить").assertDoesNotExist()
            assertEquals(1, shown)
            assertEquals(listOf(2), answers)
        }
    }

    @Test
    fun campaignHistoryOpensTheSamePublicationEvenForAnImageWithoutText() {
        val item = poll.copy(title = "", message = "", kind = "banner", options = emptyList(),
            image = android.graphics.Bitmap.createBitmap(64, 32, android.graphics.Bitmap.Config.ARGB_8888))
        val entry = item.historyItem(AppLanguage.RU)
        val store = com.noki.vpn.data.AppNotificationHistoryStore
        val once = store.mergeState(com.noki.vpn.data.StoredAppNotificationHistory(), entry)
        val restored = store.decodeState(store.encodeState(store.mergeState(once, entry)))
        assertEquals(1, restored.notifications.size)
        assertEquals(entry.action, restored.notifications.single().action)
        var clicked: String? = null
        renderProfile(notifications = restored.notifications, onCampaign = { clicked = it.id }).use {
            compose.onNodeWithContentDescription("Уведомления").performClick()
            compose.onNodeWithText("Изображение от Noki").performClick()
            assertEquals(item.historyId, clicked)
        }
        render { CampaignDialog(item, AppLanguage.RU, {}, {}, { it }, {}) }.use {
            compose.onNodeWithContentDescription("Изображение от Noki").assertIsDisplayed()
            compose.onNodeWithText("Закрыть").assertIsDisplayed()
        }
    }

    @Test
    @Config(qualifiers = "w360dp-h720dp-mdpi")
    fun campaignEmailLinksOnlyAfterAcknowledgmentAndExplainsTheReward() {
        var links = 0
        render {
            CampaignDialog(poll.copy(kind = "email", title = "", message = "", options = emptyList(), bonusDays = 4),
                AppLanguage.RU, {}, {}, { it }, { links++ })
        }.use {
            compose.onNodeWithText("4 дня подписки", substring = true).assertIsDisplayed()
            compose.onNodeWithText("подключим Plus", substring = true).assertIsDisplayed()
            saveImage("campaign-email")
            compose.onNodeWithText("Привязать почту").performClick()
            assertEquals(1, links)
        }
    }

    @Test
    @Config(qualifiers = "w390dp-h844dp-mdpi")
    fun profileTracksTheRemainingSharedBalanceAsUsageChanges() {
        var profile by androidx.compose.runtime.mutableStateOf(
            com.noki.vpn.data.UserProfile(sharedTrafficUsedGb = 0.0, sharedTrafficLimitGb = 1024.0),
        )
        renderProfile(profile = { profile }).use {
            compose.onNodeWithText("1024 ГБ · 100%").assertIsDisplayed()
            assertSharedBalance(1f)
            saveImage("profile-full-allowance")
            compose.runOnIdle { profile = profile.copy(sharedTrafficUsedGb = 384.0) }
            compose.onNodeWithText("640 ГБ · 62,5%").assertIsDisplayed()
            assertSharedBalance(.625f)
            saveImage("profile-partial-allowance")
            compose.runOnIdle { profile = profile.copy(sharedTrafficUsedGb = 1024.0) }
            compose.onNodeWithText("0 ГБ · 0%").assertIsDisplayed()
            assertSharedBalance(0f)
            saveImage("profile-empty-allowance")
        }
    }

    @Test
    @Config(qualifiers = "w390dp-h844dp-mdpi")
    fun profileAcceptsPromoInPlaceAndResetsFeedbackWhenEditing() {
        var checkout by androidx.compose.runtime.mutableStateOf(com.noki.vpn.PaymentCheckoutState())
        val submissions = mutableListOf<String>()
        renderProfile(
            checkout = { checkout },
            clearPromo = { checkout = com.noki.vpn.PaymentCheckoutState() },
            applyPromo = { code ->
                submissions.add(code)
                checkout = if (code == "NOKI10") checkout.copy(
                    promo = com.noki.vpn.data.BackendPromo("days", 10, code, null),
                    promoMessage = "Добавлено дней: 10",
                ) else checkout.copy(promoError = "Неверный код")
            },
        ).use {
            val input = compose.onNode(hasSetTextAction()).assertIsDisplayed()
            val apply = compose.onNodeWithText("Применить").assertIsNotEnabled()
            input.performClick().assertIsFocused().performTextInput("NOKI")
            compose.onNodeWithText("Введите промокод").assertDoesNotExist()
            compose.onNodeWithText("Текущий тариф").assertIsDisplayed()
            apply.performClick()
            compose.onNodeWithText("Неверный код").assertIsDisplayed()
            input.performClick().performTextReplacement("NOKI10")
            compose.onNodeWithText("Неверный код").assertDoesNotExist()
            input.performImeAction()
            compose.onNodeWithText("Добавлено дней: 10").assertIsDisplayed()
            compose.onNodeWithText("Применён").assertIsNotEnabled()
            assertEquals(listOf("NOKI", "NOKI10"), submissions)
            input.performTextReplacement("NEW")
            compose.onNodeWithText("Добавлено дней: 10").assertDoesNotExist()
        }
    }

    @Test
    fun invitedProfileKeepsPlanAndTrafficAccessRestrictions() {
        var denied = 0
        renderProfile(invited = true) { denied++ }.use {
            compose.onNodeWithText("Текущий тариф").performClick()
            compose.onNodeWithText("Трафик доп. устройств").performClick()
            compose.onNode(hasSetTextAction()).assertDoesNotExist()
            compose.onNodeWithText("Промокод").performClick()
            compose.onNodeWithText("Применить").performClick()
            assertEquals(4, denied)
        }
    }

    @Test
    @Config(qualifiers = "w390dp-h844dp-mdpi")
    fun profileKeepsSpaceOnBothSidesOfIdentity(): Unit = renderProfile(profile = {
        com.noki.vpn.data.UserProfile(
            username = "Александр", email = "alex@example.com",
            selectedPlanCode = com.noki.vpn.data.PlanCode.PLUS,
            selectedPlanCodeRaw = "plus", selectedPlanName = "Plus",
            subscriptionExpiresAt = "2027-10-28T12:00:00Z", sharedTrafficUsedGb = 0.0, sharedTrafficLimitGb = 2048.0,
        )
    }).use {
        val header = compose.onNodeWithContentDescription("Уведомления").fetchSemanticsNode().boundsInRoot
        val identity = compose.onNode(hasText("Александр") and hasText("alex@example.com") and hasClickAction())
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val plan = compose.onNode(hasText("Текущий тариф") and hasClickAction())
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        compose.onNodeWithText("действует до").assertIsDisplayed()
        assertTrue("Space after title", identity.top - header.bottom >= 28f)
        assertTrue("Space before plan", plan.top - identity.bottom >= 34f)
        assertSimplePanel(plan.left, plan.center.y)
        withRenderedBitmap { bitmap ->
            assertEquals("Simple plan has a uniform fill", NokiSimplePanel.toArgb(),
                bitmap.getPixel((plan.right - 10).toInt(), (plan.top + 26).toInt()))
        }
        saveImage("profile-identity")
        compose.onNodeWithText("Выйти из аккаунта").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun tallProfileStartsAtTop() = renderProfile().use {
        val header = compose.onNodeWithText("Профиль").fetchSemanticsNode().boundsInRoot
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        assertTrue("Profile must begin in the top tenth of the screen", header.top < root.height / 10)
        compose.onNodeWithText("Поддержка").performScrollTo()
        val devices = compose.onNodeWithText("Трафик доп. устройств").fetchSemanticsNode().boundsInRoot
        val support = compose.onNodeWithText("Поддержка").fetchSemanticsNode().boundsInRoot
        assertTrue("Devices must precede support", devices.bottom < support.top)
        saveImage("profile-wide")
    }
}
