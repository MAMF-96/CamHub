package com.camhub.app

import com.camhub.app.platform.HotspotSearch
import com.camhub.app.platform.NearbyHotspot
import com.camhub.app.platform.isCameraHotspot
import com.camhub.app.presentation.CameraFinder
import com.camhub.app.presentation.CameraFinder.Outcome
import com.camhub.app.presentation.CameraFinder.Problem
import com.camhub.app.presentation.CameraFinder.State
import com.camhub.app.presentation.CameraWifi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** "Add camera" without a form. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class CameraFinderTest {
    private class Wifi(vararg near: NearbyHotspot, override var mayLook: Boolean = true, val passwords: Map<String, String> = emptyMap()) : CameraWifi {
        var search: HotspotSearch = HotspotSearch.Found(near.toList())
        val asked = mutableListOf<Boolean>()
        val joined = mutableListOf<Pair<String, String>>()
        override suspend fun nearby(ask: Boolean) = search.also { asked += ask }
        var left = 0
        override suspend fun join(ssid: String, password: String) = (passwords[ssid] ?: "") == password && joined.add(ssid to password)
        override fun leave() { left++ }
    }

    private fun near(ssid: String, secured: Boolean = false) = NearbyHotspot(ssid, secured)
    /** A camera answers once the phone is on its hotspot. */
    private fun finder(wifi: Wifi) = CameraFinder(testStorage(), { if (wifi.joined.isEmpty()) Outcome(0, emptySet()) else Outcome(1, setOf("at " + wifi.joined.last().first)) }, wifi)
    private fun TestScope.go(f: CameraFinder, step: CameraFinder.() -> Unit = { start(this@go) }): State { f.step(); advanceUntilIdle(); return f.state.value }

    @Test fun joinsTheOnlyCameraNearByItself() = runTest {
        val wifi = Wifi(near("Home", true), near("Nax_22000A000001"))
        assertEquals(State.Idle, go(finder(wifi)))
        assertEquals(listOf("Nax_22000A000001" to ""), wifi.joined)
    }

    @Test fun aCameraOnThisNetworkNeedsNoPermission() = runTest {
        val wifi = Wifi(mayLook = false)
        assertEquals(State.Idle, go(CameraFinder(testStorage(), { Outcome(1, setOf("cam")) }, wifi)))
        assertTrue(wifi.asked.isEmpty())
        // None here: only now it is asked for.
        wifi.search = HotspotSearch.NoPermission
        assertEquals(State.Failed(Problem.NO_PERMISSION), go(finder(wifi)))
        assertEquals(listOf(true), wifi.asked)
    }

    @Test fun asksOnlyWhatItCannotKnow() = runTest {
        val wifi = Wifi(near("GP12345678", true), near("PV-CC10W", true), passwords = mapOf("GP12345678" to "sesame123", "PV-CC10W" to "88888888"))
        val f = finder(wifi)
        val choice = go(f) as State.Choose
        assertEquals(2, choice.hotspots.size)
        assertEquals(State.AskPassword(choice.hotspots[0], wrong = false), go(f) { join(this@runTest, choice.hotspots[0], null) })
        assertEquals(State.AskPassword(choice.hotspots[0], wrong = true), go(f) { join(this@runTest, choice.hotspots[0], "wrong-one") })
        assertEquals(State.Idle, go(f) { join(this@runTest, choice.hotspots[0], "sesame123") })
        // The maker's password, and next time the remembered one.
        assertEquals(State.Idle, go(f) { join(this@runTest, choice.hotspots[1], null) })
        assertEquals(State.Idle, go(f) { join(this@runTest, choice.hotspots[0], null) })
        wifi.joined.clear()
        // By itself only for a camera that is still there; other ones are no reason to leave the home Wi-Fi.
        go(f) { rejoin(this@runTest, setOf("home camera")) }
        assertTrue(wifi.joined.isEmpty())
        go(f) { rejoin(this@runTest, setOf("at GP12345678")) }
        assertEquals(listOf("GP12345678" to "sesame123"), wifi.joined)
        // Of several hotspots the one of the camera asked for.
        wifi.joined.clear()
        assertEquals(State.Idle, go(f) { reach(this@runTest, "at PV-CC10W") })
        assertEquals(listOf("PV-CC10W" to "88888888"), wifi.joined)
    }

    @Test fun saysWhatIsWrong() = runTest {
        assertEquals(State.Failed(Problem.NOTHING_FOUND), go(finder(Wifi(near("Home", true)))))
        assertEquals(State.Failed(Problem.WIFI_OR_LOCATION_OFF), go(finder(Wifi().apply { search = HotspotSearch.Off })))
        val silent = Wifi(near("ZIOT_1"))
        assertEquals(State.Failed(Problem.NO_ANSWER), go(CameraFinder(testStorage(), { Outcome(0, emptySet()) }, silent)))
        assertEquals(1, silent.left, "does not stay on a Wi-Fi that is good for nothing")
        assertEquals(State.Failed(Problem.NOT_JOINED), go(finder(Wifi(near("ZIOT_1"), passwords = mapOf("ZIOT_1" to "x")))))
    }

    @Test fun knowsCameraNames() {
        listOf("Nax_22000A000001", "ZIOT-1", "PV-CC10W", "GP24500001", "HERO7 Black", "DGOK-123456-ABCDE", "FTYC123456ABCDE", "wifi_camera_ab12", "WIFICAMERA", "Soulear-1A2B", "HNDEC-NE3", "SJ8PRO_1a2b", "YDXJ_1234567", "DIRECT-abC1:ILCE-6000").forEach { assertTrue(isCameraHotspot(it), it) }
        listOf("Home", "AndroidAP", "DIRECT-ab-HP", "Vodafone-1234", "GPS", "DIRECT-cd-SONY-TV", "SJ Home").forEach { assertFalse(isCameraHotspot(it), it) }
    }
}
