package com.camhub.app

import com.camhub.app.discovery.FoundCamera
import com.camhub.app.discovery.FoundCameraKind
import com.camhub.app.discovery.filterFoundCameras
import com.camhub.app.discovery.mergeFoundCameras
import com.camhub.app.integration.camera.pv.Hisi
import com.camhub.app.integration.camera.pv.HisiSd
import com.camhub.app.integration.camera.pv.NvtEvent
import com.camhub.app.integration.camera.pv.NvtEventDecoder
import com.camhub.app.integration.camera.pv.NvtEventType
import com.camhub.app.integration.camera.pv.Nvt
import com.camhub.app.integration.camera.pv.NvtException
import com.camhub.app.integration.camera.pv.PvCapabilities
import com.camhub.app.integration.camera.pv.PvSettings
import com.camhub.app.model.IntegrationConfig
import com.camhub.app.model.IntegrationKind
import com.camhub.app.media.captureFileName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PvProtocolTest {
    private val firmware = """<?xml version="1.0" encoding="UTF-8" ?>
<Function>
<Cmd>3012</Cmd>
<Status>0</Status>
<String>PV-CC10W_V1.0_20240101</String>
</Function>"""

    @Test fun parsesReplyWithStringAndValue() {
        val r = Nvt.parseReply(firmware)
        assertEquals(3012, r.cmd); assertEquals(0, r.status); assertTrue(r.ok)
        assertEquals("PV-CC10W_V1.0_20240101", r.string); assertNull(r.value)
        val v = Nvt.parseReply("<Function><Cmd>3017</Cmd><Status>0</Status><Value>123456789</Value></Function>")
        assertEquals(123456789L, v.value)
        val err = Nvt.parseReply("<Function><Cmd>2001</Cmd><Status>-22</Status></Function>")
        assertFalse(err.ok); assertEquals(-22, err.status)
        assertFailsWith<NvtException> { Nvt.parseReply("<html>404</html>") }
    }

    @Test fun matchesModelsLongestFirst() {
        assertEquals("PV-CC10W", Nvt.matchModel("PV-CC10W_V1.0"))
        assertEquals("PV-500HDW Pro", Nvt.matchModel("xx PV-500HDW Pro v2"))
        assertEquals("PV-500HDW", Nvt.matchModel("PV-500HDW v2"))
        assertEquals("PMC-5S", Nvt.matchModel("PMC-5S_1.2"))
        assertEquals(33, Nvt.MODELS.size)
        assertNull(Nvt.matchModel("CARDV_NT96658"))
    }

    @Test fun parsesAllSettings() {
        val xml = """<?xml version="1.0" encoding="UTF-8" ?><Function><Cmd>3014</Cmd><Status>0</Status>
<Cmd>2002</Cmd><Status>1</Status><Cmd>2006</Cmd><Status>0</Status><Cmd>2007</Cmd><Status>0</Status>
<Cmd>2008</Cmd><Status>1</Status><Cmd>2019</Cmd><Status>2</Status><Cmd>2020</Cmd><Status>0</Status></Function>"""
        val m = Nvt.parseSettings(xml)
        assertEquals(mapOf(2002 to 1, 2006 to 0, 2007 to 0, 2008 to 1, 2019 to 2, 2020 to 0), m)
        val s = PvSettings.from(m)
        assertEquals(PvSettings(micOn = true, resolution = 1, fps = 2, datestampOn = false, motionOn = true), s)
    }

    @Test fun parsesFileListNewestFirstAndPaths() {
        val xml = """<?xml version="1.0" encoding="UTF-8" ?><LIST><ALLFile>
<File><NAME>2025_0101_120000_001.MOV</NAME><FPATH>A:\CARDV\MOVIE\2025_0101_120000_001.MOV</FPATH><SIZE>1000</SIZE><TIMECODE>1</TIMECODE><TIME>2025/01/01 12:00:00</TIME><ATTR>32</ATTR></File>
<File><NAME>2025_0102_080000_002.JPG</NAME><FPATH>A:\CARDV\PHOTO\2025_0102_080000_002.JPG</FPATH><SIZE>200</SIZE><TIME>2025/01/02 08:00:00</TIME><ATTR>33</ATTR></File>
</ALLFile></LIST>"""
        val files = Nvt.parseFileList(xml)
        assertEquals(listOf("2025_0102_080000_002.JPG", "2025_0101_120000_001.MOV"), files.map { it.name })
        val photo = files[0]; val movie = files[1]
        assertTrue(photo.locked && photo.isPhoto && !photo.isVideo)
        assertFalse(movie.locked); assertTrue(movie.isVideo); assertEquals(1000, movie.size)
        assertEquals("/CARDV/MOVIE/2025_0101_120000_001.MOV", movie.httpPath)
        assertEquals("video/quicktime", movie.mime)
        // Without the wrapper too.
        assertEquals(1, Nvt.parseFileList("<File><NAME>a.MOV</NAME><FPATH>A:\\a.MOV</FPATH><SIZE>1</SIZE></File>").size)
    }

    @Test fun buildsQueries() {
        assertEquals("/?custom=1&cmd=2001&par=1", Nvt.query(2001, par = 1))
        assertEquals("/?custom=1&cmd=4003&str=A:\\CARDV\\MOVIE\\x.MOV", Nvt.query(4003, str = "A:\\CARDV\\MOVIE\\x.MOV"))
        assertEquals("/?custom=1&cmd=3004&str=pass%20word", Nvt.query(3004, str = "pass word"))
        assertEquals("2025-01-05", Nvt.dateStr(2025, 1, 5)); assertEquals("09:04:05", Nvt.timeStr(9, 4, 5))
        assertEquals("/sd/VIDEO/a.MP4", Nvt.httpPath("sd/VIDEO/a.MP4"))
    }

    @Test fun rejectsMaliciousCardPaths() {
        for (bad in listOf(
            "A:\\CARDV\\..\\..\\etc\\passwd", "../x.MOV", "sd/VIDEO/../../a.MP4", "A:\\CARDV\\.\\x.MOV",
            "A:\\x.MOV?custom=1&cmd=3010", "A:\\x.MOV#frag", "A:\\a%2e%2e\\x.MOV", "sd/a&-cmd=format.MP4",
            "http://evil.example/x.MOV", "//evil.example/x.MOV", "A:\\x\u0000.MOV", "A:\\x\nMOV", "", "A:\\",
        )) {
            assertFalse(Nvt.isSafePath(bad), bad)
            assertFailsWith<NvtException>(bad) { Nvt.fileUrl("192.168.1.254", 80, bad) }
        }
        assertTrue(Nvt.isSafePath("A:\\CARDV\\MOVIE\\2025_0101_120000_001.MOV"))
        assertTrue(Nvt.isSafePath("sd/VIDEO/a b-c.MP4"))
        // Segments are URL-encoded; the default port is omitted.
        assertEquals("http://192.168.1.254/CARDV/MOVIE/a%20b.MOV", Nvt.fileUrl("192.168.1.254", 80, "A:\\CARDV\\MOVIE\\a b.MOV"))
        assertEquals("http://127.0.0.1:8085/CARDV/x.MOV?custom=1&cmd=4001",
            Nvt.fileUrl("127.0.0.1", 8085, "A:\\CARDV\\x.MOV", listOf("custom" to "1", "cmd" to "4001")))
        // Unsafe list entries are dropped, the rest kept.
        val xml = "<File><NAME>ok.MOV</NAME><FPATH>A:\\CARDV\\ok.MOV</FPATH></File>" +
            "<File><NAME>evil.MOV</NAME><FPATH>A:\\..\\evil.MOV</FPATH></File>" +
            "<File><NAME>q.MOV</NAME><FPATH>A:\\q.MOV?x=1</FPATH></File>"
        assertEquals(listOf("ok.MOV"), Nvt.parseFileList(xml).map { it.name })
        assertEquals(listOf("sd/VIDEO/ok.MP4"), Hisi.parseFileList("sd/VIDEO/ok.MP4;sd/VIDEO/../x.MP4;sd/VIDEO/a.MP4&-x=1;"))
        // Hisi query values are encoded (card paths keep their slashes).
        assertEquals("a%26-cmd%3Dx%20y", Hisi.enc("a&-cmd=x y"))
        assertEquals("sd/VIDEO/a.MP4", Hisi.enc("sd/VIDEO/a.MP4", keepSlash = true))
    }

    @Test fun redactsWifiPasswords() {
        assertEquals("/?custom=1&cmd=3004&str=***", Nvt.redactedQuery(Nvt.CMD_WIFI_PASSWORD, str = "secret123"))
        assertEquals("/?custom=1&cmd=4003&str=A:\\x.MOV", Nvt.redactedQuery(Nvt.CMD_DELETE, str = "A:\\x.MOV"))
        assertEquals("/cgi-bin/hisnet/setwifi.cgi?&-wifikey=***", Hisi.redact("/cgi-bin/hisnet/setwifi.cgi?&-wifikey=se%26cret"))
        assertEquals("/cgi-bin/hisnet/setwifi.cgi?&-wifikey=***&-x=1", Hisi.redact("/cgi-bin/hisnet/setwifi.cgi?&-wifikey=abc&-x=1"))
    }

    @Test fun sanitizesCaptureFileNames() {
        val n = captureFileName("Cup", "SD_../..\\etc/passwd\u0001", "j/p\\g")
        assertFalse(n.contains('/') || n.contains('\\') || n.contains("..") || n.any { it.code < 32 }, n)
        assertEquals("CamHub_Cup_SD_x.MOV.mov", captureFileName("Cup", "SD_x.MOV", "mov"))
        assertTrue(captureFileName("Cup", "", "").endsWith("_file.bin"))
    }

    @Test fun decodesSplitAndBareEvents() {
        val d = NvtEventDecoder()
        val one = """<?xml version="1.0" encoding="UTF-8" ?><Function><Cmd>3020</Cmd><Status>1</Status></Function>"""
        val two = """<?xml version="1.0" encoding="UTF-8" ?><Function><Cmd>3020</Cmd><Status>-11</Status></Function>"""
        val all = one + two
        val got = mutableListOf<NvtEvent>()
        all.chunked(7).forEach { got += d.feed(it) }
        assertEquals(listOf(1, -11), got.map { it.code })
        assertEquals(listOf(NvtEventType.RECORD_STARTED, NvtEventType.SD_FULL), got.map { it.type })
        assertEquals(3020, got[0].cmd)
        // Bare fragments split across reads, garbage in between.
        val b = NvtEventDecoder()
        assertEquals(emptyList(), b.feed("junk<Stat"))
        assertEquals(listOf(-25), b.feed("us>-25</Status>xx").map { it.code })
        assertEquals(listOf(2), b.feed("<Value>2</Value>").map { it.code })
        assertEquals(NvtEventType.DISCONNECT, NvtEvent(6).type)
        assertEquals(NvtEventType.BATTERY_LOW, NvtEvent(-10).type)
    }

    @Test fun hisiParsers() {
        val attr = "var model=\"PV-WT20W\";\r\nvar type=\"cam\";\r\nvar softversion=\"PV-WT20W_1.0.3\";\r\n"
        assertEquals(mapOf("model" to "PV-WT20W", "type" to "cam", "softversion" to "PV-WT20W_1.0.3"), Hisi.parseVars(attr))
        assertEquals("PV-WT20W", Hisi.matchModel("PV-WT20W_1.0.3"))
        assertEquals(0, Hisi.resultCode("Success"))
        assertEquals(-222, Hisi.resultCode("var SvrFuncResult=\"-222\";"))
        assertEquals(-1, Hisi.resultCode("Error"))
        assertEquals(listOf("sd/VIDEO/2025_0101_120000.MP4", "sd/VIDEO/2025_0101_121000.MP4"),
            Hisi.parseFileList("sd/VIDEO/2025_0101_120000.MP4;sd/VIDEO/2025_0101_121000.MP4;\r\n"))
        val f = Hisi.file("sd/VIDEO/a.MP4", mapOf("create" to "2025/01/01 12:00:00", "size" to "4096", "u8Flag" to "1"))
        assertTrue(f.locked); assertEquals(4096, f.size); assertEquals("a.MP4", f.name)
        assertEquals("sd/VIDEO/a.THM", Hisi.thumbPath(f.path))
        val sd = HisiSd.from(mapOf("sdstatus" to "5", "sdfreespace" to "10", "sdtotalspace" to "100"))
        assertTrue(sd.full && sd.present); assertEquals(10L * 1024 * 1024, sd.freeBytes)
        assertFalse(HisiSd.from(mapOf("sdstatus" to "0")).present)
    }

    @Test fun perModelCapabilities() {
        assertEquals(listOf("30FPS", "25FPS"), PvCapabilities.novatek("PV-CC10W").fpsOptions(0))
        assertEquals(listOf("60FPS", "30FPS", "25FPS"), PvCapabilities.novatek("PV-CC10W").fpsOptions(1))
        assertEquals(listOf("30FPS"), PvCapabilities.novatek("PV-PB30W").fpsOptions(0))
        assertEquals(listOf("60FPS", "30FPS"), PvCapabilities.novatek("PC-700W").fpsOptions(2))
        val h = PvCapabilities.hisilicon()
        assertFalse(h.motion); assertTrue(h.led); assertFalse(h.events)
        assertEquals(emptyList(), h.fpsOptions(1))
    }

    @Test fun foundPvCamerasAreTheirOwnFamily() {
        val pv = FoundCamera.of(FoundCameraKind.PV, "192.168.1.254", 80, "PV-CC10W")
        val rtsp = FoundCamera.of(FoundCameraKind.RTSP, "192.168.1.254", 554, "Camera")
        assertEquals("pv://192.168.1.254", pv.id)
        assertEquals("pv_novatek://192.168.1.254", pv.pairAddress)
        assertEquals("pv_novatek://127.0.0.1:8085", FoundCamera.of(FoundCameraKind.PV, "127.0.0.1", 8085, "x").pairAddress)
        assertEquals(2, mergeFoundCameras(listOf(pv, rtsp)).size)
        val camInt = IntegrationConfig("c", IntegrationKind.CAMERA, "Cam", "192.168.1.254")
        assertEquals(listOf(pv), filterFoundCameras(listOf(rtsp, pv), emptyList(), emptySet()), "one address, one camera: the better way to it")
        assertTrue(filterFoundCameras(listOf(rtsp, pv), listOf(camInt), emptySet()).isEmpty())
    }
}
