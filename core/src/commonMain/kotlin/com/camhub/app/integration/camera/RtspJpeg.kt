package com.camhub.app.integration.camera

import com.camhub.app.integration.camera.v720.ALaw
import com.camhub.app.integration.net.TcpConnection
import com.camhub.app.integration.net.TcpConnector
import com.camhub.app.platform.currentTimeMillis
import com.camhub.app.platform.secureRandomBytes
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.BoundDatagramSocket
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.aSocket
import io.ktor.utils.io.readByte
import io.ktor.utils.io.readByteArray
import io.ktor.utils.io.readUTF8Line
import io.ktor.utils.io.writeByteArray
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray
import kotlin.random.Random

/** The video track of an RTSP answer (SDP). */
internal data class RtspVideo(val payloadType: Int, val isJpeg: Boolean, val control: String?, val sound: RtspSound? = null, val codec: String? = null)
/** Its sound track, when it is one we can play: G.711, 8 kHz, one channel. */
internal data class RtspSound(val payloadType: Int, val aLaw: Boolean, val control: String?)

internal fun parseSdpVideo(sdp: String): RtspVideo? {
    val lines = sdp.lines().map(String::trim)
    /** Payload type, codec as in `a=rtpmap` (`JPEG/90000`), control address. */
    fun track(kind: String): Triple<Int, String?, String?>? {
        val start = lines.indexOfFirst { it.startsWith("m=$kind") }.takeIf { it >= 0 } ?: return null
        val media = lines.drop(start + 1).takeWhile { !it.startsWith("m=") }
        val type = lines[start].split(' ').getOrNull(3)?.toIntOrNull() ?: return null
        return Triple(
            type, media.firstOrNull { it.startsWith("a=rtpmap:$type ") }?.substringAfter(' ')?.trim()?.uppercase(),
            media.firstOrNull { it.startsWith("a=control:") }?.substringAfter(':')?.trim(),
        )
    }
    val sound = track("audio")?.let { (type, codec, control) ->
        when (codec?.removeSuffix("/1") ?: when (type) { 0 -> "PCMU/8000"; 8 -> "PCMA/8000"; else -> "" }) {
            "PCMU/8000" -> RtspSound(type, aLaw = false, control)
            "PCMA/8000" -> RtspSound(type, aLaw = true, control)
            else -> null
        }
    }
    return track("video")?.let { (type, codec, control) -> RtspVideo(type, codec?.startsWith("JPEG/") ?: (type == 26), control, sound, codec) }
}

internal fun rtspControlUrl(base: String, control: String?): String = when {
    control.isNullOrEmpty() || control == "*" -> base
    control.startsWith("rtsp://", ignoreCase = true) -> control
    else -> base.trimEnd('/') + "/" + control.trimStart('/')
}

internal class RtspReply(val status: Int, val headers: Map<String, String>, val body: String, val challenges: List<String> = emptyList())
/** The camera takes the request but sends no picture this way. */
private class NoPictureException : Exception("The camera sends no picture")

/** One RTSP connection to [address], which may carry a login. */
internal class RtspSession(private val conn: TcpConnection, address: String) {
    private val login = splitCredentials(address)
    private val url = login.url
    private var challenges: List<String>? = null
    private val writeLock = Mutex()
    private var cseq = 0
    private var session: String? = null

    suspend fun send(method: String, target: String = url, vararg headers: String) = writeLock.withLock {
        val lines = listOf("$method $target RTSP/1.0", "CSeq: ${++cseq}", "User-Agent: CamHub") + listOfNotNull(session?.let { "Session: $it" }, authorization(method, target)?.let { "Authorization: $it" }) + headers
        conn.output.writeByteArray((lines.joinToString("\r\n") + "\r\n\r\n").encodeToByteArray())
        conn.output.flush()
    }

    private fun authorization(method: String, target: String): String? {
        val asked = challenges ?: return null
        val user = login.username ?: return null
        return asked.firstNotNullOfOrNull(DigestAuth::parseChallenge)?.let { DigestAuth.authorization(it, user, login.password.orEmpty(), method, target, secureRandomBytes(8).toHex()) }
            ?: basicAuthorization(user, login.password.orEmpty()).also { DigestHosts.checkBasic(hostPortOf(url)?.let { (h, p) -> "$h:$p" }.orEmpty()) }
    }

    /** Reads up to the next answer; media that arrives in between on the same connection goes to [onMedia]. */
    suspend fun read(onMedia: suspend (channel: Int, packet: ByteArray) -> Unit = { _, _ -> }): RtspReply {
        val input = conn.input
        while (true) {
            val first = input.readByte().toInt()
            if (first == '$'.code) {
                val channel = input.readByte().toInt() and 0xFF
                val length = input.readByteArray(2).let { ((it[0].toInt() and 0xFF) shl 8) or (it[1].toInt() and 0xFF) }
                onMedia(channel, input.readByteArray(length))
                continue
            }
            if (first == '\r'.code || first == '\n'.code) continue
            suspend fun line() = input.readUTF8Line(8 * 1024) ?: throw CameraHttpException("Stream ended")
            val status = (first.toChar() + line()).split(' ').getOrNull(1)?.toIntOrNull()
            val challenges = mutableListOf<String>()
            val headers = buildMap {
                while (size < 64) { val l = line(); if (l.isEmpty()) break; if (l.startsWith("WWW-Authenticate:", ignoreCase = true)) challenges += l.substringAfter(':').trim(); put(l.substringBefore(':').trim().lowercase(), l.substringAfter(':').trim()) }
            }
            val length = (headers["content-length"]?.toIntOrNull() ?: 0).coerceIn(0, 64 * 1024)
            val body = input.readByteArray(length).decodeToString()
            headers["session"]?.let { session = it.substringBefore(';').trim() }
            return RtspReply(status ?: throw CameraHttpException("Not an RTSP camera"), headers, body, challenges)
        }
    }

    suspend fun request(method: String, target: String = url, vararg headers: String, onMedia: suspend (channel: Int, packet: ByteArray) -> Unit = { _, _ -> }): RtspReply {
        suspend fun once() = withTimeoutOrNull(5_000) { send(method, target, *headers); read(onMedia) } ?: throw CameraHttpException("Camera did not answer")
        val r = once()
        if (r.status != 401 || login.username == null || challenges != null) return r
        challenges = r.challenges
        return once()
    }

    suspend fun describe(): Pair<RtspVideo, String> {
        val r = request("DESCRIBE", url, "Accept: application/sdp")
        if (r.status == 401) throw LoginRefusedException(if (login.username == null) "The camera asks for a password" else "Wrong user name or password")
        if (r.status != 200) throw CameraHttpException("Camera answered RTSP ${r.status}")
        return (parseSdpVideo(r.body) ?: throw CameraHttpException("The camera offers no video")) to
            (r.headers["content-base"] ?: r.headers["content-location"] ?: url)
    }
}

internal suspend fun <T> withRtsp(url: String, block: suspend (RtspSession) -> T): T {
    val (host, port) = hostPortOf(url) ?: throw CameraHttpException("Bad address")
    val connector = TcpConnector()
    try {
        val conn = withTimeoutOrNull(4_000) { connector.connect(host, port) } ?: throw CameraHttpException("Camera not answering")
        try { return block(RtspSession(conn, url)) } finally { conn.close() }
    } finally {
        connector.close()
    }
}

internal suspend fun rtspVideo(url: String): RtspVideo = withRtsp(url) { it.describe().first }

/** Whether there is a video at [url], which may carry a login; throws [LoginRefusedException] when that is not taken. */
internal suspend fun rtspAnswers(url: String): Boolean {
    return withRtsp(url) { r ->
        val answer = r.request("DESCRIBE", splitCredentials(url).url, "Accept: application/sdp")
        if (answer.status == 401) throw LoginRefusedException()
        answer.status == 200 && "m=video" in answer.body
    }
}

/** The camera at [url] gives no video without user name and password. */
internal suspend fun rtspWantsLogin(url: String): Boolean = runCatchingCancellable { rtspVideo(url) }.exceptionOrNull() is LoginRefusedException

/** When a stream of this address last connected or gave a picture: meanwhile nobody needs to disturb a one-client camera with a health check. */
internal object RtspJpegActivity {
    private val last = MutableStateFlow<Map<String, Long>>(emptyMap())
    fun mark(url: String) = last.update { it + (url to currentTimeMillis()) }
    fun isActive(url: String) = last.value[url]?.let { currentTimeMillis() - it < 15_000 } == true
}

/** Sound of the running streams, per address; it comes along with the pictures and never opens a connection by itself. */
internal object RtspSounds {
    private val flows = MutableStateFlow<Map<String, MutableSharedFlow<ShortArray>>>(emptyMap())
    fun of(url: String): MutableSharedFlow<ShortArray> =
        flows.updateAndGet { if (url in it) it else it + (url to MutableSharedFlow(extraBufferCapacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)) }.getValue(url)
}

/** G.711 µ-law byte → 16-bit sample. */
internal fun decodeULaw(b: Int): Short {
    val u = b.inv() and 0xFF
    val t = (((u and 0x0F) shl 3) + 0x84) shl ((u and 0x70) shr 4)
    return (if (u and 0x80 != 0) 0x84 - t else t - 0x84).toShort()
}

/** Addresses that gave no picture either way once their sound was asked for too: the next try goes without sound. */
private val soundless = MutableStateFlow<Set<String>>(emptySet())

/** Addresses that stayed dark over TCP but worked over UDP: go there directly next time. */
private val udpOnly = MutableStateFlow<Set<String>>(emptySet())

/**
 * Live JPEG pictures from an RTSP camera whose video is motion-JPEG, which the platform players cannot show.
 * Media comes through the RTSP connection; if the camera refuses that or sends nothing, over UDP.
 * [even] shows them at the pace they were taken; [onLost] hears of every picture that came with a hole.
 */
fun rtspJpegFrames(url: String, udpFirst: Boolean = false, even: Boolean = false, onLost: () -> Unit = {}): Flow<ByteArray> = channelFlow {
    var shown = false
    var askedSound = false
    val playout = Playout()
    val waiting = Channel<Pair<Long, ByteArray>>(16, BufferOverflow.DROP_OLDEST)
    val showing = if (!even) null else launch { for ((due, jpeg) in waiting) { delay(due - currentTimeMillis()); send(jpeg) } }
    val emit: suspend (ByteArray, Int) -> Unit = { jpeg, time ->
        shown = true
        RtspJpegActivity.mark(url)
        if (even) waiting.trySend(playout.due(time, currentTimeMillis()) to jpeg) else send(jpeg)
    }
    try {
        if (udpFirst) try {
            play(url, udp = true, { askedSound = true }, onLost, emit)
        } catch (_: NoPictureException) {
            // TCP, then.
        }
        if (url !in udpOnly.value) try {
            play(url, udp = false, { askedSound = true }, onLost, emit)
        } catch (_: NoPictureException) {
            // Fall through to UDP.
        }
        try {
            play(url, udp = true, { askedSound = true }, onLost) { jpeg, time -> if (url !in udpOnly.value) udpOnly.update { s -> s + url }; emit(jpeg, time) }
        } catch (e: NoPictureException) {
            // Another camera on the same address, perhaps: start over with TCP.
            udpOnly.update { it - url }
            throw e
        }
    } catch (e: Exception) {
        if (e !is CancellationException && !shown) soundless.update { if (askedSound) it + url else it - url }
        throw e
    } finally {
        showing?.cancel()
    }
}

private suspend fun play(url: String, udp: Boolean, onAskSound: () -> Unit, onLost: () -> Unit, emit: suspend (ByteArray, Int) -> Unit): Unit = withRtsp(url) { rtsp ->
    val (video, base) = rtsp.describe()
    RtspJpegActivity.mark(url)
    if (!video.isJpeg) throw CameraHttpException("The camera's video is not JPEG")
    val track = rtspControlUrl(base, video.control)
    val pictures = RtpJpegAssembler(video.payloadType)
    var lastPicture = 0L
    val sound = video.sound?.takeIf { url !in soundless.value && it.control != null }
    val soundTrack = rtspControlUrl(base, sound?.control)
    val sounds = RtspSounds.of(url)
    fun heard(packet: ByteArray) {
        val p = RtpPacket.of(packet)?.takeIf { it.type == sound?.payloadType } ?: return
        sounds.tryEmit(ShortArray(p.end - p.start) { i -> packet[p.start + i].toInt().let { if (sound!!.aLaw) ALaw.decodeSample(it).toShort() else decodeULaw(it) } })
    }
    /** The picture matters more: whatever goes wrong here, go on without sound. */
    suspend fun setupSound(transport: String): RtspReply? =
        if (sound == null) null else runCatchingCancellable { onAskSound(); rtsp.request("SETUP", soundTrack, transport) }.getOrNull()?.takeIf { it.status == 200 }
    suspend fun media(packet: ByteArray) {
        val before = pictures.lost
        val jpeg = pictures.feed(packet)
        if (pictures.lost != before) onLost()
        if (jpeg != null) { lastPicture = currentTimeMillis(); emit(jpeg, pictures.seen ?: 0) }
    }

    if (!udp) try {
        val setup = rtsp.request("SETUP", track, "Transport: RTP/AVP/TCP;unicast;interleaved=0-1")
        fun RtspReply.channel() = headers["transport"]?.let { Regex("interleaved=(\\d+)").find(it) }?.groupValues?.get(1)?.toIntOrNull()
        val channel = setup.channel()
        if (setup.status != 200 || channel == null) throw NoPictureException()
        val soundChannel = setupSound("Transport: RTP/AVP/TCP;unicast;interleaved=2-3")?.channel()
        playing(rtsp, base, { lastPicture }) {
            while (true) rtsp.read { ch, packet -> if (ch == channel) media(packet) else if (ch == soundChannel) heard(packet) }.also(::requireOk)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // Refused, silent or hung up before the first picture: worth a try over UDP.
        throw if (lastPicture == 0L) NoPictureException() else e
    } else {
        val selector = SelectorManager(Dispatchers.IO)
        try {
            val (rtp, rtcp) = udpPair(selector)
            rtp.use { rtcp.use {
                val port = (rtp.localAddress as InetSocketAddress).port
                requireOk(rtsp.request("SETUP", track, "Transport: RTP/AVP;unicast;client_port=$port-${port + 1}"))
                val soundSockets = if (sound == null) null else udpPair(selector)
                try {
                    soundSockets?.let { (s, _) -> (s.localAddress as InetSocketAddress).port.let { setupSound("Transport: RTP/AVP;unicast;client_port=$it-${it + 1}") } }
                    playing(rtsp, base, { lastPicture }) {
                        launch { while (true) requireOk(rtsp.read()) }
                        soundSockets?.let { (s, _) -> launch { while (true) heard(s.receive().packet.readByteArray()) } }
                        while (true) media(rtp.receive().packet.readByteArray())
                    }
                } finally {
                    soundSockets?.toList()?.forEach { it.close() }
                }
            } }
        } finally {
            selector.close()
        }
    }
}

private fun requireOk(r: RtspReply) {
    // Keep-alives may be answered "not implemented": only a lost session matters.
    if (r.status == 454) throw CameraHttpException("Stream ended")
}

/** Starts playing and runs [receive] with keep-alives, until pictures stop. */
private suspend fun playing(rtsp: RtspSession, base: String, lastPicture: () -> Long, receive: suspend CoroutineScope.() -> Unit): Unit = try { coroutineScope {
    rtsp.send("PLAY", base, "Range: npt=0.000-")
    val started = currentTimeMillis()
    launch {
        var ticks = 0
        while (true) {
            delay(1_000)
            val last = lastPicture()
            if (last == 0L && currentTimeMillis() - started > 6_000) throw NoPictureException()
            if (last != 0L && currentTimeMillis() - last > 10_000) throw CameraHttpException("The picture stopped")
            if (++ticks % 20 == 0) rtsp.send("OPTIONS", base)
        }
    }
    receive()
} } finally {
    // A camera that serves one viewer must not keep the place for us.
    withContext(NonCancellable) { withTimeoutOrNull(500) { runCatching { rtsp.send("TEARDOWN", base) } } }
}

/** RTP wants an even port with its control port right above. */
private suspend fun udpPair(selector: SelectorManager): Pair<BoundDatagramSocket, BoundDatagramSocket> {
    repeat(20) {
        val port = Random.nextInt(10_000, 30_000) * 2
        val rtp = runCatchingCancellable { aSocket(selector).udp().bind(InetSocketAddress("0.0.0.0", port)) { receiveBufferSize = 1 shl 20 } }.getOrNull() ?: return@repeat
        runCatchingCancellable { aSocket(selector).udp().bind(InetSocketAddress("0.0.0.0", port + 1)) }.onSuccess { return rtp to it }
        rtp.close()
    }
    throw CameraHttpException("No free network port")
}
