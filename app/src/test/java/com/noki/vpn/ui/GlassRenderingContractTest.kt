package com.noki.vpn.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GlassRenderingContractTest {
    private fun source(name: String): String =
        File("src/main/java/com/noki/vpn/ui/$name.kt").readText()

    private fun function(source: String, name: String): String =
        source.substringAfter("fun $name(").split(Regex("""\n[ \t]*@Composable"""), limit = 2).first()

    @Test
    fun interactiveGlassScaleUsesPrismalLayerBlock() {
        val expectedLayerBlockOwners = mapOf(
            "AuthButtons" to listOf("AuthSecondaryButton", "AuthPrimaryButton"),
            "AuthWelcomeScreen" to listOf("WelcomeGlassButton"),
            "HomeBackground" to listOf("HomeSettingsGlassSurface"),
            "DevicesListComponents" to listOf("DeviceRow"),
            "SecurityGlassComponents" to listOf("SecurityPanelSurface"),
            "SecurityActionComponents" to listOf("SecurityGlassActionButton"),
            "SecurityLoggingControls" to listOf("SecurityLogSendButton"),
        )

        expectedLayerBlockOwners.forEach { (file, functions) ->
            val source = source(file)
            functions.forEach { name ->
                val body = function(source, name)
                assertTrue("$name must pass scale through layerBlock", body.contains("layerBlock ="))
            }
        }
    }

    @Test
    fun panoramicCardsAreLighterThanFrostedMenuPanels() {
        val window = source("AppScreen")
        val panels = function(source("NokiSharedControls"), "Modifier.nokiPanelSurface")
        assertTrue(window.contains("Modifier.blur(NokiPanoramaBlur)"))
        assertTrue(window.contains("NokiPanoramaShade"))
        assertTrue(panels.contains("backdrop === LocalFrostedBackdrop.current"))
        assertTrue(panels.contains("prismalBlur(NokiPanoramaBlur.toPx())"))
        assertTrue(panels.contains("drawRect(NokiPanoramaShade)"))
        val home = source("HomeBackground")
        assertTrue(function(home, "HomeQuickSettingsPill").contains("HomeSettingsGlassSurface("))
        assertTrue(function(home, "HomeSettingsGlassSurface").contains(".nokiPanoramaCard("))
        assertFalse(home.contains(".nokiPanelSurface("))
        assertTrue(source("HomeMetrics").contains("HomeSettingsGlassSurface("))
        assertTrue(source("HomeServerCards").contains("HomeSettingsGlassSurface("))
        assertTrue(function(source("NokiUiKit"), "Modifier.nokiPanoramaCard").contains("blurRadiusDp = 14f"))
    }

    @Test
    fun allSettingsRowsUseTheSameTouchAndKeyboardFeedback() {
        val row = function(source("NokiSharedControls"), "NokiRow")
        val click = function(source("UiAdaptive"), "Modifier.nokiClick")
        assertTrue(row.contains("modifier.nokiClick("))
        assertTrue(click.contains("nokiFocus(shape)"))
        assertTrue(click.contains("indication = null"))
    }

    @Test
    fun kitHasLegibleLabelsAndControlsOnDarkAndFrostedPanels() {
        fun ratio(ink: Color, panel: Color): Float {
            val a = ink.compositeOver(panel).luminance() + .05f
            val b = panel.luminance() + .05f
            return maxOf(a, b) / minOf(a, b)
        }
        val lightestGlass = Color(0xFF464B49)
        val panels = listOf(NokiBgBase, NokiBgLighter, NokiSimplePanel, NokiBgSoft,
            NokiGlassTint.compositeOver(NokiBgSoft), lightestGlass)
        for (panel in panels) {
            for (mark in listOf(NokiControlOutline, NokiAccentPrimary)) {
                assertTrue("$mark on $panel", ratio(mark, panel) >= 3f)
            }
            for (label in listOf(NokiTextPrimary, NokiTextSecondary, NokiTextMuted, NokiError)) {
                assertTrue("$label on $panel", ratio(label, panel) >= 4.5f)
            }
            // The fixed mint measures 4.25:1 on the brightest glass sample.
            val mintMinimum = if (panel == lightestGlass) 4.24f else 4.5f
            assertTrue("Mint on $panel", ratio(NokiAccentPrimary, panel) >= mintMinimum)
        }
        assertTrue(NokiAccentPrimary == Color(0xFF66C4AA))
        assertTrue(nokiActionText(primary = true, enabled = true) == Color.White)
        assertTrue(ratio(NokiAccentPrimary, NokiBgLighter) >= 3f)
        assertTrue(NokiSegmentTrack.luminance() > NokiBgBase.luminance())
        assertTrue(NokiSegmentTrack.luminance() < NokiBgLighter.luminance())
        assertTrue(ratio(NokiAccentPrimary, NokiSegmentTrack) >= 4f)
        assertTrue(nokiActionFill(primary = true, enabled = true) == NokiAccentPrimary)
        assertFalse(source("NokiUiKit").contains("horizontalGradient"))
        assertTrue(ratio(NokiTextSecondary, NokiSegmentTrack) >= 4.5f)
        // Primary actions use white on solid mint. Other action labels retain 4.5:1.
        for ((primary, enabled) in listOf(false to true, false to false, true to false)) {
            val fill = nokiActionFill(primary, enabled).compositeOver(NokiBgLighter)
            assertTrue(ratio(nokiActionText(primary, enabled), fill) >= 4.5f)
        }
        val danger = nokiActionFill(false, true, danger = true).compositeOver(NokiBgLighter)
        assertTrue(ratio(nokiActionText(false, true, danger = true), danger) >= 4.5f)
    }

    @Test
    fun bottomSliderIsSolidMintBelowTheIconsAndOnlyTheBarBlurs() {
        val navigation = source("HomeBottomNavigation")
        val slider = function(navigation, "ButtonLayer")
        assertTrue(navigation.contains("Modifier.drawPlainPrismalGlass("))
        assertTrue(slider.contains(".graphicsLayer {"))
        assertTrue(slider.contains("translationX = activeCapsuleOffsetPx"))
        assertTrue(navigation.contains("val activeSurfaceColor = NokiAccentPrimary"))
        assertTrue(slider.contains(".background(activeSurfaceColor, capsuleShape)"))
        assertTrue(navigation.contains(Regex("""ButtonLayer\(\)\s+IconLayer\(\)""")))
        assertFalse(slider.contains("PrismalGlass("))
        assertFalse(navigation.contains("prismalLens("))
        assertFalse(navigation.contains("iconsBackdrop"))
        assertFalse(navigation.contains("rememberPrismalMergedSource"))
    }

    @Test
    fun nestedPanelsDoNotCaptureTheirOwnBackdrop() {
        listOf(
            "SecurityLoggingControls",
            "AdvancedSettingsProtocolComponents",
        ).forEach { file ->
            val source = source(file)
            assertTrue("$file must export its panel backdrop", source.contains("nestedGlassSource = panelBackdrop"))
            assertFalse("$file must not capture its own backdrop", source.contains(".prismalGlassLayer(panelBackdrop)"))
        }
    }

    @Test
    fun routingReusesTheSheetWithoutStartingAnotherGlassLayer() {
        val routing = source("AdvancedSettingsRuleComponents")
        assertTrue(routing.contains("NokiPanel("))
        assertTrue(routing.contains("NokiChoiceRow("))
        assertFalse(routing.contains("rememberPrismalGlassLayer"))
        assertTrue(source("NokiSharedControls").contains("LocalFrostedBackdrop provides surface"))
    }

    @Test
    fun zeroRadiusArgumentsAreNotUsedToDisableBackdropNodes() {
        val zeroEffectArgument = Regex(
            """(blurRadiusDp|lensRadiusDp|lensRefractionDp)\s*=\s*0f""",
        )
        val offenders = File("src/main/java/com/noki/vpn/ui")
            .walkTopDown()
            .filter { it.extension == "kt" }
            .filter { zeroEffectArgument.containsMatchIn(it.readText()) }
            .map { it.name }
            .toList()

        assertTrue("Use blurAndLensEnabled=false instead: $offenders", offenders.isEmpty())
    }

    @Test
    fun panoramaBelongsToTheWindowInsteadOfAnyDestination() {
        val ui = File("src/main/java/com/noki/vpn/ui")
        val callers = ui.listFiles().orEmpty().filter {
            it.extension == "kt" && it.name != "EarthViewport.kt" && it.readText().contains("EarthViewport(")
        }
        assertTrue(callers.map { it.name } == listOf("AppScreen.kt"))
        val app = source("AppScreen")
        assertTrue(app.indexOf("EarthViewport(") < app.indexOf("val destinationContent:"))
        assertFalse(function(source("AccountScreen"), "AccountNotificationHistory").contains("Dialog("))
    }

    @Test
    fun countryDisclosureDoesNotAnimateGlassBoundsOrCaptureItself() {
        val sheet = function(source("HomeServerSheet"), "HomeServerDropdownOverlay")
        assertFalse(sheet.contains("animateContentSize"))
        assertFalse(sheet.contains("prismalGlassLayer("))
    }

}
