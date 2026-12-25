package com.camhub.app.integration.camera

import com.camhub.app.integration.camera.v720.ALaw
import com.camhub.app.integration.int
import com.camhub.app.integration.str
import com.camhub.app.integration.net.TcpConnection
import com.camhub.app.platform.currentTimeMillis
import io.ktor.utils.io.readByteArray
import io.ktor.utils.io.writeByteArray
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * DVRIP / "Sofia": the protocol of Xiongmai cameras and recorders (apps XMEye, iCSee), TCP 34567.
 * JSON commands behind a 20-byte header; H.264 / H.265 video and G.711 sound on the same connection.
 */
internal object Dvrip {
    const val PORT = 34567
    const val LOGIN = 1000
    const val KEEP_ALIVE = 1006
    const val NAMES = 1048
    const val PTZ = 1400
    const val ALARMS = 1500
    const val ALARM = 1504
    const val START = 1410
    const val CLAIM = 1413

    private const val LETTERS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
    fun passwordHash(password: String): String = md5(password.encodeToByteArray()).let { h -> (0 until 8).map { LETTERS[(h.u8(2 * it) + h.u8(2 * it + 1)) % 62] }.joinToString("") }
}

/** Header fields that matter, and what follows. */
internal class DvripMessage(val session: Int, val command: Int, val body: ByteArray)

/** Cuts the media stream into video units and sounds. */
internal class DvripMedia {
    sealed interface Part
    class Video(val unit: ByteArray, val width: Int, val height: Int) : Part
    class Sound(val samples: ShortArray) : Part

    private var data = ByteArray(0)
    private var width = 1280
    private var height = 720

    fun feed(chunk: ByteArray): List<Part> {
        data += chunk
        val out = mutableListOf<Part>()
        var at = 0
        while (data.size - at >= 8) {
            val type = if (data.u8(at) == 0 && data.u8(at + 1) == 0 && data.u8(at + 2) == 1) data.u8(at + 3) else -1
            val (header, size) = when (type) {
                0xFC, 0xFE -> 16 to if (data.size - at >= 16) data.le32(at + 12) else break
                0xFD -> 8 to data.le32(at + 4)
                0xFA, 0xF9 -> 8 to data.le16(at + 6)
                else -> { at++; continue }
            }
            if (size !in 0..MAX) { at++; continue }
            if (data.size - at < header + size) break
            val from = at + header
            when (type) {
                0xFC, 0xFE -> { width = (data.u8(at + 6) * 8).takeIf { it > 0 } ?: width; height = (data.u8(at + 7) * 8).takeIf { it > 0 } ?: height; out += Video(data.copyOfRange(from, from + size), width, height) }
                0xFD -> out += Video(data.copyOfRange(from, from + size), width, height)
                // Only 8 kHz G.711, like everywhere in the app.
                0xFA -> if (data.u8(at + 5) == 2) when (data.u8(at + 4)) {
                    10 -> out += Sound(ShortArray(size) { decodeULaw(data[from + it].toInt()) })
                    14 -> out += Sound(ShortArray(size) { ALaw.decodeSample(data[from + it].toInt()).toShort() })
                }
            }
            at = from + size
        }
        data = data.copyOfRange(at, data.size)
        return out
    }

    private companion object { const val MAX = 8 * 1024 * 1024 }
}

internal class DvripLink(private val conn: TcpConnection) {
    private var session = 0
    private var number = 0
    private val writing = Mutex()

    private suspend fun send(command: Int, json: JsonObject) = writing.withLock {
        val body = json.toString().encodeToByteArray() + byteArrayOf(0x0A, 0)
        conn.output.writeByteArray(hexBytes("FF000000") + le32Bytes(session) + le32Bytes(number++) + ByteArray(2) + le16Bytes(command) + le32Bytes(body.size) + body)
        conn.output.flush()
    }

    suspend fun read(): DvripMessage {
        val h = conn.input.readByteArray(20)
        val size = h.le32(16)
        if (h.u8(0) != 0xFF || size !in 0..MAX_BODY) throw CameraHttpException("Unexpected answer")
        return DvripMessage(h.le32(4), h.le16(14), conn.input.readByteArray(size))
    }

    private suspend fun readJson(): Pair<DvripMessage, JsonObject?> = read().let { m -> m to (runCatching { Json.parseToJsonElement(m.body.decodeToString().trimEnd('\n', '\u0000')) }.getOrNull() as? JsonObject) }

    suspend fun login(user: String, password: String) {
        send(Dvrip.LOGIN, buildJsonObject {
            put("EncryptType", "MD5"); put("LoginType", "DVRIP-Web"); put("PassWord", Dvrip.passwordHash(password)); put("UserName", user.ifEmpty { "admin" })
        })
        val (m, reply) = withTimeoutOrNull(5_000) { readJson() } ?: throw CameraHttpException("The camera didn't answer the login")
        if (reply.int("Ret") !in OK) throw LoginRefusedException()
        session = m.session
        channels = reply.int("ChannelNum") ?: 1
    }

    /** How many cameras the recorder has room for; 1 = a camera. */
    var channels = 1
        private set

    suspend fun channelNames(): List<String> {
        send(Dvrip.NAMES, buildJsonObject { put("Name", "ChannelTitle"); put("SessionID", sessionId) })
        val (_, reply) = withTimeoutOrNull(3_000) { readJson() } ?: return emptyList()
        return (reply?.get("ChannelTitle") as? JsonArray)?.map { (it as? JsonPrimitive)?.contentOrNull.orEmpty() }.orEmpty()
    }

    private val sessionId get() = "0x" + session.toUInt().toString(16).uppercase().padStart(8, '0')

    private suspend fun ask(command: Int, name: String, fill: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = send(command, buildJsonObject {
        put("Name", name); put("SessionID", sessionId); putJsonObject(name, fill)
    })

    suspend fun startVideo(small: Boolean, channel: Int = 0) {
        fun kotlinx.serialization.json.JsonObjectBuilder.monitor(action: String) {
            put("Action", action)
            putJsonObject("Parameter") { put("Channel", channel); put("CombinMode", "NONE"); put("StreamType", if (small) "Extra1" else "Main"); put("TransMode", "TCP") }
        }
        ask(Dvrip.CLAIM, "OPMonitor") { monitor("Claim") }
        val (_, reply) = withTimeoutOrNull(5_000) { readJson() } ?: throw CameraHttpException("The camera didn't start the video")
        reply.int("Ret")?.let { if (it !in OK) throw CameraHttpException("The camera refused the video ($it)") }
        ask(Dvrip.START, "OPMonitor") { monitor("Start") }
    }

    suspend fun keepAlive() = send(Dvrip.KEEP_ALIVE, JsonObject(mapOf("Name" to JsonPrimitive("KeepAlive"), "SessionID" to JsonPrimitive(sessionId))))

    /** Channels are counted from 0. */
    suspend fun listen(said: (Int, CameraAlarm) -> Unit): Unit = coroutineScope {
        send(Dvrip.ALARMS, buildJsonObject { put("Name", ""); put("SessionID", sessionId) })
        val alive = launch { while (true) { delay(15_000); keepAlive() } }
        try {
            while (true) {
                val (m, json) = withTimeoutOrNull(60_000) { readJson() } ?: throw CameraHttpException("Camera not answering")
                if (m.command == Dvrip.ALARM) dvripAlarm(json)?.let { said(it, CameraAlarm.MOTION) }
            }
        } finally {
            alive.cancel()
        }
    }

    /** [command] like `DirectionUp`; the same one again with [start] = false ends it. */
    suspend fun turn(command: String, start: Boolean, channel: Int = 0) {
        ask(Dvrip.PTZ, "OPPTZControl") {
            put("Command", command)
            putJsonObject("Parameter") {
                putJsonObject("AUX") { put("Number", 0); put("Status", "On") }
                put("Channel", channel); put("MenuOpts", "Enter"); put("Pattern", "Start"); put("Preset", if (start) 65535 else -1); put("Step", 5); put("Tour", 0)
            }
        }
        withTimeoutOrNull(2_000) { read() }
    }

    private companion object {
        val OK = setOf(100, 515)
        const val MAX_BODY = 4 * 1024 * 1024
    }
}

/** The camera where something begins to move. */
internal fun dvripAlarm(json: JsonObject?): Int? = (json?.get("AlarmInfo") as? JsonObject)?.let { a ->
    a.int("Channel")?.takeIf { a.str("Status") == "Start" && a.str("Event")?.let { e -> "Motion" in e || "Human" in e } == true }
}

internal suspend fun <T> withDvrip(url: String, block: suspend (DvripLink) -> T): T {
    val a = CameraAddress(url, Dvrip.PORT)
    return withTcp(a.host, a.port) { c -> DvripLink(c).let { it.login(a.user, a.password); block(it) } }
}

fun dvripFrames(url: String): Flow<ByteArray> = channelFlow {
    withDvrip(url) { link ->
        val media = DvripMedia()
        val pictures = VideoPictures()
        val sounds = RtspSounds.of(url)
        var last = 0L
        RtspJpegActivity.mark(url)
        try {
            watchingPictures({ last }) {
                CameraAddress(url, Dvrip.PORT).let { link.startVideo(it.small, it.channel) }
                val alive = launch { while (true) { delay(15_000); link.keepAlive() } }
                try {
                    while (true) {
                        val m = link.read()
                        // Answers to our own commands are JSON.
                        if (m.command == Dvrip.KEEP_ALIVE + 1 || m.command == Dvrip.START + 1) continue
                        media.feed(m.body).forEach { part ->
                            when (part) {
                                is DvripMedia.Sound -> sounds.tryEmit(part.samples)
                                is DvripMedia.Video -> {
                                    // Received video counts: the decoder may leave out or delay pictures.
                                    if (last != 0L) last = currentTimeMillis()
                                    pictures.feed(part.unit, part.width, part.height).forEach { last = currentTimeMillis(); RtspJpegActivity.mark(url); send(it) }
                                }
                            }
                        }
                    }
                    @Suppress("UNREACHABLE_CODE") Unit
                } finally {
                    alive.cancel()
                }
            }
        } finally {
            withContext(NonCancellable) { pictures.close() }
        }
    }
}

/** Path of an address: which camera of a recorder (from 0), and whether the smaller of its two videos. */
internal fun videoPath(channel: Int, small: Boolean) = listOfNotNull("ch$channel".takeIf { channel > 0 }, "small".takeIf { small }).joinToString("/").let { if (it.isEmpty()) "" else "/$it" }
internal val CameraAddress.small get() = path.endsWith("small")
internal val CameraAddress.channel get() = Regex("^ch(\\d+)").find(path)?.groupValues?.get(1)?.toIntOrNull() ?: 0
