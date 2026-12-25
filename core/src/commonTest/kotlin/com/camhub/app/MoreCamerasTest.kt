package com.camhub.app

import kotlinx.serialization.json.JsonObject
import com.camhub.app.integration.camera.HikvisionEvents
import com.camhub.app.integration.camera.dvripAlarm
import com.camhub.app.integration.camera.reolinkAlarms
import com.camhub.app.integration.camera.CameraAlarm
import com.camhub.app.integration.camera.Onvif
import com.camhub.app.integration.camera.DepstechTalk
import com.camhub.app.integration.camera.EteqTalk
import com.camhub.app.integration.camera.JoyHonestTalk
import com.camhub.app.integration.camera.ScopePieces
import com.camhub.app.integration.camera.decodeULaw
import com.camhub.app.integration.camera.encodeULaw
import com.camhub.app.integration.camera.hexBytes
import com.camhub.app.integration.camera.hikvisionTalkChannel
import com.camhub.app.integration.camera.plainJpegHeader
import com.camhub.app.integration.camera.sonyStatus
import com.camhub.app.integration.camera.trimJpeg
import com.camhub.app.integration.camera.u8
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MoreCamerasTest {
    private val picture = hexBytes("FFD8FFE0") + ByteArray(40) { (it + 1).toByte() } + hexBytes("FFD9")

    @Test fun uLawThereAndBack() {
        assertEquals(0xFF, encodeULaw(0).toInt() and 0xFF)
        assertEquals(0x80, encodeULaw(32767).toInt() and 0xFF)
        assertEquals(0x00, encodeULaw(-32768).toInt() and 0xFF)
        // Every code but "minus zero" survives.
        for (code in 0..255) if (code != 0x7F) assertEquals(code, encodeULaw(decodeULaw(code).toInt()).toInt() and 0xFF)
    }

    @Test fun picturesFromPieces() {
        val p = ScopePieces()
        assertNull(p.add(1, 1, 3, byteArrayOf(2)))
        assertNull(p.add(1, 0, 3, byteArrayOf(1)))
        assertContentEquals(byteArrayOf(1, 2, 3), p.add(1, 2, 3, byteArrayOf(3)))
        assertNull(p.add(1, 0, 1, byteArrayOf(9)), "late copy of a finished one")
        assertNull(p.add(2, 0, 2, byteArrayOf(4)))
        assertContentEquals(byteArrayOf(5), p.add(3, 0, 1, byteArrayOf(5)), "the next one drops an unfinished one")
        assertContentEquals(picture, trimJpeg(ByteArray(16) + picture + ByteArray(3)))
        assertContentEquals(picture, trimJpeg(picture.copyOf(picture.size - 2)))
        assertNull(trimJpeg(ByteArray(100)))
    }

    /** From a broken or bad sender: dropped, and the next one is good again. */
    @Test fun hugePicturesAreDropped() {
        val p = ScopePieces()
        repeat(80) { assertNull(p.add(1, it, 0, ByteArray(60_000))) }
        assertNull(p.add(1, 0, 1, ByteArray(9)), "given up on")
        assertContentEquals(byteArrayOf(5), p.add(2, 0, 1, byteArrayOf(5)))
    }

    /** MAX-VIEW: every picture has the same number, its pieces come in any order. */
    @Test fun joyHonestPicturesWithOneNumber() = runTest {
        val talk = JoyHonestTalk()
        val none: suspend (ByteArray, Int) -> Unit = { _, _ -> }
        fun piece(i: Int, b: ByteArray) = byteArrayOf(7, 0, 3, i.toByte(), 0, 0, 0, 0) + b
        val pieces = listOf(piece(0, ByteArray(16) + picture.copyOf(20)), piece(1, picture.copyOfRange(20, 30)), piece(2, picture.copyOfRange(30, picture.size) + ByteArray(4)))
        repeat(2) {
            assertTrue(talk.feed(pieces[1], 0, none).isEmpty())
            assertTrue(talk.feed(pieces[2], 0, none).isEmpty())
            assertContentEquals(picture, talk.feed(pieces[0], 0, none).single())
        }
        // One lost: the picture after it is whole again.
        talk.feed(pieces[1], 0, none); talk.feed(pieces[2], 0, none)
        assertTrue(talk.feed(pieces[1], 0, none).isEmpty())
        talk.feed(pieces[2], 0, none)
        assertContentEquals(picture, talk.feed(pieces[0], 0, none).single())
    }

    @Test fun invertedByteStaysInside() {
        // Worked out by hand: (((7 xor 1000) + 1001) xor 1000) mod 1000.
        assertEquals(((7 xor 1000) + 1001 xor 1000) % 1000, DepstechTalk.invertedByte(7, 1000))
        for (f in listOf(0, 1, -1, 123_456)) for (s in listOf(4, 999, 70_000)) assertTrue(DepstechTalk.invertedByte(f, s) in 0 until s)
    }

    @Test fun eteqWords() {
        assertEquals("05000001Video1", EteqTalk.item("Video", "1"))
        val m = EteqTalk.eteqItems("03000001Ret104000005TypeVideo0400ffffData".encodeToByteArray(), 0)
        assertEquals(setOf("Ret", "Type"), m.keys, "one that ends too early is left out")
        assertEquals("Video", m.getValue("Type").decodeToString())
    }

    @Test fun jpegHeaderOfTheNe3() {
        val h = plainJpegHeader(720, 480, 100)
        assertTrue(h.u8(0) == 0xFF && h.u8(1) == 0xD8)
        assertTrue("0801E002D003011100021101031101" in h.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0').uppercase() })
    }

    @Test fun hikvisionChannels() {
        fun ch(id: Int, codec: String) = "<TwoWayAudioChannel version=\"2.0\"><id>$id</id><audioCompressionType>$codec</audioCompressionType></TwoWayAudioChannel>"
        assertEquals("2" to true, hikvisionTalkChannel("<TwoWayAudioChannelList>" + ch(1, "AAC") + ch(2, "G.711alaw") + "</TwoWayAudioChannelList>"))
        assertEquals("1" to false, hikvisionTalkChannel(ch(1, "G.711ulaw")))
        assertNull(hikvisionTalkChannel(ch(1, "G.722.1")))
        assertNull(hikvisionTalkChannel("<html></html>"))
    }

    @Test fun subscriptionsAreGivenBackAsTheyCame() {
        val x = """<s:Envelope xmlns:s="S" xmlns:a="http://a.example/x"><s:Body><t:R><t:SubscriptionReference><w:Address>http://1.2.3.4/e</w:Address><w:ReferenceParameters><a:Id>7&amp;8</a:Id></w:ReferenceParameters></t:SubscriptionReference></t:R></s:Body></s:Envelope>"""
        assertEquals("http://1.2.3.4/e", Onvif.parseSubscription(x))
        assertEquals("""<a:Id xmlns:a="http://a.example/x">7&amp;8</a:Id>""", Onvif.subscriptionReference(x))
        assertEquals("", Onvif.subscriptionReference(x.replace("ReferenceParameters", "Other")))
    }

    @Test fun alarmsOfTheOthers() {
        assertEquals(listOf(2 to CameraAlarm.RING, 2 to CameraAlarm.MOTION), reolinkAlarms("<AlarmEvent><channelId>2</channelId><status>visitor</status><AItype>people</AItype></AlarmEvent>"))
        assertEquals(emptyList(), reolinkAlarms("<AlarmEvent><channelId>0</channelId><status>none</status><AItype>none</AItype></AlarmEvent>"))
        fun dvrip(status: String) = dvripAlarm(Json.parseToJsonElement("""{"AlarmInfo":{"Channel":3,"Event":"VideoMotion","Status":"$status"}}""") as JsonObject)
        assertEquals(3, dvrip("Start"))
        assertNull(dvrip("Stop"))
        val hik = "<eventType>VMD</eventType><channelID>9</channelID><dynChannelID>33</dynChannelID>"
        assertEquals(33 to CameraAlarm.MOTION, HikvisionEvents.read("$hik<eventState>active</eventState>", setOf(1, 33)))
        assertNull(HikvisionEvents.read("$hik<eventState>inactive</eventState>", setOf(33)))
    }

    @Test fun sonyEvents() {
        val s = sonyStatus(Json.parseToJsonElement("""[null,{"type":"cameraStatus","cameraStatus":"MovieRecording"},[],[{"type":"x"}],{"type":"shootMode","currentShootMode":"movie"},
            {"type":"batteryInfo","batteryInfo":[{"levelNumer":-1,"levelDenom":-1},{"levelNumer":3,"levelDenom":4}]}]""").jsonArray)
        assertEquals(Triple(75, true, "movie"), Triple(s.battery, s.recording, s.mode))
        assertNull(sonyStatus(Json.parseToJsonElement("[null]").jsonArray).battery)
    }
}
