package com.camhub.app

import com.camhub.app.integration.camera.Playout
import com.camhub.app.integration.camera.RtpJpegAssembler
import com.camhub.app.integration.camera.RtspSound
import com.camhub.app.integration.camera.decodeULaw
import com.camhub.app.integration.camera.jpegWidth
import com.camhub.app.integration.camera.parseSdpVideo
import com.camhub.app.integration.camera.quantTables
import com.camhub.app.integration.camera.rtspControlUrl
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RtspJpegTest {
    private val quant = ByteArray(128) { (it + 1).toByte() }

    /** Type 0x41 = 4:2:0 with restart markers, as the camera sends it. */
    private fun packet(offset: Int, data: ByteArray, last: Boolean, ts: Int = 1, q: Int = 255, tables: ByteArray? = quant): ByteArray {
        val rtp = byteArrayOf(0x80.toByte(), (26 or if (last) 0x80 else 0).toByte(), 0, 0, 0, 0, 0, ts.toByte(), 0, 0, 0, 1)
        val jpeg = byteArrayOf(0, (offset shr 16).toByte(), (offset shr 8).toByte(), offset.toByte(), 0x41, q.toByte(), 80, 60, 0, 40, -1, -1)
        val t = if (offset == 0 && q >= 128) byteArrayOf(0, 0, 0, (tables?.size ?: 0).toByte()) + (tables ?: ByteArray(0)) else ByteArray(0)
        return rtp + jpeg + t + data
    }
    private fun data(n: Int, from: Int) = ByteArray(n) { ((from + it) % 100).toByte() }
    private fun ByteArray.endsWith(b: ByteArray) = copyOfRange(size - b.size, size).contentEquals(b)

    @Test
    fun rebuildsPictureWithRestartInterval() {
        val a = RtpJpegAssembler()
        assertNull(a.feed(packet(0, data(1200, 0), last = false)))
        val jpeg = assertNotNull(a.feed(packet(1200, data(300, 1200), last = true)))
        assertEquals(640, jpegWidth(jpeg))
        assertTrue(jpeg.endsWith(data(1500, 0) + byteArrayOf(-1, 0xD9.toByte())))
        assertContentEquals(byteArrayOf(-1, 0xDB.toByte(), 0, 67, 0) + quant.copyOf(64), jpeg.copyOfRange(2, 71))
        // Restart interval 40, right after both tables.
        assertContentEquals(byteArrayOf(-1, 0xDD.toByte(), 0, 4, 0, 40), jpeg.copyOfRange(140, 146))
        // A camera that sends its own end marker does not get a second one.
        val own = assertNotNull(a.feed(packet(0, byteArrayOf(5, -1, 0xD9.toByte()), last = true)))
        assertTrue(own.endsWith(byteArrayOf(5, -1, 0xD9.toByte())))
    }

    @Test
    fun dropsDamagedPictureAndRecovers() {
        val a = RtpJpegAssembler()
        a.feed(packet(0, data(100, 0), last = false))
        assertNull(a.feed(packet(200, data(100, 0), last = true)), "a packet was lost")
        a.feed(packet(0, data(100, 0), last = false, ts = 2))
        assertNull(a.feed(packet(100, data(100, 0), last = true, ts = 3)), "belongs to another picture")
        assertNull(a.feed(ByteArray(5)))
        for (n in 12..180) a.feed(packet(0, data(10, 0), last = true, ts = 4).copyOf(n)) // cut anywhere: no crash
        assertNotNull(a.feed(packet(0, data(10, 0), last = true, ts = 5)))
        // Tables may be sent once and only named afterwards.
        assertNotNull(a.feed(packet(0, data(10, 0), last = true, ts = 6, tables = null)))
        assertNull(RtpJpegAssembler().feed(packet(0, data(10, 0), last = true, tables = null)))
    }

    @Test
    fun countsPicturesWithHoles() {
        val a = RtpJpegAssembler()
        for (ts in 1..3) assertNotNull(a.feed(packet(0, data(10, 0), last = true, ts = ts)))
        assertEquals(0, a.lost)
        a.feed(packet(0, data(100, 0), last = false, ts = 4))
        a.feed(packet(200, data(100, 0), last = true, ts = 4))
        assertNotNull(a.feed(packet(0, data(10, 0), last = true, ts = 5)))
        assertEquals(1, a.lost)
        assertEquals(5, a.seen)
    }

    @Test
    fun showsBunchedPicturesEvenly() {
        val p = Playout()
        // Taken every 40 ms, arriving three at a time.
        val due = (0 until 30).map { p.due(it * 3600, 10_000L + it / 3 * 120 + 80) }
        assertTrue(due.zipWithNext { a, b -> b - a }.all { it in 38..40 }, due.toString())
        // A long gap: at once, no pile-up, and never far behind.
        assertEquals(20_000, p.due(30 * 3600, 20_000))
        assertEquals(20_040, p.due(31 * 3600, 20_001))
        assertEquals(20_202, p.due(5, 20_002), "the camera started over")
        assertTrue((1..200).all { p.due(5 + it * 9000, 20_002L + it) <= 20_502L + it })
        // The camera's clock runs too fast: no jumps.
        val fast = Playout()
        assertTrue((0 until 300).map { fast.due(it * 3600, 10_000L + it * 33) }.zipWithNext { a, b -> b - a }.all { it in 25..40 })
    }

    @Test
    fun computedTables() {
        val t = assertNotNull(quantTables(50))
        assertEquals(128, t.size)
        assertEquals(listOf(16, 11, 12), t.take(3).map { it.toInt() })
        assertEquals(17, t[64].toInt())
        assertNull(quantTables(0)); assertNull(quantTables(100))
    }

    @Test
    fun readsSound() {
        fun sound(media: String) = assertNotNull(parseSdpVideo("m=video 0 RTP/AVP 26\r\n$media")).sound
        assertEquals(RtspSound(0, aLaw = false, "track2"), sound("m=audio 0 RTP/AVP 0\r\na=control:track2\r\n"))
        assertEquals(RtspSound(97, aLaw = true, null), sound("m=audio 0 RTP/AVP 97\r\na=rtpmap:97 pcma/8000/1\r\n"))
        assertNull(sound("m=audio 0 RTP/AVP 97\r\na=rtpmap:97 MPEG4-GENERIC/16000\r\n"))
        assertNull(sound("m=audio 0 RTP/AVP 0\r\na=rtpmap:0 PCMU/16000\r\n"))
        assertNull(sound(""))
        // G.711 reference values.
        assertEquals(listOf(-32124, 32124, 0, 0, -8, 8), listOf(0x00, 0x80, 0x7F, 0xFF, 0x7E, 0xFE).map { decodeULaw(it).toInt() })
        assertEquals(-32124, decodeULaw(0xFFFFFF00.toInt()).toInt(), "a negative byte")
    }

    @Test
    fun readsSdp() {
        val sdp = "v=0\r\na=control:*\r\nm=audio 0 RTP/AVP 0\r\na=control:a\r\nm=video 0 RTP/AVP 26\r\na=control:track1\r\n"
        val v = assertNotNull(parseSdpVideo(sdp))
        assertTrue(v.isJpeg); assertEquals("track1", v.control); assertEquals(26, v.payloadType)
        assertFalse(assertNotNull(parseSdpVideo("m=video 0 RTP/AVP 96\r\na=rtpmap:96 H264/90000")).isJpeg)
        assertTrue(assertNotNull(parseSdpVideo("m=video 0 RTP/AVP 97\r\na=rtpmap:97 JPEG/90000")).isJpeg)
        assertNull(parseSdpVideo("m=audio 0 RTP/AVP 0"))
        assertEquals("rtsp://h/webcam/track1", rtspControlUrl("rtsp://h/webcam/", "track1"))
        assertEquals("rtsp://h/webcam", rtspControlUrl("rtsp://h/webcam", "*"))
        assertEquals("rtsp://x/y", rtspControlUrl("rtsp://h/webcam", "rtsp://x/y"))
    }
}
