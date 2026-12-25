package com.camhub.app.ui.camera

import com.camhub.app.integration.camera.feedMode
import com.camhub.app.integration.camera.runCatchingCancellable
import com.camhub.app.media.jpegSize
import com.camhub.app.integration.camera.CameraFrames
import com.camhub.app.integration.camera.CameraFrame
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import com.camhub.app.integration.camera.v720.ALaw
import com.camhub.app.integration.camera.v720.V720Stream
import com.camhub.app.integration.camera.v720.V720Streams
import com.camhub.app.model.CameraStreamKind
import com.camhub.app.model.PictureLook
import com.camhub.app.model.SmartDevice
import com.camhub.app.platform.currentTimeMillis
import com.camhub.app.ui.strings.LocalStrings
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.Dispatchers
import com.camhub.app.integration.camera.LoginRefusedException
import com.camhub.app.integration.camera.RecordingSilentException
import com.camhub.app.integration.camera.recordedPictures
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * One live picture source for a camera, hoisted above the views that show it: the inline view and the fullscreen
 * dialog draw the same [frame], so opening fullscreen neither opens a second connection nor re-subscribes the camera.
 * [jpegs] carries every received JPEG (not rate-limited) for recording; [latestJpeg] is the photo source.
 */
@Stable
class CameraFeed internal constructor(val kind: CameraStreamKind) {
    var frame by mutableStateOf<ImageBitmap?>(null); internal set
    var error by mutableStateOf<String?>(null); internal set
    /** Last JPEG as received from the camera (photo capture). */
    var latestJpeg: ByteArray? = null; internal set
    internal val jpegFlow = MutableSharedFlow<ByteArray>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val jpegs: SharedFlow<ByteArray> = jpegFlow.asSharedFlow()
    /** V720 camera's media + SD card while connected. */
    var v720: V720Stream? = null; internal set
    /** Microphone PCM (8 kHz mono) where the camera has one we can read (V720, Z-IoT). */
    var audio by mutableStateOf<Flow<ShortArray>?>(null); internal set
    var look by mutableStateOf(PictureLook()); internal set
    /** Takes the picture on the screen out of the platform's player, as a JPEG of that size (0 = its own); null before the first one. */
    internal var grab: (suspend (width: Int, height: Int) -> ByteArray?)? = null
    /** Video recording needs a continuous stream; snapshot-only cameras can take photos only. */
    val canRecord: Boolean get() = kind == CameraStreamKind.V720 || kind == CameraStreamKind.MJPEG
}

/**
 * Runs the camera's picture loop while composed and the host is STARTED, or returns null for RTSP/HLS/offline cameras.
 * Decoding is conflated and capped at [maxFps]; [muted] = false plays the microphone.
 */
@Composable
fun rememberCameraFeed(device: SmartDevice, muted: Boolean = true, maxFps: Int = 15): CameraFeed? {
    val mode = device.feedMode() ?: return null
    val s = LocalStrings.current
    val http = LocalCameraHttpClient.current
    val started = rememberIsStarted()
    val key = "${device.id}|$mode|${device.streamUrl}|${device.snapshotUrl}"
    val feed = remember(key) { CameraFeed(mode) }
    val audio = remember(key, device.hasAudio) { CameraFrames.sounds(device) }
    feed.audio = audio
    SideEffect { feed.look = device.look }
    val v720 = if (mode == CameraStreamKind.V720) remember(device.id) { V720Streams.observe(device.id) }.collectAsState(V720Streams.get(device.id)).value else null
    feed.v720 = v720
    val notConnected = if (s.isArabic) "كاميرا V720 غير متصلة" else "V720 camera not connected"

    LaunchedEffect(feed, started, v720) {
        if (!started) return@LaunchedEffect
        val minGap = 1_000L / maxFps.coerceAtLeast(1)
        coroutineScope {
            val toDecode = Channel<ByteArray>(Channel.CONFLATED)
            launch {
                for (bytes in toDecode) {
                    val t0 = currentTimeMillis()
                    decodeJpeg(bytes)?.let { feed.frame = it; feed.error = null }
                        ?: run { if (feed.frame == null) feed.error = if (s.isArabic) "إطار تالف" else "Bad frame" }
                    val wait = minGap - (currentTimeMillis() - t0)
                    if (wait > 0) delay(wait)
                }
            }
            fun accept(bytes: ByteArray) { feed.latestJpeg = bytes; feed.jpegFlow.tryEmit(bytes); toDecode.trySend(bytes) }
            when (mode) {
                CameraStreamKind.V720 -> {
                    if (v720 == null) { feed.error = notConnected; return@coroutineScope }
                    v720.frames.collect { accept(it) }
                }
                else -> CameraFrames.of(http, device, mode).collect { f ->
                    when (f) { is CameraFrame.Picture -> accept(f.jpeg); is CameraFrame.Problem -> feed.error = f.message }
                }
            }
        }
    }
    PlaySound(audio, started && !muted)
    return feed
}

/**
 * For cameras that only the platform's player shows (RTSP, HLS): what it shows, for photos and, while [recording], for a
 * video. Without sound: the player keeps that to itself. Give it to the [CameraView] or [NativeVideoPlayer] on the screen.
 */
@Composable
fun rememberPlayerFeed(device: SmartDevice, recording: Boolean): CameraFeed {
    val feed = remember(device.id) { CameraFeed(CameraStreamKind.MJPEG) }
    SideEffect { feed.look = device.look }
    LaunchedEffect(feed, recording) {
        // All pictures of a video have one size, whatever the player shows next; larger ones would come too slowly.
        var size = 0 to 0
        while (recording) {
            val t0 = currentTimeMillis()
            runCatchingCancellable { feed.grab?.invoke(size.first, size.second) }.getOrNull()?.let { j ->
                if (size.first > 0) feed.jpegFlow.tryEmit(j)
                else jpegSize(j)?.let { (w, h) -> size = minOf(w, 1_280).let { it to (h * it / w).coerceAtLeast(1) } }
            }
            delay((80 - (currentTimeMillis() - t0)).coerceAtLeast(20))
        }
    }
    return feed
}

@Composable
private fun PlaySound(audio: Flow<ShortArray>?, on: Boolean) = LaunchedEffect(audio, on) {
    if (audio == null || !on) return@LaunchedEffect
    withContext(audioDispatcher) {
        val player = openPcmPlayer(ALaw.SAMPLE_RATE) ?: return@withContext
        try {
            audio.buffer(32, BufferOverflow.DROP_OLDEST).collect { player.write(it) }
        } finally {
            player.close()
        }
    }
}

/** A recording of a recorder, like a live picture. [onPosition] hears how far it is; coming back to the app goes on there. */
@Composable
fun rememberReplayFeed(device: SmartDevice, replay: Replay?, muted: Boolean, onPosition: (Long) -> Unit): CameraFeed? {
    if (replay == null) return null
    val arabic = LocalStrings.current.isArabic
    val started = rememberIsStarted()
    val feed = remember(replay) { CameraFeed(CameraStreamKind.MJPEG) }
    val sounds = remember(replay) { MutableSharedFlow<ShortArray>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST) }
    val position = remember(replay) { LongArray(1) }
    val tell by rememberUpdatedState(onPosition)
    SideEffect { feed.look = device.look }
    LaunchedEffect(feed, started) {
        while (started) {
            val before = position[0]
            val from = replay.at(before)
            val end = runCatchingCancellable {
                recordedPictures(replay.address(from)) { feed.audio = sounds; sounds.tryEmit(it) }.buffer(2).flowOn(Dispatchers.Default).collect { p ->
                    feed.latestJpeg = p.jpeg
                    feed.jpegFlow.tryEmit(p.jpeg)
                    decodeJpeg(p.jpeg)?.let { feed.frame = it; feed.error = null }
                    position[0] = before + p.atMs
                    tell(position[0])
                }
            }
            // Quiet again right where it had gone quiet: that was the end.
            val why = end.exceptionOrNull()?.takeUnless { it is RecordingSilentException && before > 0 && position[0] == before }
            feed.error = why?.let { it.message ?: it::class.simpleName } ?: if (arabic) "انتهى التسجيل" else "The recording is over"
            // A few wrong logins lock a recorder.
            if (why == null || why is LoginRefusedException) break
            delay(5_000)
        }
    }
    PlaySound(feed.audio, started && !muted)
    return feed
}

/** Draws a [CameraFeed]: picture, spinner until the first frame, or the error. */
@Composable
fun CameraFeedView(feed: CameraFeed, modifier: Modifier = Modifier, contentScale: ContentScale = ContentScale.Fit, quiet: Boolean = false) {
    CompositionLocalProvider(LocalPictureLook provides feed.look) { FrameBox(feed.frame, feed.error, modifier, contentScale, quiet) }
}
