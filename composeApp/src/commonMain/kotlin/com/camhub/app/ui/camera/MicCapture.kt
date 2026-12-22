package com.camhub.app.ui.camera

import com.camhub.app.integration.camera.v720.V720
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.IO
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

/** Blocking microphone read, 8 kHz mono 16-bit little-endian PCM. */
interface MicCapture {
    /** Fills up to [len] bytes at [off]; blocks until some are available. Returns the count, or -1 when the device is gone. */
    fun read(buf: ByteArray, off: Int, len: Int): Int
    /** Called from another thread on cancellation: makes a [read] that is blocked return promptly. Safe after [close]. */
    fun abort() {}
    fun close()
}

/** Sample rate of talk-back audio (the camera plays 8 kHz A-law). */
const val MIC_SAMPLE_RATE = 8_000

/** True where [openMicCapture] can record (Android AudioRecord; not on iOS yet). */
expect val micCaptureSupported: Boolean

/** Android: RECORD_AUDIO granted. iOS: false. */
expect fun micPermissionGranted(): Boolean

/** Android: asks for RECORD_AUDIO via the activity's launcher (answer arrives later: the user holds the button again). */
expect fun requestMicPermission()

/**
 * Opens the microphone: 8 kHz mono PCM16. Android uses VOICE_COMMUNICATION plus echo canceller / noise suppressor /
 * automatic gain control where the device has them. Null without permission, device, or platform support.
 */
expect fun openMicCapture(): MicCapture?

/**
 * Dispatcher for blocking mic reads: a one-thread view of `Dispatchers.IO`, so a blocked read never starves
 * `Dispatchers.Default` or the speaker's [audioDispatcher].
 */
@OptIn(ExperimentalCoroutinesApi::class)
private val micDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)

class MicUnavailableException(message: String) : Exception(message)

/**
 * Microphone as [V720.TALK_PCM_BYTES]-byte PCM chunks (80 ms each), paced by the device in real time. Opens on collection,
 * closes on cancellation. Reads block, so they run on a dedicated thread.
 */
@OptIn(InternalCoroutinesApi::class) // invokeOnCompletion(onCancelling): the only hook that runs while the read still blocks
fun micChunks(open: () -> MicCapture? = ::openMicCapture): Flow<ByteArray> = flow {
    val mic = open() ?: throw MicUnavailableException("Microphone unavailable")
    // Cancellation can't interrupt a blocking read on this thread: unblock it from the cancelling thread.
    val abortHandle = currentCoroutineContext()[Job]?.invokeOnCompletion(onCancelling = true) { runCatching { mic.abort() } }
    try {
        val buf = ByteArray(V720.TALK_PCM_BYTES)
        while (true) {
            var got = 0
            while (got < buf.size) {
                currentCoroutineContext().ensureActive()
                val n = mic.read(buf, got, buf.size - got)
                currentCoroutineContext().ensureActive() // an abort()ed read returns early: don't report that as a failure
                if (n < 0) throw MicUnavailableException("Microphone stopped delivering audio")
                got += n
            }
            emit(buf.copyOf())
        }
    } finally {
        abortHandle?.dispose()
        mic.close()
    }
}.flowOn(micDispatcher)
