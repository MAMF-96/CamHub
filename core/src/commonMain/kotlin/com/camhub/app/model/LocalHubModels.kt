package com.camhub.app.model

import kotlinx.serialization.Serializable

/** Camera families the app talks to directly. */
@Serializable
enum class IntegrationKind(val label: String, val labelAr: String, val defaultPort: Int, val blurb: String, val defaultHost: String = "") {
    CAMERA("IP camera", "كاميرا IP", 80, "ONVIF, RTSP, MJPEG & snapshot Wi-Fi cameras"),
    /** Experimental: Naxclow "V720" / A9 mini cameras in AP (hotspot) mode, raw TCP on 192.168.169.1:6123. */
    V720("V720 camera (AP)", "كاميرا V720 (نقطة اتصال)", 6123, "A9 / Naxclow mini cameras over their own Wi-Fi hotspot (experimental)", "192.168.169.1"),
    /** LawMate PV-series cameras (PV-CC10W coffee cup…) on their own Wi-Fi: Novatek HTTP/XML API on 192.168.1.254, RTSP live view. */
    PV_NOVATEK("PV camera (LawMate)", "كاميرا PV (لوميت)", 80, "LawMate PV cameras (PV Cam Viewer, e.g. PV-CC10W coffee cup) over their own Wi-Fi", "192.168.1.254"),
    /** Z-IOT CAM app cameras (X5…) on their own `ZIOT…` hotspot: motion-JPEG over RTSP on 192.168.1.1:7070. */
    ZIOT("Z-IoT camera (AP)", "كاميرا Z-IoT (نقطة اتصال)", 7070, "Z-IOT CAM mini cameras over their own Wi-Fi hotspot (experimental)", "192.168.1.1"),
    GO2RTC("go2rtc server", "خادم go2rtc", 1984, "All cameras of a go2rtc or Frigate server at once"),
}

/** How the camera integration finds the video: AUTO tries ONVIF, then common MJPEG/snapshot paths, then RTSP. */
@Serializable
enum class CameraProtocol(val label: String) { AUTO("Auto"), MJPEG("MJPEG"), SNAPSHOT("Snapshot"), RTSP("RTSP"), ONVIF("ONVIF") }

const val DEFAULT_ONVIF_PATH = "/onvif/device_service"

@Serializable
data class IntegrationConfig(
    val id: String,
    val kind: IntegrationKind,
    val name: String,
    val host: String,
    val port: Int = kind.defaultPort,
    val username: String = "",
    val password: String = "",
    /** Camera only: stream path (`/video`, `/live`…) or a full `rtsp://` / `http://` URL. Blank = auto. */
    val streamPath: String = "",
    /** Camera only: still-image path (`/snapshot.jpg`…) or full URL. Blank = auto. */
    val snapshotPath: String = "",
    /** Camera only: ONVIF device-service path (vendors differ; WS-Discovery tells us). */
    val onvifPath: String = DEFAULT_ONVIF_PATH,
    /** Camera only. */
    val cameraProtocol: CameraProtocol = CameraProtocol.AUTO,
    /** V720 only: the camera's 12-hex Naxclow ID (hotspot `Nax_<ID>`). Blank = learnt from the camera. */
    val v720DeviceId: String = "",
    /** PV (Novatek) only: TCP port of the camera's event socket (3333 on real cameras; tests point it elsewhere). */
    val pvEventPort: Int = 3333,
    val enabled: Boolean = true,
)

/** User edits that survive the device re-announcing itself. */
@Serializable
data class DeviceOverride(
    val name: String? = null,
    val room: RoomId? = null,
    val look: PictureLook = PictureLook(),
)

/** Everything [com.camhub.app.CameraHub] persists. */
@Serializable
data class LocalHubState(
    val integrations: List<IntegrationConfig> = emptyList(),
    val overrides: Map<String, DeviceOverride> = emptyMap(),
)

sealed interface IntegrationHealth {
    data object Stopped : IntegrationHealth
    data object Connecting : IntegrationHealth
    data object Online : IntegrationHealth
    data class Failed(val message: String) : IntegrationHealth
}

data class IntegrationStatus(
    val config: IntegrationConfig,
    val health: IntegrationHealth,
    val deviceCount: Int,
)

/** Normalises what a user may paste for a V720 camera ID: `Nax_22000A000001`, ` 22000a000001 ` → `22000A000001`. */
fun normalizeV720DeviceId(raw: String): String =
    raw.trim().removePrefix("Nax_").removePrefix("NAX_").removePrefix("nax_").filterNot { it.isWhitespace() || it == '_' || it == '-' || it == ':' }.uppercase()
