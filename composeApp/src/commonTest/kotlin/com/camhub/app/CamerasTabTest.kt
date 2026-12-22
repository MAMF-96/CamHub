package com.camhub.app

import com.camhub.app.media.MediaItem
import com.camhub.app.media.cameraOfFileName
import com.camhub.app.media.groupMediaByCamera
import com.camhub.app.model.CameraStreamKind
import com.camhub.app.model.RoomId
import com.camhub.app.model.SmartDevice
import com.camhub.app.model.onlineCameraCount
import com.camhub.app.ui.cameras.MAX_LIVE_TILES
import com.camhub.app.ui.cameras.normalizeGridColumns
import com.camhub.app.ui.cameras.planLiveTiles
import com.camhub.app.ui.settings.isValidHost
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CamerasTabTest {
    private fun cam(id: String, kind: CameraStreamKind?, online: Boolean = true, stream: String? = "http://x/$id", snap: String? = null) =
        SmartDevice(id, id, id, RoomId.ALL, isOnline = online, streamUrl = stream, snapshotUrl = snap, streamKind = kind)

    @Test fun onlyOnlineCamerasAreCounted() {
        assertEquals(1, listOf(cam("c1", CameraStreamKind.MJPEG), cam("c2", CameraStreamKind.RTSP, online = false)).onlineCameraCount())
    }

    @Test fun hostFieldTakesAddressesNotUrls() {
        listOf("192.168.1.50", "cam.local", "my-cam", "10.0.0.255").forEach { assertTrue(isValidHost(it), it) }
        listOf("", "192.168.1", "192.168.1.999", "http://10.0.0.2", "10.0.0.2/live", "10.0.0.2:80", "a b", "cam..local").forEach { assertFalse(isValidHost(it), it) }
    }

    @Test fun onlyStreamingKindsGoLive() {
        val cams = listOf(
            cam("rtsp", CameraStreamKind.RTSP), cam("hls", CameraStreamKind.HLS), cam("snap", CameraStreamKind.SNAPSHOT, stream = null, snap = "http://x/s.jpg"),
            cam("mjpeg", CameraStreamKind.MJPEG), cam("v720", CameraStreamKind.V720), cam("off", CameraStreamKind.MJPEG, online = false),
        )
        val live = planLiveTiles(cams, cams.map { it.id })
        assertEquals(setOf("mjpeg", "v720"), live)
    }

    @Test fun liveTilesAreLimitedToFourInVisibleOrder() {
        val cams = (1..7).map { cam("m$it", CameraStreamKind.MJPEG) }
        val live = planLiveTiles(cams, cams.map { it.id })
        assertEquals(MAX_LIVE_TILES, live.size)
        assertEquals(setOf("m1", "m2", "m3", "m4"), live)
        // Scrolled: only what is visible counts, and the first four of those win.
        assertEquals(setOf("m4", "m5", "m6", "m7"), planLiveTiles(cams, listOf("m4", "m5", "m6", "m7", "m1")).let { it - "m1" })
        assertEquals(4, planLiveTiles(cams, listOf("m4", "m5", "m6", "m7", "m1")).size)
    }

    @Test fun focusedCameraStaysAThumbnailAndFreesASlot() {
        val cams = (1..5).map { cam("m$it", CameraStreamKind.V720) }
        val live = planLiveTiles(cams, cams.map { it.id }, focusedId = "m1")
        assertFalse("m1" in live)
        assertEquals(setOf("m2", "m3", "m4", "m5"), live)
        assertTrue(planLiveTiles(cams, listOf("zzz", "m2"), max = 0).isEmpty())
    }

    @Test fun gridColumnsFallBackToTwo() {
        assertEquals(1, normalizeGridColumns(1)); assertEquals(4, normalizeGridColumns(4))
        assertEquals(2, normalizeGridColumns(3)); assertEquals(2, normalizeGridColumns(null))
    }

    @Test fun mediaFilesAreGroupedByCamera() {
        assertEquals("Front door", cameraOfFileName("CamHub_Front_door_20260105-163600.jpg"))
        assertEquals("Cup", cameraOfFileName("CamHub_Cup_SD_20260105_163600.avi"))
        assertEquals("", cameraOfFileName("random.jpg"))
        fun m(n: String, t: Long) = MediaItem(n, n, "image/jpeg", false, 1, t)
        val groups = groupMediaByCamera(listOf(
            m("CamHub_A_20260101-000001.jpg", 1), m("other.jpg", 99), m("CamHub_B_20260101-000002.jpg", 5), m("CamHub_A_20260102-000001.jpg", 7),
        ))
        assertEquals(listOf("A", "B", ""), groups.map { it.first })
        assertEquals(listOf(7L, 1L), groups.first().second.map { it.modifiedMs })
    }
}
