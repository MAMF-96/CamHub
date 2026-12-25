package com.camhub.app

import com.camhub.app.integration.camera.CameraHttpException
import com.camhub.app.integration.camera.HtcReBluetooth
import com.camhub.app.integration.camera.htcReCommand
import com.camhub.app.integration.camera.htcReFile
import com.camhub.app.integration.camera.htcReLiveUrl
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HtcReTest {
    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test fun bluetoothWords() {
        val p = HtcReBluetooth.pieces(ByteArray(20) { it.toByte() })
        assertEquals(2, p.size)
        assertContentEquals(b(18, 0), p[0].copyOf(2))
        assertContentEquals(b(0x82, 18, 18, 19), p[1])
        assertContentEquals(b(0x92, 0), HtcReBluetooth.pieces(ByteArray(18)).single().copyOf(2))
        assertContentEquals(b(0, 49, 50), HtcReBluetooth.passwordForms("12")[0])
        assertEquals(listOf(true, false, true, false, false), listOf(b(0), b(1), b(2), b(3), b()).map(HtcReBluetooth::passwordRight))
        assertContentEquals(b(1, 0, 'E'.code, 'D'.code), HtcReBluetooth.country("de"))
        assertContentEquals(b(1, 0, 'S'.code, 'U'.code), HtcReBluetooth.country("419"))
        assertContentEquals(b(0xF1, 4, 1), HtcReBluetooth.join(-1))
    }

    @Test fun whyItSleeps() {
        assertTrue("at 5%" in HtcReBluetooth.asleep(b(1, 5, 1, 0, 1, 0)))
        assertTrue("computer (battery 80%)" in HtcReBluetooth.asleep(b(1, 80, 1, 1, 1, 1)))
        assertTrue("(battery 80%). Switch" in HtcReBluetooth.asleep(b(1, 80, 1, 0, 1, 1)))
        for (odd in listOf(null, b(), b(1), b(1, 200, 0, 0, 0, 0))) assertTrue("Charge it, and" in HtcReBluetooth.asleep(odd))
    }

    @Test fun itsOwnWifi() {
        val name = "HTC RE own Wi-Fi 1234567890"
        val p = HtcReBluetooth.pieces(name.encodeToByteArray())
        assertEquals(name, HtcReBluetooth.whole(p))
        assertEquals(name, HtcReBluetooth.whole(p.reversed() + p))
        assertNull(HtcReBluetooth.whole(p.take(1)))
        assertNull(HtcReBluetooth.whole(p.drop(1)))
        assertNull(HtcReBluetooth.whole(listOf(b(0x85, 0, 1), b(), b(0x80))))
        assertEquals(0xA202, HtcReBluetooth.event(0xAE01, b(0x22, 0x81, 0, 65))!!.first)
        assertContentEquals(b(0, 1, 87, 84), HtcReBluetooth.OWN_WIFI)
    }

    @Test fun bluetoothNews() {
        val (id, v) = HtcReBluetooth.event(0xAE01, b(0x34, 0, 0, 192, 168, 49, 77))!!
        assertEquals(0xA304, id)
        assertEquals("192.168.49.77", HtcReBluetooth.joined(v))
        assertEquals("", HtcReBluetooth.joined(b(0, 0)))
        assertEquals("", HtcReBluetooth.joined(b(0, 0, 0, 0, 0, 0)))
        assertFailsWith<CameraHttpException> { HtcReBluetooth.joined(b(0, 3)) }
        assertEquals(0xA106, HtcReBluetooth.event(0xA106, b(2))!!.first)
        assertNull(HtcReBluetooth.event(0xAE02, b(0x77, 1)))
        assertTrue(HtcReBluetooth.isRe("HTC GC1234", null))
        assertTrue(HtcReBluetooth.isRe(null, b(2, 1, 6, 3, 3, 0, 0xA0, 0)))
        assertFalse(HtcReBluetooth.isRe("Headset", b(2, 1, 6, 3, 3, 0x0D, 0x18, 0)))
    }

    @Test fun overTheNetwork() {
        assertContentEquals(b(0x37, 1, 0, 0, 17, 0, 0, 0, 5, 0, 0, 0, 0, 0, 0, 0, 0), htcReCommand(311, 5, b(0)))
        assertEquals("rtsp://10.0.0.2:8554/MJPEG_unicast", htcReLiveUrl("10.0.0.2", "\u0000"))
        assertEquals("rtsp://10.0.0.2:8555/x", htcReLiveUrl("10.0.0.2", "rtsp://1.2.3.4:8555/x\u0000"))
        assertFailsWith<CameraHttpException> { htcReLiveUrl("10.0.0.2", "http://elsewhere/") }
        fun file(name: String) = ByteArray(72).also { "100MEDIA".encodeToByteArray().copyInto(it, 4); name.encodeToByteArray().copyInto(it, 13); it[47] = 44; it[48] = 1 }
        val f = htcReFile(file("RE_0001.JPG"), 0x5A21, 0x6000)!!
        assertEquals(listOf<Any>("RE_0001.JPG", "100MEDIA/RE_0001.JPG", 300L, "2025-01-01 12:00"), listOf(f.name, f.path, f.size, f.time))
        assertNull(htcReFile(file("../x.JPG"), 0, 0))
    }
}
