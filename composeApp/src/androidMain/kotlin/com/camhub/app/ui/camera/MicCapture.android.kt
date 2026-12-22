package com.camhub.app.ui.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import com.camhub.app.CamHubApplication
import com.camhub.app.media.AndroidAppContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi

actual val micCaptureSupported: Boolean = true

actual fun micPermissionGranted(): Boolean =
    AndroidAppContext.context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

actual fun requestMicPermission() {
    (AndroidAppContext.context as? CamHubApplication)?.micPermissionRequester?.invoke()
}

@SuppressLint("MissingPermission") // checked by micPermissionGranted()
actual fun openMicCapture(): MicCapture? {
    if (!micPermissionGranted()) return null
    var rec: AudioRecord? = null
    val effects = mutableListOf<android.media.audiofx.AudioEffect>()
    return try {
        val min = AudioRecord.getMinBufferSize(MIC_SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val r = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION, MIC_SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            maxOf(min, 1280) * 2,
        )
        rec = r
        if (r.state != AudioRecord.STATE_INITIALIZED) { r.release(); return null }
        // Phone-side 3A, as the vendor app's init3A(): the camera's speaker is next to its microphone, so echo matters.
        val id = r.audioSessionId
        if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(id)?.let { it.enabled = true; effects += it }
        if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(id)?.let { it.enabled = true; effects += it }
        if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(id)?.let { it.enabled = true; effects += it }
        r.startRecording()
        object : MicCapture {
            private val lock = Any()
            private var released = false

            override fun read(buf: ByteArray, off: Int, len: Int): Int = r.read(buf, off, len).let { if (it < 0) -1 else it }

            /** AudioRecord.stop() from the cancelling thread makes a blocked read() return; release waits for [close]. */
            override fun abort() = synchronized(lock) {
                if (!released && r.recordingState == AudioRecord.RECORDSTATE_RECORDING) runCatching { r.stop() }
                Unit
            }

            /** Runs on the reading thread once read() has returned, so release() never races a read in progress. */
            override fun close() = synchronized(lock) {
                if (released) return@synchronized
                released = true
                effects.forEach { runCatching { it.release() } }
                if (r.recordingState == AudioRecord.RECORDSTATE_RECORDING) runCatching { r.stop() }
                r.release()
            }
        }
    } catch (e: Throwable) {
        effects.forEach { runCatching { it.release() } }
        runCatching { rec?.release() }
        null
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal actual val micDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)
