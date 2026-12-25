package com.camhub.app.platform

/** Haptics: the Vibrator, or nothing in tests. */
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
