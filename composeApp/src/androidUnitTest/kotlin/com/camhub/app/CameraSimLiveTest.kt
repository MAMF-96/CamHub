package com.camhub.app

import android.graphics.BitmapFactory
import android.net.Uri
import com.camhub.app.debug.DebugLogger
import com.camhub.app.discovery.CameraAutoScanner
import com.camhub.app.discovery.CameraDiscoveryStore
import com.camhub.app.discovery.CameraProbeOptions
import com.camhub.app.discovery.FoundCameraKind
import com.camhub.app.discovery.LanCameraDetector
import com.camhub.app.integration.camera.CameraHttpException
import com.camhub.app.integration.camera.jpegWidth
import com.camhub.app.integration.camera.ExtraControl
import com.camhub.app.integration.camera.CameraExtras
import com.camhub.app.integration.camera.OnvifFault
import com.camhub.app.integration.camera.OnvifPreset
import com.camhub.app.integration.camera.PtzCameras
import com.camhub.app.integration.camera.discoverOnvifCameras
import com.camhub.app.integration.camera.fetchSnapshot
import com.camhub.app.integration.camera.isJpeg
import com.camhub.app.integration.camera.CameraFrame
import com.camhub.app.integration.camera.CameraFrames
import com.camhub.app.integration.camera.ZiotCameraProbe
import com.camhub.app.integration.camera.mjpegFrames
import com.camhub.app.integration.net.TcpConnector
import com.camhub.app.integration.camera.pv.HisiClient
import com.camhub.app.integration.camera.pv.NovatekClient
import com.camhub.app.integration.camera.pv.NvtEventType
import com.camhub.app.integration.camera.pv.PvCameras
import com.camhub.app.integration.camera.pv.PvFamily
import com.camhub.app.integration.camera.pv.PvNotice
import com.camhub.app.integration.camera.pv.PvTransfer
import com.camhub.app.integration.camera.v720.ALaw
import com.camhub.app.integration.camera.v720.V720Accel
import com.camhub.app.integration.camera.v720.V720Commands
import com.camhub.app.integration.camera.v720.V720LiveMode
import com.camhub.app.integration.camera.v720.V720Messages
import com.camhub.app.integration.camera.v720.V720SdTransfer
import com.camhub.app.integration.camera.v720.V720StreamDecoder
import com.camhub.app.integration.camera.v720.V720Streams
import com.camhub.app.integration.camera.v720.V720WifiNetwork
import com.camhub.app.media.AviMjpegWriter
import com.camhub.app.media.MediaSaver
import com.camhub.app.media.MemoryAppendStore
import com.camhub.app.media.saveVideoBytes
import com.camhub.app.model.CameraAction
import com.camhub.app.model.CameraProtocol
import com.camhub.app.model.CameraStreamKind
import com.camhub.app.model.DeviceCommand
import com.camhub.app.model.IntegrationConfig
import com.camhub.app.model.IntegrationHealth
import com.camhub.app.model.IntegrationKind
import com.camhub.app.model.RoomId
import com.camhub.app.model.SmartDevice
import com.camhub.app.platform.SystemNotifier
import com.camhub.app.platform.httpEngineFactory
import com.camhub.app.ui.camera.MicCapture
import com.camhub.app.ui.camera.micChunks
import com.camhub.app.ui.camera.pvNoticeText
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * End to end against `python3 tools/camera-sim/fake_cameras.py`; runs only with CAMERA_SIM_LIVE=1.
 */
@RunWith(RobolectricTestRunner::class)
class CameraSimLiveTest {
    private fun client() = HttpClient(httpEngineFactory()) { expectSuccess = false; install(HttpTimeout) { requestTimeoutMillis = 6_000 } }

    /** ESP32-CAM (stream one port up) and IP Webcam with their own controls, and a go2rtc server. */
    @Test
    fun espIpWebcamAndGo2rtc() {
        if (System.getenv("CAMERA_SIM_LIVE") != "1") return
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val http = client()
            try {
                val hub = CameraHub(scope, DebugLogger(), testStorage(), http)
                hub.connect()
                suspend fun state(port: Int) = Json.parseToJsonElement(http.get("http://127.0.0.1:$port/sim/state").bodyAsText()).jsonObject
                suspend fun camera(kind: IntegrationKind, name: String, port: Int): SmartDevice {
                    val id = hub.addIntegration(IntegrationConfig("", kind, name, "127.0.0.1", port = port)).id
                    return withTimeout(15_000) { hub.cameras.first { l -> l.any { it.id.startsWith("$id:") && it.isOnline } } }.first { it.id.startsWith("$id:") }
                }
                suspend fun extras(d: SmartDevice) = withTimeout(10_000) { CameraExtras.observe(d.id).first { it != null }!! }
                suspend fun frames(d: SmartDevice) = withTimeout(10_000) { mjpegFrames(http, d.streamUrl!!).take(2).toList() }
                    .also { l -> assertTrue(l.all(::isJpeg) && !l[0].contentEquals(l[1])) }

                val esp = camera(IntegrationKind.CAMERA, "Esp", 8090)
                assertEquals("http://127.0.0.1:8091/stream", esp.streamUrl)
                assertEquals("http://127.0.0.1:8090/capture", esp.snapshotUrl)
                frames(esp)
                val espExtras = extras(esp)
                assertEquals(listOf("led_intensity", "framesize", "quality", "brightness", "hmirror", "vflip"), espExtras.controls.value.map { it.key })
                espExtras.set("led_intensity", 128)
                espExtras.set("framesize", 10)
                espExtras.set("vflip", 1)
                state(8090).let { s -> assertEquals(listOf(128, 10, 1), listOf("led_intensity", "framesize", "vflip").map { s.getValue(it).jsonPrimitive.int }) }
                assertEquals(640, jpegWidth(fetchSnapshot(http, esp.snapshotUrl!!)))

                val phone = camera(IntegrationKind.CAMERA, "Phone", 8092)
                assertEquals("http://127.0.0.1:8092/video", phone.streamUrl)
                assertEquals("http://127.0.0.1:8092/shot.jpg", phone.snapshotUrl)
                frames(phone)
                val phoneExtras = extras(phone)
                phoneExtras.set("torch", 1)
                phoneExtras.set("ffc", 1)
                phoneExtras.set("night_vision", 1)
                phoneExtras.set("focus")
                state(8092).let { s -> listOf("torch", "ffc", "night_vision", "focus").forEach { assertEquals("on", s.getValue(it).jsonPrimitive.content, it) } }
                assertTrue((phoneExtras.controls.value.first { it.key == "torch" } as ExtraControl.Toggle).on)

                // Z-IoT: motion-JPEG over RTSP, through the connection (7070) and over UDP (7071, refuses the first way).
                for (port in listOf(7070, 7071)) {
                    val ziot = camera(IntegrationKind.ZIOT, "Ziot $port", port)
                    assertEquals("rtsp://127.0.0.1:$port/webcam", ziot.streamUrl)
                    assertEquals(CameraStreamKind.MJPEG, ziot.streamKind)
                    assertEquals(true, ziot.hasAudio)
                    val heard = java.util.concurrent.ConcurrentLinkedQueue<ShortArray>()
                    val listening = scope.launch { CameraFrames.sounds(ziot)!!.collect { heard += it } }
                    val pictures = withTimeout(20_000) { mjpegFrames(http, ziot.streamUrl!!).take(12).toList() }.map { BitmapFactory.decodeByteArray(it, 0, it.size) }
                    listening.cancel()
                    val tone = heard.flatMap { it.toList() }
                    assertTrue(tone.size > 6_000, "Z-IoT sound on $port: ${tone.size} samples")
                    assertTrue(tone.max() in 7_700..8_300 && tone.min() in -8_300..-7_700, "Z-IoT loudness ${tone.min()}..${tone.max()}")
                    assertEquals(400.0, tone.zipWithNext().count { (a, b) -> a < 0 && b >= 0 } * 8000.0 / tone.size, 20.0, "Z-IoT pitch")
                    assertTrue(pictures.all { it.width == 320 && it.height == 240 }, "Z-IoT size")
                    // Red or blue all the way down: headers and restart markers were rebuilt right.
                    pictures.forEach { b ->
                        for (y in listOf(40, 120, 235)) b.getPixel(300, y).let { c ->
                            val (r, bl) = android.graphics.Color.red(c) to android.graphics.Color.blue(c)
                            assertTrue(maxOf(r, bl) in 180..220 && minOf(r, bl) in 10..50, "Z-IoT colour $r $bl")
                        }
                    }
                }
                // One viewer only: neither the health check (every 10 s) nor a scan may cut a running stream.
                val watched = hub.cameras.value.first { it.name == "Ziot 7070" }
                var problems = 0; var shown = 0
                val watching = scope.launch { CameraFrames.of(http, watched, CameraStreamKind.MJPEG).collect { if (it is CameraFrame.Problem) problems++ else shown++ } }
                delay(4_000)
                val connector = TcpConnector()
                assertEquals(null, ZiotCameraProbe().probe("127.0.0.1", connector)); connector.close()
                delay(10_000)
                watching.cancel()
                assertTrue(problems == 0 && shown > 60, "Z-IoT stream left alone: $shown pictures, $problems problems")
                delay(16_000) // no longer counts as playing

                assertEquals("ziot://127.0.0.1", TcpConnector().let { c -> try { ZiotCameraProbe().probe("127.0.0.1", c)?.id } finally { c.close() } })

                camera(IntegrationKind.GO2RTC, "Server", 1984)
                val streams = withTimeout(10_000) { hub.cameras.first { l -> l.count { it.streamKind == CameraStreamKind.RTSP } == 2 } }.filter { it.streamKind == CameraStreamKind.RTSP }
                assertEquals(listOf("porch", "Back yard"), streams.map { it.name })
                assertEquals("rtsp://127.0.0.1:8554/Back%20yard", streams[1].streamUrl)
                val stills = streams.map { fetchSnapshot(http, it.snapshotUrl!!) }
                assertTrue(stills.all(::isJpeg) && !stills[0].contentEquals(stills[1]))
                hub.disconnect()
                assertEquals(null, CameraExtras.get(esp.id))
            } finally {
                scope.cancel()
                http.close()
            }
        }
    }

    /** IP cameras (ONVIF, MJPEG, Digest auth, WS-Discovery) and the V720 camera (video, audio, talk-back, SD card, settings). */
    @Test
    fun ipCamerasAndV720() {
        if (System.getenv("CAMERA_SIM_LIVE") != "1") return
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val http = client()
            Robolectric.setupContentProvider(FakeMediaStore::class.java, "media")
            try {
            val hub = CameraHub(scope, DebugLogger(), testStorage(), http)
            hub.connect()
            // AUTO (ONVIF + MJPEG probe → MJPEG wins) and strict ONVIF (→ RTSP from GetStreamUri, digest-authenticated).
            hub.addIntegration(IntegrationConfig("", IntegrationKind.CAMERA, "Porch Cam", "127.0.0.1", port = 8084, username = "admin", password = "cam123"))
            hub.addIntegration(IntegrationConfig("", IntegrationKind.CAMERA, "Garden Cam", "127.0.0.1", port = 8084, username = "admin", password = "cam123",
                cameraProtocol = CameraProtocol.ONVIF))

            suspend fun waitFor(label: String, pred: (List<SmartDevice>) -> Boolean): List<SmartDevice> =
                withTimeoutOrNull(15_000) { hub.cameras.first { pred(it) } }?.also { println("✓ $label") }
                    ?: error("timeout: $label; have ${hub.cameras.value}; ${hub.integrations.value.map { "${it.config.name}=${it.health}" }}")
            fun List<SmartDevice>.named(n: String) = first { it.name == n }

            val cams = waitFor("both cameras online") { l -> l.count { it.isOnline } == 2 }
            val porch = cams.named("Porch Cam")
            val garden = cams.named("Garden Cam")
            println("  porch ${porch.streamKind} ${porch.streamUrl} snap=${porch.snapshotUrl} audio=${porch.hasAudio}")
            println("  garden ${garden.streamKind} ${garden.streamUrl} snap=${garden.snapshotUrl} audio=${garden.hasAudio}")
            assertEquals(CameraStreamKind.MJPEG, porch.streamKind)
            assertEquals("http://admin:cam123@127.0.0.1:8084/video", porch.streamUrl)
            assertEquals("http://admin:cam123@127.0.0.1:8084/snapshot.jpg", porch.snapshotUrl)
            assertEquals(CameraStreamKind.RTSP, garden.streamKind)
            assertEquals("rtsp://admin:cam123@127.0.0.1:8554/live?profile=main&x=1", garden.streamUrl)
            assertEquals("http://admin:cam123@127.0.0.1:8084/snapshot.jpg", garden.snapshotUrl)
            assertEquals(true, garden.hasAudio)
            assertTrue(hub.sendCommand(DeviceCommand(porch.id, cameraAction = CameraAction.IR_ON)).isFailure, "an IP camera has no IR command")
            val frames = withTimeout(10_000) { mjpegFrames(http, porch.streamUrl!!).take(3).toList() }
            assertTrue(frames.size >= 2 && frames.all { isJpeg(it) && it.size > 100 }, "MJPEG frames")
            assertTrue(frames.map { it.contentHashCode() }.distinct().size >= 2, "frames change")
            println("✓ MJPEG ${frames.map { it.size }} bytes")
            // ONVIF PTZ: offered for the strict ONVIF camera and for the one where MJPEG won.
            suspend fun ptzState() = Json.parseToJsonElement(http.get("http://127.0.0.1:8084/ptz/state").bodyAsText()).jsonObject
            fun JsonObject.num(k: String) = getValue(k).jsonPrimitive.double
            assertNotNull(PtzCameras.get(porch.id), "PTZ survives MJPEG winning")
            val ptz = assertNotNull(PtzCameras.get(garden.id), "PTZ")
            ptz.move(-0.5f, 0f, 0f)
            assertEquals(-0.5, ptzState().num("pan"))
            ptz.stop()
            assertEquals(0.0, ptzState().num("pan"))
            ptz.move(0f, 0f, 0.5f)
            assertEquals(0.5, ptzState().num("zoom"))
            ptz.stop()
            assertEquals(0.0, ptzState().num("zoom"))
            assertTrue(OnvifPreset("1", "Door") in ptz.presets())
            val saved = assertNotNull(ptz.savePreset("Window & <desk>"))
            assertTrue(OnvifPreset(saved, "Window & <desk>") in ptz.presets())
            ptz.gotoPreset(saved)
            assertEquals(saved, ptzState().getValue("at").jsonPrimitive.content)
            ptz.removePreset(saved)
            assertTrue(ptz.presets().none { it.token == saved })
            val gone = runCatching { ptz.gotoPreset(saved) }.exceptionOrNull()
            assertTrue(gone is OnvifFault && !gone.notAuthorized, "unknown preset → $gone")
            println("✓ PTZ move/zoom/stop + presets")
            // HTTP Digest (RFC 2617): the sim rejects Basic on /digest/*, so this proves the 401 → Digest retry.
            val digestUrl = "http://admin:cam123@127.0.0.1:8084/digest/snapshot.jpg"
            val digestSnap = fetchSnapshot(http, digestUrl)
            assertTrue(isJpeg(digestSnap) && digestSnap.size > 100, "Digest snapshot")
            val badDigest = runCatching { fetchSnapshot(http, "http://admin:nope@127.0.0.1:8084/digest/snapshot.jpg") }.exceptionOrNull()
            assertTrue(badDigest is CameraHttpException && badDigest.message!!.contains("password"), "wrong Digest password → $badDigest")
            val digestFrames = withTimeout(10_000) { mjpegFrames(http, "http://admin:cam123@127.0.0.1:8084/digest/video").take(2).toList() }
            assertTrue(digestFrames.size == 2 && digestFrames.all { isJpeg(it) }, "Digest MJPEG frames")
            // Credentials are withheld from a URL whose host is not the camera's, and redirects are not followed.
            val foreign = runCatching { fetchSnapshot(http, digestUrl, credentialHost = "192.0.2.1") }.exceptionOrNull()
            assertTrue(foreign is CameraHttpException, "creds not sent to a foreign host → $foreign")
            assertTrue(runCatching { fetchSnapshot(http, "http://127.0.0.1:8084/redirect/snapshot.jpg") }.isFailure, "redirect not followed")
            println("✓ Digest snapshot ${digestSnap.size} bytes + MJPEG, creds scoped, no redirects")
            val bad = hub.addIntegration(IntegrationConfig("", IntegrationKind.CAMERA, "Bad Cam", "127.0.0.1", port = 8084, username = "admin", password = "nope",
                cameraProtocol = CameraProtocol.ONVIF))
            val badHealth = withTimeout(15_000) { hub.integrations.first { l -> l.any { it.config.id == bad.id && it.health is IntegrationHealth.Failed } } }
                .first { it.config.id == bad.id }.health
            println("  wrong password → $badHealth")
            assertTrue((badHealth as IntegrationHealth.Failed).message.contains("password", ignoreCase = true))
            hub.removeIntegration(bad.id)
            withTimeout(5_000) { hub.integrations.first { l -> l.none { it.config.id == bad.id } } }

            // ONVIF WS-Discovery (UDP multicast) → one-tap pair creates a CAMERA integration.
            val probe = discoverOnvifCameras(2_000)
            println("  WS-Discovery: $probe")
            assertTrue(probe.any { it.host == "127.0.0.1" && it.port == 8084 && it.path == "/onvif/device_service" && it.name == "Sim Camera" }, "WS-Discovery found the sim camera")
            val paired = hub.pair("camera://127.0.0.1:8084", "ONVIF · Sim Camera", RoomId.LIVING_ROOM).getOrThrow()
            println("✓ paired '${paired.name}' ${paired.streamKind} ${paired.streamUrl}")
            assertEquals(RoomId.LIVING_ROOM, paired.room)
            assertEquals(CameraStreamKind.MJPEG, paired.streamKind) // no credentials: ONVIF refused, open MJPEG still works

            // Naxclow V720 camera (AP mode) on the sim's 127.0.0.1:6123: raw-TCP handshake, JPEG reassembly, A-law audio, IR.
            hub.addIntegration(IntegrationConfig("", IntegrationKind.V720, "Nax Cam", "127.0.0.1", port = 6123))
            val nax = waitFor("V720 camera online with base info") { l -> l.any { it.name == "Nax Cam" && it.isOnline && it.firmwareVersion != null } }.named("Nax Cam")
            assertEquals(CameraStreamKind.V720, nax.streamKind)
            assertEquals("202212011602", nax.firmwareVersion)
            assertEquals(88, nax.batteryPercent)
            assertTrue(Regex(".*/[0-9A-F]{12}").matches(nax.streamUrl!!), "ID learnt from the camera: ${nax.streamUrl}")
            val v720 = assertNotNull(V720Streams.get(nax.id))
            val (v720Frames, v720Audio) = withTimeout(10_000) {
                coroutineScope {
                    val audio = async { v720.audio.take(2).toList() }
                    v720.frames.take(3).toList() to audio.await()
                }
            }
            assertTrue(v720Frames.size >= 2 && v720Frames.all { isJpeg(it) && it.size > 100 }, "V720 JPEG frames")
            assertTrue(v720Frames.all { BitmapFactory.decodeByteArray(it, 0, it.size) != null }, "V720 frames decode")
            assertTrue(v720Frames.map { it.contentHashCode() }.distinct().size >= 2, "V720 frames change")
            assertTrue(v720Audio.size == 2 && v720Audio.all { pcm -> pcm.size == 800 && pcm.any { it > 1000 } && pcm.any { it < -1000 } }, "V720 A-law tone decoded")
            println("✓ V720 ${v720Frames.map { it.size }} JPEG bytes + ${v720Audio.size}×${v720Audio.first().size} PCM samples")
            hub.sendCommand(DeviceCommand(nax.id, cameraAction = CameraAction.IR_ON)).getOrThrow()
            waitFor("V720 IR on") { l -> l.named("Nax Cam").irLedOn == true }
            // V720 SD card over the same session: 400 dates → 402 + cmd-8 XML catalogue → 404 size → 406 + cmd-7 chunks → 408.
            assertEquals(true, v720.sdState.value.present, "base info sdDevStatus")
            val sdFiles = withTimeout(15_000) { v720.listSdFiles() }
            println("✓ V720 SD: ${sdFiles.map { it.path }}")
            assertEquals(listOf("/20260105/16/38.avi", "/20260105/16/37.avi", "/20260105/16/36.avi", "/20260104/09/00.avi"), sdFiles.map { it.path })
            val sdDone = withTimeout(20_000) { v720.downloadSdFile(sdFiles.first()).toList().last() } as V720SdTransfer.Done
            val avi = sdDone.readBytes().also { sdDone.temp.delete() }
            assertEquals(sdDone.file.size, avi.size.toLong(), "downloaded the announced size")
            assertTrue(avi.size > 4096 * 2, "spans several 4096-byte chunks")
            assertEquals("RIFF", avi.copyOfRange(0, 4).decodeToString()); assertEquals("AVI ", avi.copyOfRange(8, 12).decodeToString())
            fun le(o: Int) = (avi[o].toInt() and 0xFF) or ((avi[o + 1].toInt() and 0xFF) shl 8) or ((avi[o + 2].toInt() and 0xFF) shl 16) or ((avi[o + 3].toInt() and 0xFF) shl 24)
            assertEquals(avi.size - 8, le(4))
            val sdFrames = mutableListOf<ByteArray>()
            run {
                var i = 12
                while (i + 8 <= avi.size) {
                    val id = avi.copyOfRange(i, i + 4).decodeToString(); val n = le(i + 4)
                    when (id) { "LIST" -> { i += 12; continue }; "00dc" -> sdFrames += avi.copyOfRange(i + 8, i + 8 + n) }
                    i += 8 + n + (n and 1)
                }
            }
            assertEquals(60, sdFrames.size, "AVI movi frames")
            assertTrue(sdFrames.all { BitmapFactory.decodeByteArray(it, 0, it.size) != null }, "SD AVI frames decode")
            val savedSd = MediaSaver.saveVideoBytes("sd_${sdDone.file.name}.avi", avi)
            assertContentEquals(avi, RuntimeEnvironment.getApplication().contentResolver.openInputStream(Uri.parse(savedSd.ref))!!.use { it.readBytes() })
            println("✓ V720 SD download ${avi.size} B → ${savedSd.location}")
            // Live view resumes after the SD session (the integration re-sends start while someone watches).
            val after = withTimeout(10_000) { v720.frames.drop(1).first() }
            assertTrue(isJpeg(after), "V720 live resumed after SD")
            // Record ~1 s of live V720 frames + audio into an AVI the way the app's Record button does.
            val rec = AviMjpegWriter(MemoryAppendStore(), withAudio = true)
            withTimeoutOrNull(1_500) {
                coroutineScope {
                    launch { v720.audio.collect { rec.addAudio(it) } }
                    v720.frames.collect { rec.addVideoFrame(it, System.currentTimeMillis()) }
                }
            }
            val recBytes = java.io.ByteArrayOutputStream().also { os -> rec.finish { b, o, n -> os.write(b, o, n) } }.toByteArray()
            val savedRec = MediaSaver.saveVideoBytes("rec.avi", recBytes)
            assertTrue(rec.videoFrames >= 5 && rec.fps in 3.0..30.0, "recorded ${rec.videoFrames} frames @ ${rec.fps}")
            println("✓ V720 recording ${rec.videoFrames} frames @ ${(rec.fps * 10).toInt() / 10.0} fps, ${recBytes.size} B → ${savedRec.location}")
            // V720 talk-back + AP-mode features against the simulator: fake mic -> chunker -> A-law -> cmd 4 frames, settings, PTZ, Wi-Fi scan.
            coroutineScope {
                val viewer = launch { v720.frames.collect { } } // keeps the camera streaming (G-sensor samples ride on live)
                assertEquals(V720Accel(120, -240, 16384), withTimeout(5_000) { v720.accel.first { it != null } }, "G-sensor cmd 10")
                val micReads = intArrayOf(0)
                val fakeMic = object : MicCapture {
                    override fun read(buf: ByteArray, off: Int, len: Int): Int {
                        val n = minOf(len, 300) // odd-sized reads: the chunker must still emit exact 1280-byte chunks
                        for (i in 0 until n) buf[off + i] = if ((micReads[0] + i) % 2 == 0) (micReads[0] + i).toByte() else 0x10
                        micReads[0] += n; return n
                    }
                    override fun close() = Unit
                }
                val before = simV720Stats()["talk"]!!.jsonObject["frames"]!!.jsonPrimitive.int
                var sent = 0
                micChunks { fakeMic }.take(6).collect { pcm ->
                    assertEquals(1280, pcm.size)
                    v720.sendTalkFrame(ALaw.encodePcm16le(pcm)); sent++
                }
                var talk = simV720Stats()["talk"]!!.jsonObject
                withTimeout(3_000) { while (talk["frames"]!!.jsonPrimitive.int < before + 6) { delay(50); talk = simV720Stats()["talk"]!!.jsonObject } }
                assertEquals(0, talk["bad"]!!.jsonPrimitive.int, "sim saw a talk frame with a wrong header: ${talk["last"]}")
                assertEquals(talk["frames"]!!.jsonPrimitive.int * 640, talk["bytes"]!!.jsonPrimitive.int, "640 A-law bytes per frame")
                println("✓ V720 talk-back: $sent frames reached the sim (640 B, cmd 4, forwardId \"00000000\"): ${talk["last"]!!.jsonPrimitive.content}")

                // Motion detection: sent as 502/205, reflected in base info (camera's own answer), and back off again.
                v720.command(V720Commands.motionDetection(true))
                withTimeout(5_000) { v720.info.first { it.flag("moveAlert") == true } }
                delay(600) // the base-info refresh the command triggers must agree, not flip it back
                assertEquals(true, v720.info.value.flag("moveAlert"), "camera confirmed moveAlert=1")
                v720.command(V720Commands.motionSensitivity(3))
                withTimeout(5_000) { v720.info.first { it.int("moveGrade") == 3 } }
                v720.command(V720Commands.motionDetection(false))
                withTimeout(5_000) { v720.info.first { it.flag("moveAlert") == false } }
                assertTrue(v720.info.value.hasPtz, "motorStatus from base info")
                // PTZ press/release reaches the sim.
                v720.command(V720Commands.ptz(V720Commands.PTZ_UP))
                v720.command(V720Commands.ptz(V720Commands.PTZ_STOP))
                val seen = withTimeout(5_000) {
                    var l = simV720Stats()["seen"]!!.jsonArray.map { it.jsonObject }
                    while (l.count { it["code"]?.jsonPrimitive?.int == 212 } < 2) { delay(50); l = simV720Stats()["seen"]!!.jsonArray.map { it.jsonObject } }
                    l
                }
                assertEquals(listOf(3, 0), seen.filter { it["code"]?.jsonPrimitive?.int == 212 }.takeLast(2).map { it["motorState"]!!.jsonPrimitive.int }, "PTZ up then stop")
                assertTrue(seen.any { it["code"]?.jsonPrimitive?.int == 205 && it["moveAlert"]?.jsonPrimitive?.int == 1 }, "sim got moveAlert=1")
                // Wi-Fi scan decodes scanWifiBase64.
                assertEquals(
                    listOf(V720WifiNetwork("HomeNet", -40), V720WifiNetwork("Cafe Free", -70), V720WifiNetwork("Guest 5G", -85)),
                    v720.scanWifi(),
                )
                // Video-only live keeps frames flowing; back to audio+video.
                v720.setLiveMode(V720LiveMode.VIDEO_ONLY)
                assertTrue(isJpeg(withTimeout(5_000) { v720.frames.drop(1).first() }), "video-only live")
                v720.setLiveMode(V720LiveMode.AUDIO_VIDEO)
                assertEquals(800, withTimeout(5_000) { v720.audio.first().size }, "audio resumes")
                viewer.cancel()
                println("✓ V720 features: motion toggle reflected in base info, PTZ 3→0, Wi-Fi scan 3 networks, live modes")
            }
            assertTrue(hub.integrations.value.all { it.health == IntegrationHealth.Online }, hub.integrations.value.joinToString { "${it.config.name}=${it.health}" })
            hub.disconnect()
            } finally {
                scope.cancel()
            }
        }
    }

    /** Auto-discovery against the simulator: ONVIF WS-Discovery camera on :8084 + V720 sim on :6123, both on loopback. */
    @Test
    fun cameraAutoScanFindsSimulatedCamerasAndSkipsAddedOnes() {
        if (System.getenv("CAMERA_SIM_LIVE") != "1") return
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val http = client()
            try {
                val storage = testStorage()
                val hub = CameraHub(scope, DebugLogger(), storage, http)
                hub.connect()
                val sent = mutableListOf<Pair<String, String>>()
                val notifier = object : SystemNotifier {
                    override fun notify(title: String, body: String, tag: String, image: ByteArray?) { sent += title to body }
                    override fun requestPermission() = Unit
                }
                val ints = hub.integrations.map { l -> l.map { it.config } }.stateIn(scope, SharingStarted.Eagerly, emptyList())
                val detector = LanCameraDetector(
                    http,
                    CameraProbeOptions(
                        scanSubnets = false, extraHosts = listOf("127.0.0.1"), httpPorts = listOf(8084), v720Gateway = null, onvifTimeoutMs = 2_000,
                    ),
                    localIp = { null },
                )
                val scanner = CameraAutoScanner(scope, CameraDiscoveryStore(storage), ints, detector, notifier)

                val first = scanner.scanNow()
                println("scan 1: " + first.joinToString { "${it.id} ${it.kind} :${it.port} [${it.detail}]" })
                val cam = first.first { it.id.startsWith("camera://") }
                val nax = first.first { it.isV720 }
                assertEquals("camera://127.0.0.1", cam.id)
                assertEquals(FoundCameraKind.ONVIF, cam.kind)
                assertEquals(8084, cam.port)
                assertTrue(cam.detail.contains("MJPEG"), "HTTP probe agrees with WS-Discovery: ${cam.detail}")
                assertEquals("v720://127.0.0.1", nax.id)
                assertEquals(6123, nax.port)
                assertTrue(nax.label.startsWith("Nax_"), nax.label)
                assertEquals(1, sent.size, "one notification for the first sighting")

                // Adding the V720 camera removes it from the offer; the ONVIF one stays.
                hub.addIntegration(IntegrationConfig("", IntegrationKind.V720, "Nax Cam", "127.0.0.1", port = 6123))
                withTimeout(5_000) { ints.first { l -> l.any { it.kind == IntegrationKind.V720 } } }
                val left = scanner.scanNow()
                assertEquals(setOf("camera://127.0.0.1", "ziot://127.0.0.1"), left.map { it.id }.toSet())
                assertEquals(1, sent.size, "no new notification for already-announced cameras")

                // "Add" path: pair through the same address the card uses; then nothing is left to offer.
                val paired = hub.pair(cam.pairAddress, "ONVIF · ${cam.label}").getOrThrow()
                assertEquals(CameraStreamKind.MJPEG, paired.streamKind)
                withTimeout(5_000) { ints.first { l -> l.any { it.kind == IntegrationKind.CAMERA } } }
                val ziot = hub.pair(left.first { it.kind == FoundCameraKind.ZIOT }.pairAddress, "Z-IoT").getOrThrow()
                assertEquals("rtsp://127.0.0.1:7070/webcam", ziot.streamUrl)
                withTimeout(5_000) { ints.first { l -> l.any { it.kind == IntegrationKind.ZIOT } } }
                assertEquals(emptyList(), scanner.scanNow())
                assertEquals(emptyList(), scanner.found.first { true })
                println("✓ camera auto-scan: found ONVIF+V720 sims, excluded added ones, 1 notification")
                hub.disconnect()
            } finally {
                scope.cancel()
            }
        }
    }

    /** The sim's deterministic SD files (`fake_mov` in fake_cameras.py). */
    private fun fakeMov(seed: Int, n: Int): ByteArray {
        val head = byteArrayOf(0, 0, 0, 0x14) + "ftypqt  ".encodeToByteArray() + byteArrayOf(0, 0, 2, 0) + "qt  ".encodeToByteArray()
        return head + ByteArray(n) { i -> (((i * 31 + seed * 17) xor (i shr 3)) and 0xFF).toByte() }
    }

    /** LawMate PV cameras on the sim: Novatek (PV-CC10W coffee cup) :8085 + events :3333, HiSilicon (PV-WT20W) :8086. */
    @Test
    fun pvCamerasNovatekAndHisilicon() {
        if (System.getenv("CAMERA_SIM_LIVE") != "1") return
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val http = client()
            val notices = CopyOnWriteArrayList<PvNotice>()
            val noticeJob = scope.launch { PvCameras.notices.collect { notices += it } }
            try {
                http.get("http://127.0.0.1:8085/sim/reset"); http.get("http://127.0.0.1:8086/sim/reset")
                val storage = testStorage()
                val hub = CameraHub(scope, DebugLogger(), storage, http)
                hub.connect()
                suspend fun device(name: String) = withTimeout(20_000) { hub.cameras.first { l -> l.any { it.name == name && it.isOnline } } }.first { it.name == name }

                // ---------------- Novatek
                hub.addIntegration(IntegrationConfig("", IntegrationKind.PV_NOVATEK, "Coffee Cup", "127.0.0.1", port = 8085, pvEventPort = 3333))
                val cup = device("Coffee Cup")
                assertEquals("PV-CC10W", cup.model)
                assertEquals(CameraStreamKind.RTSP, cup.streamKind)
                assertEquals("rtsp://127.0.0.1/xxxx.mov", cup.streamUrl)
                assertEquals(false, cup.hasAudio)
                val cam = assertNotNull(PvCameras.get(cup.id))
                withTimeout(10_000) { cam.state.first { it.eventsConnected && it.totalBytes != null } }
                assertEquals(PvFamily.NOVATEK, cam.state.value.family)
                assertEquals(60, hub.cameras.value.first { it.id == cup.id }.batteryPercent, "battery level 1 = medium")
                println("✓ PV Novatek online: ${cam.state.value}")
                val nvt = NovatekClient(http, "127.0.0.1", 8085)

                val paused = CopyOnWriteArrayList<Boolean>()
                val pauseJob = scope.launch { cam.streamPaused.collect { paused += it } }
                val started = async { withTimeout(10_000) { cam.events.first { it.type == NvtEventType.RECORD_STARTED } } }
                delay(100)
                cam.setRecording(true)
                started.await()
                assertTrue(nvt.recording(), "2024 = 2 while recording")
                assertEquals(2L, nvt.cmd(2024).value)
                assertTrue(cam.state.value.recording)
                withTimeout(5_000) { cam.streamPaused.first { !it } }
                assertTrue(paused.contains(true), "RTSP paused around the record command: $paused")
                pauseJob.cancel()
                assertTrue(notices.any { it.event.type == NvtEventType.RECORD_STARTED && it.fromApp }, "own command is marked fromApp")
                delay(1_200)
                val stopped = async { withTimeout(10_000) { cam.events.first { it.type == NvtEventType.RECORD_STOPPED } } }
                delay(100)
                cam.setRecording(false)
                stopped.await()
                assertTrue(!nvt.recording() && !cam.state.value.recording)
                println("✓ PV record start/stop with :3333 events")

                // Button on the cup (no app command) → a notice the app shows.
                delay(5_200)
                http.get("http://127.0.0.1:8085/sim/button")
                withTimeout(10_000) { cam.state.first { it.recording } }
                assertTrue(withTimeout(5_000) { while (notices.none { it.event.type == NvtEventType.RECORD_STARTED && !it.fromApp }) delay(50); true })
                assertEquals("Coffee Cup: recording started on the camera", pvNoticeText(notices.last { it.event.type == NvtEventType.RECORD_STARTED }, false)?.first)
                http.get("http://127.0.0.1:8085/sim/button")
                withTimeout(10_000) { cam.state.first { !it.recording } }
                println("✓ PV device-button events")

                cam.takePhoto()
                cam.setMic(false)
                assertEquals(false, cam.state.value.settings.micOn)
                assertEquals(1, nvt.settings()[2007], "mic off = par 1 on the wire")
                cam.setResolution(1)
                assertEquals(1, cam.state.value.settings.resolution)
                cam.setDatestamp(false); cam.setMotion(true)
                assertEquals(false, cam.state.value.settings.datestampOn); assertEquals(true, cam.state.value.settings.motionOn)

                // Listing while recording: the integration stops recording, lists, restarts.
                cam.setRecording(true)
                val files = cam.listFiles()
                assertTrue(nvt.recording(), "recording resumed after listing")
                cam.setRecording(false)
                println("✓ PV files: ${files.map { "${it.name}(${it.size}${if (it.locked) ",locked" else ""})" }}")
                assertTrue(files.size >= 6, "3 seeded + recordings + photo")
                assertEquals(files.sortedByDescending { it.time }.map { it.time }, files.map { it.time }, "newest first")
                assertTrue(files.any { it.isPhoto && it.name != "2025_0101_121500_003.JPG" }, "photo taken onto the card")
                val mov = files.first { it.name == "2025_0101_120000_001.MOV" }
                val done = withTimeout(15_000) { cam.download(mov).toList().last() } as PvTransfer.Done
                val bytes = done.readBytes().also { done.temp.delete() }
                assertContentEquals(fakeMov(1, 24000), bytes)
                assertNotNull(cam.thumbnail(mov), "4001 thumbnail")
                cam.deleteFile(mov)
                assertTrue(cam.listFiles().none { it.path == mov.path })
                val locked = files.first { it.locked }
                assertTrue(runCatching { cam.deleteFile(locked) }.isFailure, "locked file refused")
                println("✓ PV download ${bytes.size} B matches, delete ok, locked refused")

                // ---------------- HiSilicon
                hub.addIntegration(IntegrationConfig("", IntegrationKind.PV_NOVATEK, "Hisi Cam", "127.0.0.1", port = 8086))
                val hd = device("Hisi Cam")
                assertEquals("PV-WT20W", hd.model)
                assertEquals("rtsp://127.0.0.1:554/livestream/1", hd.streamUrl)
                val hc = assertNotNull(PvCameras.get(hd.id))
                withTimeout(10_000) { hc.state.first { it.batteryPercent != null && it.totalBytes != null } }
                val hs = hc.state.value
                assertEquals(PvFamily.HISILICON, hs.family)
                assertEquals(76, hs.batteryPercent); assertEquals(30000L * 1024 * 1024, hs.totalBytes)
                assertEquals(true, hs.settings.micOn); assertEquals(0, hs.settings.resolution); assertEquals(true, hs.ledOn)
                assertTrue(!hs.capabilities.motion && hs.capabilities.led)
                val hisi = HisiClient(http, "127.0.0.1", 8086)
                hc.setRecording(true); assertTrue(hisi.recording())
                hc.setRecording(false); assertTrue(!hisi.recording())
                hc.takePhoto()
                hc.setLed(false); assertEquals(false, hisi.led())
                hc.setFps(1); assertEquals("1080P25", hisi.mediaMode())
                val hf = hc.listFiles()
                println("✓ PV HiSilicon files: ${hf.map { it.path }}")
                assertTrue(hf.size >= 5)
                val mp4 = hf.first { it.path == "sd/VIDEO/2025_0102_090000.MP4" }
                val hdone = withTimeout(15_000) { hc.download(mp4).toList().last() } as PvTransfer.Done
                assertContentEquals(fakeMov(7, 26000), hdone.readBytes().also { hdone.temp.delete() })
                assertNotNull(hc.thumbnail(mp4), ".THM thumbnail")
                assertTrue(runCatching { hc.deleteFile(hf.first { it.locked }) }.isFailure)
                hc.deleteFile(mp4)
                assertTrue(hc.listFiles().none { it.path == mp4.path })
                println("✓ PV HiSilicon record/photo/settings/download/delete")

                // ---------------- Scanner finds both families; pairing creates a PV integration.
                hub.removeIntegration(hub.integrations.value.first { it.config.name == "Hisi Cam" }.config.id)
                for ((port, model) in listOf(8085 to "PV-CC10W", 8086 to "PV-WT20W")) {
                    val detector = LanCameraDetector(
                        http,
                        CameraProbeOptions(scanSubnets = false, extraHosts = listOf("127.0.0.1"), httpPorts = emptyList(),
                            v720Gateway = null, onvif = false, pvPort = port, pvGateways = emptyList()),
                        localIp = { null },
                    )
                    val hits = withTimeout(20_000) { detector.detect().toList() }.filter { it.isPv }
                    println("  scan :$port → $hits")
                    assertEquals(1, hits.size)
                    assertEquals(model, hits.first().label)
                    assertEquals("pv://127.0.0.1", hits.first().id)
                    if (port == 8086) {
                        val paired = hub.pair(hits.first().pairAddress, "PV · $model").getOrThrow()
                        assertEquals(model, paired.model)
                        assertTrue(hub.integrations.value.any { it.config.kind == IntegrationKind.PV_NOVATEK && it.config.port == 8086 })
                    }
                }
                println("✓ PV scanner found Novatek + HiSilicon sims, pair() created a PV integration")
                hub.disconnect()
            } finally {
                noticeJob.cancel()
                scope.cancel()
            }
        }
    }
}

/** Asks the simulator what its V720 camera received (sim-only code 9000, answered with a 9001 JSON: talk-back counters + the 502 contents seen). */
private fun simV720Stats(): JsonObject = java.net.Socket("127.0.0.1", 6123).use { sk ->
    sk.soTimeout = 3_000
    sk.getOutputStream().apply { write(V720Messages.json(buildJsonObject { put("code", 9000) }).encode()); flush() }
    val dec = V720StreamDecoder(); val buf = ByteArray(16 * 1024); val input = sk.getInputStream()
    var found: JsonObject? = null
    while (found == null) {
        val n = input.read(buf)
        check(n >= 0) { "sim closed the connection" }
        found = dec.feed(buf, n).firstNotNullOfOrNull { p -> p.json()?.takeIf { it["code"]?.jsonPrimitive?.int == 9001 } }
    }
    found
}
