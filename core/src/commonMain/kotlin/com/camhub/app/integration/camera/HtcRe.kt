package com.camhub.app.integration.camera

import com.camhub.app.debug.DebugLogger
import com.camhub.app.integration.camera.pv.PvFile
import com.camhub.app.integration.camera.pv.PvTransfer
import com.camhub.app.integration.net.TcpConnection
import com.camhub.app.integration.net.TcpConnector
import com.camhub.app.media.MediaSaver
import com.camhub.app.model.IntegrationConfig
import com.camhub.app.model.IntegrationKind
import com.camhub.app.model.SmartDevice
import com.camhub.app.platform.currentTimeMillis
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readByteArray
import io.ktor.utils.io.writeByteArray
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** It is there, but not on the Wi-Fi: worth trying the other one. */
class HtcReWifiException(message: String) : CameraHttpException(message)

/** The way to an HTC RE: it is woken over Bluetooth, then joins a Wi-Fi the phone opens for it or opens one itself. */
interface HtcReLink {
    /** Its address on that Wi-Fi, the likeliest first: what it said, what came by packet, what the phone gave it. May grow, may be wrong. */
    fun hosts(): List<String>
    /** For the user to read when none of them answers. */
    fun story(): String
    val alive: Boolean
    fun close()
}

/** What the platform can do about it; [phone] is null where that is nothing. */
interface HtcReLinks {
    /** Whether the app may use Bluetooth and Wi-Fi Direct; asks the user first if [ask]. */
    suspend fun allowed(ask: Boolean): Boolean
    /** Whether an HTC RE is in reach of Bluetooth. */
    suspend fun near(): Boolean
    /** Takes half a minute or more. Throws [LoginRefusedException] when the camera has another password, [HtcReWifiException] when only the Wi-Fi fails. */
    suspend fun open(password: String, own: Boolean): HtcReLink
    /** Which Wi-Fi worked last, remembered: the camera's own ("compatibility mode" in the maker's app) or the phone's. */
    var own: Boolean

    companion object {
        @Volatile var phone: HtcReLinks? = null
        /** Host of a camera that is reached this way; any other host is an address on the network. */
        const val HOST = "bluetooth"
        const val FACTORY_PASSWORD = "00000000"
        /** Start of the addresses on the Wi-Fi shared with the camera ("192.168.49."): not for the camera search, whose questions it would take for commands. */
        @Volatile var network: String? = null
    }
}

/** Pieces of the Bluetooth conversation (service A000) that need no Bluetooth. */
object HtcReBluetooth {
    /** By name, or service A000 first in the advertisement (behind the flags). */
    fun isRe(name: String?, advertisement: ByteArray?): Boolean =
        name?.contains("HTC GC", ignoreCase = true) == true || advertisement != null && advertisement.size > 7 && advertisement.u8(5) == 0 && advertisement.u8(6) == 0xA0

    /** Bundled news (AE01, AE02) start with what it is about; the rest is the value of that characteristic. */
    fun event(from: Int, value: ByteArray): Pair<Int, ByteArray>? =
        if (from != 0xAE01 && from != 0xAE02) from to value
        else if (value.isEmpty()) null
        else when (value.u8(0)) { 0x11 -> 0xA101; 0x22 -> 0xA202; 0x23 -> 0xA203; 0x24 -> 0xA204; 0x34 -> 0xA304; else -> null }?.let { it to value.copyOfRange(1, value.size) }

    /** SSID and password go in pieces of 18 bytes: length (top bit: the last one), offset, bytes. */
    fun pieces(value: ByteArray): List<ByteArray> = (value.indices step 18).map { at ->
        val n = minOf(18, value.size - at)
        byteArrayOf((n or if (at + n == value.size) 0x80 else 0).toByte(), at.toByte()) + value.copyOfRange(at, at + n)
    }

    /** The other way round, in whatever order they came; null while some are missing. */
    fun whole(pieces: List<ByteArray>): String? {
        val good = pieces.filter { it.size >= 2 && it.size >= 2 + (it.u8(0) and 127) }
        val end = good.firstOrNull { it.u8(0) and 128 != 0 }?.let { it.u8(1) + (it.u8(0) and 127) } ?: return null
        val all = ByteArray(end)
        var at = 0
        for (p in good.sortedBy { it.u8(1) }) {
            val n = p.u8(0) and 127
            if (p.u8(1) > at || p.u8(1) + n > end) return null
            p.copyInto(all, p.u8(1), 2, 2 + n)
            at = maxOf(at, p.u8(1) + n)
        }
        return if (at == end) all.decodeToString().trimEnd('\u0000') else null
    }

    /** Asks for a Wi-Fi of its own; name (A202) and password (A203) come in [pieces]. The country is the one the maker's app always gives here. */
    val OWN_WIFI = byteArrayOf(0, 1, 'W'.code.toByte(), 'T'.code.toByte())

    /** The maker's app sends it as it is, another app that works with a real camera ends it with a zero: the second form is for when the first is refused. */
    fun passwordForms(p: String): List<ByteArray> = (byteArrayOf(0) + p.encodeToByteArray()).let { listOf(it, it + 0) }

    /** Three pairs of `known, value`: battery %, plugged into a computer, on a charger. What it says about why it does not wake up. */
    fun asleep(v: ByteArray?): String {
        val battery = v?.getOrNull(1)?.toInt()?.takeIf { v.size == 6 && it in 0..100 }
        val usb = battery != null && v[3].toInt() != 0
        return "The camera does not wake up" + when {
            battery == null -> ". Charge it, and switch it off and on"
            battery <= 10 -> ": its battery is at $battery%. Charge it first"
            usb -> ". Unplug it from the computer (battery $battery%)"
            else -> " (battery $battery%). Switch it off and on, and close HTC's app on every phone"
        }
    }

    fun newPassword(p: String): ByteArray = byteArrayOf(1) + p.encodeToByteArray()

    /** 0 and 2: right, 1 and 3: wrong; below 2 it is still the factory's. */
    fun passwordRight(answer: ByteArray): Boolean = answer.isNotEmpty() && answer[0].toInt().let { it == 0 || it == 2 }

    fun country(code: String): ByteArray = code.uppercase().takeIf { c -> c.length == 2 && c.all { it in 'A'..'Z' } }.let { it ?: "US" }.let { byteArrayOf(1, 0, it[1].code.toByte(), it[0].code.toByte()) }

    /** Join a Wi-Fi as a client. */
    fun join(random: Int) = byteArrayOf(((random and 15 shl 4) or 1).toByte(), 4, 1)

    /** Up to this Bluetooth firmware it is asked whether it is awake before it is woken. */
    const val OLD_FIRMWARE = 2250

    /** `[?, status, address]`; "" = joined, address not said, null = not an answer. Throws when it could not join. */
    fun joined(v: ByteArray): String? {
        if (v.size < 2) return null
        if (v[1].toInt() != 0) throw CameraHttpException("The camera could not join the phone's Wi-Fi (${v.u8(1)})")
        return if (v.size < 6) "" else (2..5).joinToString(".") { v.u8(it).toString() }.takeIf { it != "0.0.0.0" }.orEmpty()
    }
}

/** It is there and said no. */
internal class HtcReRefusal(command: Int, private val code: Int) : CameraHttpException(
    when (code) {
        17, 53 -> "The camera is busy"
        20, 30 -> "The camera's memory card is full"
        49 -> "No memory card in the camera"
        50 -> "The camera's battery is too low"
        else -> "The camera refused ($command: $code)"
    },
) {
    /** For now only. */
    val busy get() = code == 17 || code == 53
}

internal data class HtcReSpace(val free: Long, val total: Long)

/**
 * HTC RE over TCP, little endian: commands go to [port], answers come from the next one, then events, files and thumbnails,
 * each on a connection of its own; it wants all five. One command at a time.
 */
internal class HtcRe private constructor(private val host: String, private val lines: List<TcpConnection>, private val connector: TcpConnector) {
    private val scope = CoroutineScope(Dispatchers.IO)
    private val mutex = Mutex()
    private var sequence = 0
    private val liveReady = MutableStateFlow(0)
    @Volatile var open = true
        private set
    var firmware = 0
        private set

    private class Frame(val flags: Int, val body: ByteArray)

    private suspend fun ByteReadChannel.frame(command: Int, number: Int): Frame {
        val h = readByteArray(16)
        val size = h.le32(4)
        if (h.le32(0) != command || h.le32(8) != number || size !in 16..MAX_FRAME) throw CameraHttpException("Unexpected answer")
        return Frame(h.le32(12), readByteArray(size - 16))
    }

    private suspend fun write(command: Int, body: ByteArray): Int {
        val number = sequence++
        lines[0].output.writeByteArray(htcReCommand(command, number, body))
        lines[0].output.flush()
        return number
    }

    /** Live picture on. */
    private val viewing = MutableStateFlow(false)
    private val holds = MutableStateFlow(0)
    val watched get() = viewing.value || holds.value > 0

    /** While it sends the live picture a real one does not answer to these, so the picture pauses. */
    private suspend fun <T> quietly(block: suspend () -> T): T {
        holds.update { it + 1 }
        try {
            withTimeoutOrNull(10_000) { viewing.first { !it } }
            return block()
        } finally {
            holds.update { it - 1 }
        }
    }

    fun frames(): Flow<ByteArray> = channelFlow {
        var before = false
        holds.map { it > 0 }.distinctUntilChanged().collectLatest { held ->
            if (held) return@collectLatest
            // More may follow, as with the previews of a list.
            if (before) delay(1_500)
            before = true
            // From here on others wait, or a time-lapse would start in between.
            viewing.value = true
            var begun = false
            try {
                // Started with its own button, perhaps.
                try { doing() } catch (_: HtcReRefusal) { }
                currentCoroutineContext().ensureActive()
                if (lapse) throw CameraHttpException("Time-lapse is running on the camera: the picture comes back when it is stopped")
                begun = true
                var count = 0
                var since = currentTimeMillis()
                var slow = 0
                val lost = MutableStateFlow(0)
                // UDP as in its own app: over TCP late pictures pile up.
                rtspJpegFrames(startView(), udpFirst = true, even = true, onLost = { lost.update { it + 1 } }).collect { p ->
                    send(p)
                    count++
                    val ms = currentTimeMillis() - since
                    if (ms >= 2_000) {
                        // One lost packet costs the whole picture: with smaller ones that happens less.
                        val holes = lost.getAndUpdate { 0 }
                        slow = if (holes * 8 > count) slow + 2 else if (count * 1_000L / ms < 12) slow + 1 else 0
                        count = 0; since += ms
                        // Takes a new start: no more questions than needed while the picture runs.
                        if (slow > 3 && !small) { small = true; this@channelFlow.launch { quietly { } } }
                    }
                }
            } finally {
                withContext(NonCancellable) { if (begun) runCatching { stopView() }; viewing.value = false }
            }
        }
    }
    /** The connection is too slow for the medium size. */
    private var small = false

    /** A file is on its way, which can take minutes. */
    @Volatile private var transferring = false
    private var stopLater = false

    /**
     * After anything but a refusal nobody knows what the next bytes belong to: hang up. With [limitMs] the answer is read
     * to its end even for somebody who has left, so that this need not happen.
     */
    private suspend fun <T : Any> alone(limitMs: Long?, block: suspend () -> T): T = mutex.withLock {
        if (!open) throw CameraHttpException("Camera not answering")
        var fine = false
        try {
            (if (limitMs == null) block() else withContext(NonCancellable) { withTimeoutOrNull(limitMs) { block() } } ?: throw CameraHttpException("Camera not answering")).also { fine = true }
        } catch (e: CancellationException) {
            // A line closed under a reader looks like a cancellation too.
            currentCoroutineContext().ensureActive()
            throw CameraHttpException("Camera not answering")
        } catch (e: HtcReRefusal) {
            fine = true
            throw e
        } finally {
            if (!fine) close()
        }
    }

    /** What follows the status byte. */
    private suspend fun ask(command: Int, body: ByteArray = ByteArray(0), timeoutMs: Long = 30_000): ByteArray {
        if (transferring) throw HtcReRefusal(command, 17)
        return alone(timeoutMs) { checked(command, lines[1].input.frame(command, write(command, body)).body, 0) }
    }

    private fun checked(command: Int, body: ByteArray, at: Int): ByteArray {
        val status = body.getOrNull(at)?.toInt()?.and(0xFF) ?: throw CameraHttpException("Unexpected answer")
        if (status != 0) throw HtcReRefusal(command, status)
        return body.copyOfRange(at + 1, body.size)
    }

    private suspend fun hello() {
        val r = ask(501, PHONE + le32Bytes(1), 10_000)
        if (r.size < 24 || !r.copyOf(16).contentEquals(CAMERA)) throw CameraHttpException("Not an HTC RE")
        firmware = r.le32(20)
        scope.launch {
            runCatchingCancellable {
                val events = lines[2].input
                while (true) {
                    // It says something every few seconds; when not, ask whether it is still there. That hangs up if it is not.
                    if (withTimeoutOrNull(30_000) { events.awaitContent(); true } == null) { try { doing() } catch (_: HtcReRefusal) { }; continue }
                    val h = events.readByteArray(12)
                    if (h.le32(4) !in 12..4_096) throw CameraHttpException("Unexpected answer")
                    events.readByteArray(h.le32(4) - 12)
                    if (h.le32(0) == LIVE_READY) liveReady.update { it + 1 }
                }
            }
            close()
        }
    }

    /** For taking pictures; "already so" is a refusal too. */
    suspend fun ready() { try { ask(222, byteArrayOf(2)) } catch (_: HtcReRefusal) { } }
    suspend fun photo() { ask(311, byteArrayOf(0)) }
    suspend fun record(on: Boolean) { if (on) ask(106, byteArrayOf(0)) else ask(107) }
    /** Never together with the live picture: the camera hangs. */
    suspend fun timelapse(on: Boolean) = quietly {
        if (on && firmware >= 7090) try { ask(261, byteArrayOf(2)) } catch (_: HtcReRefusal) { }
        ask(if (on) 327 else 328)
        lapse = on
    }
    @Volatile private var lapse = false

    /** Percent; on a charger the number stands one further on. */
    suspend fun battery(): Int? = ask(231).let { b -> if (b.isNotEmpty() && b.u8(0) == 255) b.getOrNull(1) else b.getOrNull(0) }?.toInt()?.takeIf { it in 0..100 }

    /** 0 nothing, 1 time-lapse, 2 recording, 3 playing, 4 working on a picture, 5 time-lapse paused. */
    suspend fun doing(): Int = ask(201).let { if (it.isEmpty()) 0 else it.u8(0) }.also { lapse = it == 1 || it == 5 }

    /** Null = this camera does not have it. */
    suspend fun setting(s: HtcReSetting): Int? = try { ask(s.get).getOrNull(0)?.toInt() } catch (e: HtcReRefusal) { if (e.busy) throw e else null }
    suspend fun settings(): Map<HtcReSetting, Int> = quietly { HtcReSetting.entries.mapNotNull { k -> setting(k)?.let { k to it } }.toMap() }
    suspend fun set(s: HtcReSetting, value: Int) { quietly { ask(s.set, byteArrayOf(value.toByte())) } }

    suspend fun space(): HtcReSpace? {
        // What is left per mode (5 bytes each) stands before it.
        val r = ask(213, byteArrayOf(0))
        return if (r.size < 16) null else HtcReSpace(r.le64(r.size - 16), r.le64(r.size - 8))
    }

    /** 24 pictures a second, medium size, strongest compression, as in its own app. Returns the RTSP address. */
    suspend fun startView(): String {
        val before = liveReady.value
        // Photo view; older ones know no other.
        if (firmware >= 7090) ask(261, byteArrayOf(0))
        ask(234, le16Bytes(2400)); ask(233, byteArrayOf(if (small) 1 else 2)); ask(235, byteArrayOf(2))
        val url = htcReLiveUrl(host, ask(130).decodeToString())
        withTimeoutOrNull(4_000) { liveReady.first { it != before } }
        return url
    }

    suspend fun stopView() { if (transferring) stopLater = true else ask(131) }

    /** Newest first, at most 200: the name of each takes a question of its own. */
    suspend fun files(): List<Pair<Int, PvFile>> = quietly {
        val list = ask(401, byteArrayOf(0) + le16Bytes(0) + le16Bytes(200) + 1)
        // Handle, time, date, type: the two in the middle as on a FAT disk.
        (0..list.size - 9 step 9).sortedByDescending { (list.le16(it + 6) shl 16).toUInt() or list.le16(it + 4).toUInt() }.take(200).mapNotNull { at ->
            val handle = list.le32(at)
            val file = try { htcReFile(ask(404, le32Bytes(handle)), list.le16(at + 6), list.le16(at + 4)) } catch (e: HtcReRefusal) { if (e.busy) throw e else null }
            file?.let { handle to it }
        }.also { if (it.isEmpty() && list.size >= 9) throw CameraHttpException("The camera does not tell its files") }
    }

    suspend fun delete(handle: Int) { quietly { ask(408, le32Bytes(handle) + le32Bytes(0)) } }

    suspend fun download(handle: Int, take: suspend (ByteArray) -> Unit) = quietly {
        try { pieces(405, lines[3], le32Bytes(handle) + le32Bytes(0), null) { transferring = true; take(it) } } finally { transferring = false }
        if (stopLater) { stopLater = false; runCatchingCancellable { stopView() } }
    }
    suspend fun thumbnail(handle: Int): ByteArray = quietly {
        var jpeg = ByteArray(0)
        pieces(402, lines[4], le32Bytes(handle), 20_000) { jpeg += it; if (jpeg.size > MAX_FRAME) throw CameraHttpException("Unexpected answer") }
        jpeg
    }

    /** Gives [take] a file in pieces, which come on [line]. */
    private suspend fun pieces(command: Int, line: TcpConnection, body: ByteArray, limitMs: Long?, take: suspend (ByteArray) -> Unit) = alone(limitMs) {
        val number = write(command, body)
        var at = 0
        while (true) {
            val f = withTimeoutOrNull(20_000) { line.input.frame(command, number) } ?: throw CameraHttpException("Camera not answering")
            if (f.flags == 0 && at == 0) { take(checked(command, f.body, 0)); break }
            if (f.flags and CANCELLED != 0) throw CameraHttpException("The camera broke off the download")
            // Offset and length count the status byte, which only the first piece has.
            if (f.body.size < 9 || f.body.le32(0) != at || f.body.le32(4) != f.body.size - 8) throw CameraHttpException("Unexpected answer")
            take(if (at == 0) checked(command, f.body, 8) else f.body.copyOfRange(8, f.body.size))
            at += f.body.size - 8
            if (f.flags and MORE == 0) break
        }
    }

    fun close() {
        if (!open) return
        open = false
        lines.forEach { runCatching { it.close() } }
        connector.close()
        scope.cancel()
        onClosed()
    }
    var onClosed: () -> Unit = {}

    companion object {
        const val PORT = 9000
        private const val LIVE_READY = 0x4012
        private const val MORE = 0x02000000
        private const val CANCELLED = 0x04000000
        private const val MAX_FRAME = 16 * 1024 * 1024
        /** How phone and camera recognise each other. */
        private val PHONE = hexBytes("87938286 82808f8f 86948883 f0f1f2f3")
        private val CAMERA = hexBytes("222d3526 2c253424 28362a25 f3f2f1f0")

        suspend fun connect(host: String, port: Int): HtcRe {
            val connector = TcpConnector()
            val lines = mutableListOf<TcpConnection>()
            try {
                repeat(5) { i -> lines += withTimeoutOrNull(5_000) { connector.connect(host, port + i) } ?: throw CameraHttpException("Camera not answering") }
                return HtcRe(host, lines, connector).also { it.hello() }
            } catch (e: Throwable) {
                lines.forEach { runCatching { it.close() } }
                connector.close()
                throw e
            }
        }
    }
}

/** One byte each. */
internal enum class HtcReSetting(val get: Int, val set: Int, val label: String, val labelAr: String, val options: List<Pair<Int, String>>?) {
    VIDEO(103, 104, "Video size", "حجم الفيديو", listOf(4 to "1080p", 0 to "720p")),
    PHOTO(335, 336, "Photo size", "حجم الصورة", listOf(2 to "L", 1 to "M", 0 to "S")),
    WIDE(329, 330, "Wide angle", "زاوية واسعة", null),
    FLIP(244, 245, "Upside down", "مقلوبة", null),
    BEEP(210, 211, "Camera sounds", "أصوات الكاميرا", listOf(0 to "0", 1 to "1", 2 to "2", 3 to "3")),
}

private fun ByteArray.le64(i: Int): Long = (le32(i).toLong() and 0xFFFFFFFF) or (le32(i + 4).toLong() shl 32)

internal fun htcReCommand(command: Int, number: Int, body: ByteArray): ByteArray = le32Bytes(command) + le32Bytes(16 + body.size) + le32Bytes(number) + le32Bytes(0) + body

/** Port and path as the camera says, on the address it has. Says nothing: the usual one. */
internal fun htcReLiveUrl(host: String, said: String): String {
    val url = said.substringBefore('\u0000').trim()
    if (url.isEmpty()) return "rtsp://$host:8554/MJPEG_unicast"
    val m = Regex("rtsp://[^/:\\s]+(:\\d{1,5})?(/\\S*)?").matchEntire(url) ?: throw CameraHttpException("Unexpected answer")
    return "rtsp://$host" + m.groupValues[1] + m.groupValues[2]
}

/** Handle 4, folder 9, name 13, type 1, date 20, size 4, duration 4 and more. [date] and [time] as on a FAT disk. */
internal fun htcReFile(b: ByteArray, date: Int, time: Int): PvFile? {
    if (b.size < 55) return null
    fun text(at: Int, n: Int) = b.copyOfRange(at, at + n).decodeToString().substringBefore('\u0000').trim()
    val folder = text(4, 9)
    val name = text(13, 13)
    // Names are the camera's word: nothing that leads elsewhere.
    if (name.isEmpty() || "$folder$name".any { it == '/' || it == '\\' } || ".." in "$folder$name") return null
    fun two(n: Int) = n.toString().padStart(2, '0')
    val day = if (date == 0) "" else "${(date shr 9) + 1980}-${two(date shr 5 and 15)}-${two(date and 31)} ${two(time shr 11)}:${two(time shr 5 and 63)}"
    return PvFile(name, "$folder/$name", b.le32(47).toLong() and 0xFFFFFFFF, day, 0).takeIf { it.isVideo || it.isPhoto }
}

/** Running sessions by picture address: the picture needs the commands of the one connection there is. */
private val sessions = MutableStateFlow<Map<String, HtcRe>>(emptyMap())

internal fun htcReFrames(url: String): Flow<ByteArray> = channelFlow {
    val camera = sessions.value[url] ?: throw CameraHttpException("Camera not answering")
    camera.frames().collect { send(it) }
}

class HtcReIntegration(config: IntegrationConfig, logger: DebugLogger) : RawCameraIntegration(config, logger, "htc_re", intervalMs = 10_000), CameraFiles {
    private var link: HtcReLink? = null
    private var host: String? = null
    @Volatile private var camera: HtcRe? = null
    private var space: HtcReSpace? = null
    private var battery: Int? = null
    private var doing = 0
    private var settings = emptyMap<HtcReSetting, Int>()
    private var asked = false
    private var skipped = 0
    private var handles = emptyMap<String, Int>()

    private fun ready() = camera?.takeIf { it.open } ?: throw CameraHttpException("Camera not answering")

    private suspend fun connect(): HtcRe {
        camera?.takeIf { it.open }?.let { return it }
        val old = link?.takeIf { it.alive }
        val made = when {
            config.host != HtcReLinks.HOST -> HtcRe.connect(config.host, config.port)
            // Only the talk broke off, perhaps: Wi-Fi and Bluetooth are still there.
            old != null -> runCatchingCancellable { reach(old, 10_000) }.getOrNull()
            else -> null
        } ?: run {
            val phone = HtcReLinks.phone ?: throw CameraHttpException("Needs Bluetooth and Wi-Fi Direct")
            if (!phone.allowed(ask = false)) throw CameraHttpException("Needs the permission for nearby devices")
            open(phone)
        }
        camera = made
        asked = false; doing = 0; battery = null; space = null
        made.onClosed = ::pollSoon
        made.ready()
        sessions.update { it + (url to made) }
        return made
    }

    /** On a Wi-Fi just joined it may take a while to answer, or do so elsewhere than it said. */
    private suspend fun reach(l: HtcReLink, ms: Long): HtcRe {
        var why = "no address"
        // Out here: at the end of the time a connection just made would get lost.
        var found: HtcRe? = null
        try {
            withTimeoutOrNull(ms) {
                var round = 0
                while (found == null && l.alive) {
                    for (h in (listOfNotNull(host) + l.hosts()).distinct()) {
                        try { found = HtcRe.connect(h, config.port); host = h; break }
                        catch (e: CancellationException) { throw e }
                        catch (e: Exception) { why = "$h: ${e.message}" }
                    }
                    if (found != null) break
                    if (++round % 3 == 2) HtcReLinks.network?.let { search(it) }?.let { host = it }
                    delay(1_500)
                }
            }
        } catch (e: Throwable) {
            found?.close()
            throw e
        }
        found?.let { return it }
        host = null
        throw HtcReWifiException("The camera does not answer ($why; ${l.story()})")
    }

    /** Over the Wi-Fi that worked last time; if that fails, the other one. */
    private suspend fun open(phone: HtcReLinks): HtcRe {
        val first = phone.own
        val why = mutableListOf<String?>()
        for (own in listOf(first, !first)) {
            link?.close(); link = null; host = null
            // It has to notice that it was left.
            if (why.isNotEmpty()) delay(3_000)
            try {
                val l = phone.open(config.password.ifEmpty { HtcReLinks.FACTORY_PASSWORD }, own).also { link = it }
                return reach(l, 25_000).also { phone.own = own }
            } catch (e: CameraHttpException) {
                if (e is LoginRefusedException || e !is HtcReWifiException && why.isEmpty()) throw e
                why += (if (own) "Camera's Wi-Fi: " else "Phone's Wi-Fi: ") + e.message
            }
        }
        link?.close(); link = null
        throw CameraHttpException(why.joinToString("\n"))
    }

    private suspend fun search(network: String): String? {
        val connector = TcpConnector()
        try {
            for (part in (1..254).chunked(64)) coroutineScope {
                part.map { n -> async { "$network$n".takeIf { h -> runCatchingCancellable { withTimeoutOrNull(1_200) { connector.connect(h, config.port).close(); true } }.getOrNull() == true } } }.awaitAll()
            }.firstNotNullOfOrNull { it }?.let { return it }
            return null
        } finally {
            connector.close()
        }
    }

    override suspend fun poll(): List<SmartDevice> { check(); return listOf(camera()) }

    override suspend fun check() {
        val c = connect()
        // It may not tell while it is busy, and is there all the same.
        if (!asked) try { settings = c.settings(); asked = true } catch (_: HtcReRefusal) { }
        // With the live picture on, only now and then: it has enough to do.
        if (!c.watched) {
            try { doing = c.doing() } catch (_: HtcReRefusal) { }
            try { space = c.space() } catch (e: HtcReRefusal) { if (!e.busy) space = null }
        }
        if (!c.watched || ++skipped >= 6) { skipped = 0; try { battery = c.battery() } catch (_: HtcReRefusal) { } }
        CameraFileCards.register(cameraId, this)
        if (!offered) offer(ExtraCamera(controls(), read = { runCatchingCancellable { doing = ready().doing() }; controls() }) { key, v ->
            when (key) {
                "photo" -> ready().photo()
                "record" -> { ready().record(v == 1); doing = if (v == 1) 2 else 0 }
                "timelapse" -> { ready().timelapse(v == 1); doing = v }
                else -> HtcReSetting.valueOf(key).let { ready().set(it, v); settings += it to v }
            }
        })
        else if (seen != listOf(doing, settings)) CameraExtras.get(cameraId)?.refresh()
        seen = listOf(doing, settings)
    }
    private var seen: List<Any> = emptyList()

    private fun controls() = listOf(
        ExtraControl.Action("photo", "Photo on camera", "صورة على الكاميرا"),
        ExtraControl.Toggle("record", "Record on camera", "التسجيل على الكاميرا", doing == 2),
        ExtraControl.Toggle("timelapse", "Time-lapse on camera", "تصوير متقطع على الكاميرا", doing == 1 || doing == 5),
    ) + settings.map { (s, v) -> if (s.options == null) ExtraControl.Toggle(s.name, s.label, s.labelAr, v == 1) else ExtraControl.Choice(s.name, s.label, s.labelAr, s.options, v) }

    override fun camera() = super.camera().copy(
        ipAddress = host ?: config.host, batteryPercent = battery,
        model = IntegrationKind.HTC_RE.label + space?.let { " · ${it.free * 10 / 1_073_741_824 / 10.0} GB free" }.orEmpty(),
    )

    override suspend fun listFiles(): List<PvFile> = ready().files().also { l -> handles = l.associate { (h, f) -> f.path to h } }.map { it.second }
    private fun handle(f: PvFile) = handles[f.path] ?: throw CameraHttpException("No such file")
    override suspend fun deleteFile(file: PvFile) = ready().delete(handle(file))
    override suspend fun thumbnail(file: PvFile): ByteArray? = runCatchingCancellable { ready().thumbnail(handle(file)) }.getOrNull()?.takeIf { it.isNotEmpty() }

    override fun download(file: PvFile): Flow<PvTransfer> = flow {
        val temp = MediaSaver.newTempFile()
        try {
            var got = 0L
            var told = 0L
            emit(PvTransfer.Progress(0, file.size))
            ready().download(handle(file)) { b ->
                got += b.size
                if (got > file.size) throw CameraHttpException("Unexpected answer")
                temp.append(b, 0, b.size)
                currentTimeMillis().let { if (it - told > 200) { told = it; emit(PvTransfer.Progress(got, file.size)) } }
            }
            if (got < file.size) throw CameraHttpException("Download cut off at $got of ${file.size} bytes")
            emit(PvTransfer.Done(file, temp))
        } catch (e: Throwable) {
            temp.delete()
            // Broken off, the connection is gone with it.
            pollSoon()
            throw e
        }
    }

    override suspend fun stop() {
        // First, or a question still open would hold everything up.
        camera?.close()
        super.stop()
        CameraFileCards.unregister(cameraId, this)
        camera?.let { c -> sessions.update { s -> if (s[url] === c) s - url else s }; c.close() }; camera = null
        link?.close(); link = null
    }
}
