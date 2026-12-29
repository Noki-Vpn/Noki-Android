package com.noki.vpn.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import com.noki.vpn.data.AppLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class AdaptiveUpdateLayoutTest : AdaptiveScreenLayoutFixture() {
    @Test
    fun mandatoryUpdateAllowsLoginAfterLogoutAndReturnsAfterAuthentication() {
        val viewModel = layoutViewModel()
        var state by androidx.compose.runtime.mutableStateOf(com.noki.vpn.LogoutStateReducer.reduce(
            russianState().copy(isAuthenticated = true, androidUpdate = com.noki.vpn.AndroidUpdateUiState(isRequired = true)),
        ))
        render {
            androidx.compose.material3.Text("Войти")
            AppDialogHost(state, viewModel, onOpenVpnSettings = {})
        }.use {
            assertTrue(state.androidUpdate.requiresUpdate)
            compose.onNodeWithText("Войти").assertIsDisplayed()
            compose.onNodeWithText("Необходимо обновить приложение").assertDoesNotExist()
            compose.runOnIdle { state = state.copy(isAuthenticated = true) }
            compose.onNodeWithText("Необходимо обновить приложение").assertIsDisplayed()
        }
    }

    @Test
    @Config(qualifiers = "w412dp-h915dp-420dpi")
    fun mandatoryUpdateHasOneActionIgnoresDismissalAndReusesDownloadProgress() {
        var updates = 0
        var updateState by androidx.compose.runtime.mutableStateOf(com.noki.vpn.AndroidUpdateUiState(
            isRequired = true,
            currentVersionName = "2.2.1",
            update = com.noki.vpn.AndroidUpdateInfo(315, "2.2.2", architecture = "arm64-v8a", apkUrl = "https://example.invalid/update.apk"),
        ))
        render { MandatoryAndroidUpdateDialog(updateState, AppLanguage.RU) { updates++ } }.use {
            compose.onNodeWithText("Необходимо обновить приложение").assertIsDisplayed()
            compose.onAllNodes(hasClickAction()).assertCountEquals(1)
            saveImage("mandatory-update", includeDialogs = true)
            compose.runOnIdle {
                val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog()
                dialog.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_BACK))
                dialog.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_BACK))
                val outside = android.view.MotionEvent.obtain(0, 0, android.view.MotionEvent.ACTION_OUTSIDE, -1f, -1f, 0)
                dialog.onTouchEvent(outside)
                outside.recycle()
                assertTrue(dialog.isShowing)
            }
            compose.onNodeWithText("Обновить").performClick()
            compose.waitForIdle()
            assertEquals(1, updates)
            compose.runOnIdle { updateState = updateState.copy(isDownloading = true) }
            compose.onNodeWithContentDescription("Скачивание обновления").assertIsNotEnabled()
            compose.onAllNodes(androidx.compose.ui.test.hasProgressBarRangeInfo(
                androidx.compose.ui.semantics.ProgressBarRangeInfo.Indeterminate,
            )).assertCountEquals(1)
            assertEquals(1, updates)
            saveImage("mandatory-update-downloading", includeDialogs = true)
            compose.runOnIdle { updateState = updateState.copy(isDownloading = false, isReadyToInstall = true) }
            compose.onNodeWithText("Установить обновление").assertIsDisplayed().performClick()
            compose.waitForIdle()
            assertEquals(2, updates)
        }
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-420dpi")
    fun mandatoryUpdateTitleDoesNotTruncateOnANarrowScreen() {
        val title = "Необходимо обновить приложение"
        val state = com.noki.vpn.AndroidUpdateUiState(isRequired = true, currentVersionName = "2.3.16")
        render { MandatoryAndroidUpdateDialog(state, AppLanguage.RU, onUpdate = {}) }.use {
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            compose.onNodeWithText(title, useUnmergedTree = true).assertIsDisplayed().performSemanticsAction(
                androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult,
            ) { it(layouts) }
            val layout = layouts.single()
            assertFalse(layout.hasVisualOverflow)
            assertEquals(title.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = true))
        }
    }
}
