package com.camhub.app.integration.camera

import com.camhub.app.integration.net.TcpConnection
import com.camhub.app.integration.net.TcpConnector
import com.camhub.app.media.VideoToJpeg
import com.camhub.app.media.videoToJpeg
import com.camhub.app.platform.currentTimeMillis
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.BoundDatagramSocket
import io.ktor.network.sockets.Datagram
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.SocketAddress
import io.ktor.network.sockets.aSocket
import io.ktor.utils.io.core.buildPacket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** What the raw camera protocols (PPPP, Jieli, DVRIP, Reolink, GoPro) share. */

internal fun ByteArray.u8(i: Int) = this[i].toInt() and 0xFF
internal fun ByteArray.le16(i: Int) = u8(i) or (u8(i + 1) shl 8)
internal fun ByteArray.be16(i: Int) = (u8(i) shl 8) or u8(i + 1)
internal fun ByteArray.le32(i: Int) = le16(i) or (le16(i + 2) shl 16)
internal fun le16Bytes(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte())
internal fun be16Bytes(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())
internal fun le32Bytes(v: Int) = le16Bytes(v) + le16Bytes(v ushr 16)
internal fun hexBytes(s: String) = s.filterNot(Char::isWhitespace).chunked(2).map { it.toInt(16).toByte() }.toByteArray()

internal fun ByteArray.startsWithBytes(vararg b: Int) = size >= b.size && b.indices.all { u8(it) == b[it] }

/** The camera wants another user name or password. */
class LoginRefusedException(message: String = "Wrong user name or password") : CameraHttpException(message)

/** User name and password an address like `dvrip://user:pass@host:port` carries, and where it leads. */
internal class CameraAddress(url: String, defaultPort: Int) {
    private val login = splitCredentials(url)
    val user = login.username.orEmpty()
    val password = login.password.orEmpty()
    val host: String
    val port: Int
    val path = login.url.substringAfter("://").substringAfter('/', "")

    init {
        val target = login.url.substringAfter("://").substringBefore('/')
        host = target.substringBefore(':')
        port = target.substringAfter(':', "").toIntOrNull() ?: defaultPort
    }
}

/** Runs [block] on a connection that is closed afterwards. */
internal suspend fun <T> withTcp(host: String, port: Int, block: suspend (TcpConnection) -> T): T {
    val connector = TcpConnector()
    try {
        val conn = withTimeoutOrNull(4_000) { connector.connect(host, port) } ?: throw CameraHttpException("Camera not answering")
        try { return block(conn) } finally { conn.close() }
    } finally {
        connector.close()
    }
}

/** Runs [block] with a UDP socket on one of [ports] (the first free one, 0 = any). */
internal suspend fun <T> withUdp(vararg ports: Int, block: suspend (BoundDatagramSocket) -> T): T {
    val selector = SelectorManager(Dispatchers.IO)
    try {
        var error: Throwable? = null
        val socket = ports.toList().firstNotNullOfOrNull { p ->
            runCatchingCancellable { aSocket(selector).udp().bind(InetSocketAddress("0.0.0.0", p)) }.onFailure { error = it }.getOrNull()
        } ?: throw CameraHttpException("Network port busy: ${error?.message}")
        return socket.use { block(it) }
    } finally {
        selector.close()
    }
}

internal suspend fun BoundDatagramSocket.sendBytes(data: ByteArray, to: SocketAddress) = send(Datagram(buildPacket { write(data) }, to))

/** Runs [block] until it ends, or fails once pictures stay away. [lastPicture] is 0 before the first one. */
internal suspend fun <T> watchingPictures(lastPicture: () -> Long, firstMs: Long = 10_000, block: suspend CoroutineScope.() -> T): T = coroutineScope {
    val started = currentTimeMillis()
    val watch = launch {
        while (true) {
            delay(1_000)
            val last = lastPicture()
            if (last == 0L && currentTimeMillis() - started > firstMs) throw CameraHttpException("The camera sends no picture")
            if (last != 0L && currentTimeMillis() - last > 10_000) throw CameraHttpException("The picture stopped")
        }
    }
    try { block() } finally { watch.cancel() }
}

/** True for H.265, false for H.264, null when [unit] has no parameter sets, i.e. decoding cannot begin with it. */
internal fun videoCodecOf(unit: ByteArray): Boolean? {
    var i = 0
    while (i + 4 < unit.size) {
        if (unit[i + 2].toInt() and 0xFF > 1) { i += 3; continue }
        if (unit.u8(i) == 0 && unit.u8(i + 1) == 0 && unit.u8(i + 2) == 1) {
            val b = unit.u8(i + 3)
            if ((b == 0x40 || b == 0x42) && unit.u8(i + 4) == 1) return true
            if (b and 0x9F == 7) return false
            i += 3
        } else i++
    }
    return null
}

/**
 * Leaves out the H.264 "a picture begins" mark that MPEG-TS cameras (GoPro) put before the parameter sets: some
 * decoders look for the size only at the very start and otherwise draw a small picture into a big green one.
 */
internal fun withoutDelimiter(unit: ByteArray): ByteArray {
    val at = if (unit.size > 6 && unit.u8(2) == 0) 4 else 3
    return if (unit.size > at + 2 && unit.u8(at - 1) == 1 && unit.u8(at) == 9) unit.copyOfRange(at + 2, unit.size) else unit
}

/** Video units in, JPEG pictures out. Begins with the first complete picture and starts over with the next one after a loss. */
internal class VideoPictures(private val open: (Boolean, Int, Int) -> VideoToJpeg = ::videoToJpeg) {
    private var decoder: VideoToJpeg? = null
    private var h265 = false
    private var waiting = true

    fun feed(unit: ByteArray, width: Int = 1280, height: Int = 720): List<ByteArray> {
        // Looking for parameter sets is only needed at the start of a unit.
        val codec = videoCodecOf(if (unit.size > 512) unit.copyOf(512) else unit)
        if (codec != null && (decoder == null || codec != h265)) {
            close()
            decoder = open(codec, width, height)
            h265 = codec
        }
        if (codec != null) waiting = false
        val d = decoder
        if (waiting || d == null) return emptyList()
        return d.feed(if (h265) unit else withoutDelimiter(unit)) ?: emptyList<ByteArray>().also { waiting = true }
    }

    /** Something was lost on the way: what follows builds on it and would be garbage. */
    fun lost() { waiting = true }
    fun close() { decoder?.close(); decoder = null }
}
