package com.camhub.app.guard

import com.camhub.app.media.MediaItem
import com.camhub.app.model.PictureLook
import com.camhub.app.storage.PreferencesStorage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/** What one camera does by itself. Times are minutes since midnight, local time. */
@Serializable
data class CameraWatch(
    val motion: Boolean = false,
    val sensitivity: Int = 2,
    val timed: Boolean = false,
    val fromMinute: Int = 8 * 60,
    val toMinute: Int = 18 * 60,
    val timelapse: Boolean = false,
    val timelapseSeconds: Int = 30,
    /** Motion that the camera or its recorder finds, and the bell of a door camera. */
    val told: Boolean = false,
    val ring: Boolean = false,
) {
    /** The phone has to look at the pictures all the time. */
    val watches: Boolean get() = motion || timed || timelapse
    val listens: Boolean get() = told || ring
    val active: Boolean get() = watches || listens

    /** True inside the timed-recording hours: may run over midnight; from = to means all day. */
    fun recordsAt(minuteOfDay: Int): Boolean = timed && when {
        fromMinute == toMinute -> true
        fromMinute < toMinute -> minuteOfDay in fromMinute until toMinute
        else -> minuteOfDay >= fromMinute || minuteOfDay < toMinute
    }
}

val TIMELAPSE_SECONDS = listOf(5, 10, 30, 60)
val KEEP_DAYS = listOf(0, 3, 7, 30)
val KEEP_GB = listOf(2, 5, 20, 0)

@Serializable
data class GuardSettings(
    val cameras: Map<String, CameraWatch> = emptyMap(),
    /** Date and time written on photos and videos. */
    val stamp: Boolean = true,
    /** Sound in videos, where the camera has a microphone. */
    val sound: Boolean = true,
    /** Automatic videos older than this are deleted; 0 = never. */
    val keepDays: Int = 0,
    /** The oldest automatic videos are deleted above this size; 0 = no limit. On from the start: timed recording fills a phone in hours. */
    val keepGb: Int = 5,
)

/** A time-lapse still being collected; its pictures wait in a kept file, so it survives the app being closed. */
@Serializable
internal data class OpenLapse(val camera: String, val startedMs: Long, val look: PictureLook = PictureLook())

class GuardStore(private val storage: PreferencesStorage) {
    private val json = Json { ignoreUnknownKeys = true }
    private fun <T> read(key: String, s: kotlinx.serialization.KSerializer<T>): T? = storage.readBlob(key)?.let { runCatching { json.decodeFromString(s, it) }.getOrNull() }

    private val state = MutableStateFlow(read(KEY, GuardSettings.serializer()) ?: GuardSettings())
    val settings: StateFlow<GuardSettings> = state.asStateFlow()

    fun update(f: (GuardSettings) -> GuardSettings) { storage.writeBlob(KEY, json.encodeToString(GuardSettings.serializer(), state.updateAndGet(f))) }
    fun updateCamera(id: String, f: (CameraWatch) -> CameraWatch) = update { it.copy(cameras = it.cameras + (id to f(it.cameras[id] ?: CameraWatch()))) }

    private val lapsesSerializer = MapSerializer(String.serializer(), OpenLapse.serializer())
    internal var lapses: Map<String, OpenLapse> = read(KEY_LAPSES, lapsesSerializer).orEmpty()
        set(v) { field = v; storage.writeBlob(KEY_LAPSES, json.encodeToString(lapsesSerializer, v)) }

    companion object { const val KEY = "guard_json"; private const val KEY_LAPSES = "guard_lapses_json" }
}

/** Why a video was made without the user pressing Record; part of its file name. */
internal enum class AutoKind(val tag: String) { MOTION("motion"), TIMED("timed"), TIMELAPSE("timelapse") }

// "(1)" / "-1": what the system adds when a name is taken.
private val EXPENDABLE = Regex("""^CamHub_.+_\d{8}-\d{6}-(motion|timed)(-\d+| \(\d+\))?\.avi$""")

/** Automatic videos to delete now. Never the user's own recordings, photos or time-lapses. */
fun expiredRecordings(items: List<MediaItem>, nowMs: Long, keepDays: Int, keepGb: Int): List<MediaItem> {
    var total = 0L
    return items.filter { it.isVideo && EXPENDABLE.matches(it.name) }.sortedByDescending { it.modifiedMs }.filter {
        total += it.sizeBytes
        (keepDays > 0 && nowMs - it.modifiedMs > keepDays * 86_400_000L) || (keepGb > 0 && total > keepGb * 1_000_000_000L)
    }
}
