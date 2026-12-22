package com.camhub.app.ui.camera

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/** Camera audio playback is not implemented on this platform yet. */
actual val pcmPlaybackSupported: Boolean = false

actual val audioDispatcher: CoroutineDispatcher = Dispatchers.Default

actual fun openPcmPlayer(sampleRate: Int): PcmPlayer? = null
