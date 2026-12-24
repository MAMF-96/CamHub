package com.camhub.app.integration.camera

import com.camhub.app.discovery.FoundCamera
import com.camhub.app.discovery.FoundCameraKind
import com.camhub.app.integration.int
import com.camhub.app.model.IntegrationKind
import com.camhub.app.platform.currentTimeMillis
import io.ktor.network.sockets.BoundDatagramSocket
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.SocketAddress
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * PPPP ("iLnkP2P") mini cameras: X5, A9, "LookCam" / "YsxLite" / "FtyCamPro" apps and many more, spoken to directly over
 * UDP on the local network. Two dialects: XOR-coded packets with JSON commands, plain packets with binary commands.
 * Protocol facts and the XOR table come from the Apache-2.0 project aiopppp (see THIRD_PARTY_NOTICES.md).
 */
internal object Pppp {
    const val PORT = 32108
    const val SEARCH = 0x30
    const val PUNCH = 0x41
    const val READY = 0x42
    const val DATA = 0xD0
    const val DATA_ACK = 0xD1
    const val ALIVE = 0xE0
    const val ALIVE_ACK = 0xE1
    const val CLOSE = 0xF0
    const val COMMANDS = 0
    const val VIDEO = 1

    private val KEY = intArrayOf(0x69, 0x97, 0xCC, 0x19)
    private val TABLE = hexBytes(
        "7c9ce84a13dedcb22f2123e4307b3d8cbc0b270c3cf79ae7087196009785efc11fc4dba1c2ebd901faba3b05b81587832872d18b5ad6da9358feaacc6e1bf0a3" +
            "88ab43c00db545384f502266207f075b14981d9ba72ab9a8cbf1fc4947063eb10e043a945eee541134dd4df9ecc7c9e3781a6f706ba4bda95dd5f8e5bb26af42" +
            "37d8e1020aae5f1cc573094e6924906d12b319ad748a2940f52dbea559e0f479d24bce8982488425c6912ba2fb8fe9a6b09e3f65f603312eac0f952c5ced39b7" +
            "336c567eb4a0fd7a815351868d9f77ff6a80dfe2bf10d775645776f355cdd0c818e6364162cf99f2324c67606192cad3ea637d16b68ed46835c3529d46441e17",
    )

    fun packet(type: Int, payload: ByteArray = ByteArray(0)) = byteArrayOf(0xF1.toByte(), type.toByte()) + be16Bytes(payload.size) + payload

    /** Each byte depends on the coded byte before it. */
    private fun xor(data: ByteArray, encode: Boolean): ByteArray {
        var prev = 0
        return ByteArray(data.size) { i ->
            val out = data.u8(i) xor TABLE.u8((KEY[prev and 3] + prev) and 0xFF)
            prev = if (encode) out else data.u8(i)
            out.toByte()
        }
    }

    fun encode(data: ByteArray) = xor(data, true)
    fun decode(data: ByteArray) = xor(data, false)

    /** Type and payload, or null for something else. */
    fun parse(p: ByteArray): Pair<Int, ByteArray>? {
        if (p.size < 4 || p.u8(0) != 0xF1) return null
        // Some cameras pad their "alive" packets.
        return p.u8(1) to p.copyOfRange(4, minOf(p.size, 4 + p.be16(2)))
    }

    /** `ABCD-123456-EFGHI` as printed on the camera. */
    fun deviceId(punch: ByteArray): String? {
        if (punch.size < 12) return null
        val prefix = punch.decodeToString(0, 4).trimEnd('\u0000')
        val serial = (4 until 12).fold(0L) { a, i -> (a shl 8) or punch.u8(i).toLong() }
        val suffix = punch.decodeToString(12, minOf(punch.size, 20)).trimEnd('\u0000')
        return if (prefix.isNotEmpty() && (prefix + suffix).all(Char::isLetterOrDigit)) "$prefix-${serial.toString().padStart(6, '0')}-$suffix" else null
    }

    /** Payload coding of the binary dialect. */
    fun swapEncode(d: ByteArray): ByteArray = swap(d).let { it.copyOfRange(minOf(4, it.size), it.size) + it.copyOf(minOf(4, it.size)) }
    fun swapDecode(d: ByteArray): ByteArray = swap(d).let { val at = maxOf(0, it.size - 4); it.copyOfRange(at, it.size) + it.copyOf(at) }
    private fun swap(d: ByteArray) = ByteArray(d.size) { (d.u8(it) xor 1).toByte() }

    // Binary commands.
    const val LOGIN = 0x1020
    const val LOGIN_REPLY = 0x1120
    const val REBOOT = 0x1011
    const val STATUS = 0x1008
    const val STATUS_REPLY = 0x1108
    const val VIDEO_START = 0x3010
    const val VIDEO_STOP = 0x3011
    const val VIDEO_PARAM = 0x3018
    const val IR = 0x300A
    const val LIGHT = 0x300B
    const val PASS_THROUGH = 0x50FF
    const val PTZ_SET = 0x5049

    fun binaryCommand(command: Int, ticket: ByteArray, payload: ByteArray = ByteArray(0)) =
        byteArrayOf(0x11, 0x0A) + le16Bytes(command) + le16Bytes(payload.size + 4) + le16Bytes(if (command == LOGIN) 0xFF else 0) + ticket + swapEncode(payload)

    /** Direction 0 up, 1 down, 2 left, 3 right, 12 stop. */
    fun binaryPtz(direction: Int): ByteArray {
        val data = ByteArray(12).also { it[7] = direction.toByte() }
        return le32Bytes(12 + data.size) + be16Bytes(0x010A) + be16Bytes(PTZ_SET) + be16Bytes(data.size + 4) + be16Bytes(0xFFFF) + ByteArray(4) + data
    }

    // JSON commands.
    const val J_CHECK_USER = 100
    const val J_GET_PARMS = 101
    const val J_CONTROL = 102
    const val J_STREAM = 111
    const val J_PTZ = 128
    const val J_WHITE_LIGHT = 304
    private val names = mapOf(
        J_CHECK_USER to "check_user", J_GET_PARMS to "get_parms", J_CONTROL to "dev_control", J_STREAM to "stream", J_PTZ to "ptz_control", J_WHITE_LIGHT to "set_whiteLight",
    )

    fun jsonCommand(command: Int, user: String, password: String, vararg params: Pair<String, Int>): ByteArray {
        val json = JsonObject(
            mapOf<String, JsonElement>("pro" to JsonPrimitive(names.getValue(command)), "cmd" to JsonPrimitive(command)) + params.associate { it.first to JsonPrimitive(it.second) } +
                mapOf("user" to JsonPrimitive(user), "pwd" to JsonPrimitive(password), "devmac" to JsonPrimitive("0000")),
        ).toString().encodeToByteArray()
        return hexBytes("060AA080") + le32Bytes(json.size) + json
    }
}

/** Puts the numbered pieces of the video channel together again; a picture begins with a piece that carries a marker. */
internal class PpppPictures {
    private val pieces = HashMap<Long, ByteArray>()
    private val starts = ArrayDeque<Long>()
    private var last = -1L

    /** [index] counts to 65535 and starts over. Returns the finished picture, if this piece completes one. */
    fun feed(index: Int, data: ByteArray): ByteArray? {
        val at = if (last < 0) index + 0x10000L else last + (index - last.toInt()).toShort()
        if (at > last) last = at
        // Late copies of what was already shown, or lost in between.
        if (starts.isNotEmpty() && at < starts.first()) return null
        if (at in pieces) return null
        val begins = data.startsWithBytes(0x55, 0xAA, 0x15, 0xA8) && data.size >= HEADER
        if (begins) {
            starts += at
            starts.sort()
        } else if (starts.isEmpty()) return null
        pieces[at] = if (begins) data.copyOfRange(HEADER, data.size) else data
        // No picture is that big: its end got lost, or this is no camera.
        if (pieces.size > 4_000) { pieces.clear(); starts.clear() }
        while (starts.size >= 2) {
            val from = starts[0]
            val to = starts[1]
            val whole = (from until to).all { it in pieces }
            if (!whole && starts.size < 3) return null
            val picture = if (whole) ByteArray((from until to).sumOf { pieces.getValue(it).size }).also { out ->
                var o = 0
                (from until to).forEach { k -> pieces.getValue(k).let { it.copyInto(out, o); o += it.size } }
            } else null
            starts.removeFirst()
            pieces.keys.removeAll { it < to }
            if (picture != null && isJpeg(picture)) return picture
        }
        return null
    }

    private companion object { const val HEADER = 0x20 }
}

/** What a PPPP camera says about itself; null = it does not say. */
internal data class PpppStatus(val battery: Int?, val light: Boolean?, val ir: Boolean?)

/** One open session with a PPPP camera. */
internal class PpppLink(private val socket: BoundDatagramSocket, private val remote: SocketAddress, val json: Boolean, private val address: CameraAddress) {
    private val counter = Mutex()
    private var next = 0
    private val acks = MutableStateFlow<Set<Int>>(emptySet())
    private var ticket = ByteArray(4)
    private val replies = MutableStateFlow<Map<Int, CompletableDeferred<Any>>>(emptyMap())
    val ready = CompletableDeferred<Unit>()
    var onVideo: suspend (Int, ByteArray) -> Unit = { _, _ -> }

    private val user = address.user.ifEmpty { "admin" }
    private val password = if (address.user.isEmpty() && address.password.isEmpty()) (if (json) "6666" else "admin") else address.password

    suspend fun send(type: Int, payload: ByteArray = ByteArray(0)) =
        Pppp.packet(type, payload).let { socket.sendBytes(if (json) Pppp.encode(it) else it, remote) }

    /** Until the camera hangs up. */
    suspend fun receive() {
        while (true) {
            val d = socket.receive()
            if (d.address != remote) continue
            val raw = d.packet.readByteArray()
            val (type, body) = Pppp.parse(if (json) Pppp.decode(raw) else raw) ?: continue
            when (type) {
                Pppp.READY -> ready.complete(Unit)
                Pppp.ALIVE -> send(Pppp.ALIVE_ACK)
                Pppp.DATA_ACK -> if (body.size >= 6 && body.u8(1) == Pppp.COMMANDS) {
                    val seen = (4 until body.size - 1 step 2).map { body.be16(it) }
                    acks.update { (if (it.size > 200) emptySet() else it) + seen }
                }
                Pppp.CLOSE -> throw CameraHttpException("The camera ended the connection")
                Pppp.DATA -> if (body.size > 4) {
                    send(Pppp.DATA_ACK, byteArrayOf(0xD1.toByte(), body[1], 0, 1, body[2], body[3]))
                    val data = body.copyOfRange(4, body.size)
                    when (body.u8(1)) {
                        Pppp.VIDEO -> onVideo(body.be16(2), data)
                        Pppp.COMMANDS -> answered(data)
                    }
                }
            }
        }
    }

    private fun answered(data: ByteArray) {
        val (command, value) = when {
            data.startsWithBytes(0x06, 0x0A) && data.size > 8 -> {
                val o = runCatching { Json.parseToJsonElement(data.decodeToString(8, minOf(data.size.toLong(), 8 + (data.le32(4).toLong() and 0xFFFFFFFF)).toInt()).trimEnd('\u0000')) }.getOrNull() as? JsonObject ?: return
                (o.int("cmd") ?: return) to o
            }
            data.startsWithBytes(0x11, 0x0A) && data.size >= 12 -> {
                val payload = Pppp.swapDecode(data.copyOfRange(12, data.size))
                if (data.le16(2) == Pppp.LOGIN_REPLY && payload.size >= 8) ticket = payload.copyOfRange(4, 8)
                data.le16(2) to payload
            }
            else -> return
        }
        replies.value[command]?.complete(value)
    }

    /** Sent again until the camera confirms it: UDP loses packets. */
    private suspend fun command(data: ByteArray) {
        val index = counter.withLock { next++ and 0xFFFF }
        acks.update { it - index }
        repeat(6) {
            send(Pppp.DATA, byteArrayOf(0xD1.toByte(), Pppp.COMMANDS.toByte()) + be16Bytes(index) + data)
            val until = currentTimeMillis() + 500
            while (currentTimeMillis() < until) { if (index in acks.value) return; delay(20) }
        }
        throw CameraHttpException("The camera didn't take the command")
    }

    private suspend fun ask(reply: Int, data: ByteArray): Any? {
        val d = CompletableDeferred<Any>()
        replies.update { it + (reply to d) }
        command(data)
        return withTimeoutOrNull(4_000) { d.await() }
    }

    private suspend fun json(command: Int, vararg params: Pair<String, Int>) = command(Pppp.jsonCommand(command, user, password, *params))
    private suspend fun binary(command: Int, payload: ByteArray = ByteArray(0)) = command(Pppp.binaryCommand(command, ticket, payload))

    suspend fun login() {
        if (json) {
            val r = ask(Pppp.J_CHECK_USER, Pppp.jsonCommand(Pppp.J_CHECK_USER, user, password)) as? JsonObject ?: throw CameraHttpException("The camera didn't answer the login")
            if (r.int("result") != 0) throw LoginRefusedException()
        } else {
            // Some give a picture whatever the answer is.
            ask(Pppp.LOGIN_REPLY, Pppp.binaryCommand(Pppp.LOGIN, ticket, user.encodeToByteArray().copyOf(32) + password.encodeToByteArray().copyOf(128)))
        }
    }

    suspend fun video(on: Boolean) = when {
        json -> json(Pppp.J_STREAM, "video" to if (on) 1 else 0)
        on -> { binary(Pppp.VIDEO_PARAM, le32Bytes(1) + le32Bytes(2)); binary(Pppp.VIDEO_START) }
        else -> binary(Pppp.VIDEO_STOP)
    }

    suspend fun status(): PpppStatus {
        if (json) {
            val o = ask(Pppp.J_GET_PARMS, Pppp.jsonCommand(Pppp.J_GET_PARMS, user, password)) as? JsonObject
            return PpppStatus(percent(o.int("batValue")), o.int("lamp")?.let { it != 0 }, o.int("icut")?.let { it != 0 })
        }
        val p = ask(Pppp.STATUS_REPLY, Pppp.binaryCommand(Pppp.STATUS, ticket)) as? ByteArray
        return PpppStatus(p?.takeIf { it.size >= 8 }?.let { percent(it.le32(4)) }, null, null)
    }

    /** Some give percent, some the voltage of the (lithium) battery in mV. */
    private fun percent(v: Int?): Int? = when (v) {
        null -> null
        in 1..100 -> v
        in 3_000..4_400 -> ((v - 3_400) * 100 / 750).coerceIn(1, 100)
        else -> null
    }

    suspend fun light(on: Boolean) = if (json) json(Pppp.J_CONTROL, "lamp" to if (on) 1 else 0) else binary(Pppp.LIGHT)
    suspend fun whiteLight(on: Boolean) = json(Pppp.J_WHITE_LIGHT, "status" to if (on) 1 else 0)
    suspend fun ir(on: Boolean) = if (json) json(Pppp.J_CONTROL, "icut" to if (on) 1 else 0) else binary(Pppp.IR)
    suspend fun reboot() = if (json) json(Pppp.J_CONTROL, "reboot" to 1) else binary(Pppp.REBOOT)

    /** 0 up, 1 down, 2 left, 3 right. */
    suspend fun turn(direction: Int) = if (json) json(Pppp.J_PTZ, "parms" to 0, "value" to direction * 2) else binary(Pppp.PASS_THROUGH, Pppp.binaryPtz(direction))
    suspend fun stopTurning() {
        if (json) (0..3).forEach { json(Pppp.J_PTZ, "parms" to 0, "value" to it * 2 + 1) } else binary(Pppp.PASS_THROUGH, Pppp.binaryPtz(12))
    }
}

/** Asks [host] who it is until it answers. The reply says where to talk to and in which dialect. */
private suspend fun findPppp(socket: BoundDatagramSocket, host: String, port: Int, tries: Int = 8): Triple<SocketAddress, Boolean, ByteArray>? {
    val search = Pppp.packet(Pppp.SEARCH)
    val to = InetSocketAddress(host, port)
    repeat(tries) {
        socket.sendBytes(search, to)
        socket.sendBytes(Pppp.encode(search), to)
        withTimeoutOrNull(500) {
            while (true) {
                val d = socket.receive()
                punchOf(d.packet.readByteArray())?.let { (json, punch) -> return@withTimeoutOrNull Triple(d.address, json, punch) }
            }
            @Suppress("UNREACHABLE_CODE") null
        }?.let { return it }
    }
    return null
}

/** Is-JSON-dialect and device id bytes, when [raw] is the answer of a camera to a search. */
private fun punchOf(raw: ByteArray): Pair<Boolean, ByteArray>? {
    Pppp.parse(raw)?.let { (type, body) -> if (type == Pppp.PUNCH) return false to body }
    Pppp.parse(Pppp.decode(raw))?.let { (type, body) -> if (type == Pppp.PUNCH) return true to body }
    return null
}

/** The session that plays now, per address: these cameras serve one client at a time, so commands go through it. */
private val liveLinks = MutableStateFlow<Map<String, PpppLink>>(emptyMap())
private val openings = MutableStateFlow<Map<String, Mutex>>(emptyMap())
private fun opening(url: String): Mutex = openings.updateAndGet { if (url in it) it else it + (url to Mutex()) }.getValue(url)

/** Opens a session, logs in, runs [block] and closes it again. */
private suspend fun <T> withPppp(url: String, block: suspend (PpppLink) -> T): T = withUdp(0) { socket ->
    val address = CameraAddress(url, Pppp.PORT)
    val (remote, json, punch) = findPppp(socket, address.host, address.port) ?: throw CameraHttpException("Camera not answering")
    val link = PpppLink(socket, remote, json, address)
    coroutineScope {
        val receiver = launch { link.receive() }
        val alive = launch { while (isActive) { delay(10_000); link.send(Pppp.ALIVE) } }
        try {
            withTimeoutOrNull(8_000) {
                while (!link.ready.isCompleted) {
                    link.send(Pppp.PUNCH, punch)
                    if (!json) link.send(Pppp.READY, punch)
                    withTimeoutOrNull(1_000) { link.ready.await() }
                }
            } ?: throw CameraHttpException("The camera didn't open a connection")
            link.login()
            block(link)
        } finally {
            withContext(NonCancellable) { withTimeoutOrNull(300) { runCatching { link.send(Pppp.CLOSE) } } }
            receiver.cancel(); alive.cancel()
        }
    }
}

/** Runs [block] on the session that plays, or on one opened for it. */
internal suspend fun <T> pppp(url: String, block: suspend (PpppLink) -> T): T =
    liveLinks.value[url]?.let { block(it) } ?: opening(url).withLock { liveLinks.value[url]?.let { block(it) } ?: withPppp(url, block) }

fun ppppFrames(url: String): Flow<ByteArray> = channelFlow {
    // Never beside a short session for a command, and none beside this one: held until commands can go through it.
    val opening = opening(url)
    val mine = Any()
    opening.lock(mine)
    try { withPppp(url) { link ->
        val pictures = PpppPictures()
        var last = 0L
        liveLinks.update { it + (url to link) }
        opening.unlock(mine)
        RtspJpegActivity.mark(url)
        try {
            watchingPictures({ last }) {
                link.onVideo = { index, data -> pictures.feed(index, data)?.let { last = currentTimeMillis(); RtspJpegActivity.mark(url); send(it) } }
                link.video(true)
                while (true) {
                    delay(5_000)
                    if (currentTimeMillis() - last > 5_000) link.video(true)
                }
            }
        } finally {
            liveLinks.update { if (it[url] === link) it - url else it }
            withContext(NonCancellable) { withTimeoutOrNull(700) { runCatchingCancellable { link.video(false) } } }
        }
    } } finally {
        // Didn't get that far.
        if (opening.holdsLock(mine)) opening.unlock(mine)
    }
}

/** Calls out to all [hosts] at once: these cameras have no open TCP port a scan could find. */
internal suspend fun findPpppCameras(hosts: List<String>, port: Int = Pppp.PORT, waitMs: Long = 1_500): List<FoundCamera> = runCatchingCancellable {
    withUdp(0) { socket ->
        val search = Pppp.packet(Pppp.SEARCH)
        val coded = Pppp.encode(search)
        val asked: Map<SocketAddress, String> = hosts.associateBy { InetSocketAddress(it, port) }
        val found = mutableMapOf<String, FoundCamera>()
        coroutineScope {
            val listening = launch {
                while (true) {
                    val d = socket.receive()
                    val (_, punch) = punchOf(d.packet.readByteArray()) ?: continue
                    // As it was asked: "hostname" would ask the router for a name. Answers of others do not count.
                    val from = asked[d.address] ?: continue
                    found[from] = FoundCamera.of(FoundCameraKind.PPPP, from, port, Pppp.deviceId(punch) ?: IntegrationKind.PPPP.label)
                }
            }
            repeat(2) {
                asked.keys.forEach { runCatchingCancellable { socket.sendBytes(search, it); socket.sendBytes(coded, it) } }
                delay(waitMs / 2)
            }
            listening.cancel()
        }
        found.values.toList()
    }
}.getOrDefault(emptyList())
