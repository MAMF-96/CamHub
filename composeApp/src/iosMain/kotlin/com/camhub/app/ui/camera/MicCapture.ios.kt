package com.camhub.app.ui.camera

/** Talk-back (microphone capture) is not implemented on this platform yet. */
actual val micCaptureSupported: Boolean = false

actual fun micPermissionGranted(): Boolean = false

actual fun requestMicPermission() = Unit

actual fun openMicCapture(): MicCapture? = null
