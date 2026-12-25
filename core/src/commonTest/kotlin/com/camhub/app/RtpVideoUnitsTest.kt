package com.camhub.app

import com.camhub.app.integration.camera.RtpVideoUnits
import com.camhub.app.integration.camera.hexBytes
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RtpVideoUnitsTest {
    private fun packet(number: Int, time: Int, hex: String, mark: Boolean = false) =
        hexBytes("80" + (if (mark) "E0" else "60") + number.toString(16).padStart(4, '0') + time.toString(16).padStart(8, '0') + "00000007") + hexBytes(hex)

    @Test fun h264() {
        val u = RtpVideoUnits(96, h265 = false)
        // Parameters with a mark of their own do not make a picture.
        assertNull(u.feed(packet(0xFFFE, 90, "67AA", mark = true)))
        assertNull(u.feed(packet(0xFFFF, 90, "18 0002 68BB 0002 06CC")))
        assertNull(u.feed(packet(0, 90, "7C85 0102")))
        assertNull(u.feed(packet(1, 90, "7C45 03", mark = true)))
        val one = u.feed(packet(2, 180, "4101"))!!
        assertContentEquals(hexBytes("00000001 67AA 00000001 68BB 00000001 06CC 00000001 65 010203"), one.bytes)
        assertEquals(90, one.time)
        assertEquals(0, u.lost)
        // 3 is missing: neither the picture it was of nor the rest of it comes out.
        assertNull(u.feed(packet(4, 180, "7C45 09")))
        assertEquals(1, u.lost)
        assertNull(u.feed(packet(5, 270, "4102")))
        assertContentEquals(hexBytes("00000001 4102"), u.feed(packet(6, 360, "4103"))!!.bytes)
    }

    @Test fun h265() {
        val u = RtpVideoUnits(96, h265 = true)
        u.feed(packet(1, 90, "6001 0003 4001AA 0003 4201BB"))
        u.feed(packet(2, 90, "6201 93 01"))
        u.feed(packet(3, 90, "6201 53 02"))
        assertContentEquals(hexBytes("00000001 4001AA 00000001 4201BB 00000001 2601 0102"), u.feed(packet(4, 180, "0201CC"))!!.bytes)
        assertNull(u.feed(hexBytes("80")))
        assertNull(u.feed(packet(5, 180, "")))
    }
}
