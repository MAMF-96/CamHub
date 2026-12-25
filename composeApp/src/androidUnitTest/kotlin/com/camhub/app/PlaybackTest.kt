package com.camhub.app

import com.camhub.app.integration.camera.RecordedPart
import com.camhub.app.ui.camera.ClockFreeInput
import com.camhub.app.ui.camera.startAt
import kotlinx.datetime.LocalDateTime
import java.io.InputStream
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PlaybackTest {
    /** Hands out [data] in pieces of random length, like a network. */
    private class Pieces(private val data: ByteArray, private val r: Random) : InputStream() {
        private var at = 0
        override fun read() = if (at < data.size) data[at++].toInt() and 0xFF else -1
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (at >= data.size) return -1
            val n = minOf(len, data.size - at, r.nextInt(1, 40))
            data.copyInto(b, off, at, at + n); at += n
            return n
        }
    }

    @Test fun clockTimesAreHiddenWhereverTheLineIsCut() {
        val video = Random(1).nextBytes(5_000)
        fun talk(r: String, s: String) = "RTSP/1.0 200 OK\r\nContent-Length: 60\r\n\r\nv=0\r\na=${s}ange:clock=20260301T0Z-\r\na=range:npt=0-\r\n${r}ange: clock=20260301T0Z-\r\n\r\n".toByteArray()
        repeat(200) { i -> assertContentEquals(talk("x", "x") + video + "ran".toByteArray(), ClockFreeInput(Pieces(talk("R", "r") + video + "ran".toByteArray(), Random(i))).readBytes()) }
    }

    /** The end of an answer must not wait for the next one. */
    @Test fun nothingWaitsThatIsNoBeginning() {
        val open = object : InputStream() {
            private var said = false
            override fun read() = error("not used")
            override fun read(b: ByteArray, off: Int, len: Int): Int { check(!said) { "asked for more" }; said = true; return "OK\r\n\r\n".toByteArray().also { it.copyInto(b, off) }.size }
        }
        assertEquals(6, ClockFreeInput(open).read(ByteArray(100)))
    }

    @Test fun aTouchPlaysFromThereOrTheNextPiece() {
        fun at(h: Int, m: Int = 0) = LocalDateTime(2026, 3, 1, h, m)
        val parts = listOf(RecordedPart(at(8), at(9), false), RecordedPart(at(12), at(13), true))
        assertEquals(at(8, 30), startAt(parts, 8 * 3600 + 1800))
        assertEquals(at(12), startAt(parts, 9 * 3600))
        assertEquals(at(8), startAt(parts, 0))
        assertNull(startAt(parts, 14 * 3600))
    }

    @Test fun timeOfDayOverGaps() {
        fun t(h: Int, m: Int) = LocalDateTime(2026, 3, 1, h, m)
        val r = com.camhub.app.ui.camera.Replay(t(8, 0), listOf(RecordedPart(t(0, 0), t(9, 0), false), RecordedPart(t(12, 0), t(13, 0), true))) { "" }
        val minutes = listOf(0, 59, 60, 61, 90, 120, 500).map { r.at(it * 60_000L) }
        assertEquals(listOf(t(8, 0), t(8, 59), t(9, 0), t(12, 1), t(12, 30), t(13, 0), t(13, 0)), minutes)
    }
}
