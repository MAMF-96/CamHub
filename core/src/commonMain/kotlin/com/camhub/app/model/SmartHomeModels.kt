package com.camhub.app.model

import kotlinx.serialization.Serializable

@Serializable
enum class RoomId(val labelEn: String, val labelAr: String) {
    ALL("All", "الكل"),
    LIVING_ROOM("Living Room", "الصالة"),
    BEDROOM("Bedroom", "غرفة النوم"),
    KITCHEN("Kitchen", "المطبخ"),
    OTHER("Other", "أخرى"),
}

/** How a camera's [SmartDevice.streamUrl] is played: MJPEG/SNAPSHOT run everywhere, RTSP/HLS need a native player. */
@Serializable
enum class CameraStreamKind { MJPEG, SNAPSHOT, RTSP, HLS, /** Naxclow V720 raw-TCP JPEG + G.711 stream, served in-process by the V720 integration. */ V720 }

/** One-shot camera actions (cameras are otherwise read-only). */
@Serializable
enum class CameraAction { IR_ON, IR_OFF, FLIP_ON, FLIP_OFF, REBOOT }

/** One camera. Field names match HomeCore's `SmartDevice` so fixes port across. */
@Serializable
data class SmartDevice(
    val id: String,
    val name: String,
    val nameAr: String,
    val room: RoomId,
    val isOnline: Boolean = true,
    val ipAddress: String = "",
    val batteryPercent: Int? = null,
    /** Free-form area name. */
    val areaName: String? = null,
    // URLs may carry `user:pass@` userinfo; HTTP players turn it into Basic auth.
    val streamUrl: String? = null,
    val snapshotUrl: String? = null,
    val streamKind: CameraStreamKind? = null,
    val hasAudio: Boolean? = null,
    /** Infrared night LED state, when the camera reports it. */
    val irLedOn: Boolean? = null,
    /** Picture flipped (mirror/upside-down), when the camera reports it. */
    val imageFlipped: Boolean? = null,
    val firmwareVersion: String? = null,
    val model: String? = null,
) {
    fun displayName(arabic: Boolean) = if (arabic) nameAr else name
}

@Serializable
data class DeviceCommand(
    val deviceId: String,
    val cameraAction: CameraAction,
)

/** The state the camera is expected to be in once [command] went through. */
fun SmartDevice.apply(command: DeviceCommand): SmartDevice = copy(
    irLedOn = when (command.cameraAction) { CameraAction.IR_ON -> true; CameraAction.IR_OFF -> false; else -> irLedOn },
    imageFlipped = when (command.cameraAction) { CameraAction.FLIP_ON -> true; CameraAction.FLIP_OFF -> false; else -> imageFlipped },
)

/** A failed command. */
class CommandFailedException(message: String) : Exception(message)
