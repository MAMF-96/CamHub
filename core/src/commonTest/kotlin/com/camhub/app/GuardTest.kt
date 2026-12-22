package com.camhub.app

import com.camhub.app.guard.CameraWatch
import com.camhub.app.guard.MotionDetector
import com.camhub.app.guard.expiredRecordings
import com.camhub.app.media.AviMjpegWriter
import com.camhub.app.media.MediaItem
import com.camhub.app.media.MemoryAppendStore
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GuardTest {
    private val w = MotionDetector.W
    private val h = MotionDetector.H
    /** A gradient with sensor noise, a [box] cells wide square at [x], and everything [brighter]. */
    private fun scene(x: Int? = null, box: Int = 10, brighter: Int = 0, seed: Int = 0): ByteArray {
        val r = Random(seed)
        return ByteArray(w * h) { i ->
            val cx = i % w; val cy = i / w
            val inBox = x != null && cx in x until x + box && cy in 12 until 12 + box
            ((if (inBox) 210 else 60 + cx) + brighter + r.nextInt(-5, 6)).coerceIn(0, 255).toByte()
        }
    }

    @Test
    fun noiseAndLightChangesAreNotMotion() {
        val d = MotionDetector()
        assertFalse((0 until 40).any { d.accept(scene(seed = it), 3) }, "sensor noise")
        assertFalse((0 until 40).any { d.accept(scene(seed = it, brighter = it), 3) }, "slowly brighter")
        assertFalse((0 until 10).any { d.accept(scene(seed = it, brighter = 100), 3) }, "light switched on")
    }

    @Test
    fun somethingWalkingThroughIsMotionUntilItStops() {
        val d = MotionDetector()
        repeat(5) { d.accept(scene(seed = it), 2) }
        assertFalse(d.accept(scene(x = 5), 2), "one picture is not enough")
        assertTrue((2..6).all { d.accept(scene(x = 5 * it, seed = it), 2) })
        repeat(40) { d.accept(scene(x = 30, seed = it), 2) }
        assertFalse(d.accept(scene(x = 30), 2), "learnt as background")
    }

    @Test
    fun sensitivityDecidesHowSmall() {
        fun seen(sensitivity: Int): Boolean {
            val d = MotionDetector()
            repeat(5) { d.accept(scene(seed = it), sensitivity) }
            return (1..6).any { d.accept(scene(x = 7 * it, box = 5, seed = it), sensitivity) }
        }
        assertFalse(seen(1)); assertTrue(seen(3))
    }

    @Test
    fun recordingHours() {
        val day = CameraWatch(timed = true, fromMinute = 480, toMinute = 1080)
        assertEquals(listOf(false, true, true, false), listOf(479, 480, 1079, 1080).map(day::recordsAt))
        val night = CameraWatch(timed = true, fromMinute = 1320, toMinute = 360)
        assertEquals(listOf(true, true, false, false), listOf(1320, 0, 360, 720).map(night::recordsAt))
        assertTrue(CameraWatch(timed = true, fromMinute = 60, toMinute = 60).recordsAt(5))
        assertFalse(day.copy(timed = false).recordsAt(500))
    }

    @Test
    fun onlyAutomaticVideosExpire() {
        val now = 1_000_000_000_000L
        fun item(name: String, daysOld: Int, gb: Double = 0.1, video: Boolean = true) =
            MediaItem(name, name, "", video, (gb * 1e9).toLong(), now - daysOld * 86_400_000L)
        val mine = listOf(
            item("CamHub_Porch_20260105-163600.avi", 99), item("CamHub_Porch_20260105-163600-timelapse.avi", 99),
            item("CamHub_Porch_20260105-163600-motion.jpg", 99, video = false), item("holiday-motion.avi", 99),
            // A camera that is called "motion": still the user's own recording.
            item("CamHub_x-motion_20260105-163600.avi", 99),
        )
        val old = listOf(item("CamHub_Porch_20260101-000000-timed.avi", 8), item("CamHub_My_cam_20260101-000000-motion (1).avi", 9))
        val fresh = item("CamHub_Porch_20260110-000000-motion.avi", 1)
        assertEquals(old.map { it.name }, expiredRecordings(mine + fresh + old, now, 7, 0).map { it.name })
        assertEquals(emptyList(), expiredRecordings(mine + fresh + old, now, 0, 0))
        // Newest first until the space is used up.
        val big = (1..4).map { item("CamHub_a_2026010$it-000000-timed.avi", 10 - it, 1.5) }
        assertEquals(listOf(big[2], big[1], big[0]).map { it.name }, expiredRecordings(big, now, 0, 2).map { it.name })
    }

    private fun jpeg(n: Int) = byteArrayOf(-1, 0xD8.toByte(), -1, 0xC0.toByte(), 0, 11, 8, 1, 0x68, 2, 0x80.toByte(), 1, 1, 0x11, 0) + ByteArray(20 + n) { n.toByte() } + byteArrayOf(-1, 0xD9.toByte())
    private fun AviMjpegWriter.file(): ByteArray { var out = ByteArray(0); finish { b, o, n -> out += b.copyOfRange(o, o + n) }; return out }

    @Test
    fun aVideoCutOffByTheAppClosingGoesOn() {
        fun write(store: MemoryAppendStore, range: IntRange, resume: Boolean) = AviMjpegWriter(store, false).apply {
            if (resume) resume(40)
            for (i in range) addVideoFrame(jpeg(i), i * 40L)
        }
        val whole = write(MemoryAppendStore(), 0..9, false).file()
        val store = MemoryAppendStore()
        write(store, 0..4, false)
        assertContentEquals(whole, write(store, 5..9, true).file())
        // Killed in the middle of writing a frame: that frame is dropped, the rest is intact.
        for (cut in listOf(3L, 8L, 20L)) {
            val s = MemoryAppendStore()
            write(s, 0..4, false)
            val good = s.size
            write(s, 5..5, true)
            s.truncate(good + cut)
            assertContentEquals(whole, write(s, 5..9, true).file(), "cut $cut")
        }
        for (junk in listOf(ByteArray(100), ByteArray(100) { -1 })) {
            val s = MemoryAppendStore()
            write(s, 0..4, false)
            s.append(junk)
            assertContentEquals(whole, write(s, 5..9, true).file(), "junk ${junk[0]}")
        }
    }
}
