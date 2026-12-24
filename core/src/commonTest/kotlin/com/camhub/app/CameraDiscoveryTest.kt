package com.camhub.app

import com.camhub.app.discovery.CameraAutoScanner
import com.camhub.app.discovery.CameraDetector
import com.camhub.app.discovery.CameraDiscoveryStore
import com.camhub.app.discovery.FoundCamera
import com.camhub.app.discovery.FoundCameraKind
import com.camhub.app.discovery.filterFoundCameras
import com.camhub.app.discovery.mergeFoundCameras
import com.camhub.app.model.IntegrationConfig
import com.camhub.app.model.IntegrationKind
import com.camhub.app.platform.SystemNotifier
import com.camhub.app.storage.PreferencesStorage
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private class FakePrefs : PreferencesStorage {
    val blobs = mutableMapOf<String, String>()
    override val languageCode: StateFlow<String> = MutableStateFlow("en")
    override val isDarkTheme: StateFlow<Boolean> = MutableStateFlow(true)
    override fun setLanguageCode(code: String) = Unit
    override fun setDarkTheme(dark: Boolean) = Unit
    override fun readBlob(key: String): String? = blobs[key]
    override fun writeBlob(key: String, value: String) { blobs[key] = value }
}

private class FakeNotifier : SystemNotifier {
    val sent = mutableListOf<Pair<String, String>>()
    override fun notify(title: String, body: String, tag: String, image: ByteArray?) { sent += title to body }
    override fun requestPermission() = Unit
}

private fun hit(kind: FoundCameraKind, host: String, port: Int, label: String = "Camera $host") = FoundCamera.of(kind, host, port, label)
private fun integration(kind: IntegrationKind, host: String, port: Int = kind.defaultPort) = IntegrationConfig("i-$host", kind, "x", host, port)

@OptIn(ExperimentalCoroutinesApi::class)
class CameraDiscoveryTest {
    @Test
    fun probesOfOneHostCollapseIntoOneCamera() {
        val merged = mergeFoundCameras(listOf(
            hit(FoundCameraKind.RTSP, "192.168.1.20", 554),
            hit(FoundCameraKind.ONVIF, "192.168.1.20", 8000, "Acme Cam").copy(path = "/onvif/dev"),
            hit(FoundCameraKind.MJPEG, "192.168.1.20", 80),
            hit(FoundCameraKind.MJPEG, "192.168.1.3", 8080),
        ))
        assertEquals(listOf("192.168.1.3", "192.168.1.20"), merged.map { it.host }, "sorted numerically, one per host")
        val cam = merged.last()
        assertEquals(FoundCameraKind.ONVIF, cam.kind)
        assertEquals(8000, cam.port)
        assertEquals("Acme Cam", cam.label)
        assertEquals("camera://192.168.1.20:8000/onvif/dev", cam.pairAddress)
        assertTrue(cam.detail.startsWith("ONVIF + MJPEG + RTSP"), cam.detail)
    }

    @Test
    fun rtspOnlyCameraIsPairedOnTheDefaultPortAndV720IsASeparateFamily() {
        val merged = mergeFoundCameras(listOf(
            hit(FoundCameraKind.RTSP, "192.168.169.1", 554),
            hit(FoundCameraKind.V720, "192.168.169.1", 6123, "Nax_22000A000001"),
        ))
        assertEquals(2, merged.size)
        assertEquals("camera://192.168.169.1", merged.first { !it.isV720 }.pairAddress)
        assertEquals("v720://192.168.169.1:6123", merged.first { it.isV720 }.pairAddress)
    }

    @Test
    fun alreadyAddedAndDismissedAreFilteredOut() {
        val all = mergeFoundCameras(listOf(
            hit(FoundCameraKind.ONVIF, "10.0.0.5", 8000), hit(FoundCameraKind.RTSP, "10.0.0.6", 554),
            hit(FoundCameraKind.V720, "192.168.169.1", 6123), hit(FoundCameraKind.MJPEG, "10.0.0.7", 8080),
        ))
        val out = filterFoundCameras(
            all,
            integrations = listOf(integration(IntegrationKind.CAMERA, "10.0.0.5", 8000), integration(IntegrationKind.CAMERA, "10.0.0.6"), integration(IntegrationKind.PV_NOVATEK, "10.0.0.7")),
            dismissed = emptySet(),
        )
        // One address is one camera, whatever way it was added.
        assertEquals(listOf("v720://192.168.169.1"), out.map { it.id })
        val dismissed = filterFoundCameras(all, emptyList(), setOf("camera://10.0.0.5", "v720://192.168.169.1"))
        assertEquals(listOf("camera://10.0.0.6", "camera://10.0.0.7"), dismissed.map { it.id }.sorted())
        // A dismissed camera does not come back under another name.
        assertTrue(filterFoundCameras(listOf(hit(FoundCameraKind.DVRIP, "10.0.0.5", 34567)), emptyList(), setOf("camera://10.0.0.5")).isEmpty())
        // Several ways to one camera: the best one, once.
        assertEquals(listOf(FoundCameraKind.ONVIF), filterFoundCameras(listOf(hit(FoundCameraKind.DVRIP, "10.0.0.8", 34567), hit(FoundCameraKind.ONVIF, "10.0.0.8", 80)), emptyList(), emptySet()).map { it.kind })
    }

    /** Known by its ID: two addresses, or a new one, are still one camera. */
    @Test
    fun camerasWithAnIdAreOne() {
        fun at(host: String) = FoundCamera.of(FoundCameraKind.PPPP, host, 32108, "DGOK-123456-ABCDE")
        assertEquals(listOf("10.0.0.5"), filterFoundCameras(listOf(at("10.0.0.5"), at("10.0.0.6")), emptyList(), emptySet()).map { it.host })
        val added = integration(IntegrationKind.PPPP, "10.0.0.5").copy(name = "DGOK-123456-ABCDE")
        assertTrue(filterFoundCameras(listOf(at("10.0.0.6")), listOf(added), emptySet()).isEmpty())
        assertTrue(filterFoundCameras(listOf(at("10.0.0.6")), emptyList(), setOf("pppp://DGOK-123456-ABCDE")).isEmpty())
    }

    @Test
    fun scanNotifiesOnlyAboutCamerasNeverSeenBefore() = runTest {
        val prefs = FakePrefs()
        val store = CameraDiscoveryStore(prefs)
        val notifier = FakeNotifier()
        val ints = MutableStateFlow(listOf(integration(IntegrationKind.CAMERA, "10.0.0.5")))
        var hits = listOf(hit(FoundCameraKind.ONVIF, "10.0.0.5", 80), hit(FoundCameraKind.RTSP, "10.0.0.6", 554), hit(FoundCameraKind.RTSP, "10.0.0.6", 554))
        val scanner = CameraAutoScanner(backgroundScope, store, ints, CameraDetector { hits.asFlow() }, notifier, now = { 1_000L })

        val first = scanner.scanNow()
        assertEquals(listOf("camera://10.0.0.6"), first.map { it.id }, "added camera excluded, duplicates collapsed")
        assertEquals(1, notifier.sent.size)
        assertTrue(notifier.sent.single().second.contains("10.0.0.6"))
        assertEquals(1_000L, scanner.lastScan.value)

        scanner.scanNow()
        assertEquals(1, notifier.sent.size, "same camera again: no second notification")

        hits = hits + hit(FoundCameraKind.V720, "192.168.169.1", 6123, "Nax_1")
        scanner.scanNow()
        assertEquals(2, notifier.sent.size)
        assertTrue(notifier.sent.last().second.contains("Nax_1") && !notifier.sent.last().second.contains("10.0.0.6"))

        store.dismiss("camera://10.0.0.6")
        assertEquals(listOf("v720://192.168.169.1"), scanner.scanNow().map { it.id })

        // The "seen" and "dismissed" sets survive a restart.
        val reloaded = CameraDiscoveryStore(prefs).settings.value
        assertEquals(setOf("camera://10.0.0.6"), reloaded.dismissed)
        assertEquals(setOf("camera://10.0.0.6", "v720://192.168.169.1"), reloaded.notified)
    }

    @Test
    fun notificationsOffStillMarksCamerasAsSeenButStaysSilent() = runTest {
        val store = CameraDiscoveryStore(FakePrefs()).also { it.setNotifications(false) }
        val notifier = FakeNotifier()
        val scanner = CameraAutoScanner(backgroundScope, store, MutableStateFlow(emptyList()), CameraDetector { listOf(hit(FoundCameraKind.RTSP, "10.0.0.9", 554)).asFlow() }, notifier)
        assertEquals(1, scanner.scanNow().size)
        assertTrue(notifier.sent.isEmpty())
        assertEquals(setOf("camera://10.0.0.9"), store.settings.value.notified)
    }

    @Test
    fun defaultsMatchTheSpec() {
        val s = CameraDiscoveryStore(FakePrefs())
        assertTrue(s.settings.value.autoScan && s.settings.value.notifications)
        assertEquals(15, s.settings.value.intervalMinutes)
        s.setIntervalMinutes(7)
        assertEquals(15, s.settings.value.intervalMinutes, "only 5/15/30/60 are accepted")
        s.setIntervalMinutes(60)
        assertEquals(60, s.settings.value.intervalMinutes)
    }
}
