package com.camhub.app.ui.cameras

import com.camhub.app.model.CameraStreamKind
import com.camhub.app.model.SmartDevice
import com.camhub.app.integration.camera.feedMode
import com.camhub.app.integration.camera.liveIsCostly

/** Most V720 / MJPEG streams the grid keeps open at once (each is a socket plus a decoder). */
const val MAX_LIVE_TILES = 4

/** Grid layouts offered by the toggle. */
val CAMERA_GRID_COLUMNS = listOf(1, 2, 4)

fun normalizeGridColumns(v: Int?): Int = if (v != null && v in CAMERA_GRID_COLUMNS) v else 2

/** True for cameras whose picture is a continuous stream that is cheap enough to show live in a tile (V720, MJPEG). */
fun SmartDevice.canStreamInTile(): Boolean = !liveIsCostly && feedMode().let { it == CameraStreamKind.V720 || it == CameraStreamKind.MJPEG }

/**
 * Which tiles stream live. Walks [visibleIds] in on-screen order and grants live to the first [max] cameras that
 * can stream in a tile; everything else (RTSP/HLS, snapshot-only, offline, over the limit, or the camera currently
 * open in the inspector = [focusedId]) shows a thumbnail. Tiles never open RTSP sessions.
 */
fun planLiveTiles(cameras: List<SmartDevice>, visibleIds: List<String>, focusedId: String? = null, max: Int = MAX_LIVE_TILES): Set<String> {
    val byId = cameras.associateBy { it.id }
    val live = LinkedHashSet<String>()
    for (id in visibleIds) {
        if (live.size >= max) break
        if (id == focusedId) continue
        val d = byId[id] ?: continue
        if (d.canStreamInTile()) live += id
    }
    return live
}
