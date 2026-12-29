package com.noki.vpn.ui

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.noki.vpn.AppUiState
import com.noki.vpn.MainViewModel
import com.noki.vpn.data.AppLanguage
import com.noki.vpn.data.PersonalizationSettings
import com.noki.vpn.vpn.AppVpnServiceTestFixture.InMemoryAndroidKeyStore
import com.styropyr0.prismal.sources.rememberPrismalGlassLayer
import java.io.File
import java.security.Provider
import java.security.Security
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w512dp-h1108dp-xxhdpi")
internal abstract class AdaptiveScreenLayoutFixture {
    @get:Rule val compose = createEmptyComposeRule()
    protected lateinit var activity: ComponentActivity
        private set

    @Before
    fun provideInMemoryAndroidKeyStore() {
        android.provider.Settings.Secure.putString(
            RuntimeEnvironment.getApplication().contentResolver,
            android.provider.Settings.Secure.ANDROID_ID,
            "noki-layout-test",
        )
        Security.addProvider(object : Provider("NokiAdaptiveScreenTest", 1.0, "Test-only Android keystore") {
            init { put("KeyStore.AndroidKeyStore", InMemoryAndroidKeyStore::class.java.name) }
        })
    }

    @After
    fun removeInMemoryAndroidKeyStore() {
        Security.removeProvider("NokiAdaptiveScreenTest")
    }

    protected fun russianState() = com.noki.vpn.SettingsPreparedStatePolicy.withPreparedSettingsState(
        AppUiState(personalizationSettings = PersonalizationSettings(language = AppLanguage.RU)),
    )

    protected fun layoutViewModel() = MainViewModel(RuntimeEnvironment.getApplication(), SavedStateHandle()).also {
        // Layout uses the supplied state; keep account bootstrap/network work out of this UI fixture.
        it.viewModelScope.cancel()
    }

    protected fun render(content: @Composable () -> Unit): AutoCloseable {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        activity = controller.get()
        activity.setContent {
            NokiTheme {
                Box(Modifier.fillMaxSize().background(NokiBgBase)) { content() }
            }
        }
        compose.waitForIdle()
        return AutoCloseable { controller.pause().stop().destroy() }
    }

    protected fun renderHome(state: AppUiState = AppUiState(
        personalizationSettings = PersonalizationSettings(language = AppLanguage.RU),
    )): AutoCloseable {
        val viewModel = layoutViewModel()
        return render {
            HomeScreen(
                state = state,
                viewModel = viewModel, onConnectClicked = {}, onDisconnectClicked = {},
                sharedBackdrop = rememberPrismalGlassLayer(), liveGlassEnabled = false,
                showBackground = false,
                // The shared navigation's RuntimeShader requires hardware rendering.
                showBottomNavigation = false,
            )
        }
    }

    protected fun renderProfile(
        invited: Boolean = false,
        profile: () -> com.noki.vpn.data.UserProfile = { com.noki.vpn.data.UserProfile() },
        notifications: List<com.noki.vpn.data.BackendAppNotification> = emptyList(),
        onCampaign: (com.noki.vpn.data.BackendAppNotification) -> Unit = {},
        onDelete: (String) -> Unit = {},
        checkout: () -> com.noki.vpn.PaymentCheckoutState = { com.noki.vpn.PaymentCheckoutState() },
        applyPromo: (String) -> Unit = {},
        clearPromo: () -> Unit = {},
        logout: () -> Unit = {},
        denied: () -> Unit = {},
    ) = render {
        AccountScreen(
            state = AppUiState(
                userProfile = profile(),
                paymentCheckout = checkout(),
                currentDeviceAccessRole = if (invited) "invited" else "owner",
                appNotificationHistory = notifications,
                personalizationSettings = PersonalizationSettings(language = AppLanguage.RU),
            ),
            sharedBackdrop = null, liveGlassEnabled = false,
            onPersonalizationClicked = {}, onPlansClicked = {}, onDevicesClicked = {}, onSupportClicked = {},
            onSecurityClicked = {}, onNotificationsClicked = {}, onNotificationDeleted = onDelete,
            onCampaignClicked = onCampaign,
            onPaymentHistoryClicked = {}, onApplyPromoCode = applyPromo, onClearPromoCode = clearPromo,
            onRequestLogout = logout, onLogoutConfirmed = {},
            onDeleteAccountClicked = {}, onAccessDenied = denied, onDismissDialog = {}, onConfirmDialog = {},
        )
    }

    protected fun checkActionAspect(text: String) {
        val bounds = compose.onNode(hasText(text) and hasClickAction()).fetchSemanticsNode().boundsInRoot
        assertTrue("Action must scale with its width", bounds.height / bounds.width > 0.145f)
        compose.onNode(hasText(text) and hasClickAction()).assertIsDisplayed()
    }

    protected fun assertSimplePanel(left: Float, y: Float) {
        val inset = 9f * activity.resources.displayMetrics.density
        withRenderedBitmap { bitmap ->
            assertEquals("Opaque simple panel", Color(0xFF262626).toArgb(),
                bitmap.getPixel((left + inset).toInt(), y.toInt()))
        }
    }

    protected fun assertSharedBalance(expected: Float) {
        compose.onNode(androidx.compose.ui.test.hasProgressBarRangeInfo(
            androidx.compose.ui.semantics.ProgressBarRangeInfo(expected, 0f..1f),
        ), useUnmergedTree = true).assertIsDisplayed()
    }

    protected fun saveImage(name: String, includeDialogs: Boolean = false) {
        val directory = File("build-compose-2026/reports/ui-layout").apply { mkdirs() }
        File(directory, "$name.png").outputStream().use { output ->
            withRenderedBitmap(includeDialogs) { bitmap ->
                bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output)
            }
        }
    }

    protected fun withRenderedBitmap(includeDialogs: Boolean = false, check: (android.graphics.Bitmap) -> Unit) {
        compose.runOnIdle {
            val view = if (includeDialogs) {
                org.robolectric.shadow.api.Shadow.extract<org.robolectric.shadows.ShadowWindowManagerImpl>(
                    activity.windowManager,
                ).views.last()
            } else activity.window.decorView
            val bitmap = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
            try {
                view.draw(android.graphics.Canvas(bitmap))
                check(bitmap)
            } finally {
                bitmap.recycle()
            }
        }
    }
}
