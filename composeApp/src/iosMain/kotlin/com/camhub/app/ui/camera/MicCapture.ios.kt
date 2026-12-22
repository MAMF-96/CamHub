package com.camhub.app.ui.camera

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.IO

/** Talk-back (microphone capture) is not implemented on this platform yet. */
actual val micCaptureSupported: Boolean = false

actual fun micPermissionGranted(): Boolean = false

actual fun requestMicPermission() = Unit

actual fun openMicCapture(): MicCapture? = null

@OptIn(ExperimentalCoroutinesApi::class)
internal actual val micDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)
