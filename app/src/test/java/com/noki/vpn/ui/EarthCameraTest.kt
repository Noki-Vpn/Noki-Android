package com.noki.vpn.ui

import androidx.compose.ui.geometry.Offset
import com.noki.vpn.AppDestination
import com.noki.vpn.AppUiState
import com.noki.vpn.data.ServerSelectionMode
import com.noki.vpn.data.UserProfile
import com.noki.vpn.data.VpnConnectionState
import java.io.DataInputStream
import java.io.File
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class EarthCameraTest {
    private val dir = File("src/main/assets/earth")
    private val manifest = JSONObject(dir.resolve("manifest.json").readText())
    private val reference = manifest.getJSONObject("cameras").getJSONObject("overview")
    private val overview = EarthCamera.fromManifest(reference)
    private val lens = tan(reference.getDouble("fovY") / 2).toFloat()
    private val wideAspects = listOf(4f / 3, 1.6f, 5f / 3, 16f / 9)
    private val point = EarthCountryPoint(.43f, .99f, 1.001f)

    @Test fun landscapeRendersAtNativeFullHdWithBoundedBuffers() {
        assertEquals(1f, earthRenderScale(1280, 720, false), 0f)
        assertEquals(1f, earthRenderScale(1920, 1080, false), 0f)
        assertEquals(.5f, earthRenderScale(3840, 2160, false), .00001f)
        assertEquals(896f, earthRenderScale(1920, 1080, true) * 1920f, .01f)
        assertEquals(1440f, earthRenderScale(1080, 2400, false) * 2400f, .01f)
    }

    @Test fun cameraStopsAndRestartsWithoutJumping() {
        val flight = EarthFlight(overview)
        val now = 15_000_000L
        flight.retarget(point.camera(overview), now)
        val mid = now + EarthFlight.DURATION_NANOS / 2
        val before = flight.camera(mid)
        assertTrue(flight.moving)
        assertNotEquals(overview.distance, before.distance)
        flight.retarget(overview, mid)
        val after = flight.camera(mid)
        assertEquals(before.distance, after.distance, .0001f)
        assertEquals(before.longitude, after.longitude, .0001f)
        assertEquals(before.latitude, after.latitude, .0001f)
        assertEquals(overview, flight.camera(mid + EarthFlight.DURATION_NANOS))
        assertFalse(flight.moving)
        flight.retarget(point.camera(overview), mid + 2_000_000_000L, immediate = true)
        assertFalse(flight.moving)
        assertEquals(point.camera(overview), flight.camera(mid + 2_000_000_000L))
    }

    private fun EarthCountryPoint.project(camera: EarthCamera, aspect: Float): Offset {
        val delta = longitude - camera.longitude
        val facing = sin(camera.latitude) * sin(latitude) + cos(camera.latitude) * cos(latitude) * cos(delta)
        assertTrue(facing * camera.distance >= 1.016f)
        val depth = camera.distance - radius * facing
        val x = cos(latitude) * sin(delta)
        val y = cos(camera.latitude) * sin(latitude) - sin(camera.latitude) * cos(latitude) * cos(delta)
        val projected = Offset(x, y) * (radius / (2 * lens * depth)) - camera.shift
        return Offset(.5f + projected.x / aspect, .5f - projected.y)
    }

    @Test fun portraitKeepsTheOriginalCloseViewBelowTheReadings() {
        for (aspect in listOf(.46f, .625f, .75f)) {
            val camera = earthCamera(overview, aspect, point, emptyList(), lens, wide = false)
            val marker = point.project(camera, aspect)
            assertEquals(.5f, marker.x, .001f)
            assertEquals(.525f, marker.y, .001f)
            assertEquals(2.2f, camera.distance, .001f)
            val horizon = .5f + camera.shift.y - 1f / (2 * lens * sqrt(camera.distance * camera.distance - 1f))
            assertTrue(horizon > .20f)
        }
    }

    @Test fun wideOverviewAndCountriesKeepTheSameHorizonClearOfTheControls() {
        val relief = 1f + manifest.getJSONObject("atlas").getDouble("heightRange").toFloat()
        val countries = listOf(point, EarthCountryPoint(-.4f, 1.15f, 1.016f), EarthCountryPoint(2.4f, -.6f, 1f))
        for (aspect in wideAspects) {
            val automatic = earthCamera(overview, aspect, null, emptyList(), lens, wide = true)
            val radius = relief / (2 * lens * sqrt(automatic.distance * automatic.distance - relief * relief))
            val centerX = .5f - automatic.shift.x / aspect
            val centerY = .5f + automatic.shift.y
            assertTrue(centerX - radius / aspect > .49f)
            assertTrue(centerX + radius / aspect > 1f)
            assertTrue(centerY - radius in 0.03f..0.08f)
            assertTrue(centerY + radius > 1f)
            for (country in countries) {
                val camera = earthCamera(overview, aspect, country, emptyList(), lens, wide = true)
                assertEquals(automatic.distance, camera.distance, .001f)
                assertEquals(automatic.shift, camera.shift)
                val marker = country.project(camera, aspect)
                assertEquals(.755f, marker.x, .001f)
                assertEquals(.48f, marker.y, .001f)
            }
        }
    }

    @Test fun widePolarMarkersRemainCenteredWhenTheCloseViewWouldTurnPastThePole() {
        for (aspect in wideAspects) {
            for (latitude in listOf(1.38f, -1.4f)) {
                val country = point.copy(latitude = latitude)
                val camera = earthCamera(overview, aspect, country, emptyList(), lens, wide = true)
                val marker = country.project(camera, aspect)
                assertEquals(.755f, marker.x, .001f)
                assertEquals(.48f, marker.y, .001f)
            }
        }
    }

    @Test fun wideMultiHopKeepsBothMarkersAndTheArcInTheRightPane() {
        for (aspect in wideAspects) {
            for (start in listOf(EarthCountryPoint(.32f, 1f, 1f), EarthCountryPoint(-2.1f, .6f, 1f))) {
                val arc = start.routeTo(point)
                val camera = earthCamera(overview, aspect, point, arc, lens, wide = true)
                val radius = 1f / (2 * lens * sqrt(camera.distance * camera.distance - 1f))
                assertTrue(.5f - (camera.shift.x + radius) / aspect > .49f)
                for (p in arc) {
                    val projected = p.project(camera, aspect)
                    assertTrue(projected.x in 0.52f..0.98f)
                    assertTrue(projected.y in 0.05f..0.95f)
                }
            }
        }
    }

    @Test fun automaticLocationDoesNotExposeAStaleCountry() {
        val state = AppUiState(userProfile = UserProfile(
            serverSelectionMode = ServerSelectionMode.AUTO, actualCountryCode = "lv",
        ))
        assertNull(homeEarthView(state, wide = false, animate = true).country)
        assertEquals("LV", homeEarthView(state.copy(connectionState = VpnConnectionState.CONNECTED), false, true).country)
        val manual = state.copy(userProfile = state.userProfile.copy(
            serverSelectionMode = ServerSelectionMode.COUNTRY, selectedCountryCode = "de",
        ))
        assertEquals("DE", homeEarthView(manual, false, false).country)
    }

    @Test fun onlyACountryChangeStartsAFlight() {
        val state = AppUiState(
            screenStack = listOf(AppDestination.HOME),
            connectionState = VpnConnectionState.CONNECTED,
            userProfile = UserProfile(serverSelectionMode = ServerSelectionMode.COUNTRY,
                selectedCountryCode = " lv ", actualCountryCode = "DE"),
        )
        val lv = homeEarthView(state, wide = false, animate = true)
        assertEquals("LV", lv.country)
        assertFalse(lv.shouldFlyFrom(null))
        for (page in AppDestination.entries) {
            val next = homeEarthView(state.copy(screenStack = listOf(page)), false, true)
            assertEquals(lv, next)
            assertFalse(next.shouldFlyFrom(lv))
        }
        val server = state.userProfile.copy(selectedCountryCode = "LV", selectedServerCode = "lv-2")
        assertFalse(homeEarthView(state.copy(userProfile = server), false, true).shouldFlyFrom(lv))
        val de = homeEarthView(state.copy(userProfile = server.copy(selectedCountryCode = "de")), false, true)
        assertTrue(de.shouldFlyFrom(lv))
        assertTrue(de.copy(entry = "FR").shouldFlyFrom(de))
        assertFalse(de.copy(animate = false).shouldFlyFrom(lv))
        assertFalse(de.copy(wide = true).shouldFlyFrom(de))
        assertFalse(de.shouldFlyFrom(null))
    }

    @Test fun routeCrossingTheDatelineTakesTheShortArc() {
        val start = EarthCountryPoint(3.1f, 0f, 1f)
        val end = EarthCountryPoint(-3.1f, 0f, 1f)
        val arc = start.routeTo(end)
        assertEquals(start, arc.first())
        assertEquals(end, arc.last())
        assertTrue(arc.all { kotlin.math.abs(it.longitude) >= 3.09f })
        assertTrue(arc[arc.size / 2].radius > 1f)
    }

    @Test fun packagedCountriesContainMarkersAndRealOutlines() {
        val markers = mutableSetOf<String>()
        val outlines = mutableSetOf<String>()
        DataInputStream(dir.resolve("countries.bin").inputStream().buffered()).use { data ->
            assertEquals(1, data.readInt())
            repeat(data.readInt()) {
                markers += data.readUTF()
                assertTrue(data.readFloat().isFinite() && data.readFloat().isFinite())
                assertTrue(data.readFloat() in 1f..1.02f)
            }
            repeat(data.readInt()) {
                val code = data.readUTF()
                repeat(data.readInt()) {
                    val count = data.readInt()
                    if (count > 3) outlines += code
                    assertEquals(count * 12, data.skipBytes(count * 12))
                }
            }
            assertEquals(-1, data.read())
        }
        assertTrue(markers.intersect(outlines).containsAll(listOf("LV", "DE", "NL", "FI", "US", "JP")))
        assertTrue(dir.resolve(manifest.getJSONObject("atlas").getString("file")).isFile)
    }
}
