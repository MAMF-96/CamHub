package com.camhub.app.ui.camera

import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi

actual val micCaptureSupported: Boolean = true

actual fun micPermissionGranted(): Boolean = true

actual fun requestMicPermission() = Unit

actual fun openMicCapture(): MicCapture? = runCatching {
    val format = AudioFormat(MIC_SAMPLE_RATE.toFloat(), 16, 1, true, false)
    val line = AudioSystem.getTargetDataLine(format)
    try {
        line.open(format, 1280 * 4)
        line.start()
    } catch (e: Throwable) {
        runCatching { line.close() }
        throw e
    }
    object : MicCapture {
        override fun read(buf: ByteArray, off: Int, len: Int): Int = line.read(buf, off, len).let { if (it < 0) -1 else it }
        /** stop() + flush() from the cancelling thread make a blocked read() return what it has. */
        override fun abort() { runCatching { line.stop(); line.flush() } }
        override fun close() { runCatching { line.stop() }; line.close() }
    }
}.getOrNull()

@OptIn(ExperimentalCoroutinesApi::class)
internal actual val micDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)
