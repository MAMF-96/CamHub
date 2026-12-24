package com.camhub.app.media

/** Turns H.264 / H.265 video into JPEG pictures, which everything else in the app works with. Not thread-safe. */
interface VideoToJpeg {
    /** [unit] is one picture in Annex-B form. Returns the finished pictures (they may lag, and some are left out to spare the phone); null = could not take it. */
    fun feed(unit: ByteArray): List<ByteArray>?
    fun close()
}

/** [width] and [height] are a hint; the stream itself knows better. Throws where the platform cannot do it. */
expect fun videoToJpeg(h265: Boolean, width: Int, height: Int): VideoToJpeg
