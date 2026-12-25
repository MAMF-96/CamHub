package com.camhub.app.integration.camera

import com.camhub.app.integration.net.TcpConnection
import com.camhub.app.platform.aesCfb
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

/**
 * Reolink's own protocol ("Baichuan"), TCP 9000: works on mains-powered models even when RTSP and ONVIF are switched off.
 * XML commands, scrambled or AES-coded with a key made of the password; H.264 / H.265 video on the same connection.
 */
internal object Reolink {
    const val PORT = 9000
    const val LOGIN = 1
    const val VIDEO = 3
    const val VIDEO_STOP = 4
    const val PTZ = 18
    const val ALARMS = 31
    const val ALARM = 33
    const val PING = 93
    const val HOST_CHANNEL = 250

    private val MAGIC = hexBytes("F0DEBC0A")
    private val KEY = hexBytes("1F2D3C4B5A6978FF")
    private val IV = "0123456789abcdef".encodeToByteArray()

    fun scramble(data: ByteArray, offset: Int) = ByteArray(data.size) { i -> (data.u8(i) xor KEY.u8((offset + i) % 8) xor (offset and 0xFF)).toByte() }
    fun hash(text: String) = md5Hex(text).uppercase().take(31)
    fun aesKey(nonce: String, password: String) = hash("$nonce-$password").take(16).encodeToByteArray()
    fun aes(key: ByteArray, data: ByteArray, encrypt: Boolean) = if (data.isEmpty()) data else aesCfb(key, IV, data, encrypt)
    fun xmlValue(xml: String, tag: String): String? = Regex("<$tag>([^<]*)</$tag>").find(xml)?.groupValues?.get(1)

    /** [extension]: length of the part before the payload. */
    fun header(command: Int, length: Int, channel: Int, number: Int, legacy: Boolean = false, extension: Int = 0, small: Boolean = false) =
        MAGIC + le32Bytes(command) + le32Bytes(length) + byteArrayOf(channel.toByte(), if (small) 1 else 0) + le16Bytes(number) +
            if (legacy) hexBytes("12DC1465") else hexBytes("00001464") + le32Bytes(extension)

    class Message(val command: Int, val channel: Int, val status: Int, val short: Boolean, val split: Int, val body: ByteArray)

    suspend fun read(c: TcpConnection): Message {
        val h = c.input.readByteArray(20)
        val size = h.le32(8)
        if (!h.copyOf(4).contentEquals(MAGIC) || size !in 0..MAX_BODY) throw CameraHttpException("Unexpected answer")
        val short = h.u8(18) == 0x14 && (h.u8(19) == 0x65 || h.u8(19) == 0x66)
        val split = if (short) 0 else c.input.readByteArray(4).le32(0)
        return Message(h.le32(4), h.u8(12), h.le16(16), short, split.coerceIn(0, size), c.input.readByteArray(size))
    }

    private const val MAX_BODY = 8 * 1024 * 1024

    /** Asks for the login challenge. */
    suspend fun nonce(c: TcpConnection): String {
        c.output.writeByteArray(header(LOGIN, 0, HOST_CHANNEL, 1, legacy = true)); c.output.flush()
        val m = withTimeoutOrNull(4_000) { read(c) } ?: throw CameraHttpException("Camera not answering")
        val xml = if (m.body.decodeToString().startsWith("<?xml")) m.body.decodeToString() else scramble(m.body, m.channel).decodeToString()
        return xmlValue(xml, "nonce") ?: throw CameraHttpException(
            if (xmlValue(xml, "sigVer") == "v3") "This camera is bound to a Reolink account, which blocks other apps. Reset it and set it up as a local device" else "Unexpected answer",
        )
    }
}

/** Cuts the media stream into video units. */
internal class ReolinkMedia {
    private var data = ByteArray(0)

    fun feed(chunk: ByteArray): List<ByteArray> {
        data += chunk
        val out = mutableListOf<ByteArray>()
        var at = 0
        while (data.size - at >= 8) {
            // Text tags like "00dc" (video) or "05wb" (sound), and "1001" / "1002" for the stream's data sheet.
            val tag = data.decodeToString(at, at + 4)
            val length = when {
                tag == "1001" || tag == "1002" -> 32
                isVideo(tag) -> {
                    if (data.size - at < 24) break
                    val size = data.le32(at + 8)
                    val extra = data.le32(at + 12)
                    if (size !in 0..MAX || extra !in 0..4096) { at++; continue }
                    val total = 24 + extra + (size + 7) / 8 * 8
                    if (data.size - at < total) break
                    out += data.copyOfRange(at + 24 + extra, at + 24 + extra + size)
                    total
                }
                tag == "05wb" || tag == "01wb" -> 8 + (data.le16(at + 4) + 7) / 8 * 8
                else -> { at++; continue }
            }
            if (data.size - at < length) break
            at += length
        }
        data = data.copyOfRange(at, data.size)
        return out
    }

    private fun isVideo(tag: String) = (tag.endsWith("dc")) && tag[0] == '0' && tag[1].isDigit()
    private companion object { const val MAX = 8 * 1024 * 1024 }
}

/** A logged-in connection. */
internal class ReolinkLink(private val conn: TcpConnection) {
    private val writing = Mutex()
    private var number = 1
    private var key = ByteArray(0)
    var name: String? = null
        private set
    var bell = false
        private set
    /** How many cameras the recorder has room for; 1 = a camera. */
    var channels = 1
        private set

    private suspend fun send(command: Int, xml: String, channel: Int, aes: Boolean = true, extension: String = "", small: Boolean = false) = writing.withLock {
        fun code(s: String) = s.encodeToByteArray().let { if (it.isEmpty()) it else if (aes) Reolink.aes(key, it, true) else Reolink.scramble(it, channel) }
        val ext = code(extension)
        val body = code(xml)
        conn.output.writeByteArray(Reolink.header(command, ext.size + body.size, channel, ++number, extension = ext.size, small = small) + ext + body)
        conn.output.flush()
    }

    suspend fun login(user: String, password: String) {
        val nonce = Reolink.nonce(conn)
        key = Reolink.aesKey(nonce, password)
        send(
            Reolink.LOGIN,
            "$XML<body>\n<LoginUser version=\"1.1\">\n<userName>${Reolink.hash(user.ifEmpty { "admin" } + nonce)}</userName>\n<password>${Reolink.hash(password + nonce)}</password>\n<userVer>1</userVer>\n</LoginUser>\n" +
                "<LoginNet version=\"1.1\">\n<type>LAN</type>\n<udpPort>0</udpPort>\n</LoginNet>\n</body>\n",
            Reolink.HOST_CHANNEL, aes = false,
        )
        val reply = withTimeoutOrNull(6_000) { var m = Reolink.read(conn); while (m.command != Reolink.LOGIN) m = Reolink.read(conn); m } ?: throw CameraHttpException("The camera didn't answer the login")
        if (reply.status == 401) throw LoginRefusedException()
        if (reply.status !in OK) throw CameraHttpException("The camera refused the login (${reply.status})")
        val info = xmlOf(reply.body, reply.channel)
        name = Reolink.xmlValue(info, "deviceName") ?: Reolink.xmlValue(info, "typeInfo")
        bell = Reolink.xmlValue(info, "typeInfo")?.contains("doorbell", ignoreCase = true) == true
        channels = Reolink.xmlValue(info, "channelNum")?.toIntOrNull() ?: 1
    }

    private fun xmlOf(b: ByteArray, channel: Int): String =
        sequenceOf({ Reolink.aes(key, b, false) }, { Reolink.scramble(b, channel) }, { b }).map { it().decodeToString() }.firstOrNull { it.startsWith("<?xml") }.orEmpty()

    suspend fun startVideo(small: Boolean, channel: Int = 0) =
        send(Reolink.VIDEO, "$XML<body>\n<Preview version=\"1.1\">\n<channelId>$channel</channelId>\n<handle>${if (small) 256 else 0}</handle>\n<streamType>${if (small) "subStream" else "mainStream"}</streamType>\n</Preview>\n</body>\n", channel + 1, small = small)

    suspend fun stopVideo(small: Boolean, channel: Int = 0) =
        send(Reolink.VIDEO_STOP, "$XML<body>\n<Preview version=\"1.1\">\n<channelId>$channel</channelId>\n<handle>${if (small) 256 else 0}</handle>\n</Preview>\n</body>\n", channel + 1, small = small)

    suspend fun ping() = send(Reolink.PING, "", Reolink.HOST_CHANNEL)

    /** left, right, up, down, zoomInc, zoomDec or stop. */
    suspend fun turn(command: String, channel: Int = 0) {
        send(
            Reolink.PTZ, "$XML<body>\n<PtzControl version=\"1.1\">\n<channelId>$channel</channelId>\n<speed>32</speed>\n<command>$command</command>\n</PtzControl>\n</body>\n", channel + 1,
            extension = "$XML<Extension version=\"1.1\">\n<channelId>$channel</channelId>\n</Extension>\n",
        )
        val r = withTimeoutOrNull(3_000) { var m = Reolink.read(conn); while (m.command != Reolink.PTZ) m = Reolink.read(conn); m }
        if (r != null && r.status !in OK) throw CameraHttpException("The camera can't do that (${r.status})")
    }

    /** Channels are counted from 0. */
    suspend fun listen(said: (Int, CameraAlarm) -> Unit): Unit = coroutineScope {
        send(Reolink.ALARMS, "", Reolink.HOST_CHANNEL)
        val alive = launch { while (true) { delay(20_000); ping() } }
        try {
            while (true) {
                val m = withTimeoutOrNull(70_000) { Reolink.read(conn) } ?: throw CameraHttpException("Camera not answering")
                if (m.command != Reolink.ALARM || m.short) continue
                reolinkAlarms(xmlOf(m.body.copyOfRange(m.split, m.body.size), m.channel)).forEach { (c, a) -> said(c, a) }
            }
        } finally {
            alive.cancel()
        }
    }

    /** Next piece of the media stream; other messages are passed over. */
    suspend fun media(): ByteArray {
        while (true) {
            val m = Reolink.read(conn)
            if (m.command != Reolink.VIDEO || m.short) continue
            if (m.status !in OK && m.status != 0) throw CameraHttpException("The camera refused the video (${m.status})")
            if (m.split == 0) { if (m.body.isEmpty() || xmlOf(m.body.copyOf(minOf(m.body.size, 64)), m.channel).isNotEmpty()) continue; return m.body }
            if (m.split == m.body.size) continue
            val payload = m.body.copyOfRange(m.split, m.body.size)
            // Some code only the beginning of each piece.
            val coded = Reolink.xmlValue(xmlOf(m.body.copyOf(m.split), m.channel), "encryptLen")?.toIntOrNull()?.coerceIn(0, payload.size) ?: return payload
            return Reolink.aes(key, payload.copyOf(coded), false) + payload.copyOfRange(coded, payload.size)
        }
    }

    private companion object {
        const val XML = "<?xml version=\"1.0\" encoding=\"UTF-8\" ?>\n"
        val OK = setOf(200, 201, 300)
    }
}

/** "MD" is motion, "visitor" the bell; people and cars come in a field of their own. */
internal fun reolinkAlarms(xml: String): List<Pair<Int, CameraAlarm>> = Onvif.elements(xml, "AlarmEvent").flatMap { e ->
    val channel = Reolink.xmlValue(e.inner, "channelId")?.toIntOrNull() ?: return@flatMap emptyList()
    val status = Reolink.xmlValue(e.inner, "status").orEmpty()
    listOfNotNull(
        CameraAlarm.RING.takeIf { "visitor" in status },
        CameraAlarm.MOTION.takeIf { "MD" in status || Reolink.xmlValue(e.inner, "AItype").let { !it.isNullOrBlank() && it != "none" } },
    ).map { channel to it }
}

internal suspend fun <T> withReolink(url: String, block: suspend (ReolinkLink) -> T): T {
    val a = CameraAddress(url, Reolink.PORT)
    return withTcp(a.host, a.port) { c -> ReolinkLink(c).let { it.login(a.user, a.password); block(it) } }
}

fun reolinkFrames(url: String): Flow<ByteArray> = channelFlow {
    val (small, channel) = CameraAddress(url, Reolink.PORT).let { it.small to it.channel }
    withReolink(url) { link ->
        val media = ReolinkMedia()
        val pictures = VideoPictures()
        var last = 0L
        RtspJpegActivity.mark(url)
        try {
            watchingPictures({ last }) {
                link.startVideo(small, channel)
                val alive = launch { while (true) { delay(20_000); link.ping() } }
                try {
                    while (true) media.feed(link.media()).forEach { unit ->
                        if (last != 0L) last = currentTimeMillis()
                        pictures.feed(unit).forEach { last = currentTimeMillis(); RtspJpegActivity.mark(url); send(it) }
                    }
                    @Suppress("UNREACHABLE_CODE") Unit
                } finally {
                    alive.cancel()
                    withContext(NonCancellable) { withTimeoutOrNull(300) { runCatching { link.stopVideo(small, channel) } } }
                }
            }
        } finally {
            withContext(NonCancellable) { pictures.close() }
        }
    }
}
