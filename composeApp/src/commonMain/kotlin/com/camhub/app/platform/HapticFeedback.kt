package com.camhub.app.platform

/** Haptics: Android Vibrator, iOS UIImpactFeedbackGenerator, no-op elsewhere. */
interface HapticFeedback {
    fun tick()
    fun success()
    fun error()
}

object NoOpHaptics : HapticFeedback {
    override fun tick() = Unit
    override fun success() = Unit
    override fun error() = Unit
}
