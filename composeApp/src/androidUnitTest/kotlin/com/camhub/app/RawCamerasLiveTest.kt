package com.camhub.app

import com.camhub.app.debug.DebugLogger
import com.camhub.app.discovery.CameraProbeOptions
import com.camhub.app.discovery.FoundCameraKind
import com.camhub.app.discovery.LanCameraDetector
import com.camhub.app.integration.camera.CameraExtras
import com.camhub.app.integration.camera.CameraFileCards
import com.camhub.app.integration.camera.CameraFrames
import com.camhub.app.integration.camera.ExtraCamera
import com.camhub.app.integration.camera.ExtraControl
import com.camhub.app.integration.camera.PtzCameras
import com.camhub.app.integration.camera.isJpeg
import com.camhub.app.integration.camera.mjpegFrames
import com.camhub.app.integration.camera.pv.PvTransfer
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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

    private suspend fun camera(kind: IntegrationKind, port: Int, user: String = "", password: String = ""): SmartDevice {
        val id = hub.addIntegration(IntegrationConfig("", kind, kind.label, "127.0.0.1", port = port, username = user, password = password)).id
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
