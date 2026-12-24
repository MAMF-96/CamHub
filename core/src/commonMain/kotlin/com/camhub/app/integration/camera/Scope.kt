package com.camhub.app.integration.camera

import com.camhub.app.integration.int
import com.camhub.app.platform.currentTimeMillis
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.utils.io.readByteArray
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json

/**
 * Ear scopes, borescopes and microscopes on their own hotspot. Every app has its own protocol, nearly all over UDP; the port
 * tells which one. None names itself, so the app says hello only to the address each kind always has.
 */
internal enum class ScopeKind(val port: Int, val host: String, val label: String, private val open: (() -> ScopeTalk)?) {
    ETEQ(1000, "192.168.2.103", "WIFI TOOL borescope", ::EteqTalk),
    WIFIVIEW(8032, "192.168.0.10", "Ear scope", ::WifiviewTalk),
    ITIMO(8031, "192.168.10.123", "Ear scope", ::WifiviewTalk),
    SOULEAR(10005, "192.168.1.1", "Ear scope", ::SoulearTalk),
    NE3(8800, "192.168.169.1", "Ear scope", ::Ne3Talk),
    NE7(44506, "192.168.1.1", "Ear scope", ::Ne7Talk),
    EARVISION(61501, "192.168.1.1", "Ear scope", ::EarVisionTalk),
    JOYHONEST(20000, "192.168.29.1", "Wi-Fi microscope", ::JoyHonestTalk),
    DEPSTECH(8030, "192.168.10.123", "Borescope", ::DepstechTalk),
    /** The only one over TCP: [boundaryFrames]. */
    BOUNDARY(7060, "192.168.10.123", "Borescope", null);

    fun talk(): ScopeTalk? = open?.invoke()

    companion object { fun of(port: Int): ScopeKind = entries.firstOrNull { it.port == port } ?: throw CameraHttpException("Unknown scope port $port") }
}

/** Sends to a port of the camera. */
internal typealias ScopeSend = suspend (data: ByteArray, port: Int) -> Unit

/** One session with a UDP scope. */
internal abstract class ScopeTalk {
    /** Port of this phone the camera sends to, when it is fixed. */
    open val localPort: Int = 0
    /** [knock] is repeated this often: it starts the video and keeps it running. */
    open val everyMs: Long = 1_000
    var battery: Int? = null
        protected set

    /** [localPort]: the one the socket got; [idle]: no picture came for a second. */
    abstract suspend fun knock(send: ScopeSend, localPort: Int, idle: Boolean)
    /** Whole pictures this datagram from port [from] completes. */
    abstract suspend fun feed(d: ByteArray, from: Int, send: ScopeSend): List<ByteArray>
    /** Proof that this is the expected kind of camera. */
    abstract fun knows(d: ByteArray, from: Int): Boolean
    open suspend fun bye(send: ScopeSend) {}
    open fun close() {}
    /** Only whether it is there: no video wanted. */
    var asking = false
}

/** No picture is larger; what claims to be is dropped before it fills the memory. */
private const val MAX_PICTURE = 4 * 1024 * 1024

/** Joins the numbered pieces of a picture, in any order. A new picture throws an unfinished one away. */
internal class ScopePieces {
    private var id: Any? = null
    private var done: Any? = null
    private var pieces = HashMap<Int, ByteArray>()

    /** [count] 0 = not known yet. Pieces count from 0. */
    fun add(picture: Any, index: Int, count: Int, piece: ByteArray): ByteArray? {
        if (picture == done || index !in 0..MAX || count > MAX) return null
        if (picture != id) { id = picture; pieces = HashMap(); total = 0; size = 0 }
        size += piece.size - (pieces.put(index, piece)?.size ?: 0)
        if (size > MAX_PICTURE) { pieces = HashMap(); done = picture; id = null; return null }
        if (count > 0) total = count
        if (total == 0 || pieces.size < total) return null
        val parts = (0 until total).map { pieces[it] ?: return null }
        done = picture; id = null
        return parts.joined()
    }
    private var total = 0
    private var size = 0

    /** The same number may come again for the next picture. */
    fun forget() { done = null }

    private companion object { const val MAX = 4_096 }
}

internal fun List<ByteArray>.joined(): ByteArray {
    val out = ByteArray(sumOf { it.size })
    var at = 0
    forEach { it.copyInto(out, at); at += it.size }
    return out
}

/** The picture from its first to its last mark; some cameras put bytes around it. */
internal fun trimJpeg(b: ByteArray): ByteArray? {
    val start = (0..minOf(64, b.size - 4)).firstOrNull { b.u8(it) == 0xFF && b.u8(it + 1) == 0xD8 && b.u8(it + 2) == 0xFF } ?: return null
    val end = (b.size - 2 downTo maxOf(start + 2, b.size - 2_048)).firstOrNull { b.u8(it) == 0xFF && b.u8(it + 1) == 0xD9 }
    return if (end != null) b.copyOfRange(start, end + 2) else b.copyOfRange(start, b.size) + hexBytes("FFD9")
}

private val WIFIVIEW_HELLO = hexBytes("99990100") + ByteArray(20)

/** Enjoy-, JesHome-, iTiMO-, jetion_ hotspots: 24-byte header, pieces from 0 or 1. */
internal class WifiviewTalk : ScopeTalk() {
    override val everyMs = 800L
    private var picture = 0
    private var total = 0
    private var parts = mutableListOf<ByteArray>()
    private var next = -1

    override suspend fun knock(send: ScopeSend, localPort: Int, idle: Boolean) = repeat(if (idle) 3 else 1) { send(WIFIVIEW_HELLO, 0) }
    override fun knows(d: ByteArray, from: Int) = d.size > HEADER && d.u8(0) == 0x66 && d.u8(2) <= 8 && d.le32(4) in 1..MAX

    override suspend fun feed(d: ByteArray, from: Int, send: ScopeSend): List<ByteArray> {
        // Format 1 is JPEG; no other one was ever described.
        if (!knows(d, from) || d.u8(2) != 1) return emptyList()
        val number = d.le16(12)
        val length = d.le16(14)
        if (length == 0 || HEADER + length > d.size) return emptyList()
        // Pictures have no number: one begins where a piece starts with the picture mark.
        if (d.startsWithJpegAt(HEADER)) { parts = mutableListOf(); picture = 0; total = d.le32(4); next = number }
        if (number != next || d.le32(4) != total) { next = -1; return emptyList() }
        next = number + 1
        parts += d.copyOfRange(HEADER, HEADER + length)
        picture += length
        if (picture < total) return emptyList()
        next = -1
        return listOfNotNull(trimJpeg(parts.joined()))
    }

    private companion object { const val HEADER = 24; const val MAX = 4 * 1024 * 1024 }
}

private fun ByteArray.startsWithJpegAt(i: Int) = size > i + 2 && u8(i) == 0xFF && u8(i + 1) == 0xD8 && u8(i + 2) == 0xFF

/** Soulear, SUEAR, i4season, inskam: commands to 10005, "open video" to 10006. */
internal class SoulearTalk : ScopeTalk() {
    private var seq = 0
    private var knocks = 0
    private val client = currentTimeMillis().toInt()
    private var picture = -1
    private var last = -1
    private var whole = false
    private var parts = mutableListOf<ByteArray>()

    private fun request(cmd: Int, payload: ByteArray = ByteArray(0)) =
        MAGIC + le16Bytes(++seq) + le16Bytes(cmd) + byteArrayOf(1, 0) + le16Bytes(payload.size) + payload

    override suspend fun knock(send: ScopeSend, localPort: Int, idle: Boolean) {
        if (knocks++ % 10 == 0) send(request(DEVICE_INFO), 0)
        if (idle) send(request(OPEN_VIDEO, le16Bytes(localPort) + le16Bytes(0) + le32Bytes(client)), VIDEO_PORT)
    }

    override fun knows(d: ByteArray, from: Int) = d.size >= 12 && d.copyOf(4).contentEquals(MAGIC)

    override suspend fun feed(d: ByteArray, from: Int, send: ScopeSend): List<ByteArray> {
        if (knows(d, from)) {
            val info = d.copyOfRange(12, d.size)
            // Bits 9 to 15 of the status word.
            if (d.le16(6) == DEVICE_INFO && info.size >= 0x79) (info.le16(0x77) shr 9).takeIf { it in 0..100 }?.let { battery = it }
            return emptyList()
        }
        val header = when (d.firstOrNull()?.toInt()) { 1 -> 16; 6 -> 28; else -> return emptyList() }
        if (d.size < header) return emptyList()
        if (d.u8(2) != picture) { picture = d.u8(2); parts = mutableListOf(); whole = true } else if (d.u8(1) != (last + 1) and 0xFF) whole = false
        last = d.u8(1)
        // The number of pieces is one byte.
        if (parts.size > 255) whole = false
        if (whole) parts += d.copyOfRange(header, d.size)
        if (d.u8(3) == 0) return emptyList()
        val done = if (whole && parts.size == d.u8(4)) parts.joined() else null
        picture = -1
        return listOfNotNull(done?.let(::trimJpeg))
    }

    private companion object {
        val MAGIC = hexBytes("EEFFEEFF")
        const val DEVICE_INFO = 1
        const val OPEN_VIDEO = 4
        const val VIDEO_PORT = 10006
    }
}

/** HNDEC NE3: sends the picture without its JPEG headers, and the next one only when asked. */
internal class Ne3Talk : ScopeTalk() {
    override val everyMs = 500L
    private var knocks = 0
    private var received = 0
    private var heard = false
    private val pieces = ScopePieces()
    private var shown = -1L

    private fun message(vararg parts: ByteArray): ByteArray {
        val body = parts.toList().joined()
        val size = 4 + 4 + 8 + 8 + 8 + body.size + 8
        return hexBytes("EF02") + le16Bytes(size) + hexBytes("02020001") + le64(parts.size.toLong()) + ByteArray(8) + hexBytes("0A4B142D00000000") + body + ByteArray(8)
    }

    private fun le64(v: Long) = le32Bytes(v.toInt()) + le32Bytes((v ushr 32).toInt())
    private fun next(after: Long) = message(le64(after) + hexBytes("0100000014000000FFFFFFFF"), le64(after + 1) + hexBytes("0300000010000000"))

    override suspend fun knock(send: ScopeSend, localPort: Int, idle: Boolean) {
        // The maker's app sends an empty packet; the socket library here refuses to.
        if (knocks++ % 10 == 0) send(ByteArray(1), 1234)
        if (idle) { send(HELLO, 0); shown = -1; pieces.forget() } else if (!heard && shown >= 0) send(next(shown), 0) else send(message(), 0)
        heard = false
    }

    override fun knows(d: ByteArray, from: Int) = d.size > HEADER && d.startsWithBytes(0x93, 0x01) && d.le32(36) in 1..4_096 && d.le16(44) in 16..8_192 && d.le16(46) in 16..8_192

    override suspend fun feed(d: ByteArray, from: Int, send: ScopeSend): List<ByteArray> {
        if (!knows(d, from)) return emptyList()
        heard = true
        val number = d.le32(8).toLong() and 0xFFFFFFFFL
        val index = d.le32(32)
        val piece = d.copyOfRange(HEADER, minOf(d.size, HEADER + PIECE))
        val scan = pieces.add(number, index, d.le32(36), piece)
        if (scan == null) { if (++received % 32 == 0) send(message(), 0); return emptyList() }
        shown = number
        send(next(number), 0)
        return listOf(plainJpegHeader(d.le16(44), d.le16(46), d.u8(48)) + scan + hexBytes("FFD9"))
    }

    private companion object { val HELLO = hexBytes("EF000400"); const val HEADER = 56; const val PIECE = 1_024 }
}

/** HNDEC NE7. */
internal class Ne7Talk : ScopeTalk() {
    private val pieces = ScopePieces()
    override suspend fun knock(send: ScopeSend, localPort: Int, idle: Boolean) { if (idle) { pieces.forget(); send(hexBytes("2036"), 0) } }
    override fun knows(d: ByteArray, from: Int) = d.size > 4 && from == ScopeKind.NE7.port && d.u8(2) >= 1
    override suspend fun feed(d: ByteArray, from: Int, send: ScopeSend): List<ByteArray> {
        if (!knows(d, from)) return emptyList()
        val last = d.u8(1) and 1 != 0
        return listOfNotNull(pieces.add(d.u8(0), d.u8(2) - 1, if (last) d.u8(2) else 0, d.copyOfRange(4, d.size))?.let(::trimJpeg))
    }
}

/** EarVision / JEGOAT: a control port beside the video tells the battery. */
internal class EarVisionTalk : ScopeTalk() {
    private var knocks = 0
    private val pieces = ScopePieces()
    override suspend fun knock(send: ScopeSend, localPort: Int, idle: Boolean) {
        send(hexBytes("2001"), 0)
        if (knocks++ % 5 == 0) send(hexBytes("1001"), CONTROL)
    }
    override fun knows(d: ByteArray, from: Int) = if (from == CONTROL) '{'.code.toByte() in d else from == ScopeKind.EARVISION.port && d.size > HEADER && d.u8(1) < d.u8(2)
    override suspend fun feed(d: ByteArray, from: Int, send: ScopeSend): List<ByteArray> {
        if (!knows(d, from)) return emptyList()
        if (from == CONTROL) {
            val text = d.decodeToString()
            runCatching { Json.parseToJsonElement(text.substring(text.indexOf('{'), text.lastIndexOf('}') + 1)) }.getOrNull().int("battery_percentage")?.takeIf { it in 0..100 }?.let { battery = it }
            return emptyList()
        }
        return listOfNotNull(pieces.add(d.u8(0), d.u8(1), d.u8(2), d.copyOfRange(HEADER, d.size))?.let(::trimJpeg))
    }
    override suspend fun bye(send: ScopeSend) = repeat(3) { send(hexBytes("2002"), 0) }
    /** Header: picture, piece, pieces, angle. */
    private companion object { const val CONTROL = 61500; const val HEADER = 24 }
}

/** Maxsee, MAX-VIEW, JoyHonest microscopes: the video always goes to port 10900 of the phone. */
internal class JoyHonestTalk : ScopeTalk() {
    override val localPort = 10900
    private var knocks = 0
    private var picture = -1
    private var end = -1
    private val pieces = HashMap<Int, ByteArray>()

    private fun command(hex: String) = NAME + hexBytes(hex)
    override suspend fun knock(send: ScopeSend, localPort: Int, idle: Boolean) {
        if (idle && knocks++ % 3 == 0) listOf("1000", "2000", "D001").forEach { send(command(it), 0) }
        send(command("D001"), 0)
    }
    override fun knows(d: ByteArray, from: Int) = d.size > HEADER && (d.startsWithBytes(*NAME.map { it.toInt() }.toIntArray()) || d.u8(3) == 0 && trimJpeg(d.copyOfRange(HEADER, d.size)) != null)

    override suspend fun feed(d: ByteArray, from: Int, send: ScopeSend): List<ByteArray> {
        if (d.size <= HEADER || d.startsWithBytes(*NAME.map { it.toInt() }.toIntArray())) return emptyList()
        val index = d.u8(3)
        // MAX-VIEW gives every picture the same number: a piece there already belongs to the next one.
        if (d.le16(0) != picture || index in pieces) { pieces.clear(); end = -1; picture = d.le16(0) }
        val filled = d.indexOfLast { it.toInt() != 0 } + 1
        // The end mark, not the count in the header, tells which piece is the last.
        if (filled >= HEADER + 2 && d.u8(filled - 2) == 0xFF && d.u8(filled - 1) == 0xD9) end = index
        pieces[index] = d.copyOfRange(HEADER, d.size)
        if (end < 0) return emptyList()
        val parts = (0..end).map { pieces[it] ?: return emptyList() }
        pieces.clear(); end = -1; picture = -1
        return listOfNotNull(trimJpeg(parts.joined()))
    }
    override suspend fun bye(send: ScopeSend) = send(command("D002"), 0)
    /** Header: picture (2 bytes), pieces, piece. */
    private companion object { val NAME = "JHCMD".encodeToByteArray(); const val HEADER = 8 }
}

/** Depstech borescopes: one byte of every picture is sent inverted. */
internal class DepstechTalk : ScopeTalk() {
    private val pieces = ScopePieces()
    override suspend fun knock(send: ScopeSend, localPort: Int, idle: Boolean) = send(WIFIVIEW_HELLO, 0)
    override fun knows(d: ByteArray, from: Int) = d.size > HEADER && d.u8(2) == 3 && d.le32(0x1D) in 4..MAX
    override suspend fun feed(d: ByteArray, from: Int, send: ScopeSend): List<ByteArray> {
        if (!knows(d, from)) return emptyList()
        val size = d.le32(0x1D)
        val frame = d.le32(0x27)
        val b = pieces.add(frame, d.le16(0x21) - 1, (size + PIECE - 1) / PIECE, d.copyOfRange(HEADER, d.size))?.takeIf { it.size >= size }?.copyOf(size) ?: return emptyList()
        val i = invertedByte(frame, size)
        b[i] = b[i].toInt().inv().toByte()
        return listOfNotNull(trimJpeg(b))
    }
    companion object {
        const val HEADER = 51
        const val PIECE = 1_390
        const val MAX = 4 * 1024 * 1024
        fun invertedByte(frame: Int, size: Int): Int {
            val s = size.toLong()
            val f = frame.toLong() and 0xFFFFFFFFL
            return ((((((f xor s) + (s or 1)) and 0xFFFFFFFFL) xor s)) % s).toInt()
        }
    }
}

/**
 * OV780 borescopes (WIFI TOOL app: eTEQ, Gardner Bender WIC-100). H.264 in numbered packets, each of which must be
 * confirmed at once, or the camera sends it again and in the end gives up.
 */
internal class EteqTalk(private val pictures: VideoPictures = VideoPictures()) : ScopeTalk() {
    private var sent = 0
    private var expected = 0
    private var knocks = 0
    private var silent = 0
    private var started = false
    private val early = HashMap<Int, ByteArray>()
    private var unit = mutableListOf<ByteArray>()
    private var joined = 0
    private var size = 0

    /** Our own packets not yet confirmed. */
    private val open = LinkedHashMap<Int, ByteArray>()

    private suspend fun say(code: String, body: String, send: ScopeSend) {
        val n = sent and 0xFF; sent++
        val text = "0010" + code + body.length.toString(16).padStart(6, '0') + body
        open[n] = text.encodeToByteArray()
        if (open.size > 8) open.remove(open.keys.first())
        send(packet(DATA, n) + text.encodeToByteArray(), 0)
    }

    private fun packet(type: Int, n: Int) = byteArrayOf(type.toByte(), n.toByte(), expected.toByte(), MARK)

    override suspend fun knock(send: ScopeSend, localPort: Int, idle: Boolean) {
        // Lost on the way: once more, with the number it had.
        open.entries.toList().forEach { (n, b) -> send(packet(DATA, n) + b, 0) }
        silent = if (idle) silent + 1 else 0
        if (knocks++ == 0) say("0008", item("AllInfo", "1"), send)
        else if (asking) return
        else if (!started) start(send)
        else say("0015", "0C000000GetSnapPhoto", send)
        if (silent > 6) throw CameraHttpException("The picture stopped")
    }

    /** Settings only count together with the start; changed later they stop the camera's encoder. */
    private suspend fun start(send: ScopeSend) { started = true; say("0006", START, send) }

    override fun knows(d: ByteArray, from: Int) = d.size >= 4 && d.u8(3) == MARK.toInt() && d.u8(0) <= 2

    override suspend fun feed(d: ByteArray, from: Int, send: ScopeSend): List<ByteArray> {
        if (!knows(d, from)) return emptyList()
        // What it expects next confirms all before.
        open.keys.toList().forEach { n -> if ((d.u8(2) - n - 1) and 0xFF < 128) open.remove(n) }
        if (d.u8(0) != DATA) { if (d.u8(0) == NACK) open[d.u8(1)]?.let { send(packet(DATA, d.u8(1)) + it, 0) }; return emptyList() }
        val n = d.u8(1)
        val ahead = (n - expected) and 0xFF
        if (ahead >= WINDOW) { send(packet(ACK, n), 0); return emptyList() }
        early[n] = d
        val out = mutableListOf<ByteArray>()
        val ready = mutableListOf<ByteArray>()
        while (true) { ready += early.remove(expected) ?: break; expected = (expected + 1) and 0xFF }
        send(packet(ACK, n), 0)
        var gap = expected
        while (gap != n && (n - gap) and 0xFF < WINDOW) { if (gap !in early) send(packet(NACK, gap), 0); gap = (gap + 1) and 0xFF }
        if (!started && !asking && ready.isNotEmpty()) start(send)
        ready.forEach { chunk(it)?.let { u -> out += pictures.feed(u, 640, 240) } }
        return out
    }

    /** A whole video unit once its last chunk is in. */
    private fun chunk(d: ByteArray): ByteArray? {
        // A repeated packet has zeros in place of "0010".
        if (d.size < 18 || d.decodeToString(8, 12) != "0011") return null
        val items = eteqItems(d, 18)
        val info = items["Info"]?.takeIf { it.size >= 28 } ?: return null
        val data = items["Data"] ?: return null
        if (items["Type"]?.decodeToString()?.let { it != "Video" } == true) return null
        fun be32(i: Int) = (info.be16(4 * i) shl 16) or info.be16(4 * i + 2)
        if (be32(3) == 0) { if (unit.isNotEmpty()) pictures.lost(); unit = mutableListOf(); size = be32(1).takeIf { it in 1..MAX_PICTURE } ?: 0; joined = 0 }
        else if (be32(3) != unit.size) return null.also { pictures.lost(); unit = mutableListOf(); size = 0 }
        // Not begun, or too large to be true.
        if (size == 0) { unit = mutableListOf(); return null }
        unit += data
        joined += data.size
        if (joined < size) return null
        return unit.joined().also { unit = mutableListOf(); size = 0 }
    }

    override suspend fun bye(send: ScopeSend) { if (started) say("0006", item("Video", "0"), send) }
    override fun close() = pictures.close()

    internal companion object {
        const val DATA = 0
        const val ACK = 1
        const val NACK = 2
        const val MARK: Byte = 0x76
        const val WINDOW = 32
        fun item(key: String, value: String) = key.length.toString(16).padStart(2, '0') + value.length.toString(16).padStart(6, '0') + key + value
        val START = listOf("Audio" to "0", "Video" to "1", "FrameSize" to "28000f0", "FrameRate" to "14", "BitRate" to "800", "Zoom" to "0", "Brightness" to "80", "Contrast" to "4", "Saturation" to "4", "FlipMirror" to "3")
            .joinToString("") { (k, v) -> item(k, v) }

        fun eteqItems(d: ByteArray, from: Int): Map<String, ByteArray> {
            val out = HashMap<String, ByteArray>()
            var at = from
            while (at + 8 <= d.size) {
                val key = d.decodeToString(at, at + 2).toIntOrNull(16) ?: break
                val value = d.decodeToString(at + 2, at + 8).toIntOrNull(16) ?: break
                at += 8
                if (key < 0 || value < 0 || at + key + value > d.size) break
                out[d.decodeToString(at, at + key)] = d.copyOfRange(at + key, at + key + value)
                at += key + value
            }
            return out
        }
    }
}

/** Borescopes that send `BoundaryS` … `BoundaryE` over TCP; one byte in the middle of each picture is inverted. */
internal suspend fun boundaryFrames(host: String, port: Int, onPicture: suspend (ByteArray) -> Unit): Unit = withTcp(host, port) { c ->
    while (true) {
        val head = c.input.readByteArray(9)
        while (head.decodeToString() != "BoundaryS") { head.copyInto(head, 0, 1); head[8] = c.input.readByteArray(1)[0] }
        val size = c.input.readByteArray(BOUNDARY_HEADER - 9).le32(13 - 9)
        if (size !in 4..4 * 1024 * 1024) throw CameraHttpException("Unexpected answer")
        val b = c.input.readByteArray(size)
        b[size / 2] = b[size / 2].toInt().inv().toByte()
        trimJpeg(b)?.let { onPicture(it) }
    }
}

private const val BOUNDARY_HEADER = 41

/** Told along with the pictures; asking apart would disturb them. */
internal object ScopeBatteries {
    private val percent = MutableStateFlow<Map<String, Int>>(emptyMap())
    fun set(host: String, v: Int) = percent.update { if (it[host] == v) it else it + (host to v) }
    fun get(host: String): Int? = percent.value[host]
}

/** What a scope that answers tells about itself; null when none does. */
internal class ScopeAnswer(val battery: Int?)

/** Anybody can send to our port. Only told apart where [host] is an address, as it nearly always is. */
private fun sentBy(from: InetSocketAddress?, host: String): Boolean =
    // Not `hostname`: that may look the name up first. As text it is "name/address:port".
    from == null || host.any { it != '.' && !it.isDigit() } || from.toString().substringAfterLast('/').substringBeforeLast(':') == host

internal suspend fun scopeAnswer(host: String, port: Int, waitMs: Long = 2_500): ScopeAnswer? {
    val talk = ScopeKind.of(port).talk() ?: return runCatchingCancellable {
        withTcp(host, port) { c -> withTimeoutOrNull(waitMs) { c.input.readByteArray(9).decodeToString() } }?.takeIf { it == "BoundaryS" }?.let { ScopeAnswer(null) }
    }.getOrNull()
    talk.asking = true
    try {
        return withUdp(talk.localPort) { s ->
            val send: ScopeSend = { d, p -> s.sendBytes(d, InetSocketAddress(host, if (p == 0) port else p)) }
            val local = (s.localAddress as InetSocketAddress).port
            var last: ScopeAnswer? = null
            withTimeoutOrNull(waitMs) {
                // Those that tell their battery get the time to do so.
                val batteryPort = talk is SoulearTalk || talk is EarVisionTalk
                var until = Long.MAX_VALUE
                val knocking = launch { while (true) { talk.knock(send, local, idle = true); delay(400) } }
                try {
                    while (currentTimeMillis() < until) {
                        val g = withTimeoutOrNull(500) { s.receive() } ?: continue
                        val from = g.address as? InetSocketAddress
                        val d = g.packet.readByteArray()
                        if (!sentBy(from, host)) continue
                        if (!talk.knows(d, from?.port ?: 0)) continue
                        talk.feed(d, from?.port ?: 0, send)
                        if (last == null) until = if (batteryPort) currentTimeMillis() + 800 else 0
                        last = ScopeAnswer(talk.battery)
                        if (talk.battery != null) break
                    }
                } finally {
                    knocking.cancel()
                }
            }
            withContext(NonCancellable) { runCatching { talk.bye(send) } }
            last
        }
    } finally {
        talk.close()
    }
}

fun scopeFrames(url: String): Flow<ByteArray> = channelFlow {
    val a = CameraAddress(url, ScopeKind.WIFIVIEW.port)
    val talk = ScopeKind.of(a.port).talk()
    var last = 0L
    suspend fun show(p: ByteArray) { last = currentTimeMillis(); RtspJpegActivity.mark(url); send(p); talk?.battery?.let { ScopeBatteries.set(a.host, it) } }
    RtspJpegActivity.mark(url)
    if (talk == null) { watchingPictures({ last }) { boundaryFrames(a.host, a.port, ::show) }; return@channelFlow }
    try {
        withUdp(talk.localPort) { s ->
            val say: ScopeSend = { d, p -> s.sendBytes(d, InetSocketAddress(a.host, if (p == 0) a.port else p)) }
            val local = (s.localAddress as InetSocketAddress).port
            // Knocks and answers change the same counters.
            val lock = Mutex()
            try {
                watchingPictures({ last }) {
                    val knocking = launch {
                        while (true) { lock.withLock { talk.knock(say, local, idle = currentTimeMillis() - last > 1_000) }; delay(talk.everyMs) }
                    }
                    try {
                        while (true) {
                            val g = s.receive()
                            val d = g.packet.readByteArray()
                            if (!sentBy(g.address as? InetSocketAddress, a.host)) continue
                            val from = (g.address as? InetSocketAddress)?.port ?: 0
                            lock.withLock { talk.feed(d, from, say) }.forEach { show(it) }
                        }
                        @Suppress("UNREACHABLE_CODE") Unit
                    } finally {
                        knocking.cancel()
                    }
                }
            } finally {
                withContext(NonCancellable) { withTimeoutOrNull(300) { runCatching { talk.bye(say) } } }
            }
        }
    } finally {
        talk.close()
    }
}

/** For adding by hand: what the makers' apps are called, and where their cameras are. */
class ScopeModel(val name: String, val host: String, val port: Int)

val SCOPE_MODELS: List<ScopeModel> = listOf(
    ScopeKind.WIFIVIEW to "Wifiview", ScopeKind.ITIMO to "iTiMO", ScopeKind.SOULEAR to "Soulear / inskam", ScopeKind.NE3 to "HNDEC NE3", ScopeKind.NE7 to "HNDEC NE7",
    ScopeKind.EARVISION to "EarVision", ScopeKind.JOYHONEST to "Maxsee / MAX-VIEW", ScopeKind.ETEQ to "WIFI TOOL", ScopeKind.DEPSTECH to "Depstech", ScopeKind.BOUNDARY to "Borescope 7060",
).map { (k, name) -> ScopeModel(name, k.host, k.port) }
