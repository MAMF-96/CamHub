package com.camhub.app.integration.camera

import com.camhub.app.integration.int
import com.camhub.app.integration.str
import io.ktor.client.HttpClient
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** A setting a camera offers beyond its picture. */
sealed interface ExtraControl {
    val key: String
    val label: String
    val labelAr: String

    data class Toggle(override val key: String, override val label: String, override val labelAr: String, val on: Boolean) : ExtraControl
    /** [options] are value to (language-neutral) text. */
    data class Choice(override val key: String, override val label: String, override val labelAr: String, val options: List<Pair<Int, String>>, val selected: Int) : ExtraControl
    data class Slider(override val key: String, override val label: String, override val labelAr: String, val value: Int, val min: Int, val max: Int) : ExtraControl
    data class Action(override val key: String, override val label: String, override val labelAr: String) : ExtraControl
}

/** The extra controls of one camera. [read] asks it for their state, [write] changes one. */
class ExtraCamera(
    initial: List<ExtraControl>,
    private val read: suspend () -> List<ExtraControl>,
    private val write: suspend (key: String, value: Int) -> Unit,
) {
    private val state = MutableStateFlow(initial)
    val controls: StateFlow<List<ExtraControl>> = state.asStateFlow()
    private val mutex = Mutex()

    /** The camera's own web page or app may have changed things. */
    suspend fun refresh() = mutex.withLock { state.value = read() }

    /** Toggles take 1 / 0; actions ignore [value]. The state shown is what the camera reports afterwards. */
    suspend fun set(key: String, value: Int = 1) = mutex.withLock {
        write(key, value)
        state.value = read()
    }
}

/** Process-wide lookup from a CAMERA device id to its extra controls (like [PtzCameras]). */
object CameraExtras {
    private val cams = MutableStateFlow<Map<String, ExtraCamera>>(emptyMap())
    fun get(deviceId: String): ExtraCamera? = cams.value[deviceId]
    fun observe(deviceId: String): Flow<ExtraCamera?> = cams.map { it[deviceId] }.distinctUntilChanged()
    internal fun register(deviceId: String, c: ExtraCamera) = cams.update { it + (deviceId to c) }
    internal fun unregister(deviceId: String, c: ExtraCamera) = cams.update { if (it[deviceId] === c) it - deviceId else it }
}

/** Asks the camera at [base] (may carry credentials, only sent to [host]) whether it is one with known controls. */
suspend fun detectCameraExtras(http: HttpClient, base: String, host: String): ExtraCamera? {
    val get: suspend (String) -> String = { fetchText(http, base + it, host) }
    return runCatchingCancellable { esp32(get) { fetchSnapshot(http, "$base/capture", 4_000, host) } }.getOrNull()
        ?: runCatchingCancellable { ipWebcam(get) }.getOrNull()
}

private fun jsonObject(text: String): JsonObject = Json.parseToJsonElement(text) as JsonObject

// ---- ESP32-CAM: Espressif's CameraWebServer example (app_httpd.cpp) ----

/** framesize_t numbering, told apart by the picture's width: esp32-camera added two square sizes. */
private class FrameSizes(val widths: List<Int>, val offered: List<Pair<Int, String>>)

private val FRAME_SIZE_NAMES = listOf("QVGA 320×240", "VGA 640×480", "SVGA 800×600", "HD 1280×720", "UXGA 1600×1200")
private val CURRENT_SIZES = FrameSizes(
    listOf(96, 160, 128, 176, 240, 240, 320, 320, 400, 480, 640, 800, 1024, 1280, 1280, 1600),
    listOf(6, 10, 11, 13, 15).zip(FRAME_SIZE_NAMES),
)
/** Arduino core 2.x (esp32-camera 2.0). */
private val OLD_SIZES = FrameSizes(
    listOf(96, 160, 176, 240, 240, 320, 400, 480, 640, 800, 1024, 1280, 1280, 1600),
    listOf(5, 8, 9, 11, 13).zip(FRAME_SIZE_NAMES),
)

private suspend fun esp32(get: suspend (String) -> String, capture: suspend () -> ByteArray): ExtraCamera? {
    suspend fun status() = jsonObject(get("/status"))
    val first = status()
    val size = first.int("framesize") ?: return null
    if (first.int("quality") == null) return null
    // Unconfirmed numbering means no resolution control: a wrong number can stall the camera.
    val width = runCatchingCancellable { jpegWidth(capture()) }.getOrNull()
    val sizes = listOf(CURRENT_SIZES, OLD_SIZES).singleOrNull { it.widths.getOrNull(size) == width }

    fun controls(s: JsonObject): List<ExtraControl> = listOfNotNull(
        // -1: built without an LED pin.
        s.int("led_intensity")?.takeIf { it >= 0 }?.let { ExtraControl.Slider("led_intensity", "LED light", "ضوء LED", it, 0, 255) },
        sizes?.let { z -> s.int("framesize")?.let { ExtraControl.Choice("framesize", "Resolution", "الدقة", z.offered, it) } },
        s.int("quality")?.let { ExtraControl.Slider("quality", "JPEG quality (lower is sharper)", "جودة JPEG (الأقل أوضح)", it, 4, 63) },
        s.int("brightness")?.let { ExtraControl.Slider("brightness", "Brightness", "السطوع", it, -2, 2) },
        s.int("hmirror")?.let { ExtraControl.Toggle("hmirror", "Mirror", "عكس أفقي", it != 0) },
        s.int("vflip")?.let { ExtraControl.Toggle("vflip", "Upside down", "قلب رأسي", it != 0) },
    )
    return ExtraCamera(controls(first), { controls(status()) }) { key, value -> get("/control?var=$key&val=$value") }
}

// ---- "IP Webcam" Android app (endpoints as in the pydroid-ipcam client library) ----

private suspend fun ipWebcam(get: suspend (String) -> String): ExtraCamera? {
    suspend fun curvals() = jsonObject(get("/status.json?show_avail=1"))["curvals"] as? JsonObject
    fun controls(v: JsonObject): List<ExtraControl> {
        fun toggle(key: String, label: String, labelAr: String) = v.str(key)?.let { ExtraControl.Toggle(key, label, labelAr, it == "on") }
        return listOfNotNull(
            toggle("torch", "Torch", "الكشاف"),
            toggle("ffc", "Front camera", "الكاميرا الأمامية"),
            toggle("night_vision", "Night vision", "الرؤية الليلية"),
            ExtraControl.Action("focus", "Focus", "ضبط التركيز"),
            ExtraControl.Action("nofocus", "Release focus", "إلغاء التركيز"),
        )
    }
    val first = curvals() ?: return null
    return ExtraCamera(controls(first), { controls(curvals() ?: throw CameraHttpException("No status from the camera")) }) { key, value ->
        val path = when (key) {
            "torch" -> if (value != 0) "/enabletorch" else "/disabletorch"
            "focus", "nofocus" -> "/$key"
            else -> "/settings/$key?set=${if (value != 0) "on" else "off"}"
        }
        if ("Ok" !in get(path)) throw CameraHttpException("The camera refused")
    }
}
