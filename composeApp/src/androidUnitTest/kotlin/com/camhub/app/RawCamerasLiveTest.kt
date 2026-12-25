package com.camhub.app

import com.camhub.app.debug.DebugLogger
import com.camhub.app.discovery.CameraProbeOptions
import com.camhub.app.discovery.FixedAddress
import com.camhub.app.discovery.FoundCamera
import com.camhub.app.discovery.FoundCameraKind
import com.camhub.app.discovery.LanCameraDetector
import com.camhub.app.integration.camera.CameraExtras
import com.camhub.app.integration.camera.CameraFileCards
import com.camhub.app.integration.camera.CameraFrames
import com.camhub.app.integration.camera.CameraTalks
import com.camhub.app.integration.camera.ExtraCamera
import com.camhub.app.integration.camera.ExtraControl
import com.camhub.app.integration.camera.HtcReLink
import com.camhub.app.integration.camera.HtcReLinks
import com.camhub.app.integration.camera.HtcReWifiException
import com.camhub.app.integration.camera.PtzCameras
import com.camhub.app.integration.camera.isJpeg
import com.camhub.app.integration.camera.mjpegFrames
import com.camhub.app.integration.camera.pv.PvTransfer
import com.camhub.app.model.CameraProtocol
import com.camhub.app.model.CameraStreamKind
import com.camhub.app.model.IntegrationConfig
import com.camhub.app.model.IntegrationHealth
import com.camhub.app.model.IntegrationKind
import com.camhub.app.model.SmartDevice
import com.camhub.app.platform.httpEngineFactory
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import com.camhub.app.integration.camera.CameraAlarm
import com.camhub.app.integration.camera.CameraAlarms
import com.camhub.app.integration.camera.RecordedCameras
import com.camhub.app.integration.camera.RecorderDisk
import kotlinx.datetime.LocalDate
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The cameras with protocols of their own, against `tools/camera-sim/raw_cameras.py`; only with CAMERA_SIM_LIVE=1.
 * H.264 pictures need Android's decoder, which Robolectric lacks: DeviceSmokeTest looks at those.
 */
@RunWith(RobolectricTestRunner::class)
class RawCamerasLiveTest {
    private lateinit var scope: CoroutineScope
    private lateinit var http: HttpClient
    private lateinit var hub: CameraHub

    private fun live(block: suspend () -> Unit) {
        if (System.getenv("CAMERA_SIM_LIVE") != "1") return
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        http = HttpClient(httpEngineFactory()) { expectSuccess = false; install(HttpTimeout) { requestTimeoutMillis = 6_000 } }
        hub = CameraHub(scope, DebugLogger(), testStorage(), http)
        try { runBlocking { hub.connect(); block(); hub.disconnect() } } finally { scope.cancel(); http.close() }
    }

    private suspend fun camera(kind: IntegrationKind, port: Int, user: String = "", password: String = "", host: String = "127.0.0.1"): SmartDevice {
        val id = hub.addIntegration(IntegrationConfig("", kind, kind.label, host, port = port, username = user, password = password)).id
        return withTimeout(20_000) { hub.cameras.first { l -> l.any { it.id.startsWith("$id:") && it.isOnline } } }.first { it.id.startsWith("$id:") }
    }

    private suspend fun told(kind: String): List<String> =
        Json.parseToJsonElement(http.get("http://127.0.0.1:8093/sim/state").bodyAsText()).jsonObject.getValue(kind).jsonArray.map { (it as? JsonPrimitive)?.contentOrNull ?: it.toString() }

    private suspend fun moving(d: SmartDevice) {
        val l = withTimeout(20_000) { mjpegFrames(http, d.streamUrl!!).take(4).toList() }
        assertTrue(l.all(::isJpeg) && l.all { it[it.size - 2] == 0xFF.toByte() && it[it.size - 1] == 0xD9.toByte() }, "whole pictures")
        assertTrue(l.map { it.contentHashCode() }.distinct().size > 1, "moving pictures")
    }

    private fun extras(d: SmartDevice): ExtraCamera = assertNotNull(CameraExtras.get(d.id), "controls of ${d.name}")

    @Test fun ppppAndJieli() = live {
        val json = camera(IntegrationKind.PPPP, 32108)
        assertEquals(76, json.batteryPercent)
        moving(json)
        extras(json).set("light", 1)
        assertTrue((extras(json).controls.value.first { it.key == "light" } as ExtraControl.Toggle).on)
        assertNotNull(PtzCameras.get(json.id)).run { move(-0.5f, 0f, 0f); stop() }
        told("pppp").let { l -> assertTrue(l.any { "\"lamp\":1" in it } && l.any { "128" in it }, "told: $l") }

        val binary = camera(IntegrationKind.PPPP, 32109)
        assertTrue(binary.batteryPercent != null)
        moving(binary)
        extras(binary).set("light", 1)
        told("pppp").let { l -> assertTrue(l.any { it.startsWith("login ") } && l.none { it == "bad ticket" } && l.any { it.startsWith("0x") }, "told: $l") }

        moving(camera(IntegrationKind.JIELI, 3334))
        assertTrue("OPEN_RT_STREAM" in told("jieli"))
    }

    @Test fun xmEyeAndReolink() = live {
        for ((kind, name) in listOf(IntegrationKind.DVRIP to "dvrip", IntegrationKind.REOLINK to "reolink")) {
            // Found without its password: says so, and does not go on trying.
            val id = hub.addIntegration(IntegrationConfig("", kind, "Locked", "127.0.0.1", port = kind.defaultPort)).id
            val health = withTimeout(20_000) { hub.integrations.first { l -> l.any { it.config.id == id && it.health is IntegrationHealth.Failed } } }.first { it.config.id == id }.health
            assertTrue((health as IntegrationHealth.Failed).wrongLogin, "$kind: $health")
            hub.removeIntegration(id)

            val d = camera(kind, kind.defaultPort, "admin", "cam123")
            assertTrue("login ok" in told(name))
            assertEquals(listOf("quality"), extras(d).controls.value.map { it.key })
            assertNotNull(PtzCameras.get(d.id)).run { move(0f, 0.5f, 0f); stop() }
            if (kind == IntegrationKind.DVRIP) {
                assertTrue(told(name).any { it.startsWith("DirectionUp") }, "${told(name)}")
                val watching = scope.launch { CameraFrames.of(http, d, CameraStreamKind.MJPEG).collect { } }
                val sound = withTimeout(15_000) { assertNotNull(CameraFrames.sounds(d)).take(2).toList() }
                watching.cancel()
                assertTrue(sound.all { it.isNotEmpty() })
            }
            extras(d).set("quality", 1)
            assertTrue(withTimeout(5_000) { hub.cameras.first { l -> l.any { it.id == d.id && it.streamUrl!!.endsWith("/small") } } }.isNotEmpty())
        }
    }

    @Test fun goPro() = live {
        val d = camera(IntegrationKind.GOPRO, 8093)
        assertEquals(81, d.batteryPercent)
        val x = extras(d)
        x.set("record", 1)
        assertTrue((x.controls.value.first { it.key == "record" } as ExtraControl.Toggle).on)
        x.set("record", 0)
        x.set("photo")
        assertEquals(1, (x.controls.value.first { it.key == "mode" } as ExtraControl.Choice).selected)
        val card = assertNotNull(CameraFileCards.get(d.id))
        val files = card.listFiles()
        assertEquals(3, files.size)
        assertNotNull(card.thumbnail(files.first()))
        val done = withTimeout(10_000) { card.download(files.first { it.name.endsWith(".MP4") }).toList().last() } as PvTransfer.Done
        assertEquals(5012, done.readBytes().size); done.temp.delete()
        card.deleteFile(files.first())
        assertEquals(2, card.listFiles().size)
        x.set("sleep")
        told("gopro").let { l -> assertTrue(l.any { it.startsWith("command/system/sleep") }, "told: $l") }
    }

    @Test fun scopes() = live {
        // By port: each has its own way of cutting pictures into pieces.
        for (port in listOf(8032, 8030, 8800, 44506, 20000, 7060)) try { moving(camera(IntegrationKind.SCOPE, port)) } catch (e: Throwable) { throw AssertionError("scope on $port: $e", e) }
        for ((port, percent) in listOf(10005 to 58, 61501 to 64)) camera(IntegrationKind.SCOPE, port).let { assertEquals(percent, it.batteryPercent, "$port"); moving(it) }
        assertTrue(told("ne3").isEmpty(), "messages the NE3 can't read: ${told("ne3")}")
        camera(IntegrationKind.SCOPE, 1000)
        assertTrue("start" !in told("eteq"), "only asked whether it is there")
    }

    @Test fun htcRe() = live {
        val before = told("htcre").size
        val d = camera(IntegrationKind.HTC_RE, 9100, password = "sesame123")
        assertEquals(79, d.batteryPercent)
        assertTrue(d.model!!.endsWith("5.0 GB free"), d.model)
        val x = extras(d)
        // Wide angle: this one says no.
        assertEquals(listOf("photo", "record", "timelapse", "VIDEO", "PHOTO", "FLIP", "BEEP"), x.controls.value.map { it.key })
        x.set("photo"); x.set("record", 1)
        assertTrue((x.controls.value.first { it.key == "record" } as ExtraControl.Toggle).on)
        x.set("record", 0); x.set("VIDEO", 0)
        assertEquals(0, (x.controls.value.first { it.key == "VIDEO" } as ExtraControl.Choice).selected)
        moving(d)
        withTimeout(5_000) { while ("131" !in told("htcre")) delay(100) }
        assertEquals(listOf("311 00", "106 00", "107", "104 00", "261 00", "234 6009", "233 02", "235 02", "130", "131"),
            told("htcre").drop(before).filter { it.substringBefore(' ') in setOf("311", "106", "107", "104", "261", "234", "233", "235", "130", "131") })
        val card = assertNotNull(CameraFileCards.get(d.id))
        val files = card.listFiles()
        assertEquals(listOf("RE_0003.JPG", "RE_0002.MP4", "RE_0001.JPG"), files.map { it.name })
        assertTrue(com.camhub.app.integration.camera.isJpeg(assertNotNull(card.thumbnail(files[0]))))
        for ((f, size) in listOf(files[1] to 5000, files[0] to 300)) {
            val done = withTimeout(10_000) { card.download(f).toList().last() } as PvTransfer.Done
            assertEquals(size, done.readBytes().size)
            if (size == 5000) assertTrue(done.readBytes().withIndex().all { (i, b) -> b == (i * 7).toByte() })
            done.temp.delete()
        }
        // Somebody scrolls away: the line stays up.
        repeat(5) { withTimeoutOrNull(it.toLong()) { card.thumbnail(files[0]) } }
        card.deleteFile(files[2])
        assertEquals(2, card.listFiles().size)
        assertEquals(1, told("htcre").drop(before).count { it.startsWith("501") })
    }

    /** Settings and files while the picture is on: it pauses, and comes back. */
    @Test fun htcReWhileWatched() = live {
        val d = camera(IntegrationKind.HTC_RE, 9100, password = "sesame123")
        val before = told("htcre").size
        var pictures = 0
        coroutineScope {
            val watch = launch { mjpegFrames(http, d.streamUrl!!).collect { pictures++ } }
            withTimeout(15_000) { while (pictures < 3) delay(50) }
            extras(d).set("BEEP", 3)
            assertEquals(3, (extras(d).controls.value.first { it.key == "BEEP" } as ExtraControl.Choice).selected)
            assertTrue(assertNotNull(CameraFileCards.get(d.id)).listFiles().isNotEmpty())
            val seen = pictures
            withTimeout(15_000) { while (pictures < seen + 3) delay(50) }
            watch.cancelAndJoin()
            // A time-lapse ends the picture, and says so; afterwards it comes back.
            val problem = async { runCatching { mjpegFrames(http, d.streamUrl!!).collect { } }.exceptionOrNull() }
            delay(1_000)
            extras(d).set("timelapse", 1)
            assertTrue("Time-lapse" in withTimeout(15_000) { problem.await() }?.message.orEmpty())
            extras(d).set("timelapse", 0)
            withTimeout(15_000) { mjpegFrames(http, d.streamUrl!!).take(3).toList() }
        }
        val said = told("htcre").drop(before)
        assertTrue("stuck" !in said && said.none { it.startsWith("501") }, said.toString())
        assertTrue(hub.cameras.value.first { it.id == d.id }.isOnline)
    }

    /** The phone's Wi-Fi fails, so the camera's own is tried and remembered; there it is found by searching. */
    @Test fun htcReOwnWifi() = live {
        val opened = mutableListOf<Boolean>()
        val phone = object : HtcReLinks {
            override var own = false
            override suspend fun allowed(ask: Boolean) = true
            override suspend fun near() = true
            override suspend fun open(password: String, own: Boolean): HtcReLink {
                opened += own
                if (!own) throw HtcReWifiException("no route")
                return object : HtcReLink {
                    override fun hosts() = emptyList<String>()
                    override fun story() = "test"
                    override var alive = true
                    override fun close() { alive = false }
                }
            }
        }
        HtcReLinks.phone = phone
        HtcReLinks.network = "127.0.0."
        try {
            val d = camera(IntegrationKind.HTC_RE, 9100, password = "sesame123", host = HtcReLinks.HOST)
            assertEquals("127.0.0.1", d.ipAddress)
            assertEquals(79, d.batteryPercent)
            assertEquals(listOf(false, true), opened)
            assertTrue(phone.own)
        } finally {
            HtcReLinks.phone = null; HtcReLinks.network = null
        }
    }

    @Test fun actionCamera() = live {
        val before = told("ambarella").size // the search was here
        val d = camera(IntegrationKind.AMBARELLA, 7878)
        assertEquals(listOf(45, "SJCAM SJ8 {Sim}", "rtsp://127.0.0.1/live", CameraStreamKind.RTSP), listOf(d.batteryPercent, d.model, d.streamUrl, d.streamKind))
        val x = extras(d)
        x.set("photo"); x.set("record", 1)
        assertTrue((x.controls.value.first { it.key == "record" } as ExtraControl.Toggle).on)
        hub.disconnect()
        // One session all the time, and closed at the end.
        withTimeout(5_000) { while ("258" !in told("ambarella").drop(before)) delay(100) }
        assertEquals(listOf("257", "11", "2 rtsp", "259 none_force", "769", "513", "258"), told("ambarella").drop(before))
    }

    @Test fun sony() = live {
        val d = camera(IntegrationKind.SONY, 8098)
        assertEquals(75, d.batteryPercent)
        moving(d)
        val x = extras(d)
        // It says "still at it" to a photo first.
        x.set("photo")
        x.set("record", 1)
        assertTrue((x.controls.value.first { it.key == "record" } as ExtraControl.Toggle).on)
        x.set("record", 0)
        val l = told("sony").filter { it != "startRecMode" }
        assertTrue(l.first() == "startLiveview" && "stopLiveview" in l, "$l")
        assertEquals(listOf("setShootMode still", "actTakePicture", "awaitTakePicture", "setShootMode movie", "startMovieRec", "stopMovieRec"), l.filter { "Liveview" !in it })
    }

    /** 640 samples of a loud tone, as from the microphone. */
    private suspend fun talk(d: SmartDevice) = withTimeoutOrNull(3_000) {
        val speaker = withTimeout(10_000) { CameraTalks.observe(d.id).first { it != null }!! }
        speaker.speak(flow { while (true) { emit(ByteArray(1_280) { 0x20 }); delay(80) } })
    }

    @Test fun doorBird() = live {
        val d = camera(IntegrationKind.DOORBIRD, 8095, "admin", "cam123")
        assertEquals("DoorBird Sim", d.model)
        moving(d)
        assertTrue("audio-receive.cgi" !in told("doorbird"), "nobody listens")
        val watching = scope.launch { CameraFrames.of(http, d, CameraStreamKind.MJPEG).collect { } }
        assertTrue(withTimeout(15_000) { assertNotNull(CameraFrames.sounds(d)).take(2).toList() }.all { it.isNotEmpty() })
        watching.cancel()
        extras(d).set("light")
        runCatching { talk(d) }
        assertTrue(told("doorbird").containsAll(listOf("light-on.cgi", "heard 1280")), "${told("doorbird")}")
    }

    @Test fun hikvisionTalk() = live {
        val id = hub.addIntegration(IntegrationConfig("", IntegrationKind.CAMERA, "Hik", "127.0.0.1", port = 8099, username = "admin", password = "cam123", snapshotPath = "/snapshot.jpg", cameraProtocol = CameraProtocol.SNAPSHOT)).id
        val d = withTimeout(20_000) { hub.cameras.first { l -> l.any { it.id.startsWith("$id:") && it.isOnline } } }.first { it.id.startsWith("$id:") }
        runCatching { talk(d) }
        withTimeout(5_000) { while (told("hikvision").lastOrNull() != "/1/close") delay(100) }
        assertEquals(listOf("/1/close", "/1/open", "/1/audioData", "heard 1280", "/1/close"), told("hikvision"))
    }

    @Test fun hikvisionRecorder() = live {
        // The simulator remembers the other tests too.
        val before = told("recorder").size
        suspend fun asked() = told("recorder").drop(before)
        val added = hub.addFound(listOf(FoundCamera.of(FoundCameraKind.HIKVISION, "127.0.0.1", 8100, "Hikvision 127.0.0.1"), FoundCamera.of(FoundCameraKind.RTSP, "127.0.0.1", 554, "Camera 127.0.0.1"))).single()
        assertEquals(listOf(IntegrationKind.HIKVISION to 8100), hub.configs.map { it.kind to it.port })
        suspend fun refused() = withTimeout(20_000) { hub.integrations.first { l -> (l.single().health as? IntegrationHealth.Failed)?.wrongLogin == true } }
        refused()
        assertEquals(emptyList(), asked(), "no login sent before there is one")

        hub.addIntegration(added.copy(username = "admin", password = "cam123"))
        val l = withTimeout(20_000) { hub.cameras.first { it.isNotEmpty() } }
        assertEquals(listOf("Gate & yard", "Stairs", "Garage"), l.map { it.name })
        assertEquals("iDS-7116HQHI-M1/S", l.first().model)
        assertEquals(listOf(101, 201, 1701).map { "rtsp://admin:cam123@127.0.0.1:8554/Streaming/Channels/$it" }, l.map { it.streamUrl })
        l.forEach { assertTrue(isJpeg(com.camhub.app.integration.camera.fetchSnapshot(http, it.snapshotUrl!!, credentialHost = it.ipAddress))) }
        extras(l[1]).set("quality", 1)
        assertEquals(listOf("101", "202", "1701"), hub.cameras.first { c -> c[1].streamUrl!!.endsWith("2") }.map { it.streamUrl!!.substringAfterLast('/') })
        assertTrue(asked().none { it == "basic" || it == "wrong" }, "${asked()}")

        hub.addIntegration(added.copy(username = "admin", password = "no"))
        refused()
        assertEquals(1, asked().count { it == "wrong" }, "a few wrong ones lock it")
    }

    private suspend fun first(c: IntegrationConfig): List<SmartDevice> { hub.addIntegration(c); return withTimeout(20_000) { hub.cameras.first { it.isNotEmpty() } } }
    private suspend fun alarm(d: SmartDevice) = withTimeout(15_000) { CameraAlarms.observe(d.id).first { it != null }!!.alarms.first() }

    @Test fun recordingsAndMotionOfAHikvisionRecorder() = live {
        val l = first(IntegrationConfig("", IntegrationKind.HIKVISION, "Home", "127.0.0.1", port = 8100, username = "admin", password = "cam123"))
        val r = assertNotNull(RecordedCameras.get(l[0].id))
        val day = LocalDate(2026, 3, 1)
        val parts = r.of(day)
        assertEquals(listOf("00:00-06:30 false", "09:15:10-09:16 true", "18:40-18:42:30 true"), parts.map { "${it.from.time}-${it.to.time} ${it.event}" })
        assertEquals("rtsp://admin:cam123@127.0.0.1:8554/Streaming/tracks/101/?starttime=20260301T091510Z&endtime=20260301T184230Z", r.play(parts[1].from, parts[2].to))
        assertEquals(listOf(RecorderDisk(1863, null)), r.disks())

        coroutineScope { listOf(l[1], l[2]).map { async { alarm(it) } }.forEach { assertEquals(CameraAlarm.MOTION, it.await()) } }
        assertEquals(false, CameraAlarms.get(l[0].id)!!.rings)

        val e = extras(l[0])
        e.refresh()
        e.set("motion", 1); e.set("sensitivity", 80)
        assertEquals(listOf("quality", "motion", "sensitivity", "reboot"), e.controls.value.map { it.key })
        assertEquals(true to 80, (e.controls.value[1] as ExtraControl.Toggle).on to (e.controls.value[2] as ExtraControl.Slider).value)
        // One without that setting still has its picture quality.
        extras(l[1]).let { it.refresh(); assertEquals(listOf("quality", "reboot"), it.controls.value.map { c -> c.key }) }
        e.set("reboot")
        assertEquals("PUT /ISAPI/System/reboot", told("recorder").last { it.startsWith("PUT") })
        assertTrue(told("recorder").none { it == "basic" })
    }

    @Test fun recordingsAndMotionOfADahuaRecorder() = live {
        val l = first(IntegrationConfig("", IntegrationKind.DAHUA, "Shop", "127.0.0.1", port = 8101, username = "admin", password = "cam123"))
        val r = assertNotNull(RecordedCameras.get(l[0].id))
        val parts = r.of(LocalDate(2026, 3, 1))
        assertEquals(listOf("08:00-08:30 false", "12:00-12:30 true"), parts.map { "${it.from.time}-${it.to.time} ${it.event}" })
        assertEquals(emptyList(), RecordedCameras.get(l[1].id)!!.of(LocalDate(2026, 3, 1)))
        assertEquals("destroy&object=08137", told("dahua").last { "object=" in it })
        assertTrue(r.play(parts[0].from, parts[1].to).endsWith("/cam/playback?channel=1&starttime=2026_03_01_08_00_00&endtime=2026_03_01_12_30_00"))
        assertEquals(listOf(RecorderDisk(1024, null)), r.disks())
        assertEquals(CameraAlarm.MOTION, alarm(l[1]))
        assertEquals(CameraAlarm.RING, alarm(l[0]))
        val e = extras(l[0])
        e.set("motion", 1)
        assertEquals(true, (e.controls.value.first { it.key == "motion" } as ExtraControl.Toggle).on)
    }

    @Test fun recorderAwayFromHome() = live {
        val c = IntegrationConfig("", IntegrationKind.HIKVISION, "Home", "127.0.0.2", port = 8100, username = "admin", password = "cam123", awayHost = "127.0.0.1", awayPort = 8100, awayRtspPort = 10554)
        val d = first(c).first()
        assertEquals("rtsp://admin:cam123@127.0.0.1:10554/Streaming/Channels/101", d.streamUrl)
        assertTrue(isJpeg(com.camhub.app.integration.camera.fetchSnapshot(http, d.snapshotUrl!!, credentialHost = d.ipAddress)))
        // At home the way over the internet is left alone.
        hub.addIntegration(hub.configs.single().copy(host = "127.0.0.1", awayHost = "127.0.0.2"))
        withTimeout(20_000) { hub.cameras.first { l -> l.firstOrNull()?.streamUrl == "rtsp://admin:cam123@127.0.0.1:8554/Streaming/Channels/101" } }
    }

    /** Somebody else's network has another device at the recorder's address. */
    @Test fun aStrangerDoesNotGetTheLogin() = live {
        val before = told("dahua").size
        val d = first(IntegrationConfig("", IntegrationKind.HIKVISION, "Home", "127.0.0.1", port = 8101, username = "admin", password = "cam123", awayHost = "127.0.0.1", awayPort = 8100, awayRtspPort = 10554)).first()
        assertTrue(d.streamUrl!!.startsWith("rtsp://admin:cam123@127.0.0.1:10554/"))
        assertTrue(told("dahua").drop(before).none { it == "basic" || it == "wrong" })
    }

    @Test fun camerasThatRing() = live {
        val door = camera(IntegrationKind.DOORBIRD, 8095, "admin", "cam123")
        assertEquals(CameraAlarm.RING, alarm(door))
        assertEquals(true, CameraAlarms.get(door.id)!!.rings)
        assertEquals(CameraAlarm.RING, alarm(camera(IntegrationKind.REOLINK, 9000, "admin", "cam123")))
        assertEquals(CameraAlarm.MOTION, alarm(camera(IntegrationKind.DVRIP, 34567, "admin", "cam123")))
        val onvif = camera(IntegrationKind.CAMERA, 8084, "admin", "cam123")
        assertEquals(CameraAlarm.RING, alarm(onvif))
        assertEquals(true, CameraAlarms.get(onvif.id)!!.rings)
    }

    @Test fun whatAnOlderVersionMadeOfARecorderIsReplaced() = live {
        val seen = listOf(FoundCamera.of(FoundCameraKind.ONVIF, "127.0.0.1", 80, "DVR"), FoundCamera.of(FoundCameraKind.HIKVISION, "127.0.0.1", 8100, "Hikvision 127.0.0.1"))
        for (name in listOf("Camera 127.0.0.1", "Garden")) hub.addIntegration(IntegrationConfig("", IntegrationKind.CAMERA, name, "127.0.0.1", port = 8100))
        hub.dropForRecorders(emptyList(), emptySet())
        withTimeout(35_000) { hub.integrations.first { l -> l.size == 2 && l.all { it.health is IntegrationHealth.Failed } } }
        hub.dropForRecorders(seen.take(1), emptySet())
        assertEquals(2, hub.configs.size)
        hub.dropForRecorders(seen, emptySet())
        assertEquals(listOf("Garden"), hub.configs.map { it.name })
    }

    /** Not with a name of its own: added by hand for a recorder, with a mistyped password. */
    @Test fun lookingForPicturesDoesNotLockARecorder() = live {
        hub.addIntegration(IntegrationConfig("", IntegrationKind.CAMERA, "Shop", "127.0.0.1", port = 8101, username = "admin", password = "mistyped"))
        withTimeout(35_000) { hub.integrations.first { l -> l.single().health is IntegrationHealth.Failed } }
        assertTrue(told("dahua").count { it == "wrong" } <= 3, "${told("dahua")}")
    }

    @Test fun dahuaRecorder() = live {
        val c = IntegrationConfig("", IntegrationKind.DAHUA, "Shop", "127.0.0.1", port = 8101, username = "admin", password = "cam123")
        hub.addIntegration(c)
        val l = withTimeout(20_000) { hub.cameras.first { it.isNotEmpty() } }
        assertEquals(listOf("Front door", "Kitchen", "Camera 4"), l.map { it.name })
        assertEquals("rtsp://admin:cam123@127.0.0.1:554/cam/realmonitor?channel=4&subtype=0", l.last().streamUrl)
        l.forEach { assertTrue(isJpeg(com.camhub.app.integration.camera.fetchSnapshot(http, it.snapshotUrl!!, credentialHost = it.ipAddress))) }

        // The password was changed on the recorder: all its pictures together may try the old one once.
        val before = told("dahua").count { it == "wrong" }
        val old = l.map { it.snapshotUrl!!.replace("cam123", "old") }
        repeat(2) { old.forEach { u -> assertTrue(runCatching { com.camhub.app.integration.camera.fetchSnapshot(http, u, credentialHost = "127.0.0.1") }.isFailure) } }
        assertEquals(1, told("dahua").count { it == "wrong" } - before, "a few wrong ones lock it")
    }

    @Test fun recorderThatOnlyHasRtsp() = live {
        val c = IntegrationConfig("", IntegrationKind.CAMERA, "Office", "127.0.0.1", username = "admin", password = "cam123", cameraProtocol = CameraProtocol.RTSP, streamPath = "rtsp://127.0.0.1:8103/")
        hub.addIntegration(c)
        val l = withTimeout(40_000) { hub.cameras.first { it.isNotEmpty() } }
        assertEquals(listOf("Office 1", "Office 2", "Office 10"), l.map { it.name })
        assertEquals("rtsp://admin:cam123@127.0.0.1:8103/unicast/c10/s0/live", l.last().streamUrl)
        assertEquals(3, l.map { it.id }.toSet().size)

        hub.addIntegration(hub.configs.single().copy(streamPath = "rtsp://127.0.0.1:8103/unicast/c{n}/s0/live"))
        assertEquals(3, withTimeout(40_000) { hub.cameras.first { it.isNotEmpty() } }.size)
        assertEquals(0, told("rtsp_recorder").count { it == "wrong" })

        hub.addIntegration(hub.configs.single().copy(password = "no"))
        withTimeout(40_000) { hub.integrations.first { i -> (i.single().health as? IntegrationHealth.Failed)?.wrongLogin == true } }
        assertEquals(1, told("rtsp_recorder").count { it == "wrong" })
    }

    @Test fun recordersWithTheirOwnProtocol() = live {
        for ((kind, port, names, heard) in listOf(
            Quad(IntegrationKind.DVRIP, 34568, listOf("Shop", "Camera 2", "Store"), "Extra1 2"),
            Quad(IntegrationKind.REOLINK, 9001, listOf("Camera 1", "Camera 2"), "small 2"),
            Quad(IntegrationKind.ESEE, 8102, listOf("Camera 1", "Camera 2"), "stream 1 of 1"),
        )) {
            hub.addIntegration(IntegrationConfig("", kind, "Recorder", "127.0.0.1", port = port, username = "admin", password = "cam123"))
            val l = withTimeout(20_000) { hub.cameras.first { it.size == names.size } }
            assertEquals(names, l.map { it.name }, "$kind")
            extras(l.last()).set("quality", 1)
            val last = withTimeout(10_000) { hub.cameras.first { c -> c.lastOrNull()?.streamUrl?.endsWith("/small") == true } }.last()
            assertEquals(l.dropLast(1).map { it.streamUrl }, hub.cameras.value.dropLast(1).map { it.streamUrl })
            val watching = scope.launch { CameraFrames.of(http, last, CameraStreamKind.MJPEG).collect { } }
            withTimeout(15_000) { while (heard !in told(kind.name.lowercase())) delay(200) }
            watching.cancel()
            hub.removeIntegration(hub.configs.single().id)
            withTimeout(10_000) { hub.cameras.first { it.isEmpty() } }
        }
    }
    private data class Quad(val kind: IntegrationKind, val port: Int, val names: List<String>, val heard: String)

    @Test fun esee() = live {
        val d = camera(IntegrationKind.ESEE, 8096, "admin", "cam123")
        val watching = scope.launch { CameraFrames.of(http, d, CameraStreamKind.MJPEG).collect { } }
        assertTrue(withTimeout(15_000) { assertNotNull(CameraFrames.sounds(d)).take(2).toList() }.all { it.isNotEmpty() })
        watching.cancel()
        extras(d).set("quality", 1)
        assertTrue(hub.cameras.first { l -> l.any { it.id == d.id && it.streamUrl!!.endsWith("/small") } }.isNotEmpty())
    }

    @Test fun searchKnowsTheNewOnes() = live {
        suspend fun search(o: CameraProbeOptions) = withTimeout(30_000) {
            LanCameraDetector(http, o.copy(scanSubnets = false, extraHosts = listOf("127.0.0.1"), httpPorts = emptyList(), v720Gateway = null, onvif = false, pvGateways = emptyList(), pvPort = 9, ziotPort = 9, v720Port = 9, rtspPort = 9, dvripPort = 9, reolinkPort = 9, jieliPort = 9, ppppPort = 0, goProHost = null), localIp = { null }).detect().toList()
        }
        assertEquals(listOf(FoundCameraKind.DOORBIRD), search(CameraProbeOptions(webPort = 8095)).map { it.kind })
        for (p in listOf(8096, 8097)) assertEquals(listOf(FoundCameraKind.ESEE), search(CameraProbeOptions(webPort = p)).map { it.kind }, "$p")
        assertEquals(listOf(FoundCameraKind.HIKVISION), search(CameraProbeOptions(webPort = 8100)).map { it.kind })
        assertEquals(listOf(FoundCameraKind.DAHUA), search(CameraProbeOptions(webPort = 8101)).map { it.kind })
        // Other web servers, one of which asks for a login.
        for (p in listOf(8084, 8092, 8099)) assertEquals(emptyList(), search(CameraProbeOptions(webPort = p)), "$p")
        val fixed = listOf(FoundCameraKind.SONY to 8098, FoundCameraKind.AMBARELLA to 7878, FoundCameraKind.SCOPE to 8031, FoundCameraKind.SCOPE to 1000).map { FixedAddress(it.first, "127.0.0.1", it.second) }
        // Left alone while another test's camera counts as in use.
        withTimeout(60_000) { while (search(CameraProbeOptions(webPort = 9, fixed = fixed)).map { it.kind to it.port }.toSet() != setOf(FoundCameraKind.SONY to 8098, FoundCameraKind.AMBARELLA to 7878, FoundCameraKind.SCOPE to 1000)) delay(2_000) }
        assertEquals(emptyList(), search(CameraProbeOptions(webPort = 9, fixed = fixed.map { it.copy(host = "192.0.2.1") })), "not on that network")
    }

    @Test fun aCameraWithANewAddressIsFollowed() = live {
        hub.addIntegration(IntegrationConfig("", IntegrationKind.PPPP, "SIMC-123456-ABCDE", "127.0.0.9", port = 9))
        withTimeout(30_000) { hub.integrations.first { l -> l.any { it.health is IntegrationHealth.Failed } } }
        hub.followMoved(listOf(FoundCamera.of(FoundCameraKind.PPPP, "127.0.0.1", 32108, "OTHR-123456-ABCDE")))
        assertEquals("127.0.0.9", hub.configs.single().host)
        hub.followMoved(listOf(FoundCamera.of(FoundCameraKind.PPPP, "127.0.0.1", 32108, "SIMC-123456-ABCDE")))
        assertEquals("127.0.0.1", hub.configs.single().host)
    }

    @Test fun routersAreNoCameras() = live {
        fun detector(port: Int) = LanCameraDetector(http, CameraProbeOptions(scanSubnets = false, extraHosts = listOf("127.0.0.1"), httpPorts = listOf(port), v720Gateway = null, onvif = false, pvGateways = emptyList(), pvPort = 9, ziotPort = 9,
            v720Port = 9, rtspPort = 9, dvripPort = 9, reolinkPort = 9, jieliPort = 9, ppppPort = 0, goProHost = null, webPort = 9, fixed = emptyList()), localIp = { null }, wifiIps = { emptyList() })
        for (p in listOf(8094, 8088)) assertEquals(emptyList(), detector(p).detect().toList(), "$p")
        // Added by an older version, and one the user named: only the first goes.
        for (name in listOf("Camera 127.0.0.1", "Garden")) hub.addIntegration(IntegrationConfig("", IntegrationKind.CAMERA, name, "127.0.0.1", port = 8094))
        withTimeout(35_000) { hub.integrations.first { l -> l.size == 2 && l.all { it.health is IntegrationHealth.Failed } } }
        hub.dropMistaken(answering = setOf("127.0.0.1"), cameras = setOf("127.0.0.1"))
        hub.dropMistaken(answering = emptySet(), cameras = emptySet())
        assertEquals(2, hub.configs.size)
        hub.dropMistaken(answering = setOf("127.0.0.1"), cameras = emptySet())
        assertEquals(listOf("Garden"), hub.configs.map { it.name })
    }

    @Test fun oneSearchFindsThemAndAddsThem() = live {
        suspend fun search(o: CameraProbeOptions) = withTimeout(30_000) {
            LanCameraDetector(http, o.copy(scanSubnets = false, extraHosts = listOf("127.0.0.1"), httpPorts = emptyList(), v720Gateway = null, onvif = false, pvGateways = emptyList(), pvPort = 9, ziotPort = 9, v720Port = 9, rtspPort = 9), localIp = { null }).detect().toList()
        }
        val off = CameraProbeOptions(dvripPort = 9, reolinkPort = 9, jieliPort = 9, ppppPort = 0, goProHost = null)
        assertEquals(listOf(FoundCameraKind.DVRIP), search(off.copy(dvripPort = 34567)).map { it.kind })
        assertEquals(listOf(FoundCameraKind.REOLINK), search(off.copy(reolinkPort = 9000)).map { it.kind })
        // Left alone while another test's picture counts as playing.
        assertEquals(listOf(FoundCameraKind.JIELI), withTimeout(40_000) { flow { while (true) { emit(search(off.copy(jieliPort = 3334))); delay(2_000) } }.first { it.isNotEmpty() } }.map { it.kind })
        assertEquals(listOf("SIMC-123456-ABCDE"), search(off.copy(ppppPort = 32109)).map { it.label })
        val gopro = search(off.copy(goProHost = "127.0.0.1", goProPort = 8093))
        assertEquals(listOf("HERO7 Sim"), gopro.map { it.label })

        // One address is one camera: the best way to it is added, once.
        val all = search(off.copy(dvripPort = 34567, ppppPort = 32108)) + gopro
        assertEquals(listOf("HERO7 Sim"), hub.addFound(all).map { it.name })
        assertTrue(hub.addFound(all).isEmpty())
        assertEquals(81, withTimeout(20_000) { hub.cameras.first { l -> l.any { it.isOnline } } }.single().batteryPercent)
    }
}
