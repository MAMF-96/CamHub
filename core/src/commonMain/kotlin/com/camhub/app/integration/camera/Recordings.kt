package com.camhub.app.integration.camera

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime

/** A piece of recording, in the recorder's own time. [event]: something moved, and it is no recording by the clock. */
data class RecordedPart(val from: LocalDateTime, val to: LocalDateTime, val event: Boolean)

/** [problem]: what the recorder says about it, null when all is well. */
data class RecorderDisk(val totalGb: Int, val problem: String?)

/** What a recorder kept of one camera. */
interface CameraRecordings {
    /** Oldest first, cut to [day]. */
    suspend fun of(day: LocalDate): List<RecordedPart>
    /** Address of the video; gaps are skipped. */
    fun play(from: LocalDateTime, to: LocalDateTime): String
    suspend fun disks(): List<RecorderDisk>
}

/** Process-wide lookup from a camera device id to its recordings (like [PtzCameras]). */
object RecordedCameras {
    private val cams = MutableStateFlow<Map<String, CameraRecordings>>(emptyMap())
    fun observe(deviceId: String): Flow<CameraRecordings?> = cams.map { it[deviceId] }.distinctUntilChanged()
    fun get(deviceId: String): CameraRecordings? = cams.value[deviceId]
    internal fun register(deviceId: String, r: CameraRecordings) = cams.update { it + (deviceId to r) }
    internal fun unregister(deviceId: String, r: CameraRecordings) = cams.update { if (it[deviceId] === r) it - deviceId else it }
}

internal fun dayStart(day: LocalDate) = LocalDateTime(day, LocalTime(0, 0))
internal fun dayEnd(day: LocalDate) = LocalDateTime(day, LocalTime(23, 59, 59))

/** In order, and only what lies on [day]. */
internal fun List<RecordedPart>.on(day: LocalDate): List<RecordedPart> =
    map { it.copy(from = maxOf(it.from, dayStart(day)), to = minOf(it.to, dayEnd(day))) }.filter { it.from < it.to }.distinct().sortedBy { it.from }

/** Digits only, `20260131T080000`. */
internal fun LocalDateTime.packed(between: String = "", middle: String = "T"): String {
    fun p(v: Int) = v.toString().padStart(2, '0')
    return listOf(year.toString(), p(monthNumber), p(dayOfMonth)).joinToString(between) + middle + listOf(p(hour), p(minute), p(second)).joinToString(between)
}

/** `2026-01-31 08:00:00`, also with one digit, a T, or a zone, which recorders write without meaning it. */
internal fun recorderTime(text: String): LocalDateTime? = Regex("""(\d{4})-(\d+)-(\d+)[T ](\d+):(\d+):(\d+)""").find(text)?.destructured?.let { (y, mo, d, h, mi, s) ->
    runCatching { LocalDateTime(y.toInt(), mo.toInt(), d.toInt(), h.toInt(), mi.toInt(), s.toInt()) }.getOrNull()
}
