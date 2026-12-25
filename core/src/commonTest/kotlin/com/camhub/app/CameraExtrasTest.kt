package com.camhub.app

import com.camhub.app.debug.DebugLogger
import com.camhub.app.integration.camera.CameraExtras
import com.camhub.app.integration.camera.CameraIntegration
import com.camhub.app.integration.camera.ExtraControl
import com.camhub.app.integration.camera.detectCameraExtras
import com.camhub.app.integration.camera.jpegWidth
import com.camhub.app.model.CameraProtocol
import com.camhub.app.model.CameraStreamKind
import com.camhub.app.model.IntegrationConfig
import com.camhub.app.model.IntegrationHealth
import com.camhub.app.model.IntegrationKind
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.fullPath
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** SOI + a baseline frame header saying [width] x 16. */
internal fun jpegOfWidth(width: Int) = byteArrayOf(
    0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0, 4, 0, 0,
    0xFF.toByte(), 0xC0.toByte(), 0, 11, 8, 0, 16, (width shr 8).toByte(), width.toByte(), 1, 1, 0x11, 0,
    0xFF.toByte(), 0xD9.toByte(),
)

/** ESP32 CameraWebServer (web on :80, stream on :81) or the IP Webcam app, behind a mock engine. */
private class FakeCam(
    val esp: Boolean = false,
    val ipWebcam: Boolean = false,
    var led: Int? = 0,
    var framesize: Int = 6,
    val width: Int = 320,
    val mainMjpeg: Boolean = false,
    val hangStatus: Boolean = false,
) {
    val calls = mutableListOf<String>() // "port path?query"
    val auth = mutableListOf<String?>()
    val settings = mutableMapOf("torch" to "off", "ffc" to "off", "night_vision" to "off")
    private var vflip = 0

    val http = HttpClient(MockEngine) {
        install(HttpTimeout)
        engine {
            addHandler { request ->
                val path = request.url.fullPath
                calls += "${request.url.port} $path"
                auth += request.headers[HttpHeaders.Authorization]
                val port = request.url.port
                val mjpeg = headersOf(HttpHeaders.ContentType, "multipart/x-mixed-replace; boundary=f")
                fun json(s: String) = respond(s, headers = headersOf(HttpHeaders.ContentType, "application/json"))
                fun image() = respond(jpegOfWidth(width), headers = headersOf(HttpHeaders.ContentType, "image/jpeg"))
                fun no() = respond("", HttpStatusCode.NotFound)
                when {
                    esp && port == 81 -> if (path == "/stream") respond("x", headers = mjpeg) else no()
                    mainMjpeg && path == "/video" -> respond("x", headers = mjpeg)
                    esp && path == "/capture" -> image()
                    esp && path == "/status" -> {
                        if (hangStatus) awaitCancellation()
                        json("""{"0xd3":8,"framesize":$framesize,"quality":10,"brightness":0,"hmirror":0,"vflip":$vflip""" + (led?.let { ""","led_intensity":$it""" } ?: "") + "}")
                    }
                    esp && path.startsWith("/control?") -> {
                        val name = request.url.parameters["var"]
                        val value = request.url.parameters["val"]!!.toInt()
                        when (name) { "framesize" -> framesize = value; "led_intensity" -> led = value; "vflip" -> vflip = value }
                        if (name == "quality" && value > 63) respond("", HttpStatusCode.InternalServerError) else respond("")
                    }
                    ipWebcam && path == "/shot.jpg" -> image()
                    ipWebcam && path == "/status.json?show_avail=1" ->
                        json("""{"curvals":{${settings.entries.joinToString(",") { "\"${it.key}\":\"${it.value}\"" }}},"avail":{}}""")
                    ipWebcam && (path == "/enabletorch" || path == "/disabletorch") -> {
                        settings["torch"] = if (path == "/enabletorch") "on" else "off"
                        respond("<result>Ok</result>")
                    }
                    ipWebcam && path.startsWith("/settings/") -> {
                        settings[request.url.encodedPath.substringAfterLast('/')] = request.url.parameters["set"]!!
                        respond("<result>Ok</result>")
                    }
                    ipWebcam && (path == "/focus" || path == "/nofocus") -> respond("<result>Ok</result>")
                    else -> no()
                }
            }
        }
    }

    suspend fun extras() = detectCameraExtras(http, "http://admin:pw@10.0.0.9", "10.0.0.9")
}

private fun config(protocol: CameraProtocol = CameraProtocol.AUTO, streamPath: String = "", id: String = "x") =
    IntegrationConfig(id, IntegrationKind.CAMERA, "Cam", "10.0.0.9", cameraProtocol = protocol, streamPath = streamPath)

private fun extrasTest(block: suspend CoroutineScope.() -> Unit) = runTest { withContext(Dispatchers.Default) { block() } }

private suspend fun FakeCam.resolve(c: IntegrationConfig) = CameraIntegration(c, DebugLogger(), http, tcpProbe = { _, _ -> false }).resolveEndpoints().single()

class CameraExtrasTest {
    @Test fun esp32StreamOnTheNextPortIsFoundInAutoAndMjpeg() = extrasTest {
        for (protocol in listOf(CameraProtocol.AUTO, CameraProtocol.MJPEG)) {
            val ep = FakeCam(esp = true).resolve(config(protocol))
            assertEquals("http://10.0.0.9:81/stream", ep.streamUrl)
            assertEquals(CameraStreamKind.MJPEG, ep.streamKind)
            assertEquals("http://10.0.0.9/capture", ep.snapshotUrl)
        }
    }

    @Test fun theNextPortIsNotTriedWhenTheCameraAnswersOrAPathIsSet() = extrasTest {
        val answering = FakeCam(mainMjpeg = true)
        answering.resolve(config())
        assertTrue(answering.calls.none { it.startsWith("81 ") }, "${answering.calls}")
        val explicit = FakeCam(esp = true)
        assertEquals(CameraStreamKind.SNAPSHOT, explicit.resolve(config(streamPath = "/nothing")).streamKind)
        assertTrue(explicit.calls.none { it.startsWith("81 ") }, "${explicit.calls}")
    }

    @Test fun noAddressShowsAPassword() {
        assertEquals("rtsp://10.0.0.9/Streaming/Channels/101", com.camhub.app.integration.camera.redactCredentials("rtsp://admin:pw@10.0.0.9/Streaming/Channels/101"))
        assertEquals("rtsp://10.0.0.9/user=***&password=***&channel=1&stream=0.sdp", com.camhub.app.integration.camera.redactCredentials("rtsp://a:p@10.0.0.9/user=a&password=p_w&channel=1&stream=0.sdp"))
        assertEquals("rtsp://10.0.0.9/user=***_password=***_channel=1_stream=0.sdp", com.camhub.app.integration.camera.redactCredentials("rtsp://a:p@10.0.0.9/user=a_password=p_w_channel=1_stream=0.sdp"))
    }

    @Test fun readsTheFrameWidthOfAJpeg() {
        assertEquals(640, jpegWidth(jpegOfWidth(640)))
        assertNull(jpegWidth(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())))
        assertNull(jpegWidth(ByteArray(0)))
        assertNull(jpegWidth(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x7F, 0x7F)))
    }

    @Test fun esp32ControlsReflectStatusAndSendValues() = extrasTest {
        val cam = FakeCam(esp = true)
        val extras = assertNotNull(cam.extras())
        val controls = extras.controls.value.associateBy { it.key }
        assertEquals(listOf("led_intensity", "framesize", "quality", "brightness", "hmirror", "vflip"), extras.controls.value.map { it.key })
        assertEquals(255, (controls.getValue("led_intensity") as ExtraControl.Slider).max)
        assertEquals(listOf(6, 10, 11, 13, 15), (controls.getValue("framesize") as ExtraControl.Choice).options.map { it.first })
        cam.calls.clear()
        extras.set("vflip", 1)
        assertEquals(listOf("80 /control?var=vflip&val=1", "80 /status"), cam.calls)
        assertTrue((extras.controls.value.first { it.key == "vflip" } as ExtraControl.Toggle).on)
        assertFailsWith<Exception> { extras.set("quality", 99) }
        assertTrue(cam.auth.all { it?.startsWith("Basic ") == true })
    }

    @Test fun esp32LedIsHiddenWithoutOne() = extrasTest {
        for (led in listOf(-1, null)) assertTrue(FakeCam(esp = true, led = led).extras()!!.controls.value.none { it.key == "led_intensity" })
    }

    @Test fun esp32ResolutionNumberingFollowsTheFirmware() = extrasTest {
        fun values(cam: com.camhub.app.integration.camera.ExtraCamera) = (cam.controls.value.firstOrNull { it.key == "framesize" } as ExtraControl.Choice?)?.options?.map { it.first }
        // Arduino core 2.x firmware numbers QVGA 5, not 6.
        assertEquals(listOf(5, 8, 9, 11, 13), values(FakeCam(esp = true, framesize = 5, width = 320).extras()!!))
        assertNull(values(FakeCam(esp = true, framesize = 6, width = 1234).extras()!!))
    }

    @Test fun ipWebcamControlsUseItsEndpoints() = extrasTest {
        val cam = FakeCam(ipWebcam = true)
        val extras = assertNotNull(cam.extras())
        assertEquals(listOf("torch", "ffc", "night_vision", "focus", "nofocus"), extras.controls.value.map { it.key })
        cam.calls.clear()
        extras.set("torch", 1); extras.set("torch", 0); extras.set("ffc", 1); extras.set("night_vision", 1); extras.set("focus"); extras.set("nofocus")
        assertEquals(
            listOf("/enabletorch", "/disabletorch", "/settings/ffc?set=on", "/settings/night_vision?set=on", "/focus", "/nofocus"),
            cam.calls.map { it.substringAfter(' ') }.filterNot { it.startsWith("/status") },
        )
        assertTrue((extras.controls.value.first { it.key == "ffc" } as ExtraControl.Toggle).on)
    }

    @Test fun otherCamerasHaveNoExtras() = extrasTest { assertNull(FakeCam(mainMjpeg = true).extras()) }

    @Test fun integrationRegistersExtrasAndUnregistersOnStop() = extrasTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val camera = CameraIntegration(config(id = "extras-reg"), DebugLogger(), FakeCam(esp = true).http)
        try {
            camera.start(scope)
            withTimeout(5_000) { CameraExtras.observe("extras-reg:camera").first { it != null } }
            camera.stop()
            assertNull(CameraExtras.get("extras-reg:camera"))
        } finally { scope.cancel() }
    }

    @Test fun aHangingDetectionNeverDelaysTheCamera() = extrasTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val camera = CameraIntegration(config(id = "extras-hang"), DebugLogger(), FakeCam(esp = true, hangStatus = true).http)
        try {
            camera.start(scope)
            withTimeout(2_000) { camera.health.first { it == IntegrationHealth.Online } }
            camera.stop()
            assertNull(CameraExtras.get("extras-hang:camera"))
        } finally { scope.cancel() }
    }
}
