package com.camhub.app.ui.camera

import androidx.compose.runtime.Composable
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
import com.camhub.app.integration.camera.fetchSnapshot
import com.camhub.app.integration.camera.mjpegFrames
import com.camhub.app.integration.camera.v720.ALaw
import com.camhub.app.integration.camera.v720.V720Stream
import com.camhub.app.integration.camera.v720.V720Streams
import com.camhub.app.model.CameraStreamKind
import com.camhub.app.model.SmartDevice
import com.camhub.app.platform.currentTimeMillis
import com.camhub.app.ui.strings.LocalStrings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * How a [CameraFeed] reads this camera (same precedence as [CameraView]): V720, MJPEG, or SNAPSHOT polling; null when the
 * camera is offline or plays through the platform video player (RTSP/HLS).
 */
fun SmartDevice.feedMode(): CameraStreamKind? = when {
    !isOnline -> null
    streamKind == CameraStreamKind.V720 -> CameraStreamKind.V720
    streamUrl != null && streamKind == CameraStreamKind.MJPEG -> CameraStreamKind.MJPEG
    streamUrl != null && (streamKind == CameraStreamKind.RTSP || streamKind == CameraStreamKind.HLS) -> null
    snapshotUrl != null -> CameraStreamKind.SNAPSHOT
    else -> null
}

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
    /** Microphone PCM (8 kHz mono) where the camera has one in-process (V720). */
    val audio: Flow<ShortArray>? get() = v720?.audio
    /** Video recording needs a continuous stream; snapshot-only cameras can take photos only. */
    val canRecord: Boolean get() = kind == CameraStreamKind.V720 || kind == CameraStreamKind.MJPEG
}

/**
 * Runs the camera's picture loop while composed and the host is STARTED, or returns null for RTSP/HLS/offline cameras.
 * Decoding is conflated and capped at [maxFps]; [muted] = false plays a V720 microphone where [pcmPlaybackSupported].
 */
@Composable
fun rememberCameraFeed(device: SmartDevice, muted: Boolean = true, maxFps: Int = 15): CameraFeed? {
    val mode = device.feedMode() ?: return null
    val s = LocalStrings.current
    val http = LocalCameraHttpClient.current
    val started = rememberIsStarted()
    val key = "${device.id}|$mode|${device.streamUrl}|${device.snapshotUrl}"
    val feed = remember(key) { CameraFeed(mode) }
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
                CameraStreamKind.MJPEG -> while (isActive) {
                    try {
                        mjpegFrames(http, device.streamUrl!!, device.ipAddress).buffer(4, BufferOverflow.DROP_OLDEST).collect { accept(it) }
                    } catch (e: CancellationException) { throw e } catch (e: Throwable) { feed.error = e.message ?: "Stream error" }
                    delay(3_000) // reconnect
                }
                else -> while (isActive) {
                    try {
                        accept(fetchSnapshot(http, device.snapshotUrl!!, credentialHost = device.ipAddress))
                    } catch (e: CancellationException) { throw e } catch (e: Throwable) { feed.error = e.message ?: "Snapshot error" }
                    delay(1_000)
                }
            }
        }
    }
    LaunchedEffect(v720, started, muted) {
        if (!started || v720 == null || muted || !pcmPlaybackSupported) return@LaunchedEffect
        withContext(audioDispatcher) {
            val player = openPcmPlayer(ALaw.SAMPLE_RATE) ?: return@withContext
            try {
                v720.audio.buffer(32, BufferOverflow.DROP_OLDEST).collect { player.write(it) }
            } finally {
                player.close()
            }
        }
    }
    return feed
}

/** Draws a [CameraFeed]: picture, spinner until the first frame, or the error. */
@Composable
fun CameraFeedView(feed: CameraFeed, modifier: Modifier = Modifier, contentScale: ContentScale = ContentScale.Fit) {
    FrameBox(feed.frame, feed.error, modifier, contentScale)
}
