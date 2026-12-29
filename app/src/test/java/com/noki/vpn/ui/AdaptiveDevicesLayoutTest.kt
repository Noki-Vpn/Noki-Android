package com.noki.vpn.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import com.noki.vpn.AppDestination
import com.noki.vpn.AppUiState
import com.noki.vpn.DevicePairingReview
import com.noki.vpn.data.AppLanguage
import com.noki.vpn.data.DeviceSession
import com.noki.vpn.data.PersonalizationSettings
import com.styropyr0.prismal.sources.rememberPrismalGlassLayer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class AdaptiveDevicesLayoutTest : AdaptiveScreenLayoutFixture() {
    @Test
    fun currentPhoneCanRenameWithoutRemovalOrRoleActions() {
        val state = russianState().copy(
            devices = listOf(DeviceSession("current", "Pixel 9", "Android", true, true)),
            dialog = com.noki.vpn.AppDialog.RenameDevice("current"),
        )
        val model = layoutViewModel()
        render {
            DevicesScreen(state, model, showBackground = false, liveGlassEnabled = false,
                sharedBackdrop = rememberPrismalGlassLayer())
        }.use {
            compose.onNodeWithText("Дать полный доступ").assertDoesNotExist()
            compose.onNodeWithText("Удалить устройство").assertDoesNotExist()
            compose.onNodeWithText("Переименовать").performClick()
            compose.onNodeWithText("Название устройства").assertIsDisplayed()
            compose.onNodeWithText("Имя").assertIsDisplayed()
            compose.onNodeWithText("В доп. устройства").assertDoesNotExist()
            compose.onNode(hasText("Pixel 9") and hasSetTextAction()).performTextReplacement("   ")
            compose.onNodeWithText("Сохранить").assertIsNotEnabled()
            compose.onNodeWithText("Отмена").assertIsDisplayed()
        }
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-mdpi")
    fun deviceListScrollsUnderTheFloatingBarAndKeepsSignOutOnOneLine() {
        val model = layoutViewModel()
        val state = russianState().copy(devices = listOf(DeviceSession("phone", "Pixel", "Android", true, true)) +
            (1..9).map { DeviceSession("id$it", "PC $it", "Windows", false, true) })
        render {
            DevicesScreen(state, model, sharedBackdrop = rememberPrismalGlassLayer(),
                showBackground = false, liveGlassEnabled = false)
        }.use {
            val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
            val list = compose.onNode(androidx.compose.ui.test.hasScrollAction(), useUnmergedTree = true)
            assertEquals(root.bottom, list.fetchSemanticsNode().boundsInRoot.bottom, 1f)
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            compose.onNodeWithText("Выйти на всех устройствах, кроме текущего", useUnmergedTree = true)
                .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(layouts) }
            assertEquals(1, layouts.single().lineCount)
            assertFalse(layouts.single().hasVisualOverflow)
            list.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.ScrollBy) { it(0f, 5000f) }
            val end = compose.onNodeWithText("Доп. устройства").assertIsDisplayed().fetchSemanticsNode()
            assertTrue(end.boundsInRoot.bottom <= root.bottom - 60f)
        }
    }

    @Test
    fun deviceActionsKeepTheOriginalOrderAndCurrentPhoneRemainsAccessible() {
        val viewModel = layoutViewModel()
        render {
            DevicesScreen(
                state = AppUiState(
                    personalizationSettings = PersonalizationSettings(language = AppLanguage.RU),
                    devices = listOf(
                        DeviceSession("current", "Google Pixel 6", "Android", true, true),
                        DeviceSession("fixture", "Noki — тестовое устройство", "Android", false, false),
                    ),
                ),
                viewModel = viewModel, sharedBackdrop = rememberPrismalGlassLayer(),
                showBackground = false, liveGlassEnabled = false,
            )
        }.use {
            compose.onNodeWithContentDescription("Управление устройством").assertIsDisplayed()
            compose.onNodeWithText("Переименовать").assertDoesNotExist()
            val phone = compose.onNode(hasText("Google Pixel 6") and hasText("Текущее устройство") and hasClickAction())
                .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            compose.onNodeWithText("Основные устройства").assertIsDisplayed()
            compose.onNodeWithText("В доп. устройства").assertDoesNotExist()
            val exit = compose.onNodeWithText("Выйти на всех устройствах, кроме текущего")
                .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val noki = compose.onNodeWithText("Noki устройства").fetchSemanticsNode().boundsInRoot
            val add = compose.onAllNodesWithText("Добавить устройство")[0].fetchSemanticsNode().boundsInRoot
            val other = compose.onNodeWithText("Noki — тестовое устройство").fetchSemanticsNode().boundsInRoot
            assertTrue(phone.bottom <= exit.top && exit.bottom <= noki.top)
            assertTrue(noki.bottom <= add.top && add.bottom <= other.top)
            compose.onNodeWithText("Доп. устройства").performScrollTo().assertIsDisplayed()
            saveImage("devices-wide")
        }
    }

    @Test
    fun currentDeviceModalOffersPoolTransfer() {
        val viewModel = layoutViewModel()
        val runtime = org.robolectric.util.ReflectionHelpers.getField<com.noki.vpn.AppUiRuntime>(viewModel, "runtime")
        runtime.uiState = russianState().copy(
            devices = listOf(DeviceSession("current", "Phone", "Android", true, true)),
            dialog = com.noki.vpn.AppDialog.RenameDevice("current"),
        )
        render {
            DevicesScreen(
                state = viewModel.uiState,
                viewModel = viewModel, sharedBackdrop = rememberPrismalGlassLayer(),
                showBackground = false, liveGlassEnabled = false,
            )
        }.use {
            compose.onNode(hasText("В доп. устройства") and hasClickAction()).assertIsDisplayed().performClick()
            compose.onNodeWithText("Перенести устройство?").assertIsDisplayed()
            assertEquals(com.noki.vpn.AppDialog.MoveDevice("current", "shared"), viewModel.uiState.dialog)
            assertEquals("primary", viewModel.uiState.devices.single().trafficPool)
            compose.onNodeWithText("Отмена").performClick()
            compose.onNodeWithText("Переименовать").assertIsDisplayed()
            compose.onNodeWithText("Сохранить").assertDoesNotExist()
            assertEquals(com.noki.vpn.AppDialog.RenameDevice("current"), viewModel.uiState.dialog)
            compose.onNodeWithText("В доп. устройства").performClick()
            compose.onNodeWithText("Перенести").performClick()
            val failed = viewModel.uiState.dialog as com.noki.vpn.AppDialog.MoveDevice
            assertFalse(failed.isLoading)
            assertTrue(!failed.error.isNullOrBlank())
            compose.onNodeWithText(failed.error!!).assertIsDisplayed()
            assertEquals("primary", viewModel.uiState.devices.single().trafficPool)
            saveImage("current-device-modal")
        }
    }

    @Test
    fun incyMoveUsesConfirmationAndCancelRestoresItsManagementDialog() {
        val viewModel = layoutViewModel()
        val runtime = org.robolectric.util.ReflectionHelpers.getField<com.noki.vpn.AppUiRuntime>(viewModel, "runtime")
        runtime.uiState = russianState().let { it.copy(incyDevices = it.incyDevices.copy(
            devices = listOf(com.noki.vpn.data.BackendIncyDevice("incy", "Laptop", trafficPool = "shared")),
            selectedDeviceId = "incy", nameInput = "Laptop", isManageDialogVisible = true,
            importLink = com.noki.vpn.data.IncyImportLink.parse("incy://crypt1/" + "A".repeat(48)),
            v2raynSubscriptionUrl = com.noki.vpn.data.V2raynSubscriptionUrl.parse("https://example.test/v2rayn/subscriptions/demo"),
        )) }
        render {
            DevicesScreen(viewModel.uiState, viewModel, sharedBackdrop = rememberPrismalGlassLayer(),
                showBackground = false, liveGlassEnabled = false)
        }.use {
            compose.onNodeWithText("Устройство INCY").assertIsDisplayed()
            compose.onNodeWithText("Ссылка подключения INCY").assertIsDisplayed()
            compose.onNodeWithText("v2rayN").performClick()
            compose.onNodeWithText("Ссылка подписки v2rayN").assertIsDisplayed()
            compose.onNodeWithText("В основные устройства").performClick()
            compose.onNodeWithText("Перенести устройство?").assertIsDisplayed()
            assertEquals(com.noki.vpn.AppDialog.MoveDevice("incy", "primary", isIncy = true), viewModel.uiState.dialog)
            compose.onNodeWithText("Отмена").performClick()
            compose.onNodeWithText("В основные устройства").assertIsDisplayed()
            compose.onNodeWithText("Ссылка подписки v2rayN").assertIsDisplayed()
            assertEquals(null, viewModel.uiState.dialog)
            assertEquals("shared", viewModel.uiState.incyDevices.devices.single().trafficPool)
        }
    }

    @Test
    fun dismissingANoticeRestoresTheUnderlyingSheet() {
        var notice by androidx.compose.runtime.mutableStateOf(false)
        render {
            NokiSheet("Параметры", AppLanguage.RU, {}) {
                NokiRow("Открыть", onClick = { notice = true })
            }
            if (notice) NokiDialog("Нет доступа", { notice = false }) {
                NokiActionButton("Понятно", onClick = { notice = false })
            }
        }.use {
            compose.onNodeWithText("Открыть").performClick()
            compose.onNodeWithText("Параметры").assertDoesNotExist()
            compose.onNodeWithText("Понятно").performClick()
            compose.onNodeWithText("Параметры").assertIsDisplayed()
        }
    }

    @Test
    fun removingAnIncyDeviceRequiresConfirmationOfTheSavedName() {
        var deletions = 0
        val incy = com.noki.vpn.IncyDevicesUiState(
            devices = listOf(com.noki.vpn.data.BackendIncyDevice("incy", "Laptop", trafficPool = "shared")),
            selectedDeviceId = "incy", nameInput = "Черновик", isManageDialogVisible = true,
        )
        render {
            IncyDeviceDialogs(incy, AppLanguage.RU, {}, {}, {}, {}, {}, { deletions++ }, {})
        }.use {
            compose.onNodeWithText("Удалить").performScrollTo().performClick()
            compose.onNodeWithText("Удалить устройство?").assertIsDisplayed()
            compose.onNodeWithText("«Laptop»", substring = true).assertIsDisplayed()
            compose.onNodeWithText("Отмена").performClick()
            compose.onNodeWithText("Устройство INCY").assertIsDisplayed()
            assertEquals(0, deletions)
            compose.onNodeWithText("Удалить").performScrollTo().performClick()
            compose.onNodeWithText("Удалить").performClick()
            assertEquals(1, deletions)
        }
    }

    @Test
    fun moveConfirmationDisablesBothActionsDuringRequest() {
        render {
            DevicesDialog("Перенести устройство?", AppLanguage.RU, "Перенос…",
                onDismiss = {}, onConfirm = {}, isLoading = true) { androidx.compose.material3.Text("Phone") }
        }.use {
            compose.onNodeWithText("Перенос…").assertIsNotEnabled()
            compose.onNodeWithText("Отмена").assertIsNotEnabled()
        }
    }

    @Test
    fun additionalDevicesShowSharedTrafficAndNoCreationActions() {
        val viewModel = layoutViewModel()
        val state = russianState().let { it.copy(
            devices = listOf(
                DeviceSession("current", "Shared phone", "Android", true, true, trafficPool = "shared"),
                DeviceSession("primary", "Primary phone", "Android", false, true),
            ),
            incyDevices = it.incyDevices.copy(devices = listOf(
                com.noki.vpn.data.BackendIncyDevice("shared-incy", "Shared INCY", trafficPool = "shared"),
            )),
            userProfile = it.userProfile.copy(sharedTrafficUsedGb = 0.5, sharedTrafficLimitGb = 2.0,
                sharedPeriodEnd = "2026-11-01T00:00:00+03:00", sharedFreeOnly = true),
        ) }
        render {
            DevicesScreen(state, viewModel, showAdditional = true,
                sharedBackdrop = rememberPrismalGlassLayer(), showBackground = false, liveGlassEnabled = false)
        }.use {
            compose.onNodeWithText("Устройств: 2").assertIsDisplayed()
            compose.onNodeWithText("Общий трафик").assertIsDisplayed()
            compose.onNodeWithText("из 2 ГБ").assertIsDisplayed()
            compose.onNodeWithText("1,5").assertIsDisplayed()
            compose.onNodeWithText("Использовано 0,5 ГБ").assertIsDisplayed()
            compose.onNodeWithText("75%").assertIsDisplayed()
            assertSharedBalance(.75f)
            saveImage("additional-devices-remaining")
            compose.onNodeWithText("Квота обновится", substring = true).assertDoesNotExist()
            compose.onNodeWithText("На все доп. устройства", substring = true).assertDoesNotExist()
            compose.onNodeWithText("До обновления квоты", substring = true).assertDoesNotExist()
            compose.onNodeWithText("Noki устройства").assertIsDisplayed()
            compose.onNodeWithText("Primary phone").assertDoesNotExist()
            compose.onNodeWithText("Shared phone").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Shared INCY").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Добавить устройство").assertDoesNotExist()
            compose.onNodeWithText("Подключить устройство").assertDoesNotExist()
            saveImage("additional-devices")
        }
    }

    @Test
    fun deviceActionsAreGroupedAboveRemovalAndForwardTheSelectedDevice() {
        var deletions = 0
        var renamed = false
        var moved = false
        var access: Pair<String, Boolean>? = null
        render {
            DeviceActionsSheet(
                device = DeviceSession("fixture", "Тестовое устройство", "Android", false, false, accessRole = "invited"),
                language = AppLanguage.RU,
                onDismiss = {}, onFullAccessChanged = { id, grant -> access = id to grant }, onMove = { moved = true },
                onRename = { renamed = true }, onConfirm = { deletions++ },
            )
        }.use {
            compose.onNodeWithText("Тестовое устройство").assertIsDisplayed()
            compose.onNodeWithText("Основное устройство").assertIsDisplayed()
            val rename = compose.onNode(hasText("Переименовать") and hasClickAction())
            val move = compose.onNode(hasText("В доп. устройства") and hasClickAction())
            val delete = compose.onNode(hasText("Удалить устройство") and hasClickAction())
            val renameBounds = rename.fetchSemanticsNode().boundsInRoot
            val moveBounds = move.fetchSemanticsNode().boundsInRoot
            val deleteBounds = delete.fetchSemanticsNode().boundsInRoot
            assertEquals(deleteBounds.width, renameBounds.width, 1f)
            assertEquals(deleteBounds.left, renameBounds.left, 1f)
            assertTrue(moveBounds.top >= renameBounds.bottom && moveBounds.bottom < deleteBounds.top)
            compose.onNodeWithText("Дать полный доступ").performClick()
            assertEquals("fixture" to true, access)
            saveImage("device-dialog-wide", includeDialogs = true)
            move.performClick()
            assertTrue(moved)
            rename.performClick()
            assertTrue(renamed)
            delete.performClick()
            compose.onNodeWithText("Удалить устройство?").assertIsDisplayed()
            compose.onNodeWithText("«Тестовое устройство»", substring = true).assertIsDisplayed()
            assertEquals(0, deletions)
            compose.onNodeWithText("Отмена").performClick()
            delete.assertIsDisplayed().performClick()
            assertEquals(0, deletions)
            compose.onNodeWithText("Удалить").performClick()
            assertEquals(1, deletions)
        }
    }

    @Test
    fun inviteSheetOnlySharesTheManualCodeAndProvidesACopyAction(): Unit = render {
        DeviceInviteSheet("DEMO1-DEMO2", null, AppLanguage.RU, {})
    }.use {
        compose.onNodeWithContentDescription("QR-код приглашения").assertDoesNotExist()
        val code = compose.onNodeWithText("DEMO1-DEMO2").assertIsDisplayed().fetchSemanticsNode()
        val copy = compose.onNodeWithText("Скопировать код").assertIsDisplayed()
        assertTrue(code.boundsInRoot.bottom < copy.fetchSemanticsNode().boundsInRoot.top)
        saveImage("device-invite", includeDialogs = true)
        copy.performClick()
        compose.onNodeWithText("Скопировано").assertIsDisplayed()
        Unit
    }

    @Test
    @Config(qualifiers = "w390dp-h844dp-mdpi")
    fun pairingCameraDenialOffersSettingsOrAnInviteForTheNewDevice() {
        var settings = 0
        var invitations = 0
        render {
            Box(Modifier.fillMaxSize().padding(horizontal = 21.dp), contentAlignment = androidx.compose.ui.Alignment.Center) {
                InviteQrCameraUnavailable(AppLanguage.RU, { settings++ }, { invitations++ })
            }
        }.use {
            compose.onNodeWithText("Нет доступа к камере").assertIsDisplayed()
            compose.onNodeWithText("QR-код нового устройства", substring = true).assertIsDisplayed()
            compose.onNodeWithText("введите его на новом устройстве", substring = true).assertIsDisplayed()
            saveImage("pairing-camera-denied")
            compose.onNodeWithText("Открыть настройки").performClick()
            assertEquals(1, settings)
            assertEquals(0, invitations)
            compose.onNodeWithText("Создать код приглашения").performClick()
            assertEquals(1, invitations)
        }
        render {
            InviteQrCameraUnavailable(AppLanguage.EN, null, { invitations++ })
        }.use {
            compose.onNodeWithText("Camera unavailable").assertIsDisplayed()
            compose.onNodeWithText("Open settings").assertDoesNotExist()
            compose.onNodeWithText("Create invite code").performClick()
            assertEquals(2, invitations)
        }
    }

    @Test
    fun pairingOwnerMustSelectAnActionAndConfirmTheMatchingDevice() {
        var scans = 0
        var invitations = 0
        render {
            DeviceInviteMethods(AppLanguage.RU, { scans++ }, { invitations++ }, {})
        }.use {
            compose.onNodeWithText("Сканировать QR-код").performClick()
            assertEquals(1, scans)
            assertEquals(0, invitations)
            compose.onNodeWithText("Создать код приглашения").performClick()
            assertEquals(1, invitations)
        }
        var approvals = 0
        var dismissals = 0
        render {
            DevicePairingDialog(DevicePairingReview.Confirm("32f9a109-4019-4c33-9acf-726543abcdef", "Android TV", fullAccess = true),
                AppLanguage.RU, { dismissals++ }, { approvals++ })
        }.use {
            compose.onNodeWithText("Android TV").assertIsDisplayed()
            compose.onNodeWithText("на знакомом устройстве", substring = true).assertDoesNotExist()
            compose.onNodeWithText("Устройство получит полный доступ к аккаунту.").assertIsDisplayed()
            compose.onNodeWithText("Отмена").performClick()
            assertEquals(1, dismissals)
            assertEquals(0, approvals)
            compose.onNodeWithText("Разрешить").performClick()
            assertEquals(1, approvals)
        }
    }

    @Test
    fun pairingCannotBeApprovedWhileSignedOutOrUsingAGuestSession() {
        val model = layoutViewModel()
        val runtime = org.robolectric.util.ReflectionHelpers.getField<com.noki.vpn.AppUiRuntime>(model, "runtime")
        val id = "32f9a109-4019-4c33-9acf-726543abcdef"
        runtime.uiState = russianState().copy(screenStack = listOf(AppDestination.LOGIN))
        model.reviewDevicePairing(id)
        assertTrue(model.uiState.inviteDeviceForm.pairingReview is DevicePairingReview.Error)
        model.approveDevicePairing()
        assertFalse(model.uiState.isAuthenticated)
        model.dismissDevicePairing()
        runtime.uiState = russianState().copy(isAuthenticated = true, currentDeviceAccessRole = "invited",
            screenStack = listOf(AppDestination.HOME))
        model.reviewDevicePairing(id)
        assertEquals(com.noki.vpn.AppDialog.AccessDenied, model.uiState.dialog)
        assertEquals(null, model.uiState.inviteDeviceForm.pairingReview)
        runtime.uiState = model.uiState.copy(dialog = null, inviteDeviceForm = model.uiState.inviteDeviceForm.copy(
            pairingReview = DevicePairingReview.Confirm(id, "Android TV", fullAccess = false)))
        model.approveDevicePairing()
        assertEquals(com.noki.vpn.AppDialog.AccessDenied, model.uiState.dialog)
        assertEquals(null, model.uiState.inviteDeviceForm.pairingReview)
    }

    @Test
    fun pairingQrExpiresAndCanBeRefreshedWithoutReusingTheOldRequest() {
        var starts = 0
        var cancelled = false
        render {
            PairingQrPanel(AppLanguage.RU, 250.dp, active = true) { ready ->
                if (++starts == 1) return@PairingQrPanel "Срок действия QR-кода истёк"
                ready("32f9a109-4019-4c33-9acf-726543abcdef")
                try {
                    kotlinx.coroutines.awaitCancellation()
                } finally {
                    cancelled = true
                }
            }
        }.use {
            compose.onNodeWithText("Срок действия QR-кода истёк").assertIsDisplayed()
            compose.onNodeWithText("Обновить QR-код").performClick()
            compose.waitUntil(4000) {
                compose.onAllNodesWithContentDescription("QR-код для входа").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithContentDescription("QR-код для входа").assertIsDisplayed()
            assertEquals(2, starts)
        }
        assertTrue(cancelled)
    }
}
