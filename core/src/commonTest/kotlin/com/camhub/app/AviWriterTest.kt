package com.camhub.app

import com.camhub.app.media.AviMjpegWriter
import com.camhub.app.media.MemoryAppendStore
import com.camhub.app.media.captureFileName
import com.camhub.app.media.jpegSize
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Parses the AVI back (RIFF walk) and checks headers, chunk counts, index offsets and payloads. */
class AviWriterTest {
    private class Chunk(val id: String, val start: Int, val size: Int, val list: String? = null, val children: List<Chunk> = emptyList())

    private fun u32(b: ByteArray, o: Int): Long = (b[o].toLong() and 0xFF) or ((b[o + 1].toLong() and 0xFF) shl 8) or
        ((b[o + 2].toLong() and 0xFF) shl 16) or ((b[o + 3].toLong() and 0xFF) shl 24)
    private fun u16(b: ByteArray, o: Int): Int = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
    private fun cc(b: ByteArray, o: Int) = b.copyOfRange(o, o + 4).decodeToString()

    private fun walk(b: ByteArray, from: Int, to: Int): List<Chunk> {
        val out = mutableListOf<Chunk>()
        var i = from
        while (i + 8 <= to) {
            val id = cc(b, i); val size = u32(b, i + 4).toInt()
            out += if (id == "LIST") Chunk(id, i + 8, size, cc(b, i + 8), walk(b, i + 12, i + 8 + size)) else Chunk(id, i + 8, size)
            i += 8 + size + (size and 1)
        }
        assertEquals(to, i, "chunks fill their parent exactly")
        return out
    }

    /** Minimal baseline JPEG header with SOF0 width/height + filler, odd length on purpose. */
    private fun jpeg(w: Int, h: Int, extra: Int): ByteArray {
        val sof = byteArrayOf(0xFF.toByte(), 0xC0.toByte(), 0, 11, 8, (h shr 8).toByte(), h.toByte(), (w shr 8).toByte(), w.toByte(), 1, 1, 0x11, 0)
        val app0 = byteArrayOf(0xFF.toByte(), 0xE0.toByte(), 0, 4, 0, 0)
        return byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + app0 + sof + ByteArray(extra) { 0x22 } + byteArrayOf(0xFF.toByte(), 0xD9.toByte())
    }

    @Test
    fun readsJpegSize() {
        assertEquals(640 to 480, jpegSize(jpeg(640, 480, 10)))
        assertNull(jpegSize(byteArrayOf(1, 2, 3, 4)))
    }

    @Test
    fun writesMjpegPlusPcmAvi() {
        val store = MemoryAppendStore(16)
        val w = AviMjpegWriter(store, withAudio = true)
        val frames = (0 until 21).map { jpeg(640, 480, 100 + it) } // mixed odd/even sizes → padding
        w.addAudio(ShortArray(800) { 1 }) // before the first frame: dropped
        frames.forEachIndexed { i, f ->
            w.addVideoFrame(f, 1_000L + i * 100L) // 10 fps over 2 s
            if (i % 2 == 0) w.addAudio(ShortArray(800) { (it * 40 - 16000).toShort() })
        }
        assertEquals(10.0, w.fps, 0.001)
        val out = mutableListOf<ByteArray>()
        w.finish { b, o, n -> out += b.copyOfRange(o, o + n) }
        val avi = out.fold(ByteArray(0)) { a, b -> a + b }

        assertEquals("RIFF", cc(avi, 0)); assertEquals("AVI ", cc(avi, 8))
        assertEquals(avi.size - 8L, u32(avi, 4))
        val top = walk(avi, 12, avi.size)
        assertEquals(listOf("LIST", "LIST", "idx1"), top.map { it.id })
        val hdrl = top[0]; val movi = top[1]; val idx1 = top[2]
        assertEquals("hdrl", hdrl.list); assertEquals("movi", movi.list)

        val avih = hdrl.children[0]
        assertEquals("avih", avih.id); assertEquals(56, avih.size)
        assertEquals(100_000L, u32(avi, avih.start))       // µs per frame at 10 fps
        assertEquals(0x110L, u32(avi, avih.start + 12))    // HASINDEX | ISINTERLEAVED
        assertEquals(21L, u32(avi, avih.start + 16))       // total frames
        assertEquals(2L, u32(avi, avih.start + 24))        // streams
        assertEquals(640L, u32(avi, avih.start + 32)); assertEquals(480L, u32(avi, avih.start + 36))

        val (vStrl, aStrl) = hdrl.children.drop(1)
        val vStrh = vStrl.children[0]; val vStrf = vStrl.children[1]
        assertEquals("vids", cc(avi, vStrh.start)); assertEquals("MJPG", cc(avi, vStrh.start + 4))
        assertEquals(10.0, u32(avi, vStrh.start + 24).toDouble() / u32(avi, vStrh.start + 20)) // rate / scale
        assertEquals(21L, u32(avi, vStrh.start + 32))
        assertEquals(40, vStrf.size); assertEquals("MJPG", cc(avi, vStrf.start + 16))
        val aStrh = aStrl.children[0]; val aStrf = aStrl.children[1]
        assertEquals("auds", cc(avi, aStrh.start))
        assertEquals(11L * 800, u32(avi, aStrh.start + 32)) // samples
        assertEquals(1, u16(avi, aStrf.start)); assertEquals(1, u16(avi, aStrf.start + 2))
        assertEquals(8000L, u32(avi, aStrf.start + 4)); assertEquals(16000L, u32(avi, aStrf.start + 8))
        assertEquals(16, u16(avi, aStrf.start + 14))

        val chunks = movi.children
        assertEquals(21, chunks.count { it.id == "00dc" })
        assertEquals(11, chunks.count { it.id == "01wb" })
        assertTrue(chunks.filter { it.id == "01wb" }.all { it.size == 1600 })
        chunks.filter { it.id == "00dc" }.forEachIndexed { i, c -> assertContentEquals(frames[i], avi.copyOfRange(c.start, c.start + c.size)) }

        // idx1: one entry per chunk, offsets relative to the "movi" FOURCC.
        assertEquals(chunks.size * 16, idx1.size)
        val moviFourcc = movi.start
        for (k in chunks.indices) {
            val e = idx1.start + 16 * k
            assertEquals(chunks[k].id, cc(avi, e))
            assertEquals(0x10L, u32(avi, e + 4))
            val off = moviFourcc + u32(avi, e + 8).toInt()
            assertEquals(chunks[k].id, cc(avi, off))
            assertEquals(chunks[k].size.toLong(), u32(avi, e + 12))
        }
    }

    @Test
    fun videoOnlyAviHasOneStream() {
        val w = AviMjpegWriter(MemoryAppendStore(), withAudio = false)
        repeat(3) { w.addVideoFrame(jpeg(320, 240, 50), it * 250L) }
        w.addAudio(ShortArray(10))
        var avi = ByteArray(0)
        w.finish { b, o, n -> avi += b.copyOfRange(o, o + n) }
        val top = walk(avi, 12, avi.size)
        assertEquals(1L, u32(avi, top[0].children[0].start + 24))
        assertEquals(2, top[0].children.size) // avih + one strl
        assertEquals(3, top[1].children.size)
        assertEquals(4.0, w.fps, 0.001)
    }

    @Test
    fun missingSoundBecomesSilence() {
        val w = AviMjpegWriter(MemoryAppendStore(), withAudio = true)
        w.addVideoFrame(jpeg(320, 240, 50), 10_000)
        w.addAudio(ShortArray(800) { 1 }, 10_100)
        w.addAudio(ShortArray(800) { 1 }, 10_350) // 150 ms late: only jitter
        w.addAudio(ShortArray(800) { 1 }, 13_000) // the network was gone
        w.addVideoFrame(jpeg(320, 240, 50), 13_000)
        var avi = ByteArray(0)
        w.finish { b, o, n -> avi += b.copyOfRange(o, o + n) }
        val top = walk(avi, 12, avi.size)
        assertEquals(3L * 8000, u32(avi, top[0].children[2].children[0].start + 32), "as long as the video")
    }

    @Test
    fun aSilentMicrophoneLeavesNoTrack() {
        val w = AviMjpegWriter(MemoryAppendStore(), withAudio = true)
        repeat(3) { w.addVideoFrame(jpeg(320, 240, 50), it * 250L) }
        var avi = ByteArray(0)
        w.finish { b, o, n -> avi += b.copyOfRange(o, o + n) }
        val top = walk(avi, 12, avi.size)
        assertEquals(1L, u32(avi, top[0].children[0].start + 24)); assertEquals(2, top[0].children.size)
    }

    @Test
    fun captureNamesAreFileSystemSafe() {
        assertEquals("CamHub_Nax_Cam_1_20260105-163600.jpg", captureFileName("Nax Cam/1", "20260105-163600", "jpg"))
        assertEquals("CamHub_camera_x.avi", captureFileName("???", "x", "avi"))
    }
}
