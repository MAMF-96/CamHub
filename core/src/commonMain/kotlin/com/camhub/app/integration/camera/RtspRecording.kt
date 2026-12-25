package com.camhub.app.integration.camera

import com.camhub.app.integration.camera.v720.ALaw
import com.camhub.app.platform.currentTimeMillis
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.EOFException

/** It has gone quiet: over, or the network is. */
class RecordingSilentException(began: Boolean) : CameraHttpException(if (began) "The recording stopped" else "The recorder sends no picture")
private class RecordingOver : Exception()

/** One picture of a recording, and how far into it that is. */
class RecordedPicture(val jpeg: ByteArray, val atMs: Long)

/**
 * Plays a recording of a recorder, [url] with its login. Not with the phone's player: Hikvision leaves the picture's
 * parameters out of its description of a recording ("sprop-parameter-sets") and names times by the clock, and that player
 * takes neither. Ends when the recording does. [onSound] gets its sound, 8 kHz, where it has one we can play.
 */
fun recordedPictures(url: String, onSound: (ShortArray) -> Unit = {}): Flow<RecordedPicture> = recordedPictures(url, onSound, VideoPictures())

internal fun recordedPictures(url: String, onSound: (ShortArray) -> Unit, pictures: VideoPictures): Flow<RecordedPicture> = channelFlow {
    try {
        withRtsp(url) { rtsp ->
            val (video, base) = rtsp.describe()
            val h265 = when (val c = video.codec?.substringBefore('/')) { "H264" -> false; "H265" -> true; else -> throw CameraHttpException("The recording is in a format this app can't play: ${c ?: "unknown"}") }
            suspend fun setup(control: String?, channels: String): RtspReply {
                val how = "Transport: RTP/AVP/TCP;unicast;interleaved=$channels"
                val r = rtsp.request("SETUP", rtspControlUrl(base, control), how)
                // The times stand at the end of the address: some want the track before them, others behind.
                return if (r.status == 200 || control == null || "://" in control || '?' !in base) r
                else rtsp.request("SETUP", rtspControlUrl(base.substringBefore('?'), control) + "?" + base.substringAfter('?'), how)
            }
            fun RtspReply.channel(asked: Int) = headers["transport"]?.let { Regex("interleaved=(\\d+)").find(it) }?.groupValues?.get(1)?.toIntOrNull() ?: asked
            val channel = setup(video.control, "0-1").also { if (it.status != 200) throw CameraHttpException("Recorder answered RTSP ${it.status} (SETUP)") }.channel(0)
            val sound = video.sound?.takeIf { it.control != null }
            val soundChannel = sound?.let { s -> runCatchingCancellable { setup(s.control, "2-3") }.getOrNull()?.takeIf { it.status == 200 }?.channel(2) }

            val units = RtpVideoUnits(video.payloadType, h265)
            val playout = Playout(200)
            var began: Int? = null
            var last = 0
            var at = 0L
            var heard = currentTimeMillis()
            var shown = false
            suspend fun media(ch: Int, packet: ByteArray) {
                // RTCP says goodbye.
                if (ch == channel + 1 && saysGoodbye(packet)) throw RecordingOver()
                if (ch == soundChannel) RtpPacket.of(packet)?.takeIf { it.type == sound?.payloadType }?.let { p ->
                    onSound(ShortArray(p.end - p.start) { i -> packet[p.start + i].toInt().let { if (sound!!.aLaw) ALaw.decodeSample(it).toShort() else decodeULaw(it) } })
                }
                if (ch != channel) return
                val lost = units.lost
                val unit = units.feed(packet)
                if (units.lost != lost) pictures.lost()
                if (unit == null) return
                val step = (unit.time - (began ?: unit.time)).let { if (began == null) 0L else (unit.time - last) / 90L }
                began = began ?: unit.time
                last = unit.time
                // A hole between two pieces says nothing about how long it is.
                if (step in 0..2_000) at += step
                // Recorders may send faster than it was recorded; not reading on slows them down.
                delay(playout.due(unit.time, currentTimeMillis()) - currentTimeMillis())
                pictures.feed(unit.bytes).forEach { send(RecordedPicture(it, at)); shown = true; heard = currentTimeMillis() }
            }
            try {
                coroutineScope {
                    val play = rtsp.request("PLAY", base, "Range: npt=0.000-", onMedia = ::media)
                    if (play.status != 200) throw CameraHttpException("Recorder answered RTSP ${play.status} (PLAY)")
                    val watch = launch {
                        var ticks = 0
                        while (true) {
                            delay(1_000)
                            if (currentTimeMillis() - heard > 10_000) throw RecordingSilentException(shown)
                            if (++ticks % 20 == 0) rtsp.send("OPTIONS", base)
                        }
                    }
                    try {
                        while (true) if (rtsp.read(::media).status == 454) break
                    } catch (_: RecordingOver) {
                    } catch (e: EOFException) {
                        // Hanging up is how others say that it is over.
                        if (!shown) throw CameraHttpException("The recorder hung up")
                    }
                    watch.cancel()
                }
            } finally {
                withContext(NonCancellable) { withTimeoutOrNull(500) { runCatching { rtsp.send("TEARDOWN", base) } } }
            }
        }
    } finally {
        pictures.close()
    }
}

private fun saysGoodbye(rtcp: ByteArray): Boolean {
    var at = 0
    while (at + 4 <= rtcp.size) { if (rtcp.u8(at + 1) == 203) return true; at += 4 + 4 * rtcp.be16(at + 2) }
    return false
}

/** Puts H.264 / H.265 pictures together again from RTP packets (RFC 6184, RFC 7798). */
internal class RtpVideoUnits(private val payloadType: Int, private val h265: Boolean) {
    class Unit(val bytes: ByteArray, val time: Int)

    private var parts = mutableListOf<ByteArray>()
    private var size = 0
    private var time = 0
    private var next = -1
    private var piece = false
    /** How often something was missing. */
    var lost = 0; private set

    /**
     * The picture before the one [p] belongs to, once that has begun: the "last packet" mark cannot be trusted, some set
     * it behind the parameters too.
     */
    fun feed(p: ByteArray): Unit? {
        val r = RtpPacket.of(p)?.takeIf { it.type == payloadType } ?: return null
        val number = p.be16(2)
        val hole = next >= 0 && number != next
        next = (number + 1) and 0xFFFF
        var done: Unit? = null
        if (r.timestamp != time) {
            if (size > 0 && !hole) done = Unit(ByteArray(size).also { all -> var at = 0; parts.forEach { it.copyInto(all, at); at += it.size } }, time)
            parts = mutableListOf(); size = 0; piece = false
            time = r.timestamp
        }
        if (hole) { lost++; parts.clear(); size = 0; piece = false }
        take(p, r.start, r.end)
        return done
    }

    private fun add(b: ByteArray) { if (size + b.size <= MAX) { parts += b; size += b.size } }
    private fun whole(p: ByteArray, from: Int, to: Int) { add(START); add(p.copyOfRange(from, to)) }

    private fun take(p: ByteArray, from: Int, to: Int) {
        val head = if (h265) 2 else 1
        if (to - from <= head) return
        val kind = if (h265) p.u8(from) shr 1 and 63 else p.u8(from) and 31
        when {
            // Several in one packet, each with its length.
            kind == (if (h265) 48 else 24) -> {
                var at = from + head
                while (at + 2 <= to) { val n = p.be16(at); at += 2; if (n == 0 || at + n > to) break; whole(p, at, at + n); at += n }
            }
            // One in several packets.
            kind == (if (h265) 49 else 28) -> {
                val f = p.u8(from + head)
                if (f and 0x80 != 0) {
                    piece = true
                    add(START)
                    add(if (h265) byteArrayOf((p.u8(from) and 0x81 or (f and 63 shl 1)).toByte(), p[from + 1]) else byteArrayOf((p.u8(from) and 0xE0 or (f and 31)).toByte()))
                }
                if (piece) add(p.copyOfRange(from + head + 1, to))
            }
            // What is above has no meaning here.
            kind < (if (h265) 48 else 24) -> whole(p, from, to)
        }
    }

    private companion object { val START = byteArrayOf(0, 0, 0, 1); const val MAX = 4 * 1024 * 1024 }
}
