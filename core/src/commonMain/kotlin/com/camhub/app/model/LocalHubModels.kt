package com.camhub.app.model

import kotlinx.serialization.Serializable

/** Camera families the app talks to directly. */
@Serializable
enum class IntegrationKind(val label: String, val labelAr: String, val defaultPort: Int, val blurb: String, val defaultHost: String = "") {
    CAMERA("IP camera or other recorder", "كاميرا IP أو مسجل آخر", 80, "Cameras and recorders (DVR, NVR) of any brand with ONVIF or RTSP; MJPEG and snapshot cameras"),
    /** Hikvision recorders (and cameras) with everything connected to them, by ISAPI. */
    HIKVISION("Hikvision recorder (DVR / NVR)", "مسجل Hikvision (DVR / NVR)", 80, "All cameras of a Hikvision DVR or NVR at once, as in the Hik-Connect app"),
    /** Dahua recorders (and cameras) by their HTTP API. */
    DAHUA("Dahua recorder (DVR / NVR)", "مسجل Dahua (DVR / NVR)", 80, "All cameras of a Dahua, Amcrest or Lorex recorder at once"),
    /** Experimental: Naxclow "V720" / A9 mini cameras in AP (hotspot) mode, raw TCP on 192.168.169.1:6123. */
    V720("V720 camera (AP)", "كاميرا V720 (نقطة اتصال)", 6123, "A9 / Naxclow mini cameras over their own Wi-Fi hotspot (experimental)", "192.168.169.1"),
    /** LawMate PV-series cameras (PV-CC10W coffee cup…) on their own Wi-Fi: Novatek HTTP/XML API on 192.168.1.254, RTSP live view. */
    PV_NOVATEK("PV camera (LawMate)", "كاميرا PV (لوميت)", 80, "LawMate PV cameras (PV Cam Viewer, e.g. PV-CC10W coffee cup) over their own Wi-Fi", "192.168.1.254"),
    /** Z-IOT CAM app cameras (X5…) on their own `ZIOT…` hotspot: motion-JPEG over RTSP on 192.168.1.1:7070. */
    ZIOT("Z-IoT camera (AP)", "كاميرا Z-IoT (نقطة اتصال)", 7070, "Z-IOT CAM mini cameras over their own Wi-Fi hotspot (experimental)", "192.168.1.1"),
    /** PPPP / iLnkP2P mini cameras (X5, A9 and hundreds of no-name ones) on the local network, UDP. */
    PPPP("P2P mini camera", "كاميرا P2P صغيرة", 32108, "X5, A9 and similar mini cameras of the LookCam, YsxLite, FtyCamPro… apps (experimental)"),
    /** Jieli Wi-Fi chip on its own hotspot: CTP commands on 192.168.80.1:3333, JPEG over UDP. */
    JIELI("Jieli camera (AP)", "كاميرا Jieli (نقطة اتصال)", 3333, "Toy cameras, drones and endoscopes with a Jieli chip over their own Wi-Fi hotspot (experimental)", "192.168.80.1"),
    /** Xiongmai cameras and recorders (XMEye, iCSee). */
    DVRIP("XMEye / iCSee camera or recorder", "كاميرا أو مسجل XMEye / iCSee", 34567, "Xiongmai cameras and recorders of the XMEye and iCSee apps (DVRIP)"),
    /** GoPro HERO4 and later on their own Wi-Fi. */
    GOPRO("GoPro", "كاميرا GoPro", 80, "GoPro HERO5, HERO7, HERO9 and others over their own Wi-Fi", "10.5.5.9"),
    /** Woken over Bluetooth, then on a Wi-Fi the phone opens for it. */
    HTC_RE("HTC RE", "كاميرا HTC RE", 9000, "HTC RE over Bluetooth and Wi-Fi Direct (experimental)", "bluetooth"),
    /** Reolink's own protocol, for cameras with RTSP and ONVIF switched off. */
    REOLINK("Reolink camera or recorder", "كاميرا أو مسجل Reolink", 9000, "Reolink recorders, and cameras that are always powered (not the battery ones)"),
    /** Ear scopes, borescopes, microscopes; the port tells the protocol, see `ScopeKind`. */
    SCOPE("Ear scope / borescope", "منظار أذن / كاميرا فحص", 8032, "Wi-Fi ear scopes, borescopes and microscopes over their own hotspot (experimental)", "192.168.0.10"),
    /** Ambarella chip: SJCAM SJ8 Pro, Xiaomi Yi action cameras. */
    AMBARELLA("Action camera (SJCAM, Yi)", "كاميرا رياضية (SJCAM وYi)", 7878, "SJCAM SJ8 Pro, Xiaomi Yi and similar action cameras over their own Wi-Fi (experimental)", "192.168.42.1"),
    /** Sony Camera Remote API; Action Cams on port 10000. */
    SONY("Sony camera", "كاميرا Sony", 8080, "Sony Alpha, RX, HX, QX and Action Cam over their own Wi-Fi (Camera Remote API)", "192.168.122.1"),
    /** dvr163 cameras and recorders. */
    ESEE("EseeCloud camera or recorder", "كاميرا أو مسجل EseeCloud", 80, "Cameras and recorders of the EseeCloud and IP Pro apps"),
    DOORBIRD("DoorBird", "جرس DoorBird", 80, "DoorBird door stations: picture, sound and talking"),
    /** Through Ring's servers. [IntegrationConfig.username] is what Ring calls this phone; the token is kept apart, as it changes all the time. */
    RING("Ring doorbell or camera", "جرس أو كاميرا Ring", 443, "Works everywhere, over your Ring account (experimental)", "ring.com"),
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
    /** Recorders only: address and ports of the router that leads to it from outside. Blank = only at home. */
    val awayHost: String = "",
    val awayPort: Int = 80,
    val awayRtspPort: Int = 554,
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
    /** [wrongLogin]: it answers, but wants another user name or password. */
    data class Failed(val message: String, val wrongLogin: Boolean = false) : IntegrationHealth
}

data class IntegrationStatus(
    val config: IntegrationConfig,
    val health: IntegrationHealth,
    val deviceCount: Int,
)

/** Normalises what a user may paste for a V720 camera ID: `Nax_22000A000001`, ` 22000a000001 ` → `22000A000001`. */
fun normalizeV720DeviceId(raw: String): String =
    raw.trim().removePrefix("Nax_").removePrefix("NAX_").removePrefix("nax_").filterNot { it.isWhitespace() || it == '_' || it == '-' || it == ':' }.uppercase()
