package com.camhub.app.ui.camera

import kotlinx.coroutines.CoroutineDispatcher

/** Streams 16-bit mono PCM to the speaker. [write] may block until the device has room; call it off the main thread. */
interface PcmPlayer {
    fun write(samples: ShortArray)
    fun close()
}

/** True where [openPcmPlayer] can play audio (Android AudioTrack, desktop javax.sound). */
expect val pcmPlaybackSupported: Boolean

/** Where [PcmPlayer.write] runs: it blocks when the device buffer is full, so it must not take a shared pool thread. */
expect val audioDispatcher: CoroutineDispatcher

/** Opens a speaker for [sampleRate] Hz mono 16-bit PCM, or null where unsupported / no audio device. */
expect fun openPcmPlayer(sampleRate: Int): PcmPlayer?
