package com.camhub.app.media

import com.camhub.app.platform.currentTimeMillis
import kotlinx.datetime.Instant
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

/** The few picture operations that need the platform's JPEG codec. Call off the main thread. */
expect object JpegTools {
    /** The picture shrunk to [w]×[h] brightness values (0–255, row by row), or null when it cannot be decoded. */
    fun luma(jpeg: ByteArray, w: Int, h: Int): ByteArray?
    /** The picture with [text] written in its lower corner; the original when it cannot be decoded. */
    fun stamp(jpeg: ByteArray, text: String): ByteArray
}

internal fun localTime(ms: Long): LocalDateTime = Instant.fromEpochMilliseconds(ms).toLocalDateTime(TimeZone.currentSystemDefault())

private fun p2(v: Int) = v.toString().padStart(2, '0')

/** "2026-01-05 16:36:00" in local time: what is written on pictures. */
fun dateStamp(ms: Long): String = localTime(ms).run { "$year-${p2(monthNumber)}-${p2(dayOfMonth)} ${p2(hour)}:${p2(minute)}:${p2(second)}" }

/** "20260105-163600" in local time: what files are named after. */
fun captureStamp(ms: Long = currentTimeMillis()): String =
    localTime(ms).run { "$year${p2(monthNumber)}${p2(dayOfMonth)}-${p2(hour)}${p2(minute)}${p2(second)}" }
