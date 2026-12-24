package com.camhub.app.integration.camera

import com.camhub.app.integration.int
import com.camhub.app.integration.net.TcpConnection
import com.camhub.app.integration.str
import com.camhub.app.platform.currentTimeMillis
import io.ktor.utils.io.readByte
import io.ktor.utils.io.readByteArray
import io.ktor.utils.io.writeByteArray
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.Clock
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Cameras with a Jieli (JL) Wi-Fi chip on their own hotspot, 192.168.80.1: toy cameras, drones, endoscopes, "microscope" apps.
 * Commands go over TCP 3333 as `CTP:` messages; the pictures come as UDP to fixed ports of this phone.
 */
internal object Jieli {
    const val PORT = 3333
    /** JPEG cut in pieces with a 20-byte header. */
    const val VIDEO_PORT = 2224
    /** Whole JPEG datagrams or RTP. */
    const val ALT_VIDEO_PORT = 6666

    fun message(topic: String, vararg params: Pair<String, String>): ByteArray {
        val json = JsonObject(mapOf("op" to JsonPrimitive("PUT")) + if (params.isEmpty()) emptyMap() else mapOf("param" to JsonObject(params.associate { it.first to JsonPrimitive(it.second) })))
            .toString().encodeToByteArray()
        return "CTP:".encodeToByteArray() + le16Bytes(topic.length) + topic.encodeToByteArray() + le32Bytes(json.size) + json
    }

    /** Next message: topic and its parameters. */
    suspend fun read(c: TcpConnection): Pair<String, JsonObject> {
        val head = ByteArray(4)
        while (head.decodeToString() != "CTP:") { head.copyInto(head, 0, 1); head[3] = c.input.readByte() }
        val topic = c.input.readByteArray(c.input.readByteArray(2).le16(0)).decodeToString()
        val length = c.input.readByteArray(4).le32(0)
        if (length !in 0..65_536) throw CameraHttpException("Unexpected answer")
        val json = c.input.readByteArray(length).decodeToString().trimEnd('\u0000')
        return topic to ((runCatching { Json.parseToJsonElement(json) }.getOrNull() as? JsonObject)?.get("param") as? JsonObject ?: JsonObject(emptyMap()))
    }

    suspend fun send(c: TcpConnection, topic: String, vararg params: Pair<String, String>) {
        c.output.writeByteArray(message(topic, *params))
        c.output.flush()
    }

    /** Makes the camera speak; whatever it says proves what it is. */
    suspend fun answers(host: String, port: Int): Boolean = withTcp(host, port) { c ->
        send(c, "APP_ACCESS", "ver" to "25", "type" to "0")
        withTimeoutOrNull(2_000) { read(c) } != null
    }
}

/** Joins the pieces the camera sends to [Jieli.VIDEO_PORT]. */
internal class JieliPictures {
    private var number = -1
    private var data = ByteArray(0)
    private var got = 0

    /** One datagram may hold several pieces, and complete one picture or none. */
    fun feed(d: ByteArray): ByteArray? {
        var at = 0
        var done: ByteArray? = null
        while (at + HEADER <= d.size) {
            val type = d.u8(at) and 0x7F
            val size = d.le16(at + 2)
            val counter = d.le32(at + 4)
            val total = d.le32(at + 8)
            val offset = d.le32(at + 12)
            at += HEADER
            if (size == 0 || at + size > d.size) return done
            if (type == JPEG && total in 4..MAX && offset >= 0 && offset + size <= total) {
                // Pieces come in order; one missing spoils the picture.
                if (offset == 0) { number = counter; got = 0; if (data.size != total) data = ByteArray(total) }
                if (counter == number && offset == got && data.size == total) {
                    d.copyInto(data, offset, at, at + size)
                    got += size
                    if (got == total) { number = -1; if (isJpeg(data)) done = data.copyOf() }
                }
            }
            at += size
        }
        return done
    }

    private companion object {
        const val HEADER = 20
        const val JPEG = 2
        const val MAX = 2 * 1024 * 1024
    }
}

fun jieliFrames(url: String): Flow<ByteArray> = channelFlow {
    val a = CameraAddress(url, Jieli.PORT)
    var last = 0L
    val lock = Mutex()
    suspend fun show(p: ByteArray) = lock.withLock { last = currentTimeMillis(); RtspJpegActivity.mark(url); send(p) }
    // The ports are open before the camera is asked to send.
    withUdp(Jieli.VIDEO_PORT) { video -> withUdp(Jieli.ALT_VIDEO_PORT, 0) { alt -> withTcp(a.host, a.port) { c ->
        val params = CompletableDeferred<JsonObject>()
        val keepAliveMs = CompletableDeferred<Long>()
        watchingPictures({ last }) {
            val jobs = listOf(
                launch { val p = JieliPictures(); while (true) p.feed(video.receive().packet.readByteArray())?.let { show(it) } },
                launch {
                    val rtp = RtpJpegAssembler()
                    while (true) { val d = alt.receive().packet.readByteArray(); (if (isJpeg(d)) d else rtp.feed(d))?.let { show(it) } }
                },
                launch {
                    while (true) {
                        val (topic, p) = Jieli.read(c)
                        when (topic) {
                            "VIDEO_PARAM" -> params.complete(p)
                            "KEEP_ALIVE_INTERVAL" -> (p.str("timeout") ?: p.str("interval"))?.toLongOrNull()?.let { keepAliveMs.complete((it / 4).coerceIn(250, 7_500)) }
                        }
                    }
                },
            )
            val say = Mutex()
            suspend fun tell(topic: String, vararg p: Pair<String, String>) = say.withLock { Jieli.send(c, topic, *p) }
            try {
                tell("APP_ACCESS", "ver" to "25", "type" to "0")
                val p = withTimeoutOrNull(1_000) { params.await() }
                val t = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
                tell("DATE_TIME", "date" to listOf(t.monthNumber, t.dayOfMonth, t.hour, t.minute, t.second).fold("${t.year}") { s, n -> s + n.toString().padStart(2, '0') })
                tell("CTP_KEEP_ALIVE")
                tell("OPEN_RT_STREAM", "format" to "0", "w" to "${p.int("w") ?: 640}", "h" to "${p.int("h") ?: 480}", "fps" to "${p.int("fps") ?: 25}")
                RtspJpegActivity.mark(url)
                while (true) {
                    delay(if (keepAliveMs.isCompleted) keepAliveMs.await() else 5_000)
                    tell("CTP_KEEP_ALIVE")
                }
            } finally {
                withContext(NonCancellable) { withTimeoutOrNull(300) { runCatching { tell("CLOSE_RT_STREAM", "status" to "1") } } }
                jobs.forEach { it.cancel() }
            }
        }
    } } }
}
