package com.camhub.app.ui.camera

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/** Talk-back (microphone capture) is not implemented on this platform yet. */
actual val micCaptureSupported: Boolean = false

actual fun micPermissionGranted(): Boolean = false

actual fun requestMicPermission() = Unit

actual fun openMicCapture(): MicCapture? = null

internal actual val micDispatcher: CoroutineDispatcher = Dispatchers.Default
