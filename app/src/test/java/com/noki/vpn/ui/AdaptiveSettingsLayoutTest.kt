package com.noki.vpn.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import com.noki.vpn.data.AppFilterMode
import com.noki.vpn.data.AppLanguage
import com.styropyr0.prismal.sources.rememberPrismalGlassLayer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class AdaptiveSettingsLayoutTest : AdaptiveScreenLayoutFixture() {
    @Test
    fun statisticsDayShowsTrafficAndGroupIsCentered() = render {
        StatsScreen(russianState(), liveGlassEnabled = false, showBackground = false)
    }.use {
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        val today = compose.onNodeWithText("Сегодня").fetchSemanticsNode().boundsInRoot
        val year = compose.onNodeWithText("Год").fetchSemanticsNode().boundsInRoot
        assertEquals(root.center.x, (today.left + year.right) / 2f, 12f)
        val monday = compose.onNodeWithContentDescription("Пн: 0 МБ")
        monday.performClick().assertIsSelected()
        compose.onNode(hasText("Пн") and hasText("0 МБ")).assertIsDisplayed()
        monday.performClick().assertIsNotSelected()
        for ((tab, title, first) in listOf(
            Triple("Год", "Трафик за год", "Янв"),
            Triple("Месяц", "Трафик за месяц", "1"),
            Triple("Сегодня", "Трафик за сегодня", "Загрузка"),
            Triple("Неделя", "Трафик за неделю", "Пн"),
        )) {
            compose.onNodeWithText(tab).performClick()
            compose.onNodeWithText(title).assertIsDisplayed()
            compose.onNodeWithContentDescription("$first: 0 МБ").assertIsNotSelected()
        }
    }

    @Test
    fun securityAboutSheetShowsCurrentVersionAndLinks() = render {
        SecurityAboutSheet(AppLanguage.RU, {})
    }.use {
        compose.onNodeWithText("О приложении").assertIsDisplayed()
        compose.onNodeWithText("Версия ${com.noki.vpn.BuildConfig.VERSION_NAME}").assertIsDisplayed()
        compose.onNodeWithText("Условия использования").assertIsDisplayed()
        compose.onNodeWithText("Политика конфиденциальности").assertIsDisplayed()
        compose.onNodeWithText("Telegram").assertIsDisplayed()
        compose.onNodeWithText("Сайт Noki").assertIsDisplayed()
        compose.onNode(androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(
            androidx.compose.ui.semantics.SemanticsActions.Expand,
        )).assertDoesNotExist()
        saveImage("security-about", includeDialogs = true)
    }

    @Test
    fun widePersonalizationUsesAvailableWidth() = checkSettingsWidth("Персонализация", "personalization-wide") {
        PersonalizationScreen(
            state = russianState(), onLanguageChanged = {}, onGlassModeChanged = {},
            onVpnStatusNotificationChanged = {},
            onPickAvatarClicked = {}, onDeleteAvatarClicked = {}, onAvatarEditDenied = {},
            sharedBackdrop = rememberPrismalGlassLayer(), liveGlassEnabled = false, showBackground = false,
        )
    }

    @Test
    fun wideSupportUsesAvailableWidth() = checkSettingsWidth("Поддержка", "support-wide") {
        SupportScreen(russianState(), rememberPrismalGlassLayer(), liveGlassEnabled = false, showBackground = false)
    }

    @Test
    fun wideSecurityUsesAvailableWidth() {
        val viewModel = layoutViewModel()
        checkSettingsWidth("Безопасность", "security-wide") {
            SecurityScreen(russianState(), viewModel, {}, rememberPrismalGlassLayer(), liveGlassEnabled = false, showBackground = false)
        }
    }

    @Test
    fun wideAdvancedSettingsUsesAvailableWidth() {
        val viewModel = layoutViewModel()
        checkSettingsWidth("Расширенные настройки", "advanced-wide") {
            AdvancedSettingsScreen(russianState(), viewModel, rememberPrismalGlassLayer(), liveGlassEnabled = false, showBackground = false)
        }
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp-420dpi")
    fun bypassRuleCounterIncludesTheEnabledBuiltInRule() {
        val viewModel = layoutViewModel()
        val defaults = com.noki.vpn.data.DefaultStoredSettingsFactory.create().advancedSettings
        val state = russianState()
        var rules by androidx.compose.runtime.mutableStateOf(defaults)
        render {
            AdvancedSettingsScreen(state.copy(advancedSettings = rules), viewModel, rememberPrismalGlassLayer(),
                liveGlassEnabled = false, showBackground = false)
        }.use {
            compose.onNodeWithText("1 домен").performScrollTo().assertIsDisplayed()
            saveImage("advanced-rule-count-phone")

            compose.runOnIdle { rules = defaults.copy(bypassDomains = defaults.bypassDomains + "domain:example.com") }
            compose.onNodeWithText("2 домена").assertIsDisplayed()

            compose.runOnIdle { rules = defaults.copy(bypassDomains = emptyList()) }
            compose.onAllNodesWithText("0 доменов").assertCountEquals(2)
        }
    }

    @Test
    fun notificationPreferenceIsAnActionWithoutToggle() {
        render {
            PersonalizationScreen(russianState(), {}, {}, {}, {}, {}, {},
                rememberPrismalGlassLayer(), liveGlassEnabled = false, showBackground = false)
        }.use {
            val row = compose.onNode(hasText("Статус в уведомлении") and hasClickAction())
            row.performScrollTo().assertIsDisplayed().performClick()
            val intent = org.robolectric.Shadows.shadowOf(activity).nextStartedActivity
            assertEquals(android.provider.Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS, intent.action)
            compose.onNodeWithContentDescription("Системные настройки").assertExists()
            saveImage("personalization-notification-action")
        }
    }

    @Test
    fun routingExposesOneSelectableTargetPerOption() {
        var mode by androidx.compose.runtime.mutableStateOf(AppFilterMode.ONLY_SELECTED)
        render {
            AdvancedFilterCard(mode, AppLanguage.RU, 3, null, { mode = it }, {})
        }.use {
            val all = compose.onNodeWithText("Все приложения")
            val selected = compose.onNodeWithText("Только отмеченные")
            assertEquals(androidx.compose.ui.semantics.Role.RadioButton,
                all.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Role])
            selected.assertIsSelected()
            all.assertIsNotSelected().performClick()
            all.assertIsSelected()
            selected.assertIsNotSelected()
            compose.onNodeWithText("Выбрано 3").assertIsDisplayed()
        }
    }

    @Test
    fun settingsRowsScaleWithTheirWidth() {
        val viewModel = layoutViewModel()
        render {
            SettingsScreen(russianState(), viewModel, rememberPrismalGlassLayer(), liveGlassEnabled = false,
                showBackground = false, showBottomNavigation = false)
        }.use {
            val row = compose.onNode(hasText("Устройства") and hasClickAction()).fetchSemanticsNode().boundsInRoot
            assertEquals(76f * 1.12f * activity.resources.displayMetrics.density, row.height, 1f)
            assertSimplePanel(row.left, row.center.y)
            saveImage("settings-wide")
        }
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun narrowSettingsRetainOriginalMenuScale() {
        val viewModel = layoutViewModel()
        render {
            SettingsScreen(russianState(), viewModel, rememberPrismalGlassLayer(), liveGlassEnabled = false,
                showBackground = false, showBottomNavigation = false)
        }.use {
            val row = compose.onNode(hasText("Устройства") and hasClickAction()).fetchSemanticsNode().boundsInRoot
            assertEquals(76f * activity.resources.displayMetrics.density, row.height, 1f)
            val textLayouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            compose.onNodeWithText("Устройства", useUnmergedTree = true)
                .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(textLayouts) }
            assertEquals(16f, textLayouts.single().layoutInput.style.fontSize.value, 0.01f)
        }
    }

    @Test fun applicationsScale() {
        val viewModel = layoutViewModel()
        render { AppFilterScreen(russianState(), viewModel, rememberPrismalGlassLayer(), false, false) }.use {
            checkActionAspect("Применить")
            saveImage("apps-wide")
        }
    }

    @Test fun alwaysOnRulesScale() = checkRules(SiteRulesMode.ALWAYS_ON, "rules-always-wide")
    @Test fun bypassRulesScale() = checkRules(SiteRulesMode.BYPASS, "rules-bypass-wide")
    @Test
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun russianResourcesRuleFitsAndExplainsPermanentDirectRouting() {
        val viewModel = layoutViewModel()
        val state = russianState().let { current ->
            current.copy(advancedSettings = current.advancedSettings.copy(
                bypassDomains = listOf(com.noki.vpn.data.DomainRulePolicy.RUSSIAN_RESOURCES_RULE),
            ))
        }
        render { SiteRulesScreen(state, viewModel, SiteRulesMode.BYPASS,
            liveGlassEnabled = false, showBackground = false) }.use {
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            compose.onNodeWithText("Российские ресурсы", useUnmergedTree = true)
                .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(layouts) }
            assertFalse("Russian resources label must fit", layouts.single().isLineEllipsized(0))
            compose.onNodeWithText("Всегда напрямую").assertIsDisplayed()
            compose.onNodeWithText("Изм.").assertDoesNotExist()
            saveImage("rules-bypass-on-narrow")
        }
    }

    private fun checkRules(mode: SiteRulesMode, image: String) {
        val viewModel = layoutViewModel()
        render { SiteRulesScreen(russianState(), viewModel, mode, liveGlassEnabled = false, showBackground = false) }.use {
            val action = compose.onNode(hasText("Добавить домен") and hasClickAction()).fetchSemanticsNode().boundsInRoot
            assertTrue("Rule editor button must scale", action.height > 140f)
            saveImage(image)
        }
    }

    @Test fun statisticsScale() = render { StatsScreen(russianState(), false, false) }.use {
        val header = compose.onNodeWithText("Статистика").fetchSemanticsNode().boundsInRoot
        assertTrue("Statistics title must match the shared scale", header.height > 95f)
        val day = compose.onNodeWithText("Пн").fetchSemanticsNode().boundsInRoot
        val metric = compose.onNodeWithText("Онлайн").fetchSemanticsNode().boundsInRoot
        assertTrue("The chart must precede the metrics", metric.top - day.bottom in 1f..700f)
        saveImage("stats-wide")
    }

    @Test
    @Config(qualifiers = "w512dp-h800dp-xxhdpi")
    fun shortStatisticsKeepsChartVisible() = render { StatsScreen(russianState(), false, false) }.use {
        compose.onNodeWithText("Пн").performScrollTo().assertIsDisplayed()
        val day = compose.onNodeWithText("Пн").fetchSemanticsNode().boundsInRoot
        val metric = compose.onNodeWithText("Онлайн").fetchSemanticsNode().boundsInRoot
        assertTrue("Metrics follow the weekly chart", metric.top > day.bottom)
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        assertTrue("Chart must remain above shared navigation", day.bottom < root.bottom - 300f)
        saveImage("stats-short")
    }

    private fun checkSettingsWidth(title: String, imageName: String, content: @Composable () -> Unit) = render(content).use {
        val header = compose.onNodeWithText(title).fetchSemanticsNode().boundsInRoot
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        assertTrue("Settings header must match the wide content column", header.width > root.width * 0.8f)
        saveImage(imageName)
    }

    @Test
    @Config(qualifiers = "w390dp-h844dp-mdpi")
    fun localLogsActionStandsOutOnTheOpaqueDiagnosticsPanel() {
        var sends = 0
        render {
            SecurityLoggingRow(
                loggingEnabled = true, anonymousLogsEnabled = true,
                isUploadingLogs = false, logUploadMessage = null,
                backdrop = null, liveGlassEnabled = false, language = AppLanguage.RU,
                onLoggingEnabledChange = {}, onAnonymousLogsChange = {}, onUploadLocalLogs = { sends++ },
            )
        }.use {
            val action = compose.onNodeWithText("Отправить локальные логи").assertIsDisplayed()
            val bounds = action.fetchSemanticsNode().boundsInRoot
            saveImage("diagnostics-opaque")
            withRenderedBitmap { bitmap ->
                val y = bounds.center.y.toInt()
                assertEquals(NokiSimplePanel.toArgb(), bitmap.getPixel(10, y))
                assertEquals(NokiStroke.toArgb(), bitmap.getPixel(36, y))
            }
            action.performClick()
            assertEquals(1, sends)
        }
    }
}
