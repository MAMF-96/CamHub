package com.camhub.app

import com.camhub.app.debug.DebugLogger
import com.camhub.app.integration.camera.v720.ALaw
import com.camhub.app.integration.camera.v720.V720
import com.camhub.app.integration.camera.v720.V720Accel
import com.camhub.app.integration.camera.v720.V720BaseInfo
import com.camhub.app.integration.camera.v720.V720CameraState
import com.camhub.app.integration.camera.v720.V720Commands
import com.camhub.app.integration.camera.v720.V720LiveMode
import com.camhub.app.integration.camera.v720.V720Wifi
import com.camhub.app.integration.camera.v720.V720WifiNetwork
import com.camhub.app.integration.camera.v720.V720FrameAssembler
import com.camhub.app.integration.camera.v720.V720Header
import com.camhub.app.integration.camera.v720.V720Integration
import com.camhub.app.integration.camera.v720.V720Messages
import com.camhub.app.integration.camera.v720.V720Packet
import com.camhub.app.integration.camera.v720.V720StreamDecoder
import com.camhub.app.integration.camera.v720.V720Sd
import com.camhub.app.integration.camera.v720.V720SdFile
import com.camhub.app.integration.camera.v720.V720SdTransfer
import com.camhub.app.integration.camera.v720.V720Json
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.toList
import kotlin.test.assertFalse
import com.camhub.app.integration.camera.v720.V720Streams
import com.camhub.app.integration.camera.v720.v720AudioPayload
import com.camhub.app.integration.net.TcpConnection
import com.camhub.app.model.CameraAction
import com.camhub.app.model.CameraStreamKind
import com.camhub.app.model.DeviceCommand
import com.camhub.app.model.IntegrationConfig
import com.camhub.app.model.IntegrationHealth
import com.camhub.app.model.IntegrationKind
import com.camhub.app.model.normalizeV720DeviceId
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeByteArray
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun hex(s: String): ByteArray = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

private fun header(len: Int, cmd: Int, flag: Int = 0, fwd: ByteArray = V720.ASCII_ZERO_FORWARD_ID): ByteArray =
    byteArrayOf(len.toByte(), (len shr 8).toByte(), 0, 0, cmd.toByte(), (cmd shr 8).toByte(), flag.toByte(), 0) + fwd + byteArrayOf(0, 0, 0, 0)

/** Fake JPEG: SOI, filler (no FF), EOI. */
private fun fakeJpeg(size: Int, seed: Int = 1): ByteArray =
    ByteArray(size) { i -> ((i * 31 + seed) % 200 + 1).toByte() }.also {
        it[0] = 0xFF.toByte(); it[1] = 0xD8.toByte(); it[size - 2] = 0xFF.toByte(); it[size - 1] = 0xD9.toByte()
    }

/** AP-mode framing seen in the capture: 1004-byte chunks, last chunk + `00 <u32 LE size>`. */
private fun apFragments(jpeg: ByteArray, chunk: Int = 1004): List<V720Packet> {
    val trailer = byteArrayOf(0, jpeg.size.toByte(), (jpeg.size shr 8).toByte(), (jpeg.size shr 16).toByte(), (jpeg.size shr 24).toByte())
    val all = jpeg + trailer
    return all.toList().chunked(chunk).mapIndexed { i, c -> V720Packet(V720.CMD_JPEG, c.toByteArray(), pkgId = i.toLong(), forwardId = V720.NULL_FORWARD_ID) }
}

@OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
class V720ProtocolTest {
    @Test
    fun decodesFakeServerRegistrationResponse() {
        // fake_server.md: `19 00 00 00 00 00 ff 00 ff×8 00 00 00 00` + {"code":101,"status":200}
        val raw = hex("190000000000ff00ffffffffffffffff00000000") + """{"code":101,"status":200}""".encodeToByteArray()
        val h = V720Header.decode(raw)
        assertEquals(25, h.payloadLength); assertEquals(0, h.cmd); assertEquals(255, h.msgFlag); assertEquals(0, h.dealFlag)
        assertContentEquals(ByteArray(8) { -1 }, h.forwardId); assertEquals(0L, h.pkgId)
        val p = V720Packet.decode(raw)
        val j = assertNotNull(p.json())
        assertEquals(101, j["code"]!!.jsonPrimitive.int); assertEquals(200, j["status"]!!.jsonPrimitive.int)
        assertContentEquals(raw, p.encode())
    }

    @Test
    fun matchesPythonProtUdpVector() {
        // prot_udp.py tests(): heartbeat cmd, msg_flag 12, 6-byte payload, ASCII "00000000" forward id.
        val raw = byteArrayOf(6, 0, 0, 0, 100, 0, 12, 0) + "00000000".encodeToByteArray() + byteArrayOf(0, 0, 0, 0, 1, 2, 3, 4, 5, 6)
        val p = V720Packet.decode(raw)
        assertEquals(100, p.cmd); assertEquals(12, p.msgFlag); assertContentEquals(byteArrayOf(1, 2, 3, 4, 5, 6), p.payload)
        assertContentEquals(raw, p.encode())
        assertContentEquals(header(0, 100), V720Messages.heartbeat().encode())
    }

    @Test
    fun encodesCommandsExactlyAsTheRealCapture() {
        val id = "22000022A2AA"
        fun json(p: V720Packet) = p.payload.decodeToString()
        assertEquals("""{"code":501,"target":"$id","token":"This is TEST token","unixTimer":1675351374}""", json(V720Messages.connect(id, 1675351374)))
        assertEquals("""{"code":502,"content":{"code":4,"devTarget":"$id","unixTimer":1675351374}}""", json(V720Messages.baseInfo(id, 1675351374)))
        assertEquals("""{"code":502,"content":{"code":3,"devTarget":"$id"}}""", json(V720Messages.startLive(id)))
        assertEquals("""{"code":502,"content":{"code":0,"devTarget":"$id"}}""", json(V720Messages.stopLive(id)))
        assertEquals("""{"code":502,"content":{"IrLed":1,"code":202,"devTarget":"$id"}}""", json(V720Messages.irLed(id, true)))
        assertEquals("""{"code":502,"content":{"code":216,"devTarget":"$id","mirrorFlip":4}}""", json(V720Messages.flip(id, true)))
        assertEquals("""{"code":502,"content":{"code":216,"devTarget":"$id","mirrorFlip":0}}""", json(V720Messages.flip(id, false)))
        assertEquals("""{"code":502,"content":{"code":299,"devTarget":"$id"}}""", json(V720Messages.reboot(id)))
        val start = V720Messages.startLive(id).encode()
        assertContentEquals(header(60, 0) + json(V720Messages.startLive(id)).encodeToByteArray(), start)
        // 114 / 115 probes: empty payload, all-zero forward id.
        assertContentEquals(hex("00000000 7300 00 00 0000000000000000 00000000"), V720Messages.liveMotion().encode())
        assertContentEquals(hex("00000000 7200 00 00 0000000000000000 00000000"), V720Messages.directMotion().encode())
    }

    @Test
    fun parsesBaseInfoFromCapture() {
        val raw = """{"code":502 , "target": "22000022A2AA", "content": { "code":       4, "IrLed":      0, "devPower":   88, "speedGrade": 1, "moveAlert":  0, "sdMoveMode": 0, "wifiName": "NAXCLOW", "instLed":    1, "sdDevStatus": 1, "mirrorFlip":   0 , "version":  "202212011602" } }"""
        val p = V720Packet.decode(header(raw.length, 0, fwd = ByteArray(8)) + raw.encodeToByteArray())
        val info = V720BaseInfo.parse(p.json()!!["content"]!!.jsonObject)
        assertEquals(V720BaseInfo(irLed = false, battery = 88, mirrorFlip = 0, version = "202212011602", wifiName = "NAXCLOW", sdCard = true), info)
    }

    @Test
    fun streamDecoderSplitsArbitraryChunks() {
        val packets = listOf(V720Messages.liveMotion(), V720Messages.startLive("X"), V720Packet(V720.CMD_G711, ByteArray(800) { 0x55 }))
        val stream = packets.fold(ByteArray(0)) { a, p -> a + p.encode() }
        for (size in listOf(1, 7, 19, 20, 21, 333, stream.size)) {
            val dec = V720StreamDecoder()
            val out = stream.toList().chunked(size).flatMap { dec.feed(it.toByteArray()) }
            assertEquals(listOf(115, 0, 4), out.map { it.cmd }, "chunk $size")
            assertEquals(800, out[2].payload.size)
        }
    }

    @Test
    fun reassemblesApModeFrames() {
        // Capture tail: `… ff d9 00 d3 48 00 00` → frame size 0x48d3 = 18643 = 18 × 1004 + 571.
        val tail = hex("ffd900d3480000")
        assertEquals(18643L, (tail[3].toLong() and 0xFF) or ((tail[4].toLong() and 0xFF) shl 8))
        val a = V720FrameAssembler()
        val jpeg = fakeJpeg(18643)
        val frags = apFragments(jpeg)
        assertEquals(19, frags.size); assertEquals(576, frags.last().payload.size) // same shape as the capture
        val out = frags.mapNotNull { a.accept(it) }
        assertEquals(1, out.size); assertContentEquals(jpeg, out[0])
        // A lost middle packet drops that frame; the next one is fine.
        val second = fakeJpeg(3000, 7)
        val lossy = apFragments(fakeJpeg(3000, 3)).filterIndexed { i, _ -> i != 1 }
        assertTrue((lossy + apFragments(second)).mapNotNull { a.accept(it) }.let { it.size == 1 && it[0].contentEquals(second) })
        // Audio packets interleaved are ignored by the assembler.
        assertNull(a.accept(V720Packet(V720.CMD_G711, ByteArray(800))))
    }

    @Test
    fun emitsTrailerlessApFrameEndingInEoi() {
        // Final chunk lacks the 5-byte size trailer but the frame ends in FFD9: emitted anyway (a9_live.py behaviour).
        val a = V720FrameAssembler()
        val jpeg = fakeJpeg(2500)
        val frags = jpeg.toList().chunked(1004).mapIndexed { i, c -> V720Packet(V720.CMD_JPEG, c.toByteArray(), pkgId = i.toLong(), forwardId = V720.NULL_FORWARD_ID) }
        val out = frags.mapNotNull { a.accept(it) }
        assertEquals(1, out.size); assertContentEquals(jpeg, out[0])
        // Trailer present but size off (FFD9 at len-7, declared size fits the data): cut at the FFD9, trailer dropped.
        val withBadTrailer = V720Packet(V720.CMD_JPEG, jpeg + byteArrayOf(0, 2, 0, 0, 0), forwardId = V720.NULL_FORWARD_ID)
        assertContentEquals(jpeg, assertNotNull(a.accept(withBadTrailer)))
        // Trailing trailer packet after an early-emitted frame is ignored, not glued onto the next frame.
        assertNull(a.accept(V720Packet(V720.CMD_JPEG, byteArrayOf(0, 2, 0, 0, 0), forwardId = V720.NULL_FORWARD_ID)))
    }

    @Test
    fun reassemblesStaModeFlags() {
        val a = V720FrameAssembler()
        val jpeg = fakeJpeg(2500)
        val trailer = byteArrayOf(0, jpeg.size.toByte(), (jpeg.size shr 8).toByte(), 0, 0)
        assertNull(a.accept(V720Packet(V720.CMD_JPEG, jpeg.copyOfRange(0, 1000), V720.FLAG_HEAD)))
        assertNull(a.accept(V720Packet(V720.CMD_JPEG, jpeg.copyOfRange(1000, 2000), V720.FLAG_BODY)))
        assertContentEquals(jpeg, a.accept(V720Packet(V720.CMD_JPEG, jpeg.copyOfRange(2000, 2500) + trailer, V720.FLAG_END)))
        // Orphan END (HEAD missed) is dropped.
        assertNull(a.accept(V720Packet(V720.CMD_JPEG, jpeg.copyOfRange(2000, 2500) + trailer, V720.FLAG_END)))
        assertContentEquals(jpeg, a.accept(V720Packet(V720.CMD_JPEG, jpeg, V720.FLAG_FINISH)))
        assertEquals(795, v720AudioPayload(V720Packet(V720.CMD_G711, ByteArray(800), V720.FLAG_FINISH))!!.size)
        assertEquals(800, v720AudioPayload(V720Packet(V720.CMD_G711, ByteArray(800)))!!.size)
    }

    @Test
    fun decodesALaw() {
        // ITU-T G.711 reference values.
        assertEquals(8, ALaw.decodeSample(0xD5)); assertEquals(-8, ALaw.decodeSample(0x55))
        assertEquals(32256, ALaw.decodeSample(0xAA)); assertEquals(-32256, ALaw.decodeSample(0x2A))
        assertEquals(5504, ALaw.decodeSample(0x80))
        assertContentEquals(shortArrayOf(8, -8, 32256), ALaw.decode(byteArrayOf(0xD5.toByte(), 0x55, 0xAA.toByte())))
    }

    @Test
    fun normalisesPastedCameraIds() {
        assertEquals("22000A000001", normalizeV720DeviceId("Nax_ 22000a000001"))
        assertEquals("22000A000001", normalizeV720DeviceId("  22000A000001 "))
        assertEquals("", normalizeV720DeviceId(""))
    }

    /** Full session against an in-memory fake camera: handshake order, demand-driven live, frames, audio, IR. */
    @Test
    fun integrationRunsSessionAgainstFakeCamera() = runTest {
        val toCam = Channel<V720Packet>(Channel.UNLIMITED)
        val camScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val dial: suspend (String, Int) -> TcpConnection = { _, _ ->
            val up = ByteChannel(); val down = ByteChannel()
            camScope.launch { fakeCamera(up, down, toCam) }
            object : TcpConnection {
                override val input: ByteReadChannel = down
                override val output: ByteWriteChannel = up
                override fun close() { up.close(); down.close() }
            }
        }
        val cfg = IntegrationConfig("v1", IntegrationKind.V720, "Cam", "192.168.169.1", 6123)
        val integration = V720Integration(cfg, DebugLogger(), dial)
        val hub = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            withContext(Dispatchers.Default) {
                withTimeout(10_000) {
                    integration.start(hub)
                    integration.health.first { it == IntegrationHealth.Online }
                    val d = integration.devices.first { it.firstOrNull()?.firmwareVersion != null }.single()
                    assertEquals(CameraStreamKind.V720, d.streamKind)
                    assertEquals("202212011602", d.firmwareVersion)
                    assertEquals(88, d.batteryPercent)
                    assertTrue(d.streamUrl!!.endsWith("/22000A000001"))
                    val sent = mutableListOf<V720Packet>()
                    repeat(4) { sent += toCam.receive() } // 114 probe, 115, 501, 502/4
                    assertEquals(listOf(114, 115, 0, 0), sent.map { it.cmd })
                    assertEquals(501, sent[2].json()!!["code"]!!.jsonPrimitive.int)
                    assertEquals("22000A000001", sent[2].json()!!["target"]!!.jsonPrimitive.content)
                    // Collecting frames starts the live stream (502 / code 3).
                    val stream = assertNotNull(V720Streams.get(d.id))
                    val frame = stream.frames.first()
                    assertEquals(0xFF.toByte(), frame[0]); assertEquals(0xD8.toByte(), frame[1])
                    assertEquals(2048, frame.size)
                    val start = generateSequence { toCam.tryReceive().getOrNull() }.firstOrNull { (it.json()?.get("content") as? JsonObject)?.get("code")?.jsonPrimitive?.int == 3 }
                    assertNotNull(start, "start-live sent")
                    assertEquals(800, stream.audio.first().size)
                    integration.send(d, DeviceCommand(d.id, cameraAction = CameraAction.IR_ON)).getOrThrow()
                    var ir: V720Packet
                    do { ir = toCam.receive() } while ((ir.json()?.get("content") as? JsonObject)?.get("code")?.jsonPrimitive?.int != 202)
                    assertEquals("""{"code":502,"content":{"IrLed":1,"code":202,"devTarget":"22000A000001"}}""", ir.payload.decodeToString())
                    assertEquals(true, integration.devices.value.single().irLedOn)
                    // A battery message says nothing about IR: it must not switch the button back to "off".
                    stream.command(V720Commands.battery())
                    integration.devices.first { it.single().batteryPercent == 42 }
                    assertEquals(true, integration.devices.value.single().irLedOn)
                }
            }
        } finally {
            integration.stop()
            hub.cancel(); camScope.cancel()
        }
        assertNull(V720Streams.get("v1:camera"))
    }

    private suspend fun fakeCamera(fromApp: ByteChannel, toApp: ByteChannel, seen: Channel<V720Packet>) {
        val dec = V720StreamDecoder()
        val buf = ByteArray(4096)
        var live = false
        var n = 0
        // The app may hang up in the middle of a picture: that ends the camera, it is no error.
        suspend fun send(p: V720Packet) {
            try { toApp.writeByteArray(p.encode()); toApp.flush() } catch (e: kotlinx.io.IOException) { throw kotlinx.coroutines.CancellationException("hung up", e) }
        }
        suspend fun json(s: String) = send(V720Packet(V720.CMD_JSON, s.encodeToByteArray(), forwardId = ByteArray(8)))
        CoroutineScope(kotlin.coroutines.coroutineContext).launch {
            while (true) {
                if (live) {
                    apFragments(fakeJpeg(2048, n++)).forEach { send(it) }
                    send(V720Packet(V720.CMD_G711, ByteArray(800) { 0x55 }, forwardId = ByteArray(8)))
                }
                kotlinx.coroutines.delay(50)
            }
        }
        var ir = 0
        while (true) {
            val r = fromApp.readAvailable(buf, 0, buf.size)
            if (r < 0) break
            for (p in dec.feed(buf, r)) {
                seen.send(p)
                val j = p.json()
                when {
                    p.cmd == V720.CMD_DIRECT_MOTION -> send(V720Packet(V720.CMD_DIRECT_MOTION, """{"devId":"22000A000001","devName":"mini_camera","devModel":"A9" , "battery": 88 }""".encodeToByteArray(), forwardId = ByteArray(8)))
                    p.cmd == V720.CMD_LIVE_MOTION -> send(V720Packet(V720.CMD_LIVE_MOTION, forwardId = ByteArray(8)))
                    p.cmd == V720.CMD_HEARTBEAT -> send(V720Messages.heartbeat())
                    j?.get("code")?.jsonPrimitive?.int == 501 -> json("""{ "code":501, "target":"22000A000001","status":200}""")
                    j?.get("code")?.jsonPrimitive?.int in 400..408 -> fakeSd(j!!, ::send)
                    j?.get("code")?.jsonPrimitive?.int == 502 -> when ((j["content"] as JsonObject)["code"]!!.jsonPrimitive.int) {
                        4 -> json("""{"code":502 , "target": "22000A000001", "content": { "code": 4, "IrLed": $ir, "devPower": 88, "mirrorFlip": 0 , "version": "202212011602", "sdDevStatus": 1 } }""")
                        202 -> ir = (j["content"] as JsonObject)["IrLed"]!!.jsonPrimitive.int
                        223 -> json("""{"code":502,"target":"22000A000001","content":{"code":223,"devPower":42}}""")
                        218 -> json("""{"code":502 ,"target": "22000A000001", "content": { "code": 218 , "sdDevStatus":1}}""")
                        3 -> { live = true; send(V720Packet(10, byteArrayOf(120, 0, 16, -1, 0, 64), forwardId = ByteArray(8))) }
                        0 -> live = false
                        211 -> json("""{"code":502,"target":"22000A000001","content":{"code":211,"scanWifiBase64":"${kotlin.io.encoding.Base64.encode("HomeNet,-40\nCafe Free,-70".encodeToByteArray())}"}}""")
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- SD card (codes/payloads from live-tcp.pcapng)

    private val sdFileBytes: ByteArray = ByteArray(10_000) { (it * 7 + 3).toByte() }

    /** Mirrors the real camera's SD replies in the reference capture (replies carry forwardId = devId[0..8]). */
    private suspend fun fakeSd(j: JsonObject, send: suspend (V720Packet) -> Unit) {
        val fwd = "22000C01".encodeToByteArray()
        suspend fun reply(s: String) = send(V720Packet(V720.CMD_JSON, s.encodeToByteArray(), forwardId = fwd))
        when (j["code"]!!.jsonPrimitive.int) {
            400 -> reply("""{ "code":401 , "status": 200, "dateNum": 2,"devId": "22000A000001","forwardId": "22000A000001","dates":[20230201,20230202] } """)
            402 -> {
                val date = j["date"]!!.jsonPrimitive.int
                val xml = if (date == 20230202) CAPTURE_XML else """<?xml version="1.0" encoding="utf-8"?>
<video>
    <catalogue date="20230201" hNumb="1">
        <option hours="9" minBin="1"/>
    </catalogue>
</video>"""
                reply("""{"code": 403,"status": 200, "date": $date , "fileSize": ${xml.length} , "devId": "22000A000001","forwardId": "22000A000001" } """)
                send(V720Packet(V720.CMD_XML, xml.encodeToByteArray(), forwardId = fwd))
            }
            404 -> reply("""{"code": 405,"status": 200, "date": ${j["date"]} ,"hours": ${j["hours"]} ,"minute": ${j["minute"]}, "devId": "22000A000001","forwardId": "22000A000001", "fileSize": ${sdFileBytes.size} ,"fileName": "202302021421" } """)
            406 -> {
                reply("""{"code": 407, "status": 200}""")
                var pkg = 1L
                for (o in sdFileBytes.indices step 4096) {
                    send(V720Packet(V720.CMD_AVI, sdFileBytes.copyOfRange(o, minOf(o + 4096, sdFileBytes.size)), msgFlag = 240, dealFlag = 155, forwardId = fwd, pkgId = pkg++))
                }
            }
            408 -> reply("""{"code": 409, "fileName": "202302021421", "devId": "22000A000001","forwardId": "22000A000001"}""")
        }
    }

    @Test
    fun encodesSdRequestsAsTheVendorApp() {
        fun json(p: V720Packet) = p.payload.decodeToString()
        val f = V720SdFile(20230202, 14, 21)
        assertEquals("""{"code":400,"target":"22000022A2AA"}""", json(V720Messages.sdDateList("22000022A2AA")))
        assertEquals("""{"code":402,"date":20230202,"target":"22000022A2AA"}""", json(V720Messages.sdConfig("22000022A2AA", 20230202)))
        assertEquals("""{"code":404,"date":20230202,"hours":14,"minute":21,"target":"22000022A2AA"}""", json(V720Messages.sdMediaInfo("22000022A2AA", f)))
        assertEquals("""{"code":406,"date":20230202,"hours":14,"minute":21,"target":"22000022A2AA"}""", json(V720Messages.sdStartStream("22000022A2AA", f)))
        assertEquals("""{"code":408,"target":"22000022A2AA"}""", json(V720Messages.sdStopStream("22000022A2AA")))
        assertEquals("""{"code":502,"content":{"code":218,"devTarget":"22000022A2AA"}}""", json(V720Messages.sdStatus("22000022A2AA")))
        assertEquals("/20230202/14/21.avi", f.path)
        assertEquals("202302021421", f.name)
    }

    @Test
    fun parsesSdRepliesFromCapture() {
        val dates = V720Json.parseToJsonElement("""{ "code":401 , "status": 200, "dateNum": 5,"devId": "22000022A2AA","forwardId": "22000022A2AA","dates":[20230123,20230124,20230131,20230201,20230202] } """).jsonObject
        assertEquals(listOf(20230202, 20230201, 20230131, 20230124, 20230123), V720Sd.parseDates(dates))

        val files = V720Sd.parseCatalogue(CAPTURE_XML)
        // hour 14: minBin 4194302 = bits 1..21; hour 13: 1152921496016912381; hour 12: 1152918206071963648.
        val h14 = files.filter { it.hour == 14 }.map { it.minute }
        assertEquals((21 downTo 1).toList(), h14)
        assertEquals(files.first(), V720SdFile(20230202, 14, 21))
        val h13 = files.filter { it.hour == 13 }.map { it.minute }.sorted()
        assertEquals((0 until 60).filter { (1152921496016912381uL shr it) and 1uL == 1uL }, h13)
        val h12 = files.filter { it.hour == 12 }.map { it.minute }.sorted()
        assertEquals((0 until 64).filter { (1152918206071963648uL shr it) and 1uL == 1uL }, h12)
        assertTrue(h12.isNotEmpty() && h12.all { it < 60 })
        // Single <option> (Python's "hNumb == 1 → dict" case), empty catalogue, attributes in any order.
        assertEquals(listOf(V720SdFile(20230201, 9, 3), V720SdFile(20230201, 9, 0)),
            V720Sd.parseCatalogue("""<video><catalogue hNumb="1" date="20230201"><option minBin="9" hours="9" /></catalogue></video>"""))
        assertEquals(emptyList(), V720Sd.parseCatalogue("""<video><catalogue date="20230201" hNumb="0"></catalogue></video>"""))

        val info = V720Json.parseToJsonElement("""{"code": 405,"status": 200, "date": 20230202 ,"hours": 14 ,"minute": 21, "devId": "22000022A2AA","forwardId": "22000022A2AA", "fileSize": 11521908 ,"fileName": "202302021421" } """).jsonObject
        assertEquals(11521908L, V720Sd.parseFileSize(info))
        assertNull(V720Sd.parseFileSize(V720Json.parseToJsonElement("""{"code":405,"status":200,"fileSize":-1}""").jsonObject))
        assertEquals(true, V720BaseInfo.parse(V720Json.parseToJsonElement("""{"code":4,"sdDevStatus":1,"sdCardReco":1}""").jsonObject).sdRecording)
    }

    private suspend fun withFakeCamera(block: suspend (V720Integration, Channel<V720Packet>, com.camhub.app.model.SmartDevice) -> Unit) {
        val toCam = Channel<V720Packet>(Channel.UNLIMITED)
        val camScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val dial: suspend (String, Int) -> TcpConnection = { _, _ ->
            val up = ByteChannel(); val down = ByteChannel()
            camScope.launch { fakeCamera(up, down, toCam) }
            object : TcpConnection {
                override val input: ByteReadChannel = down
                override val output: ByteWriteChannel = up
                override fun close() { up.close(); down.close() }
            }
        }
        val integration = V720Integration(IntegrationConfig("v2", IntegrationKind.V720, "Cam", "192.168.169.1", 6123), DebugLogger(), dial)
        val hub = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            withContext(Dispatchers.Default) {
                withTimeout(20_000) {
                    integration.start(hub)
                    integration.health.first { it == IntegrationHealth.Online }
                    val d = integration.devices.first { it.firstOrNull()?.firmwareVersion != null }.single()
                    block(integration, toCam, d)
                }
            }
        } finally {
            integration.stop()
            hub.cancel(); camScope.cancel()
        }
    }

    private fun Channel<V720Packet>.liveCodes(): List<Int> = generateSequence { tryReceive().getOrNull() }
        .mapNotNull { p -> (p.json()?.get("content") as? JsonObject)?.get("code")?.jsonPrimitive?.int?.takeIf { it == 0 || it == 3 } }.toList()

    /**
     * The fullscreen regression: the inline viewer stops collecting and the fullscreen one starts right after. The second
     * subscriber must get a picture at once (replayed frame) and the camera must NOT see `stop` + `start` back to back.
     */
    @Test
    fun handsOverStreamToSecondViewerWithoutStoppingCamera() = runTest {
        withFakeCamera { integration, toCam, _ ->
            val inline = CoroutineScope(Dispatchers.Default).launch { integration.frames.collect { } }
            integration.frames.first() // streaming
            kotlinx.coroutines.delay(200)
            assertEquals(listOf(3), toCam.liveCodes())
            inline.cancel() // dialog opens: inline view leaves composition…
            kotlinx.coroutines.delay(100) // …and the dialog's view subscribes a frame later
            val first = withTimeout(500) { integration.frames.first() } // replayed: no waiting for the camera
            assertEquals(2048, first.size)
            val fullscreen = CoroutineScope(Dispatchers.Default).launch { integration.frames.collect { } }
            val fresh = withTimeout(3_000) { integration.frames.drop(1).first() }
            assertTrue(fresh.size == 2048)
            assertTrue(0 !in toCam.liveCodes(), "no stop-live during the hand-over")
            fullscreen.cancel()
            kotlinx.coroutines.delay(2_500) // grace period over: camera stops
            assertEquals(listOf(0), toCam.liveCodes())
            assertNull(integration.frames.replayCache.firstOrNull(), "no stale frame for the next viewer")
        }
    }

    @Test
    fun listsAndDownloadsSdFiles() = runTest {
        withFakeCamera { integration, toCam, _ ->
            assertEquals(true, integration.sdState.value.present)
            val viewer = CoroutineScope(Dispatchers.Default).launch { integration.frames.collect { } }
            integration.frames.first()
            val files = integration.listSdFiles()
            assertEquals(V720SdFile(20230202, 14, 21), files.first())
            assertEquals(V720SdFile(20230201, 9, 0), files.last())
            assertEquals(1 + files.count { it.date == 20230202 }, files.size)
            val transfers = integration.downloadSdFile(V720SdFile(20230202, 14, 21)).toList()
            val done = transfers.last() as V720SdTransfer.Done
            assertContentEquals(sdFileBytes, done.readBytes().also { done.temp.delete() })
            assertEquals(sdFileBytes.size.toLong(), done.file.size)
            assertTrue(transfers.first() is V720SdTransfer.Progress)
            val sent = generateSequence { toCam.tryReceive().getOrNull() }.mapNotNull { it.json() }.toList()
            val codes = sent.map { j -> j["code"]!!.jsonPrimitive.int.let { c -> if (c == 502) 5020 + (j["content"] as JsonObject)["code"]!!.jsonPrimitive.int else c } }
            // live started, paused for the SD session (stop before 400), SD requests in vendor-app order, stop after 406.
            val sd = codes.filter { it in 400..408 }
            assertEquals(listOf(400, 402, 402, 404, 406, 408), sd)
            assertTrue(codes.indexOf(5020) in 0 until codes.indexOf(400), "live stopped before SD access: $codes")
            assertFalse(integration.sdState.value.busy)
            // Live view resumes afterwards.
            if (5023 !in codes.drop(codes.indexOf(408))) withTimeout(5_000) { while (3 !in toCam.liveCodes()) kotlinx.coroutines.delay(100) }
            viewer.cancel()
        }
    }

    // ---------------------------------------------------------------- talk-back, A-law encoder, feature commands

    @Test
    fun alawEncoderRoundTripsAndMatchesG711Vectors() {
        for (a in 0..255) assertEquals(a, ALaw.encodeSample(ALaw.decodeSample(a)), "code $a")
        assertEquals(0xD5, ALaw.encodeSample(0)); assertEquals(0x55, ALaw.encodeSample(-1))
        assertEquals(0xAA, ALaw.encodeSample(32767)); assertEquals(0x2A, ALaw.encodeSample(-32768))
        // Companding error stays within one quantisation step of the segment (≤ 1/16 of the magnitude, floor 16).
        for (p in -32768..32767 step 7) {
            val back = ALaw.decodeSample(ALaw.encodeSample(p))
            assertTrue(kotlin.math.abs(back - p) <= maxOf(16, kotlin.math.abs(p) / 16), "pcm $p -> $back")
        }
        val pcm = ShortArray(640) { (it * 50 - 16000).toShort() }
        assertContentEquals(ALaw.encode(pcm), ALaw.encodePcm16le(ByteArray(1280) { i -> if (i % 2 == 0) pcm[i / 2].toByte() else (pcm[i / 2].toInt() shr 8).toByte() }))
        assertEquals(pcm.size, ALaw.encode(pcm).size)
    }

    @Test
    fun talkFrameHasTheDocumentedHeader() {
        val a = ByteArray(640) { (it % 251).toByte() }
        // 640 = 0x280 payload, cmd 4, msgFlag 0, dealFlag 0, forwardId ASCII "00000000", pkgId 0 (docs/protocols/v720-talkback.md).
        assertContentEquals(hex("80020000 0400 00 00 3030303030303030 00000000") + a, V720Messages.talkFrame(a).encode())
        assertFailsWith<IllegalArgumentException> { V720Messages.talkFrame(ByteArray(100)) }
    }

    @Test
    fun encodesFeatureCommandsByteExact() {
        val id = "22000A000001"
        fun json(c: com.camhub.app.integration.camera.v720.V720Command) = V720Messages.command(id, c).payload.decodeToString()
        assertEquals("""{"code":502,"content":{"code":212,"devTarget":"$id","motorState":3}}""", json(V720Commands.ptz(V720Commands.PTZ_UP)))
        assertEquals("""{"code":502,"content":{"code":212,"devTarget":"$id","motorState":0}}""", json(V720Commands.ptz(V720Commands.PTZ_STOP)))
        assertEquals("""{"code":502,"content":{"code":201,"devTarget":"$id","speedGrade":2}}""", json(V720Commands.quality(2)))
        assertEquals("""{"code":502,"content":{"code":210,"devTarget":"$id","instLed":0}}""", json(V720Commands.statusLed(false)))
        assertEquals("""{"code":502,"content":{"code":220,"devTarget":"$id","ledEI":1}}""", json(V720Commands.fillLight(true)))
        assertEquals("""{"code":502,"content":{"code":205,"devTarget":"$id","moveAlert":1}}""", json(V720Commands.motionDetection(true)))
        assertEquals("""{"code":502,"content":{"code":206,"devTarget":"$id","moveGrade":3}}""", json(V720Commands.motionSensitivity(3)))
        assertEquals("""{"code":502,"content":{"code":203,"devTarget":"$id","sdMoveMode":4}}""", json(V720Commands.sdRecordMode(4)))
        assertEquals("""{"code":502,"content":{"code":207,"devTarget":"$id"}}""", json(V720Commands.sdFormat()))
        assertEquals("""{"code":502,"content":{"code":224,"devTarget":"$id"}}""", json(V720Commands.powerOff()))
        assertEquals("""{"code":502,"content":{"code":223,"devTarget":"$id"}}""", json(V720Commands.battery()))
        assertEquals("""{"code":502,"content":{"code":211,"devTarget":"$id"}}""", json(V720Commands.wifiScan()))
        assertEquals("""{"code":502,"content":{"code":204,"devTarget":"$id","p":"pw d1234","s":"Home"}}""", json(V720Commands.setWifi("Home", "pw d1234")))
        assertEquals("""{"code":502,"content":{"code":221,"devTarget":"$id","setApPwd":"12345678"}}""", json(V720Commands.setApPassword("12345678")))
        assertEquals("""{"code":502,"content":{"code":208,"devTarget":"$id"}}""", json(V720Commands.switchToAp()))
        assertEquals("""{"code":502,"content":{"camId":1,"code":222,"devTarget":"$id"}}""", json(V720Commands.selectCamera(1)))
        assertEquals("""{"code":502,"content":{"code":251,"devTarget":"$id","setSpkVol":70}}""", json(V720Commands.speakerVolume(70)))
        assertTrue(V720Commands.speakerVolume(70).experimental && V720Commands.pirAlert(true).experimental && !V720Commands.ptz(1).experimental)
        assertEquals("""{"code":502,"content":{"code":213,"devTarget":"$id","pirAlert":1}}""", json(V720Commands.pirAlert(true)))
        assertEquals("""{"code":502,"content":{"code":245,"devTarget":"$id","setTimeZone":"Asia/Riyadh"}}""", json(V720Commands.timeZone("Asia/Riyadh")))
        // Live modes: 1 audio only, 2 video only, 3 both.
        assertEquals("""{"code":502,"content":{"code":1,"devTarget":"$id"}}""", V720Messages.startLive(id, V720LiveMode.AUDIO_ONLY).payload.decodeToString())
        assertEquals("""{"code":502,"content":{"code":2,"devTarget":"$id"}}""", V720Messages.startLive(id, V720LiveMode.VIDEO_ONLY).payload.decodeToString())
        assertEquals("""{"code":502,"content":{"code":3,"devTarget":"$id"}}""", V720Messages.startLive(id).payload.decodeToString())
        assertContentEquals(header(json(V720Commands.ptz(1)).length, 0) + json(V720Commands.ptz(1)).encodeToByteArray(), V720Messages.command(id, V720Commands.ptz(1)).encode())
    }

    @Test
    fun validatesWifiAndHotspotCredentials() {
        val id = "22000A000001"
        fun json(c: com.camhub.app.integration.camera.v720.V720Command) = V720Messages.command(id, c).payload.decodeToString()
        // Open network: empty password is allowed.
        assertEquals("""{"code":502,"content":{"code":204,"devTarget":"$id","p":"","s":"Cafe"}}""", json(V720Commands.setWifi("Cafe", "")))
        // SSID: 1..32 UTF-8 bytes (an Arabic letter is 2 bytes).
        assertTrue(V720Commands.isValidSsid("a".repeat(32)))
        assertFalse(V720Commands.isValidSsid("a".repeat(33)))
        assertFalse(V720Commands.isValidSsid(""))
        assertTrue(V720Commands.isValidSsid("ب".repeat(16)))
        assertFalse(V720Commands.isValidSsid("ب".repeat(17)))
        assertFailsWith<IllegalArgumentException> { V720Commands.setWifi("", "12345678") }
        assertFailsWith<IllegalArgumentException> { V720Commands.setWifi("a".repeat(33), "12345678") }
        // Password: empty or 8..36.
        V720Commands.setWifi("Home", "12345678"); V720Commands.setWifi("Home", "x".repeat(36))
        assertFailsWith<IllegalArgumentException> { V720Commands.setWifi("Home", "1234567") }
        assertFailsWith<IllegalArgumentException> { V720Commands.setWifi("Home", "x".repeat(37)) }
        assertTrue(V720Commands.isValidWifiPassword("") && !V720Commands.isValidWifiPassword("short"))
        // Hotspot password: 8..36, never empty.
        V720Commands.setApPassword("x".repeat(36))
        assertFailsWith<IllegalArgumentException> { V720Commands.setApPassword("") }
        assertFailsWith<IllegalArgumentException> { V720Commands.setApPassword("1234567") }
        assertFailsWith<IllegalArgumentException> { V720Commands.setApPassword("x".repeat(37)) }
        // SD format goes through the 502 wrapper (vendor AP builder -> sendApCommand) and ends the session.
        assertTrue(V720Commands.sdFormat().ends)
        assertEquals("""{"code":502,"content":{"code":207,"devTarget":"$id"}}""", json(V720Commands.sdFormat()))
    }

    @Test
    fun parsesStateWifiScanAndGsensor() {
        val content = V720Json.parseToJsonElement("""{"code":4,"IrLed":0,"moveAlert":1,"moveGrade":2,"motorStatus":1,"instLed":1,"ledEI":0,"speedGrade":2,"version":"x"}""").jsonObject
        val st = V720CameraState(V720CameraState.fieldsOf(content))
        assertEquals(true, st.flag("moveAlert")); assertEquals(2, st.int("moveGrade")); assertEquals(false, st.flag("ledEI")); assertTrue(st.hasPtz)
        assertFalse(st.isDual); assertNull(st.int("version")); assertFalse("code" in st.fields)
        assertEquals(false, st.with(mapOf("moveAlert" to "0")).flag("moveAlert"))
        assertFalse(V720CameraState(mapOf("motorStatus" to "0")).hasPtz)

        fun b64(s: String) = kotlin.io.encoding.Base64.encode(s.encodeToByteArray())
        fun scan(s: String) = V720Wifi.parseScan(V720Json.parseToJsonElement("""{"code":211,"scanWifiBase64":"${b64(s)}"}""").jsonObject)
        assertEquals(listOf(V720WifiNetwork("Home", -40), V720WifiNetwork("Cafe", -70), V720WifiNetwork("Open")), scan("Cafe,-70\r\nHome,-40\nOpen\n\nHome,-90"))
        assertEquals(listOf(V720WifiNetwork("A", -30), V720WifiNetwork("B")), scan("""[{"ssid":"B"},{"ssid":"A","rssi":-30}]"""))
        assertEquals(listOf(V720WifiNetwork("X")), scan("""["X"]"""))
        assertEquals(emptyList(), V720Wifi.parseScan(V720Json.parseToJsonElement("""{"code":211}""").jsonObject))

        assertEquals(V720Accel(120, -240, 16384), V720Accel.parse(byteArrayOf(120, 0, 16, -1, 0, 64)))
        assertNull(V720Accel.parse(ByteArray(3)))
    }

    @Test
    fun sendsTalkFramesCommandsAndScansWifiAgainstFakeCamera() = runTest {
        withFakeCamera { integration, toCam, _ ->
            val id = "22000A000001"
            // Talk-back: the frame the app sends is exactly the documented bytes.
            val a = ByteArray(640) { (it * 3).toByte() }
            integration.sendTalkFrame(a)
            var talk: V720Packet
            do { talk = toCam.receive() } while (talk.cmd != V720.CMD_G711)
            assertContentEquals(hex("80020000 0400 00 00 3030303030303030 00000000") + a, talk.encode())
            // Settings: applied at once to `info`, sent as 502, followed by a base-info refresh.
            assertEquals(null, integration.info.value.flag("moveAlert"))
            integration.command(V720Commands.motionDetection(true))
            assertEquals(true, integration.info.value.flag("moveAlert"))
            var mv: V720Packet
            do { mv = toCam.receive() } while ((mv.json()?.get("content") as? JsonObject)?.get("code")?.jsonPrimitive?.int != 205)
            assertEquals("""{"code":502,"content":{"code":205,"devTarget":"$id","moveAlert":1}}""", mv.payload.decodeToString())
            assertEquals(4, (toCam.receive().json()!!["content"] as JsonObject)["code"]!!.jsonPrimitive.int)
            // Wi-Fi scan reply (scanWifiBase64) is decoded.
            assertEquals(listOf(V720WifiNetwork("HomeNet", -40), V720WifiNetwork("Cafe Free", -70)), integration.scanWifi())
            // Live mode change re-sends start live with the new code; G-sensor frames land in `accel`.
            val viewer = CoroutineScope(Dispatchers.Default).launch { integration.frames.collect { } }
            integration.frames.first()
            integration.setLiveMode(V720LiveMode.VIDEO_ONLY)
            var lm: V720Packet
            do { lm = toCam.receive() } while ((lm.json()?.get("content") as? JsonObject)?.get("code")?.jsonPrimitive?.int != 2)
            assertEquals(V720Accel(120, -240, 16384), withTimeout(3_000) { integration.accel.first { it != null } })
            viewer.cancel()
        }
    }
}

/** Catalogue XML exactly as the real camera sent it in live-tcp.pcapng (cmd 8, after a 403 reply). */
private val CAPTURE_XML = """<?xml version="1.0" encoding="utf-8"?>
<video>
    <catalogue date="20230202" hNumb="3">
        <option hours="12" minBin="1152918206071963648"/>
        <option hours="13" minBin="1152921496016912381"/>
        <option hours="14" minBin="4194302"/>
    </catalogue>
</video>"""
