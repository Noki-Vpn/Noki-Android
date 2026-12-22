package com.noki.vpn.ui

import androidx.compose.ui.graphics.Color
import com.noki.vpn.data.GlassMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PersonalizationGlassModeSelectorTest {
    @Test fun `background easter egg requires ten taps within one burst and resets afterwards`() {
        val taps = BackgroundEasterEggTaps()
        repeat(9) { assertFalse(taps.tap(it * 100L)) }
        assertTrue(taps.tap(900))
        repeat(9) { assertFalse(taps.tap(1_000 + it * 100L)) }
        assertTrue(taps.tap(1_900))
        repeat(9) { assertFalse(taps.tap(2_000 + it * 100L)) }
        assertFalse(taps.tap(8_000))
        repeat(8) { assertFalse(taps.tap(8_100 + it * 100L)) }
        assertTrue(taps.tap(8_900))
    }

    @Test
    fun `full glass toggle maps to the two remaining modes`() {
        assertEquals(listOf(GlassMode.SIMPLE, GlassMode.FULL), GlassMode.entries)
        assertFalse(fullGlassEnabled(GlassMode.SIMPLE))
        assertTrue(fullGlassEnabled(GlassMode.FULL))
        assertEquals(GlassMode.SIMPLE, glassModeForFullGlassEnabled(false))
        assertEquals(GlassMode.FULL, glassModeForFullGlassEnabled(true))
    }

    @Test
    fun `glass modes map to rendering and transition policy`() {
        assertFalse(GlassMode.SIMPLE.liveGlassEnabled)
        assertTrue(GlassMode.SIMPLE.simpleTransitions)
        assertTrue(GlassMode.FULL.liveGlassEnabled)
        assertFalse(GlassMode.FULL.simpleTransitions)
    }

    @Test
    fun `simple mode hides connected Aurora`() {
        assertFalse(shouldShowConnectedAurora(liveGlassEnabled = false, connected = true))
        assertTrue(shouldShowConnectedAurora(liveGlassEnabled = true, connected = true))
        assertFalse(shouldShowConnectedAurora(liveGlassEnabled = true, connected = false))
    }

    @Test
    fun `appearance choice uses real Aurora without a VPN only in full mode`() {
        assertTrue(shouldShowConnectedAurora(liveGlassEnabled = true, connected = false,
            appearanceChooserVisible = true))
        assertFalse(shouldShowConnectedAurora(liveGlassEnabled = false, connected = false,
            appearanceChooserVisible = true))
        assertFalse(shouldShowConnectedAurora(liveGlassEnabled = false, connected = true,
            appearanceChooserVisible = true))
        assertFalse(shouldShowConnectedAurora(liveGlassEnabled = true, connected = false,
            appearanceChooserVisible = false))
    }

    @Test
    fun `home uses a solid backdrop in both appearance modes`() {
        assertEquals(Color(0xFF080B10), homeBackgroundColor(liveGlassEnabled = false))
        assertEquals(HomeBgBase, homeBackgroundColor(liveGlassEnabled = true))
    }

    @Test
    fun `simple mode makes glass surface fills opaque without changing rgb`() {
        val surface = Color(0x66335577)

        assertEquals(surface, glassSurfaceColor(surface, liveGlassEnabled = true))
        assertEquals(
            surface.copy(alpha = 1f),
            glassSurfaceColor(surface, liveGlassEnabled = false),
        )
    }

    @Test
    fun neutralPanelsUseTheCountryColorOnlyWithoutGlass() {
        for (tint in listOf(NokiGlassTint, NokiBgLighter.copy(alpha = .8f))) {
            assertEquals(Color(0xFF262626), glassSurfaceColor(tint, liveGlassEnabled = false))
            assertEquals(tint, glassSurfaceColor(tint, liveGlassEnabled = true))
        }
        assertEquals(NokiAccentPrimary, glassSurfaceColor(NokiAccentPrimary, liveGlassEnabled = false))
    }

    @Test
    fun `simple mode can use a dedicated opaque surface color`() {
        val glassSurface = Color(0x66335577)
        val simpleSurface = Color(0x8899AABB)

        assertEquals(
            glassSurface,
            glassSurfaceColor(glassSurface, liveGlassEnabled = true, simpleColor = simpleSurface),
        )
        assertEquals(
            simpleSurface.copy(alpha = 1f),
            glassSurfaceColor(glassSurface, liveGlassEnabled = false, simpleColor = simpleSurface),
        )
    }
}
