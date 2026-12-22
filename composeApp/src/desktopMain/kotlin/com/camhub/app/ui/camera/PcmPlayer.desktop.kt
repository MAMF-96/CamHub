package com.camhub.app.ui.camera

import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.SourceDataLine
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi

actual val pcmPlaybackSupported: Boolean = true

@OptIn(ExperimentalCoroutinesApi::class)
actual val audioDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)

actual fun openPcmPlayer(sampleRate: Int): PcmPlayer? = runCatching {
    val format = AudioFormat(sampleRate.toFloat(), 16, 1, true, false)
    val line = AudioSystem.getSourceDataLine(format)
    try {
        line.open(format, sampleRate / 2 * 2) // ≈ 0.5 s buffer
        line.start()
    } catch (e: Throwable) {
        closeQuietly(line)
        throw e
    }
    object : PcmPlayer {
        override fun write(samples: ShortArray) {
            val b = ByteArray(samples.size * 2)
            for (i in samples.indices) { val v = samples[i].toInt(); b[2 * i] = v.toByte(); b[2 * i + 1] = (v shr 8).toByte() }
            line.write(b, 0, b.size)
        }
        override fun close() { runCatching { line.stop() }; line.close() }
    }
}.getOrNull()

private fun closeQuietly(line: SourceDataLine) { runCatching { line.close() } }
