package com.camhub.app.integration.camera

import com.camhub.app.integration.camera.v720.V720Streams
import com.camhub.app.model.CameraStreamKind
import com.camhub.app.model.SmartDevice
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.updateAndGet

/**
 * How single JPEG pictures are read from this camera: V720, MJPEG, or SNAPSHOT polling; null when the camera is offline
 * or plays through the platform video player (RTSP / HLS).
 */
fun SmartDevice.feedMode(): CameraStreamKind? = when {
    !isOnline -> null
    streamKind == CameraStreamKind.V720 -> CameraStreamKind.V720
    streamUrl != null && streamKind == CameraStreamKind.MJPEG -> CameraStreamKind.MJPEG
    streamUrl != null && (streamKind == CameraStreamKind.RTSP || streamKind == CameraStreamKind.HLS) -> null
    snapshotUrl != null -> CameraStreamKind.SNAPSHOT
    else -> null
}

/** Its live picture runs over the maker's servers and wakes a camera with a battery: only for somebody who looks at it. */
val SmartDevice.liveIsCostly: Boolean get() = streamUrl?.startsWith("ring://") == true

/** Like [feedMode], but an RTSP / HLS camera with a snapshot address counts too: good enough for watching unattended. */
fun SmartDevice.watchMode(): CameraStreamKind? = feedMode()?.takeIf { !liveIsCostly } ?: CameraStreamKind.SNAPSHOT.takeIf { isOnline && snapshotUrl != null }

sealed interface CameraFrame {
    class Picture(val jpeg: ByteArray) : CameraFrame
    /** The connection failed or dropped; it is retried. */
    class Problem(val message: String) : CameraFrame
}

/**
 * Pictures of a camera over ONE connection, however many views, recorders and watchers read them: small cameras
 * (ESP32-CAM…) serve a single client. Connected while somebody collects; reconnects by itself; slow readers lose frames.
 */
@OptIn(ExperimentalCoroutinesApi::class)
object CameraFrames {
    private data class Key(val http: HttpClient, val mode: CameraStreamKind, val url: String)

    /** HTTP errors quote the address, which may hold the password. */
    private val USER_INFO = Regex("""://[^@/\s]*@""")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val shared = MutableStateFlow<Map<Key, SharedFlow<CameraFrame>>>(emptyMap())

    fun of(http: HttpClient, device: SmartDevice, mode: CameraStreamKind): Flow<CameraFrame> {
        if (mode == CameraStreamKind.V720) return V720Streams.observe(device.id).flatMapLatest { s ->
            s?.frames?.map { CameraFrame.Picture(it) } ?: flowOf(CameraFrame.Problem("V720 camera not connected"))
        }
        val url = (if (mode == CameraStreamKind.MJPEG) device.streamUrl else device.snapshotUrl) ?: return flowOf(CameraFrame.Problem("No picture address"))
        val key = Key(http, mode, url)
        return shared.updateAndGet { m -> if (key in m) m else m + (key to open(key, device.ipAddress)) }.getValue(key)
    }

    /** Microphone of [device] (16-bit, 8 kHz, one channel), or null when it has none we can read. All but V720: only heard while somebody reads the pictures. */
    fun sounds(device: SmartDevice): Flow<ShortArray>? {
        val url = device.streamUrl
        return when {
            device.streamKind == CameraStreamKind.V720 -> V720Streams.observe(device.id).flatMapLatest { it?.audio ?: emptyFlow() }
            device.streamKind == CameraStreamKind.MJPEG && device.hasAudio == true && url != null && !url.startsWith("http") -> RtspSounds.of(url)
            else -> null
        }
    }

    private fun open(k: Key, credentialHost: String): SharedFlow<CameraFrame> = flow {
        // Every try may wake a camera that lives on a battery.
        val costly = k.mode == CameraStreamKind.MJPEG && k.url.startsWith("ring://")
        var tries = 0
        while (true) {
            try {
                if (k.mode == CameraStreamKind.MJPEG) mjpegFrames(k.http, k.url, credentialHost).collect { tries = 0; emit(CameraFrame.Picture(it)) }
                else emit(CameraFrame.Picture(fetchSnapshot(k.http, k.url, credentialHost = credentialHost)))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                emit(CameraFrame.Problem(e.message?.replace(USER_INFO, "://") ?: "Stream error"))
                // A few more and the camera locks the account. A new password is a new address, and starts at once.
                if (e is LoginRefusedException) delay(600_000)
            }
            delay(if (costly) listOf(3_000L, 10_000L, 30_000L, 60_000L)[tries++.coerceAtMost(3)] else if (k.mode == CameraStreamKind.MJPEG) 3_000 else 1_000)
        }
    }.buffer(8, BufferOverflow.DROP_OLDEST).shareIn(scope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), replay = 1)
}
