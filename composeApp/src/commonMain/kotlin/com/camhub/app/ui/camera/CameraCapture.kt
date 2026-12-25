package com.camhub.app.ui.camera

import com.camhub.app.media.saveAvi
import com.camhub.app.media.finishedJpeg
import com.camhub.app.media.captureStamp
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import com.camhub.app.ui.components.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.camhub.app.integration.camera.runCatchingCancellable
import com.camhub.app.integration.camera.v720.ALaw
import com.camhub.app.media.AviMjpegWriter
import com.camhub.app.media.MediaSaver
import com.camhub.app.media.SavedMedia
import com.camhub.app.media.TempMediaFile
import com.camhub.app.media.captureFileName
import com.camhub.app.platform.currentTimeMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Outlives the camera panel: a recording still in progress when the panel closes is finished and saved here. */
internal val captureScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, _ -> /* never crash the app from a capture job */ })

/** Saves the feed's latest JPEG as a photo; [stamp] writes the date and time on it. */
suspend fun savePhoto(feed: CameraFeed, cameraName: String, stamp: Boolean): SavedMedia {
    // Pressed right after opening the camera: the first picture is still on its way.
    val now = withTimeoutOrNull(5_000) { var j = feed.grab?.invoke(0, 0) ?: feed.latestJpeg; while (j == null) { delay(50); j = feed.grab?.invoke(0, 0) ?: feed.latestJpeg }; j } ?: error("No picture yet")
    val jpeg = withContext(Dispatchers.Default) { finishedJpeg(now, feed.look, if (stamp) currentTimeMillis() else null) }
    return MediaSaver.savePhoto(captureFileName(cameraName, captureStamp(), "jpg"), jpeg)
}

private sealed interface RecEvent {
    class Video(val jpeg: ByteArray, val at: Long) : RecEvent
    class Audio(val pcm: ShortArray, val at: Long) : RecEvent
}

/**
 * Records a [CameraFeed] to an MJPEG AVI (+ 8 kHz PCM when the feed has a microphone): frames stream into a temp file,
 * and [stop] writes the final file through [MediaSaver]. Stops by itself at [AviMjpegWriter.MAX_BYTES].
 */
@Stable
class CameraRecorder {
    var recording by mutableStateOf(false); private set
    var saving by mutableStateOf(false); private set
    var startedAtMs by mutableLongStateOf(0L); private set
    var withAudio by mutableStateOf(false); private set

    private val lock = Mutex()
    private var job: Job? = null
    private var temp: TempMediaFile? = null
    private var writer: AviMjpegWriter? = null
    private var fileName = ""
    private var lastResult: Result<SavedMedia>? = null

    /**
     * Starts recording; [onAutoStop] receives the result when the size limit (or a write error such as a full disk)
     * ends the recording. What was written before such an error is still saved when possible.
     */
    fun start(feed: CameraFeed, cameraName: String, stamp: Boolean, sound: Boolean, onAutoStop: (Result<SavedMedia>) -> Unit) {
        if (recording || saving || !feed.canRecord) return
        val t = MediaSaver.newTempFile()
        val audio = feed.audio.takeIf { sound }
        val look = feed.look // for the whole video: its pictures must keep one shape
        val w = AviMjpegWriter(t, withAudio = audio != null, audioSampleRate = ALaw.SAMPLE_RATE)
        temp = t; writer = w; fileName = captureFileName(cameraName, captureStamp(), "avi"); lastResult = null
        withAudio = audio != null
        startedAtMs = currentTimeMillis()
        recording = true
        var writeError: Throwable? = null
        fun add(jpeg: ByteArray, at: Long) = w.addVideoFrame(finishedJpeg(jpeg, look, if (stamp) at else null), at)
        val first = feed.latestJpeg // the picture on screen starts the clip
        // Own buffered subscriptions (the shared flow drops the oldest frame for slow collectors).
        val video = feed.jpegs.map { RecEvent.Video(it, currentTimeMillis()) }.buffer(RECORDER_BUFFER)
        val events = if (audio != null) merge(video, audio.map { RecEvent.Audio(it, currentTimeMillis()) }.buffer(RECORDER_BUFFER)) else video
        job = captureScope.launch {
            try {
                first?.let { add(it, startedAtMs) }
                events.takeWhile { w.bytesWritten < AviMjpegWriter.MAX_BYTES }.collect { e ->
                    when (e) {
                        is RecEvent.Video -> add(e.jpeg, e.at)
                        is RecEvent.Audio -> w.addAudio(e.pcm, e.at)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                writeError = e
            }
            // Only reached at the size limit or on a write error (otherwise the collection runs until cancelled).
            captureScope.launch {
                val r = stop()
                val err = writeError
                onAutoStop(if (err != null && r.isFailure) Result.failure(err) else r)
            }
        }
    }

    /** Ends the recording and saves it. Safe to call twice: a second call returns the first call's result. */
    suspend fun stop(): Result<SavedMedia> = lock.withLock {
        val j = job ?: return lastResult ?: Result.failure(IllegalStateException("Not recording"))
        job = null
        val w = writer!!; val t = temp!!
        writer = null; temp = null
        try {
            j.cancelAndJoin()
            recording = false
            saving = true
            runCatchingCancellable {
                MediaSaver.saveAvi(fileName, w)
            }.also { lastResult = it }
        } finally {
            withContext(NonCancellable) { runCatching { t.delete() } }
            recording = false
            saving = false
        }
    }
}

private const val RECORDER_BUFFER = 256

/** mm:ss since [startMs], refreshed twice a second. */
@Composable
fun rememberElapsed(startMs: Long, running: Boolean): String {
    var now by remember { mutableLongStateOf(currentTimeMillis()) }
    LaunchedEffect(running, startMs) { while (running) { now = currentTimeMillis(); delay(500) } }
    val s = ((now - startMs) / 1000).coerceAtLeast(0)
    return "${(s / 60).toString().padStart(2, '0')}:${(s % 60).toString().padStart(2, '0')}"
}

/** Red dot + timer chip shown over the picture while recording. */
@Composable
fun RecordingBadge(recorder: CameraRecorder, arabic: Boolean, modifier: Modifier = Modifier) {
    if (!recorder.recording && !recorder.saving) return
    val elapsed = rememberElapsed(recorder.startedAtMs, recorder.recording)
    Row(
        modifier.clip(RoundedCornerShape(12.dp)).background(Color.Black.copy(alpha = 0.6f)).padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(if (recorder.recording) Color(0xFFE53935) else Color.Gray))
        Text(
            if (recorder.saving) (if (arabic) "جارٍ الحفظ…" else "Saving…")
            else "REC $elapsed" + if (recorder.withAudio) (if (arabic) " · صوت" else " · audio") else "",
            color = Color.White, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold,
        )
    }
}

/** A capture result shown inside the camera panel (the app snackbar sits under the bottom sheet on phones). */
class CaptureNotice(val text: String, val media: SavedMedia? = null, val isError: Boolean = false)

@Composable
fun CaptureNoticeBar(notice: CaptureNotice?, arabic: Boolean, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    if (notice == null) return
    LaunchedEffect(notice) { delay(if (notice.media != null) 8_000 else 5_000); onDismiss() }
    Surface(
        modifier, shape = RoundedCornerShape(14.dp),
        color = if (notice.isError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.inverseSurface,
        contentColor = if (notice.isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.inverseOnSurface,
    ) {
        Row(Modifier.padding(start = 14.dp, end = 4.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(notice.text, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f).padding(vertical = 8.dp))
            val media = notice.media
            if (media != null && MediaSaver.canOpen) TextButton(onClick = { MediaSaver.open(media) }) { Text(if (arabic) "فتح" else "Open") }
        }
    }
}

/** "Saved to …" / failure text for a capture result. */
fun Result<SavedMedia>.toNotice(arabic: Boolean, what: String): CaptureNotice = fold(
    onSuccess = { CaptureNotice((if (arabic) "تم حفظ $what في " else "$what saved to ") + it.location, it) },
    onFailure = { CaptureNotice((if (arabic) "تعذّر الحفظ: " else "Couldn't save: ") + (it.message ?: it::class.simpleName), isError = true) },
)
