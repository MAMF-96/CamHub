package com.camhub.app

import com.camhub.app.integration.camera.Dvrip
import com.camhub.app.integration.camera.DvripMedia
import com.camhub.app.integration.camera.JieliPictures
import com.camhub.app.integration.camera.Pppp
import com.camhub.app.integration.camera.PpppPictures
import com.camhub.app.integration.camera.Reolink
import com.camhub.app.integration.camera.ReolinkMedia
import com.camhub.app.integration.camera.TsVideo
import com.camhub.app.integration.camera.hexBytes
import com.camhub.app.integration.camera.le16Bytes
import com.camhub.app.integration.camera.le32Bytes
import com.camhub.app.integration.camera.parseGoProFiles
import com.camhub.app.integration.camera.ptzDirection
import com.camhub.app.integration.camera.videoCodecOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The codings of the cameras with protocols of their own. */
class RawCamerasTest {
    private fun jpeg(size: Int, fill: Int) = ByteArray(size) { fill.toByte() }.also { b ->
        b[0] = 0xFF.toByte(); b[1] = 0xD8.toByte(); b[2] = 0xFF.toByte(); b[size - 2] = 0xFF.toByte(); b[size - 1] = 0xD9.toByte()
    }

    @Test fun ppppCoding() {
        val p = Pppp.packet(Pppp.DATA, ByteArray(300) { it.toByte() })
        assertContentEquals(p, Pppp.decode(Pppp.encode(p)))
        assertTrue(!Pppp.encode(p).contentEquals(p))
        assertEquals(300, Pppp.parse(p)!!.second.size)
        assertNull(Pppp.parse(byteArrayOf(1, 2, 3, 4)))
        val d = ByteArray(33) { it.toByte() }
        assertContentEquals(d, Pppp.swapDecode(Pppp.swapEncode(d)))
        assertEquals("DGOK-123456-ABCDE", Pppp.deviceId("DGOK".encodeToByteArray() + hexBytes("000000000001E240") + "ABCDE\u0000\u0000\u0000".encodeToByteArray()))
    }

    @Test fun ppppPicturesSurviveMixUpLossAndTheCounterStartingOver() {
        val out = mutableListOf<ByteArray>()
        val p = PpppPictures()
        val marker = hexBytes("55AA15A8") + ByteArray(28)
        fun pieces(from: Int, j: ByteArray) = (marker + j).toList().chunked(1000).mapIndexed { i, b -> ((from + i) and 0xFFFF) to b.toByteArray() }
        val a = jpeg(2500, 1); val b = jpeg(2500, 2); val c = jpeg(2500, 3); val e = jpeg(500, 4)
        // Counter passes 65535 inside a; the pieces of a arrive swapped; the middle of b is lost.
        val sent = pieces(65534, a).let { listOf(it[0], it[2], it[1]) } + pieces(1, b).let { listOf(it[0], it[2]) } + pieces(4, c) + pieces(7, e) + pieces(8, e)
        sent.forEach { (i, d) -> p.feed(i, d)?.let { out += it } }
        assertEquals(listOf(1, 3), out.take(2).map { it[100].toInt() })
        assertContentEquals(a, out[0]); assertContentEquals(c, out[1])
        assertEquals(4, out.last()[100].toInt())
    }

    @Test fun jieliPictures() {
        fun piece(n: Int, j: ByteArray, from: Int, to: Int) = byteArrayOf(2, 0) + le16Bytes(to - from) + le32Bytes(n) + le32Bytes(j.size) + le32Bytes(from) + le32Bytes(0) + j.copyOfRange(from, to)
        val p = JieliPictures(); val j = jpeg(3000, 7)
        assertNull(p.feed(piece(1, j, 0, 1400)))
        assertNull(p.feed(piece(1, j, 1400, 2800)))
        assertContentEquals(j, p.feed(piece(1, j, 2800, 3000)))
        // One missing: no picture, and the next one is whole again.
        assertNull(p.feed(piece(2, j, 0, 1400))); assertNull(p.feed(piece(2, j, 2800, 3000)))
        assertContentEquals(j, p.feed(piece(3, j, 0, 1500) + piece(3, j, 1500, 3000)))
    }

    @Test fun dvrip() {
        // The well-known hash of the empty password.
        assertEquals("tlJwpbo6", Dvrip.passwordHash(""))
        val key = byteArrayOf(0, 0, 0, 1, 0x67) + ByteArray(20); val next = byteArrayOf(0, 0, 0, 1, 0x61, 9)
        val stream = hexBytes("000001FC020A2816") + le32Bytes(0) + le32Bytes(key.size) + key +
            hexBytes("000001FA0E02") + le16Bytes(3) + hexBytes("D5D5D5") + hexBytes("000001FD") + le32Bytes(next.size) + next
        // Cut anywhere, the same comes out.
        for (cut in listOf(1, 7, 19, stream.size)) {
            val m = DvripMedia()
            val parts = stream.toList().chunked(cut).flatMap { m.feed(it.toByteArray()) }
            assertEquals(3, parts.size, "cut $cut")
            (parts[0] as DvripMedia.Video).let { assertContentEquals(key, it.unit); assertEquals(320 to 176, it.width to it.height) }
            assertEquals(3, (parts[1] as DvripMedia.Sound).samples.size)
            assertContentEquals(next, (parts[2] as DvripMedia.Video).unit)
        }
    }

    @Test fun reolink() {
        val x = "<?xml version=\"1.0\"?>".encodeToByteArray()
        assertContentEquals(x, Reolink.scramble(Reolink.scramble(x, 250), 250))
        assertEquals(20, Reolink.header(1, 0, 250, 1, legacy = true).size)
        assertEquals(24, Reolink.header(3, 10, 0, 1).size)
        assertEquals(31, Reolink.hash("a").length)
        assertEquals("abc", Reolink.xmlValue("<body><nonce>abc</nonce></body>", "nonce"))
        val a = byteArrayOf(0, 0, 0, 1, 0x67, 5, 5); val b = byteArrayOf(0, 0, 0, 1, 0x61)
        val stream = "1001".encodeToByteArray() + le32Bytes(32) + ByteArray(24) +
            "00dcH264".encodeToByteArray() + le32Bytes(a.size) + le32Bytes(4) + ByteArray(8) + ByteArray(4) + a + ByteArray(1) +
            "05wb".encodeToByteArray() + le16Bytes(5) + le16Bytes(5) + ByteArray(8) +
            "01dcH264".encodeToByteArray() + le32Bytes(b.size) + le32Bytes(0) + ByteArray(8) + b + ByteArray(3)
        for (cut in listOf(1, 13, stream.size)) {
            val m = ReolinkMedia()
            val units = stream.toList().chunked(cut).flatMap { m.feed(it.toByteArray()) }
            assertEquals(2, units.size, "cut $cut"); assertContentEquals(a, units[0]); assertContentEquals(b, units[1])
        }
    }

    @Test fun goProPreview() {
        fun packet(pid: Int, begins: Boolean, n: Int, body: ByteArray): ByteArray {
            val stuffing = 184 - body.size
            val head = byteArrayOf(0x47, ((if (begins) 0x40 else 0) or (pid shr 8)).toByte(), pid.toByte(), ((if (stuffing > 0) 0x30 else 0x10) or (n and 15)).toByte())
            val fill = if (stuffing == 0) ByteArray(0) else byteArrayOf((stuffing - 1).toByte()) + ByteArray(stuffing - 1) { if (it == 0) 0 else -1 }
            return head + fill + body
        }
        val pat = packet(0, true, 0, byteArrayOf(0) + hexBytes("00B00D0001C100000001F000") + ByteArray(4))
        val pmt = packet(0x1000, true, 0, byteArrayOf(0) + hexBytes("02B0120001C10000E100F0001BE100F000") + ByteArray(4))
        val pes = hexBytes("000001E0000080000000").copyOf(9)
        val unit = byteArrayOf(0, 0, 0, 1, 0x67) + ByteArray(300) { (it % 100 + 1).toByte() }
        fun picture(n: Int) = packet(0x100, true, n, pes + unit.copyOf(175)) + packet(0x100, false, n + 1, unit.copyOfRange(175, unit.size))
        val ts = TsVideo()
        assertTrue(ts.feed(pat + pmt + picture(0)).isEmpty())
        assertContentEquals(unit, ts.feed(picture(2)).single())
        // A packet missing: that picture is left out and the loss reported.
        val broken = picture(4).copyOf(188)
        assertContentEquals(unit, ts.feed(broken).single())
        ts.feed(picture(6))
        assertTrue(ts.lost)
        assertContentEquals(unit, ts.feed(picture(8)).single())
    }

    @Test fun goProFiles() {
        val files = parseGoProFiles(Json.parseToJsonElement(
            """{"media":[{"d":"100GOPRO","fs":[{"n":"GOPR0001.JPG","mod":"1577836800","s":"12"},{"n":"GH010002.MP4","mod":"1577836900","s":"34"},{"n":"GH010002.THM","s":"1"},{"n":"../x.JPG","s":"1"}]}]}""",
        ).jsonObject)
        assertEquals(listOf("100GOPRO/GH010002.MP4", "100GOPRO/GOPR0001.JPG"), files.map { it.path })
        assertEquals("2020-01-01 00:00", files[1].time)
        assertEquals(34, files[0].size)
    }

    @Test fun codecAndDirections() {
        assertEquals(false, videoCodecOf(hexBytes("0000000109F0000000016764")))
        assertEquals(true, videoCodecOf(hexBytes("000000014001000C")))
        assertNull(videoCodecOf(hexBytes("0000000141E0220011")))
        assertEquals(listOf(0, 1, 2, 3, 4, 5, null), listOf(Triple(0f, .5f, 0f), Triple(0f, -.5f, 0f), Triple(-1f, 0f, 0f), Triple(1f, 0f, 0f), Triple(0f, 0f, 1f), Triple(0f, 0f, -1f), Triple(0f, 0f, 0f)).map { (p, t, z) -> ptzDirection(p, t, z) })
    }
}
