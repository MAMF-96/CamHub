package com.camhub.app.ui.camera

import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.VideocamOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.camhub.app.integration.camera.fetchSnapshot
import com.camhub.app.integration.camera.CameraFrame
import com.camhub.app.integration.camera.CameraFrames
import com.camhub.app.integration.camera.mjpegFrames
import com.camhub.app.integration.camera.pv.PvCameras
import com.camhub.app.model.CameraStreamKind
import com.camhub.app.model.SmartDevice
import com.camhub.app.platform.currentTimeMillis
import com.camhub.app.platform.httpEngineFactory
import com.camhub.app.ui.strings.ArStrings
import com.camhub.app.ui.strings.LocalStrings
import com.camhub.app.ui.strings.Strings
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.ExperimentalResourceApi
import org.jetbrains.compose.resources.decodeToImageBitmap

internal val Strings.isArabic: Boolean get() = this === ArStrings

private val fallbackCameraClient by lazy {
    HttpClient(httpEngineFactory()) {
        expectSuccess = false
        install(HttpTimeout) { requestTimeoutMillis = 8_000; connectTimeoutMillis = 4_000 }
    }
}

/** HTTP client used to pull camera pictures. App provides the LAN client. */
val LocalCameraHttpClient = staticCompositionLocalOf<HttpClient> { fallbackCameraClient }

/** True where [NativeVideoPlayer] can really play RTSP/HLS (Android); iOS falls back to snapshots. */
expect val nativeVideoSupported: Boolean

/**
 * Plays an RTSP / HLS [url] with the platform's video stack. [muted] = false plays the camera's
 * microphone. Platforms without a native player show [fallbackSnapshotUrl] stills, or a hint.
 * Views of the same [url] share one player (one RTSP session). [paused] = true closes the session until it turns false
 * (PV / Novatek cameras need RTSP closed while they switch mode for a photo or recording).
 */
@Composable
expect fun NativeVideoPlayer(url: String, muted: Boolean, modifier: Modifier = Modifier, fallbackSnapshotUrl: String? = null, paused: Boolean = false)

/** Live picture for a CAMERA device, whatever its transport. Cancels its network work on leaving composition. */
@Composable
fun CameraView(device: SmartDevice, modifier: Modifier = Modifier, muted: Boolean = true, contentScale: ContentScale = ContentScale.Fit) {
    val pv = remember(device.id) { PvCameras.observe(device.id) }.collectAsState(PvCameras.get(device.id)).value
    val notPaused = remember { kotlinx.coroutines.flow.MutableStateFlow(false) }
    val pvPaused by (pv?.streamPaused ?: notPaused).collectAsState()
    val s = LocalStrings.current
    CompositionLocalProvider(LocalPictureLook provides device.look) { Box(modifier.background(Color.Black), contentAlignment = Alignment.Center) {
        val stream = device.streamUrl
        when {
            !device.isOnline -> CameraMessage(s.offline)
            device.streamKind == CameraStreamKind.V720 -> rememberCameraFeed(device, muted)?.let { CameraFeedView(it, Modifier.fillMaxSize(), contentScale) }
            stream != null && device.streamKind == CameraStreamKind.MJPEG -> MjpegView(stream, Modifier.fillMaxSize(), contentScale, credentialHost = device.ipAddress)
            stream != null && (device.streamKind == CameraStreamKind.RTSP || device.streamKind == CameraStreamKind.HLS) ->
                NativeVideoPlayer(stream, muted, Modifier.fillMaxSize(), device.snapshotUrl, paused = pvPaused)
            device.snapshotUrl != null -> SnapshotView(device.snapshotUrl!!, 1_000, Modifier.fillMaxSize(), contentScale, credentialHost = device.ipAddress)
            else -> CameraMessage(if (s.isArabic) "لا يوجد بث لهذه الكاميرا" else "No stream configured for this camera")
        }
    } }
}

/**
 * Small still for cards: snapshot every [refreshMs], or one MJPEG frame grabbed every [refreshMs].
 * RTSP/HLS-only cameras get a static icon — a card must never spin up a video decoder.
 */
@Composable
fun CameraThumbnail(device: SmartDevice, modifier: Modifier = Modifier, refreshMs: Long = 5_000) {
    CompositionLocalProvider(LocalPictureLook provides device.look) { Box(modifier.background(Color.Black), contentAlignment = Alignment.Center) {
        val snap = device.snapshotUrl
        val stream = device.streamUrl
        when {
            !device.isOnline -> Icon(Icons.Rounded.VideocamOff, null, tint = Color.White.copy(alpha = 0.5f))
            // A card must not keep a V720 camera streaming (it streams while anyone collects): static icon.
            device.streamKind == CameraStreamKind.V720 -> Icon(Icons.Rounded.Videocam, null, tint = Color.White.copy(alpha = 0.6f), modifier = Modifier.size(32.dp))
            snap != null -> SnapshotView(snap, refreshMs, Modifier.fillMaxSize(), ContentScale.Crop, quiet = true, credentialHost = device.ipAddress)
            stream != null && device.streamKind == CameraStreamKind.MJPEG -> MjpegGrabView(device, stream, refreshMs, Modifier.fillMaxSize())
            stream != null -> Icon(Icons.Rounded.Videocam, null, tint = Color.White.copy(alpha = 0.6f), modifier = Modifier.size(32.dp))
            else -> Icon(Icons.Rounded.VideocamOff, null, tint = Color.White.copy(alpha = 0.5f))
        }
    } }
}

@OptIn(ExperimentalResourceApi::class)
internal suspend fun decodeJpeg(bytes: ByteArray): ImageBitmap? =
    withContext(Dispatchers.Default) { runCatching { bytes.decodeToImageBitmap() }.getOrNull() }

/** True while the host screen is at least STARTED (visible); network loops stop below that and resume after. */
@Composable
internal fun rememberIsStarted(): Boolean {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val state by lifecycle.currentStateFlow.collectAsState()
    return state.isAtLeast(Lifecycle.State.STARTED)
}

/** MJPEG over HTTP: frames decoded and drawn at ≤ [maxFps]; excess frames are read and dropped. */
@Composable
fun MjpegView(url: String, modifier: Modifier = Modifier, contentScale: ContentScale = ContentScale.Fit, maxFps: Int = 10, credentialHost: String? = null) {
    val http = LocalCameraHttpClient.current
    val started = rememberIsStarted()
    var frame by remember(url) { mutableStateOf<ImageBitmap?>(null) }
    var error by remember(url) { mutableStateOf<String?>(null) }
    LaunchedEffect(url, started) {
        if (!started) return@LaunchedEffect
        val minGap = 1_000L / maxFps.coerceAtLeast(1)
        while (isActive) {
            try {
                var last = 0L
                // Conflated: a slow decode drops stale frames instead of back-pressuring the socket read.
                mjpegFrames(http, url, credentialHost).buffer(Channel.CONFLATED).collect { bytes ->
                    val now = currentTimeMillis()
                    if (now - last >= minGap) {
                        decodeJpeg(bytes)?.let { frame = it; error = null; last = now }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                error = e.message ?: "Stream error"
            }
            delay(3_000) // reconnect
        }
    }
    FrameBox(frame, error, modifier, contentScale)
}

/** Grabs a single MJPEG frame every [refreshMs] (cheap thumbnail for cameras without a snapshot URL). */
@Composable
private fun MjpegGrabView(device: SmartDevice, url: String, refreshMs: Long, modifier: Modifier) {
    val http = LocalCameraHttpClient.current
    val started = rememberIsStarted()
    var frame by remember(url) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(url, started) {
        if (!started) return@LaunchedEffect
        while (isActive) {
            // Shared with a running view or recording: small cameras serve one client.
            (CameraFrames.of(http, device, CameraStreamKind.MJPEG).first() as? CameraFrame.Picture)?.let { p -> decodeJpeg(p.jpeg)?.let { frame = it } }
            delay(refreshMs)
        }
    }
    FrameBox(frame, null, modifier, ContentScale.Crop, quiet = true)
}

/** Polls a JPEG snapshot URL every [intervalMs]. */
@Composable
fun SnapshotView(url: String, intervalMs: Long, modifier: Modifier = Modifier, contentScale: ContentScale = ContentScale.Fit, quiet: Boolean = false, credentialHost: String? = null) {
    val http = LocalCameraHttpClient.current
    val started = rememberIsStarted()
    var frame by remember(url) { mutableStateOf<ImageBitmap?>(null) }
    var error by remember(url) { mutableStateOf<String?>(null) }
    LaunchedEffect(url, intervalMs, started) {
        if (!started) return@LaunchedEffect
        while (isActive) {
            try {
                decodeJpeg(fetchSnapshot(http, url, credentialHost = credentialHost))?.let { frame = it; error = null } ?: run { error = "Bad image" }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                error = e.message ?: "Snapshot error"
            }
            delay(intervalMs)
        }
    }
    FrameBox(frame, error, modifier, contentScale, quiet)
}

@Composable
internal fun FrameBox(frame: ImageBitmap?, error: String?, modifier: Modifier, contentScale: ContentScale, quiet: Boolean = false) {
    Box(modifier, contentAlignment = Alignment.Center) {
        if (frame != null) Image(
            LocalPictureLook.current.let { look -> remember(frame, look) { LookPainter(frame, look) } }, null, Modifier.fillMaxSize(), contentScale = contentScale,
            colorFilter = if (LocalNightBoost.current) ColorFilter.colorMatrix(NightBoostMatrix) else null,
        )
        when {
            frame == null && error == null -> CircularProgressIndicator(Modifier.size(28.dp), color = Color.White, strokeWidth = 2.dp)
            error != null && frame == null -> if (quiet) Icon(Icons.Rounded.VideocamOff, null, tint = Color.White.copy(alpha = 0.5f)) else CameraMessage(error)
            error != null && !quiet -> Text(
                error, color = Color.White, style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.align(Alignment.BottomCenter).background(Color.Black.copy(alpha = 0.55f)).padding(6.dp),
            )
        }
    }
}

@Composable
fun CameraMessage(text: String, modifier: Modifier = Modifier) {
    Column(modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(Icons.Rounded.VideocamOff, null, tint = Color.White.copy(alpha = 0.7f))
        Text(text, color = Color.White.copy(alpha = 0.85f), style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
    }
}

/** Shared by non-Android [NativeVideoPlayer] actuals: snapshots if the camera has them, else a clear hint. */
@Composable
fun RtspFallback(url: String, fallbackSnapshotUrl: String?, modifier: Modifier) {
    val s = LocalStrings.current
    if (fallbackSnapshotUrl != null) {
        Box(modifier) {
            SnapshotView(fallbackSnapshotUrl, 1_000, Modifier.fillMaxSize())
            Text(
                if (s.isArabic) "لقطات · البث المباشر RTSP على تطبيق أندرويد" else "Snapshots · RTSP live view on Android",
                color = Color.White, style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.align(Alignment.TopStart).padding(8.dp).background(Color.Black.copy(alpha = 0.5f)).padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
    } else {
        CameraMessage(
            if (s.isArabic) "العرض المباشر لـ RTSP يحتاج تطبيق أندرويد في هذا الإصدار — أو اضبط الكاميرا على MJPEG/لقطات"
            else "RTSP live view needs the Android app on this version — or set the camera to MJPEG/snapshot",
            modifier,
        )
    }
}
