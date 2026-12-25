package com.camhub.app

import com.camhub.app.debug.DebugLogger
import com.camhub.app.integration.camera.CameraIntegration
import com.camhub.app.integration.camera.Onvif
import com.camhub.app.integration.camera.OnvifClient
import com.camhub.app.integration.camera.OnvifPreset
import com.camhub.app.integration.camera.PtzCameras
import com.camhub.app.model.CameraStreamKind
import com.camhub.app.model.IntegrationConfig
import com.camhub.app.model.IntegrationKind
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val URL = "http://10.0.0.9/onvif/device_service"

/** ONVIF camera behind a mock engine; records every SOAP body and can fail or hold one operation. */
private class FakeOnvif(
    val ptzXAddr: String? = "http://10.0.0.9/onvif/ptz",
    val profilePtz: List<Boolean> = listOf(true, false),
    val mjpeg: Boolean = false,
    val sources: List<String?> = listOf(null, null),
) {
    val calls = mutableListOf<Pair<String, String>>() // url to body
    val ops get() = calls.map { op(it.second) }
    var failStops = 0
    var holdMove: CompletableDeferred<Unit>? = null
    val moveArrived = CompletableDeferred<Unit>()
    val log = mutableListOf<String>()

    private fun op(body: String) = Regex("<(?:t\\w+):(\\w+)").find(body.substringAfter("Body>"))?.groupValues?.get(1) ?: "?"

    private fun profile(token: String, width: Int, ptz: Boolean, source: String?) =
        """<trt:Profiles token="$token"><tt:Name>$token</tt:Name>${source?.let { "<tt:VideoSourceConfiguration token=\"c$it\"><tt:SourceToken>$it</tt:SourceToken></tt:VideoSourceConfiguration>" }.orEmpty()}<tt:VideoEncoderConfiguration><tt:Resolution><tt:Width>$width</tt:Width><tt:Height>100</tt:Height></tt:Resolution></tt:VideoEncoderConfiguration>""" +
            (if (ptz) """<tt:PTZConfiguration token="p"/>""" else "") + "</trt:Profiles>"

    val http = HttpClient(MockEngine) {
        engine {
            addHandler { request ->
                val url = request.url.toString()
                if (url.endsWith("/video") && mjpeg) return@addHandler respond("x", headers = headersOf(HttpHeaders.ContentType, "multipart/x-mixed-replace; boundary=f"))
                if (!url.contains("/onvif/")) return@addHandler respond("", HttpStatusCode.NotFound)
                val body = request.body.toByteArray().decodeToString()
                calls += url to body
                val op = op(body)
                if (op == "ContinuousMove") { log += "move"; moveArrived.complete(Unit); holdMove?.await(); log += "moved" }
                if (op == "Stop") { log += "stop"; if (failStops > 0) { failStops--; return@addHandler respond("", HttpStatusCode.InternalServerError) } }
                respond(
                    when (op) {
                        "GetCapabilities" -> "<tds:Capabilities><tt:Media><tt:XAddr>$URL</tt:XAddr></tt:Media>" +
                            (ptzXAddr?.let { "<tt:PTZ><tt:XAddr>$it</tt:XAddr></tt:PTZ>" } ?: "") + "</tds:Capabilities>"
                        "GetProfiles" -> profile("big", 1920, profilePtz[0], sources[0]) + profile("small", 640, profilePtz[1], sources[1])
                        "GetStreamUri" -> "<trt:MediaUri><tt:Uri>rtsp://10.0.0.9/live${if (sources[1] in listOf(null, sources[0])) "" else if ("small" in body) 2 else 1}</tt:Uri></trt:MediaUri>"
                        "GetPresets" -> """<tptz:Preset token="1"><tt:Name>Door</tt:Name></tptz:Preset>"""
                        "SetPreset" -> "<tptz:PresetToken>7</tptz:PresetToken>"
                        else -> ""
                    },
                )
            }
        }
    }

    suspend fun resolveAll() = OnvifClient(http, URL, "admin", "pw").resolve()
    suspend fun resolve() = resolveAll().single()
}

/** Real dispatcher: the mock engine answers off the test scheduler. */
private fun ptzTest(block: suspend CoroutineScope.() -> Unit) = runTest { withContext(Dispatchers.Default) { block() } }

class OnvifPtzTest {
    @Test fun parsesPtzAddressAndProfiles() {
        assertEquals("http://c/ptz", Onvif.parsePtzXAddr("<tt:Media><tt:XAddr>http://c/m</tt:XAddr></tt:Media><tt:PTZ><tt:XAddr> http://c/ptz </tt:XAddr></tt:PTZ>"))
        assertNull(Onvif.parsePtzXAddr("<tt:Media><tt:XAddr>http://c/m</tt:XAddr></tt:Media>"))
        val p = Onvif.parseProfiles("""<trt:Profiles token="a"><tt:PTZConfiguration token="p"><tt:Name>x</tt:Name></tt:PTZConfiguration></trt:Profiles><trt:Profiles token="b"/><trt:Profiles token="c"></trt:Profiles>""")
        assertTrue(p.first { it.token == "a" }.hasPtz)
    }

    @Test fun parsesPresetsIncludingUnnamedOnes() {
        val xml = """<tptz:GetPresetsResponse><tptz:Preset token="1"><tt:Name>Door &amp; hall</tt:Name><tt:PTZPosition><tt:PanTilt x="0" y="0"/></tt:PTZPosition></tptz:Preset>""" +
            """<tptz:Preset token="2"/><tptz:Preset token="3"><tt:Name></tt:Name></tptz:Preset></tptz:GetPresetsResponse>"""
        assertEquals(listOf(OnvifPreset("1", "Door & hall"), OnvifPreset("2", "2"), OnvifPreset("3", "3")), Onvif.parsePresets(xml))
        assertEquals(emptyList(), Onvif.parsePresets("<tptz:GetPresetsResponse/>"))
        assertEquals("7", Onvif.parsePresetToken("<tptz:SetPresetResponse><tptz:PresetToken>7</tptz:PresetToken></tptz:SetPresetResponse>"))
    }

    @Test fun continuousMoveOmitsTheAxisNotMovedAndClamps() {
        val pan = Onvif.continuousMove("p<1", -3f, 0f, 0f)
        assertTrue("<tt:PanTilt x=\"-1.0\" y=\"0.0\"/>" in pan, pan)
        assertFalse("Zoom" in pan, pan)
        assertTrue("p&lt;1" in pan, pan)
        val zoom = Onvif.continuousMove("p", 0f, Float.NaN, 0.5f)
        assertTrue("<tt:Zoom x=\"0.5\"/>" in zoom, zoom)
        assertFalse("PanTilt" in zoom, zoom)
        assertTrue("<tptz:PanTilt>true</tptz:PanTilt><tptz:Zoom>true</tptz:Zoom>" in Onvif.ptzStop("p"))
        assertTrue("<tptz:PresetName>A &amp; B</tptz:PresetName>" in Onvif.setPreset("p", "A & B"))
        assertTrue("xmlns:tptz=\"http://www.onvif.org/ver20/ptz/wsdl\"" in Onvif.envelope(""))
    }

    @Test fun aRecorderIsOneCameraPerVideoSource() = ptzTest {
        assertEquals(listOf(1 to "live1", 2 to "live2"), FakeOnvif(sources = listOf("s1", "s2")).resolveAll().map { it.number to it.streamUrl!!.substringAfterLast('/') })
        assertEquals(1, FakeOnvif(sources = listOf("s1", "s1")).resolveAll().size, "two qualities of one camera")
        assertEquals(1, FakeOnvif(sources = listOf("s1", null)).resolveAll().size, "a profile without a source is no camera of its own")
    }

    @Test fun resolveOffersPtzOnlyWithServiceAndConfiguration() = ptzTest {
        assertNotNull(FakeOnvif().resolve().ptz)
        assertNull(FakeOnvif(ptzXAddr = null).resolve().ptz)
        assertNull(FakeOnvif(profilePtz = listOf(false, false)).resolve().ptz)
        // The chosen (biggest) profile has none: fall back to one that does.
        val cam = FakeOnvif(profilePtz = listOf(false, true))
        cam.resolve().ptz!!.stop()
        assertTrue(">small</tptz:ProfileToken>" in cam.calls.last().second)
    }

    @Test fun operationsGoToThePtzServiceWithCredentials() = ptzTest {
        val cam = FakeOnvif()
        val ptz = cam.resolve().ptz!!
        cam.calls.clear()
        ptz.move(1f, 0f, 0f)
        assertEquals(listOf(OnvifPreset("1", "Door")), ptz.presets())
        ptz.gotoPreset("1")
        assertEquals("7", ptz.savePreset("Window"))
        ptz.removePreset("7")
        ptz.move(0f, 0f, 0f) // nothing to move is a stop
        assertEquals(listOf("ContinuousMove", "GetPresets", "GotoPreset", "SetPreset", "RemovePreset", "Stop"), cam.ops)
        assertTrue(cam.calls.all { it.first == cam.ptzXAddr && "UsernameToken" in it.second })
    }

    @Test fun credentialsAreNotSentToAForeignPtzHost() = ptzTest {
        val cam = FakeOnvif(ptzXAddr = "http://10.9.9.9/onvif/ptz")
        val ptz = cam.resolve().ptz!!
        cam.calls.clear()
        ptz.stop()
        assertFalse("UsernameToken" in cam.calls.single().second)
    }

    @Test fun stopIsRetried() = ptzTest {
        val cam = FakeOnvif()
        val ptz = cam.resolve().ptz!!
        cam.calls.clear()
        cam.failStops = 2
        ptz.stop()
        assertEquals(listOf("Stop", "Stop", "Stop"), cam.ops)
        cam.failStops = 9
        assertFailsWith<Exception> { ptz.stop() }
        assertEquals(6, cam.ops.size)
    }

    @Test fun stopNeverOvertakesTheMove() = ptzTest {
        val cam = FakeOnvif()
        val ptz = cam.resolve().ptz!!
        cam.holdMove = CompletableDeferred()
        val move = launch(start = CoroutineStart.UNDISPATCHED) { ptz.move(0f, 1f, 0f) }
        val stop = launch(start = CoroutineStart.UNDISPATCHED) { ptz.stop() }
        cam.moveArrived.await()
        delay(100)
        assertEquals(listOf("move"), cam.log)
        cam.holdMove!!.complete(Unit)
        move.join(); stop.join()
        assertEquals(listOf("move", "moved", "stop"), cam.log)
    }

    private fun config(id: String) = IntegrationConfig(id, IntegrationKind.CAMERA, "Cam", "10.0.0.9", username = "admin", password = "pw")

    @Test fun ptzSurvivesWhenMjpegOrAnExplicitRtspStreamWins() = ptzTest {
        val mjpeg = CameraIntegration(config("a"), DebugLogger(), FakeOnvif(mjpeg = true).http, tcpProbe = { _, _ -> false }).resolveEndpoints().single()
        assertEquals(CameraStreamKind.MJPEG, mjpeg.streamKind)
        assertNotNull(mjpeg.ptz)
        val rtsp = CameraIntegration(config("b").copy(streamPath = "rtsp://10.0.0.9/mine"), DebugLogger(), FakeOnvif().http, tcpProbe = { _, _ -> false }).resolveEndpoints().single()
        assertTrue(rtsp.streamUrl!!.endsWith("/mine"))
        assertNotNull(rtsp.ptz)
    }

    @Test fun integrationRegistersPtzAndUnregistersOnStop() = ptzTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val camera = CameraIntegration(config("ptz-reg"), DebugLogger(), FakeOnvif().http, tcpProbe = { _, _ -> true })
        try {
            camera.start(scope)
            withTimeout(5_000) { PtzCameras.observe("ptz-reg:camera").first { it != null } }
            camera.stop()
            assertNull(PtzCameras.get("ptz-reg:camera"))
        } finally { scope.cancel() }
    }
}
