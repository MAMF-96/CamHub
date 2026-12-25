package com.camhub.app.integration.camera

import com.camhub.app.integration.camera.v720.ALaw
import com.camhub.app.integration.net.TcpConnection
import com.camhub.app.platform.currentTimeMillis
import io.ktor.utils.io.readByte
import io.ktor.utils.io.readByteArray
import io.ktor.utils.io.writeByteArray
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Cameras and recorders of the EseeCloud and IP Pro apps (dvr163). Two ways, both starting as HTTP on port 80:
 * "bubble" (`/bubble/live`), and on others `/livestream/11`, RTP packets with a length in front.
 */
internal object Esee {
    const val PORT = 80
    private const val SYNC = 0xAA
    private const val AUTH = 0
    private const val MEDIA = 1
    private const val START = 0x0A
    private const val MAX = 4 * 1024 * 1024

    class Video(val unit: ByteArray, val width: Int, val height: Int)

    private fun be32Bytes(v: Int) = be16Bytes(v ushr 16) + be16Bytes(v)
    private fun ByteArray.be32(i: Int) = (be16(i) shl 16) or be16(i + 2)

    internal fun packet(command: Int, time: Int, payload: ByteArray) =
        byteArrayOf(SYNC.toByte()) + be32Bytes(5 + payload.size) + command.toByte() + be32Bytes(time) + payload + ByteArray(4)

    private suspend fun TcpConnection.say(b: ByteArray) { output.writeByteArray(b); output.flush() }

    private suspend fun TcpConnection.read(): Pair<Int, ByteArray> {
        // Zeros fill up some packets.
        var b = input.readByte().toInt() and 0xFF
        var skipped = 0
        while (b != SYNC) { if (b != 0 || ++skipped > 1_024) throw CameraHttpException("Unexpected answer"); b = input.readByte().toInt() and 0xFF }
        val h = input.readByteArray(9)
        val size = h.be32(0) - 5
        if (size !in 0..MAX) throw CameraHttpException("Unexpected answer")
        return h.u8(4) to input.readByteArray(size)
    }

    /** Text up to [end], which is included. */
    private suspend fun TcpConnection.textTo(end: String, limit: Int = 2_048): String {
        val sb = StringBuilder()
        while (!sb.endsWith(end)) { if (sb.length > limit) throw CameraHttpException("Unexpected answer"); sb.append((input.readByte().toInt() and 0xFF).toChar()) }
        return sb.toString()
    }

    private fun auth(a: CameraAddress): ByteArray {
        val b = ByteArray(48)
        be32Bytes(44).copyInto(b)
        a.user.ifEmpty { "admin" }.encodeToByteArray().let { it.copyInto(b, 8, 0, minOf(20, it.size)) }
        a.password.encodeToByteArray().let { it.copyInto(b, 28, 0, minOf(20, it.size)) }
        return b
    }

    /** Runs [block] with a bubble connection that accepted the login; null when the camera knows no such thing. */
    private suspend fun <T> bubble(a: CameraAddress, stream: Int, login: Boolean = true, block: suspend (TcpConnection, String) -> T): T? =
        rawHttp(CameraAddress("http://${a.host}:${a.port}", PORT), "GET", "/bubble/live?ch=${a.channel}&stream=$stream") { c, h ->
            if (h.status != 200 || h.header("content-type")?.contains("bubble", ignoreCase = true) == false) return@rawHttp null
            val xml = withTimeoutOrNull(3_000) { runCatchingCancellable { c.textTo("</bubble>") }.getOrNull() } ?: return@rawHttp null
            if (!login) return@rawHttp block(c, xml)
            val (command, b) = withTimeoutOrNull(5_000) {
                // Hanging up on the login is a no as well.
                runCatchingCancellable { c.say(packet(AUTH, 0x0E16C271, auth(a))); c.read() }.getOrElse { throw it as? CameraHttpException ?: LoginRefusedException() }
            } ?: throw CameraHttpException("The camera didn't answer the login")
            if (command != AUTH || b.size < 9 || b.u8(4) != 3) throw CameraHttpException("Unexpected answer")
            if (b.u8(8) != 1) throw LoginRefusedException()
            block(c, xml)
        }

    private suspend fun <T> livestream(a: CameraAddress, stream: Int, block: suspend (TcpConnection, String) -> T): T? =
        rawHttp(a, "GET", "/livestream/${a.channel + 1}${stream + 1}") { c, h ->
            if (h.status == 401) throw LoginRefusedException()
            if (h.status != 200 || h.header("content-type")?.contains("html", ignoreCase = true) == true) return@rawHttp null
            val sdp = withTimeoutOrNull(3_000) { runCatchingCancellable { c.textTo("\r\n\r\n", 4_096) }.getOrNull() }?.takeIf { "m=video" in it } ?: return@rawHttp null
            block(c, sdp)
        }

    /** How many cameras are there (recorders have several); null when it is no such device; throws when it refuses the login. */
    suspend fun cameras(a: CameraAddress): Int? =
        bubble(a, 0) { _, xml -> Regex("""<bubble [^>]*vin="(\d+)"""").find(xml)?.groupValues?.get(1)?.toIntOrNull() ?: 1 } ?: livestream(a, 0) { _, _ -> 1 }

    /** For the search: without a login, so none is refused again and again. */
    suspend fun looksLike(a: CameraAddress): Boolean = try {
        (bubble(a, 0, login = false) { _, _ -> true } ?: livestream(a, 0) { _, _ -> true }) == true
    } catch (_: LoginRefusedException) {
        // Asking for the login is an answer too, unless it does so for anything, as routers do.
        rawHttp(a, "GET", "/camhub-no-such-page") { _, h -> h.status != 401 }
    }

    suspend fun watch(a: CameraAddress, small: Boolean, onSound: (ShortArray) -> Unit, onVideo: suspend (Video) -> Unit) {
        val stream = if (small) 1 else 0
        fun aLaw(b: ByteArray, from: Int) { if (b.size > from) onSound(ALaw.decode(b.copyOfRange(from, b.size))) }
        bubble(a, stream) { c, xml ->
            val size = Regex("""<stream$stream [^>]*size="(\d+)x(\d+)"""").find(xml)?.groupValues
            val width = size?.get(1)?.toIntOrNull() ?: 1280
            val height = size?.get(2)?.toIntOrNull() ?: 720
            c.say(packet(START, 0x0E16C2DF, le32Bytes(a.channel) + le32Bytes(stream) + le32Bytes(1) + ByteArray(4)))
            while (true) {
                val (command, b) = c.read()
                if (command != MEDIA || b.size <= 6) continue
                // Sound has 36 more bytes about itself.
                if (b.u8(4) == 0) aLaw(b, 6 + 36) else onVideo(Video(b.copyOfRange(6, b.size), width, height))
            }
            @Suppress("UNREACHABLE_CODE") Unit
        } ?: livestream(a, stream) { c, sdp ->
            fun type(kind: String) = Regex("""m=$kind (\d+) """).find(sdp)?.groupValues?.get(1)?.toIntOrNull()
            val video = type("video")
            val audio = type("audio")
            while (true) {
                val h = c.input.readByteArray(8)
                val size = h.be32(4)
                if (h.u8(0) != '$'.code || size !in 0..MAX) throw CameraHttpException("Unexpected answer")
                val b = c.input.readByteArray(size)
                val p = RtpPacket.of(b) ?: continue
                when (p.type) {
                    video -> onVideo(Video(b.copyOfRange(p.start, p.end), 1280, 720))
                    audio -> aLaw(b.copyOf(p.end), p.start)
                }
            }
            @Suppress("UNREACHABLE_CODE") Unit
        } ?: throw CameraHttpException("No EseeCloud camera here")
    }
}

fun eseeFrames(url: String): Flow<ByteArray> = channelFlow {
    val a = CameraAddress(url, Esee.PORT)
    val pictures = VideoPictures()
    val sounds = RtspSounds.of(url)
    var last = 0L
    RtspJpegActivity.mark(url)
    try {
        watchingPictures({ last }, firstMs = 15_000) {
            Esee.watch(a, a.small, onSound = { sounds.tryEmit(it) }) { v ->
                // Received video counts: the decoder may leave out or delay pictures.
                if (last != 0L) last = currentTimeMillis()
                pictures.feed(v.unit, v.width, v.height).forEach { last = currentTimeMillis(); RtspJpegActivity.mark(url); send(it) }
            }
        }
    } finally {
        withContext(NonCancellable) { pictures.close() }
    }
}
