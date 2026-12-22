package com.camhub.app.ui.camera

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi

actual val pcmPlaybackSupported: Boolean = true

@OptIn(ExperimentalCoroutinesApi::class)
actual val audioDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)

actual fun openPcmPlayer(sampleRate: Int): PcmPlayer? = runCatching {
    val min = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
    val track = AudioTrack.Builder()
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
        .setBufferSizeInBytes((min.coerceAtLeast(1024)) * 4)
        .setTransferMode(AudioTrack.MODE_STREAM)
        .build()
    try {
        track.play()
    } catch (e: Throwable) {
        track.release()
        throw e
    }
    object : PcmPlayer {
        override fun write(samples: ShortArray) { track.write(samples, 0, samples.size) }
        override fun close() { runCatching { track.stop() }; track.release() }
    }
}.getOrNull()
