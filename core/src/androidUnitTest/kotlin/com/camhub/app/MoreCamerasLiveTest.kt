package com.camhub.app

import kotlinx.coroutines.flow.take
import com.camhub.app.discovery.CameraProbeOptions
import com.camhub.app.discovery.FoundCameraKind
import com.camhub.app.discovery.LanCameraDetector
import com.camhub.app.discovery.NetworkDevice
import com.camhub.app.integration.camera.Ambarella
import com.camhub.app.integration.camera.AmbarellaRefusal
import com.camhub.app.integration.camera.AmbarellaSession
import com.camhub.app.integration.camera.CameraAddress
import com.camhub.app.integration.camera.EteqTalk
import com.camhub.app.integration.camera.Esee
import com.camhub.app.integration.camera.LoginRefusedException
import com.camhub.app.integration.camera.ScopeSend
import com.camhub.app.integration.camera.VideoPictures
import com.camhub.app.integration.camera.doorBirdTalk
import com.camhub.app.integration.camera.sendBytes
import com.camhub.app.integration.camera.videoCodecOf
import com.camhub.app.integration.camera.withTcp
import com.camhub.app.integration.camera.withUdp
import com.camhub.app.media.VideoToJpeg
import com.camhub.app.platform.neighbours
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.network.sockets.InetSocketAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray
import org.junit.Assume.assumeTrue
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** H.264 of the simulated cameras in `tools/camera-sim/more_cameras.py`, bit for bit; there is no decoder here. Only with CAMERA_SIM_LIVE=1. */
class MoreCamerasLiveTest {
    private val sample = generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, "tools/camera-sim/sample.h264") }.first { it.exists() }

    private fun live(block: suspend () -> Unit) { assumeTrue(System.getenv("CAMERA_SIM_LIVE") == "1"); runBlocking { withTimeout(40_000) { block() } } }

    /** Whole and in order: the units, put together, are the sample, over and over. */
    private fun assertSample(units: List<ByteArray>) {
        assertEquals(false, videoCodecOf(units.first()))
        val all = units.reduce(ByteArray::plus)
        val want = sample.readBytes()
        assertContentEquals(ByteArray(all.size) { want[it % want.size] }, all)
    }

    @Test fun scopesThatOnlyAnswer() = live {
        for (k in listOf(8800, 44506, 8032)) assertTrue(com.camhub.app.integration.camera.scopeAnswer("127.0.0.1", k) != null, "$k")
    }

    @Test fun networksLargerThan24() {
        assertEquals(listOf("192.168.68.57", "192.168.69.1", "192.168.70.1", "192.168.71.1"), neighbours("192.168.68.57", 22))
        assertEquals(listOf("192.168.1.5", "192.168.0.1"), neighbours("192.168.1.5", 23))
        assertEquals(listOf("10.0.0.5"), neighbours("10.0.0.5", 24))
        assertEquals(listOf("10.0.0.5"), neighbours("10.0.0.5", 8))
    }

    @Test fun onvifWithoutTheSearchMessage() = live {
        val http = HttpClient(OkHttp) { install(HttpTimeout) }
        // Off for the search message: another port than the simulated camera's is not found.
        fun detector(ports: List<Int>) = LanCameraDetector(http, CameraProbeOptions(scanSubnets = false, extraHosts = listOf("127.0.0.1"), httpPorts = emptyList(), onvifPorts = ports, otherPorts = listOf(8800, 7878),
            onvifTimeoutMs = 1, v720Gateway = null, pvGateways = emptyList(), pvPort = 9, ziotPort = 9, v720Port = 9, rtspPort = 9, dvripPort = 9, reolinkPort = 9, jieliPort = 9, ppppPort = 0, goProHost = null, webPort = 9, fixed = emptyList()), localIp = { null }, wifiIps = { emptyList() })
        val d = detector(listOf(8092, 8084))
        assertEquals(listOf(FoundCameraKind.ONVIF to 8084), d.detect().toList().map { it.kind to it.port }.distinct())
        assertEquals(listOf(NetworkDevice("127.0.0.1", listOf(7878, 8084, 8092))), d.devices.value)
        http.close()
    }

    @Test fun doorBirdSaysNoToTalking() = live {
        assertFailsWith<LoginRefusedException> { doorBirdTalk("doorbird://admin:no@127.0.0.1:8095").speak(flow { while (true) { emit(ByteArray(1_280)); delay(80) } }) }
    }

    @Test fun actionCameraRefusals() = live {
        withTcp("127.0.0.1", 7878) { c ->
            // Without a session everything is refused.
            assertFailsWith<AmbarellaRefusal> { AmbarellaSession(c).ask(Ambarella.PHOTO) }
            AmbarellaSession(c).refreshBattery()
            val s = AmbarellaSession(c, recording = true)
            s.open()
            // It had stopped meanwhile.
            s.record(false)
            assertEquals(false, s.recording)
        }
    }

    @Test fun eteqThroughLossesAndOverTheEndOfItsNumbers() = live {
        val units = mutableListOf<ByteArray>()
        val talk = EteqTalk(VideoPictures { h265, w, h ->
            assertEquals(Triple(false, 640, 240), Triple(h265, w, h))
            object : VideoToJpeg { override fun feed(unit: ByteArray): List<ByteArray> { units += unit; return listOf(unit) }; override fun close() {} }
        })
        withUdp(0) { s ->
            val send: ScopeSend = { d, _ -> s.sendBytes(d, InetSocketAddress("127.0.0.2", 1000)) }
            var packets = 0
            var next = 0L
            // More than 256 packets: the numbers begin again.
            while (packets < 300) {
                if (System.currentTimeMillis() > next) { talk.knock(send, 0, idle = false); next = System.currentTimeMillis() + 1_000 }
                val d = withTimeoutOrNull(500) { s.receive().packet.readByteArray() } ?: continue
                if (d[0].toInt() == 0) packets++
                talk.feed(d, 1000, send)
            }
            talk.bye(send)
        }
        assertTrue(units.size > 100, "units: ${units.size}")
        assertSample(units)
    }

    @Test fun eseeBothWays() = live {
        for (port in listOf(8096, 8097)) {
            val units = mutableListOf<ByteArray>()
            var sound = 0
            val a = CameraAddress("esee://admin:cam123@127.0.0.1:$port", Esee.PORT)
            assertEquals(1, Esee.cameras(a))
            assertFailsWith<CancellationException> {
                Esee.watch(a, small = port == 8096, onSound = { sound += it.size }) { v -> units += v.unit; if (units.size == 5) throw CancellationException() }
            }
            assertSample(units)
            assertTrue(sound >= 3_200, "sound: $sound")
        }
        assertFailsWith<LoginRefusedException> { Esee.cameras(CameraAddress("esee://admin:no@127.0.0.1:8096", Esee.PORT)) }
        assertEquals(null, Esee.cameras(CameraAddress("esee://127.0.0.1:8092", Esee.PORT)), "another web server")
    }

    @Test fun aHikvisionRecordingPlays() = live {
        val units = mutableListOf<ByteArray>()
        var sound = 0
        val decoder = VideoPictures { h265, _, _ ->
            assertEquals(false, h265)
            object : com.camhub.app.media.VideoToJpeg { override fun feed(unit: ByteArray): List<ByteArray> { units += unit; return listOf(unit) }; override fun close() {} }
        }
        val url = "rtsp://admin:cam123@127.0.0.1:8104/Streaming/tracks/101/?starttime=20260301T091510Z&endtime=20260301T184230Z"
        val seen = withTimeout(15_000) { com.camhub.app.integration.camera.recordedPictures(url, { sound += it.size }, decoder).take(30).toList() }
        // 20 pictures a second.
        assertEquals((0L until 30).map { it * 50 }, seen.map { it.atMs })
        assertTrue(sound > 5_000, "$sound samples")
        // The film goes round after 20.
        assertTrue(units[0].contentEquals(units[20]) && !units[0].contentEquals(units[1]))
        // Said goodbye to: over, and no error. The last picture stays out, only a next one would complete it.
        assertEquals(25, withTimeout(8_000) { com.camhub.app.integration.camera.recordedPictures(url.replace("101", "201"), {}, decoder).toList() }.size)
        // A decoder that fails is no end.
        val broken = VideoPictures { _, _, _ -> error("cannot") }
        assertEquals("cannot", assertFailsWith<IllegalStateException> { withTimeout(8_000) { com.camhub.app.integration.camera.recordedPictures(url, {}, broken).toList() } }.message)
        val e = assertFailsWith<com.camhub.app.integration.camera.LoginRefusedException> { withTimeout(15_000) { com.camhub.app.integration.camera.recordedPictures(url.replace("cam123", "no"), {}, decoder).toList() } }
        assertEquals("Wrong user name or password", e.message)
    }
}
