package com.camhub.app.integration.camera

import com.camhub.app.integration.camera.pv.PvFile
import com.camhub.app.integration.camera.pv.PvTransfer
import com.camhub.app.integration.camera.pv.pvFetchJpeg
import com.camhub.app.integration.camera.pv.pvHttpDownload
import com.camhub.app.integration.int
import com.camhub.app.integration.str
import com.camhub.app.platform.currentTimeMillis
import io.ktor.client.HttpClient
import io.ktor.http.encodeURLPathPart
import io.ktor.network.sockets.InetSocketAddress
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/** SD-card files of a camera: what the file dialog works with. */
interface CameraFiles {
    /** Newest first. */
    suspend fun listFiles(): List<PvFile>
    fun download(file: PvFile): Flow<PvTransfer>
    suspend fun deleteFile(file: PvFile)
    /** JPEG, or null when there is none. */
    suspend fun thumbnail(file: PvFile): ByteArray?
}

internal data class GoProStatus(val battery: Int?, val recording: Boolean, val sdMissing: Boolean, val freeBytes: Long?, val mode: Int?)

/**
 * GoPro on its own Wi-Fi (10.5.5.9). HERO9 and later have an official API ("Open GoPro", port 8080); HERO4 to HERO8 the
 * older, unofficial `gpControl` one on port 80. Both send the preview as an MPEG transport stream to UDP 8554 of this phone.
 */
internal class GoPro(private val http: HttpClient, private val host: String, private val port: Int) {
    private val base = "http://$host" + if (port == 80) "" else ":$port"
    /** Open GoPro and the files of both kinds. Tests have everything on one port. */
    private val base8080 = "http://$host:" + if (port == 80) 8080 else port
    @kotlin.concurrent.Volatile private var open: Boolean? = null
    var model: String? = null
        private set

    private suspend fun get(url: String, timeoutMs: Long = 5_000) = fetchText(http, url, null, timeoutMs)
    private suspend fun json(url: String) = Json.parseToJsonElement(get(url)) as? JsonObject ?: throw CameraHttpException("Unexpected answer")

    /** Which of the two APIs it speaks; throws when it is no GoPro. */
    suspend fun isOpen(): Boolean = open ?: run {
        val old = runCatchingCancellable { json("$base/gp/gpControl")["info"] as? JsonObject }
        // HERO9 and later still answer parts of the old API.
        suspend fun new() = runCatchingCancellable { (json("$base8080/gopro/camera/state")["status"] as? JsonObject) != null }.getOrDefault(false)
        // Asked twice: the answer is kept, and one lost request must not decide it.
        val new = new() || (old.isSuccess && new())
        val info = old.getOrNull()
        if (!new && info == null) throw old.exceptionOrNull() ?: CameraHttpException("Not a GoPro")
        model = info?.str("model_name") ?: runCatchingCancellable { json("$base8080/gopro/camera/info").let { it.str("model_name") ?: (it["info"] as? JsonObject)?.str("model_name") } }.getOrNull()
        new.also { open = it }
    }

    suspend fun status(): GoProStatus {
        val o = isOpen()
        val s = json(if (o) "$base8080/gopro/camera/state" else "$base/gp/gpControl/status")["status"]
        // The old API gives percent as 70 from HERO5 on, and bars (0..3, 4 = charging) as 2.
        val percent = s.int("70")?.takeIf { it in 0..100 } ?: s.int("2")?.takeIf { !o && it in 0..3 }?.let { listOf(5, 33, 66, 100)[it] }
        return GoProStatus(
            battery = percent, recording = s.int(if (o) "10" else "8") == 1, sdMissing = s.int("33")?.let { it != 0 } == true,
            freeBytes = s.str("54")?.toDoubleOrNull()?.toLong()?.takeIf { it >= 0 }?.let { it * 1024 }, mode = s.int(if (o) "96" else "43")?.let { if (o) it - GROUP else it },
        )
    }

    /** 0 video, 1 photo, 2 bursts and time-lapse. */
    suspend fun setMode(mode: Int) { get(if (isOpen()) "$base8080/gopro/camera/presets/set_group?id=${GROUP + mode}" else "$base/gp/gpControl/command/mode?p=$mode") }
    suspend fun shutter(on: Boolean) { get(if (isOpen()) "$base8080/gopro/camera/shutter/${if (on) "start" else "stop"}" else "$base/gp/gpControl/command/shutter?p=${if (on) 1 else 0}") }
    suspend fun locate(on: Boolean) { get("$base/gp/gpControl/command/system/locate?p=${if (on) 1 else 0}") }
    suspend fun sleep() { get("$base/gp/gpControl/command/system/sleep") }
    suspend fun keepAlive() { if (isOpen()) get("$base8080/gopro/camera/keep_alive") }

    suspend fun preview(on: Boolean) {
        if (!isOpen()) get("$base/gp/gpControl/execute?p1=gpStream&a1=proto_v2&c1=${if (on) "restart" else "stop"}")
        else {
            // "Start" while it still runs from before is an error.
            if (on) runCatchingCancellable { get("$base8080/gopro/camera/stream/stop") }
            get("$base8080/gopro/camera/stream/${if (on) "start" else "stop"}")
        }
    }

    suspend fun files(): List<PvFile> = parseGoProFiles(json(if (isOpen()) "$base8080/gopro/media/list" else "$base/gp/gpMediaList"))

    private fun url(f: PvFile) = "$base8080/videos/DCIM/" + path(f)
    private fun path(f: PvFile) = f.path.split('/').joinToString("/") { it.encodeURLPathPart() }
    fun download(f: PvFile): Flow<PvTransfer> = pvHttpDownload(http, url(f), f, 10_000, Mutex())
    suspend fun delete(f: PvFile) {
        val path = path(f)
        if (isOpen()) get("$base8080/gopro/media/delete/file?path=$path") else get("$base/gp/gpControl/command/storage/delete?p=/$path")
    }
    suspend fun thumbnail(f: PvFile): ByteArray? = runCatchingCancellable {
        pvFetchJpeg(http, if (isOpen()) "$base8080/gopro/media/thumbnail?path=${path(f)}" else "$base/gp/gpMediaMetadata?p=/${path(f)}", 5_000)
    }.getOrNull()

    private companion object { const val GROUP = 1000 }
}

/** `{"media":[{"d":"100GOPRO","fs":[{"n":"GOPR0001.JPG","mod":"1577836800","s":"123"}]}]}` */
internal fun parseGoProFiles(o: JsonObject): List<PvFile> = (o["media"] as? JsonArray).orEmpty().flatMap { d ->
    val folder = d.str("d") ?: return@flatMap emptyList()
    ((d as JsonObject)["fs"] as? JsonArray).orEmpty().mapNotNull { f ->
        val name = f.str("n") ?: return@mapNotNull null
        // Names are the camera's word: nothing that leads elsewhere.
        if ("$folder$name".any { it == '/' || it == '\\' } || ".." in "$folder$name") return@mapNotNull null
        val time = f.str("mod")?.toLongOrNull() ?: 0
        // The camera's clock has no time zone: shown as it is.
        PvFile(name, "$folder/$name", f.str("s")?.toLongOrNull() ?: 0, if (time == 0L) "" else Instant.fromEpochSeconds(time).toLocalDateTime(TimeZone.UTC).toString().replace('T', ' ').take(16), 0) to time
    }
}.filter { it.first.isVideo || it.first.isPhoto }.sortedByDescending { it.second }.map { it.first }

/** Takes the H.264 video out of an MPEG transport stream: whole pictures in Annex-B form. */
internal class TsVideo {
    private var tables = -1
    private var video = -1
    private var unit = ByteArray(256 * 1024)
    private var size = -1
    private var counter = -1
    /** Set when packets went missing since the last picture. */
    var lost = false

    fun feed(d: ByteArray): List<ByteArray> {
        val out = mutableListOf<ByteArray>()
        var at = 0
        while (at + PACKET <= d.size) {
            if (d.u8(at) != 0x47) { at++; continue }
            packet(d, at)?.let { out += it }
            at += PACKET
        }
        return out
    }

    private fun packet(d: ByteArray, at: Int): ByteArray? {
        val pid = d.be16(at + 1) and 0x1FFF
        val begins = d.u8(at + 1) and 0x40 != 0
        val flags = d.u8(at + 3)
        var p = at + 4
        if (flags and 0x20 != 0) p += 1 + d.u8(p)
        val end = at + PACKET
        if (flags and 0x10 == 0 || p >= end) return null
        when (pid) {
            0 -> if (begins) section(d, p, end) { s, e -> if (s + 12 <= e) tables = d.be16(s + 10) and 0x1FFF }
            tables -> if (begins) section(d, p, end) { s, e ->
                var q = s + 12 + (d.be16(s + 10) and 0x0FFF)
                while (q + 5 <= e) {
                    if (d.u8(q) == H264) { video = d.be16(q + 1) and 0x1FFF; break }
                    q += 5 + (d.be16(q + 3) and 0x0FFF)
                }
            }
            video -> {
                val n = flags and 0x0F
                if (counter >= 0 && n == counter) return null // sent twice
                if (counter >= 0 && n != (counter + 1) and 0x0F) { lost = true; size = -1 }
                counter = n
                val done = if (begins && size > 0) unit.copyOf(size) else null
                if (begins) {
                    if (p + 9 > end || d.be16(p) != 0 || d.u8(p + 2) != 1) { size = -1; return done }
                    p += 9 + d.u8(p + 8)
                    size = 0
                }
                if (size >= 0 && p < end) {
                    if (size + end - p > unit.size) { if (unit.size > MAX) { size = -1; return done }; unit = unit.copyOf(unit.size * 2) }
                    d.copyInto(unit, size, p, end)
                    size += end - p
                }
                return done
            }
        }
        return null
    }

    /** [block] gets where the table begins and ends (without checksum); [start] points at the pointer field. */
    private inline fun section(d: ByteArray, start: Int, end: Int, block: (Int, Int) -> Unit) {
        val s = start + 1 + d.u8(start)
        if (s + 12 > end) return
        block(s, minOf(end, s + 3 + (d.be16(s + 1) and 0x0FFF) - 4))
    }

    private companion object {
        const val PACKET = 188
        const val H264 = 0x1B
        const val MAX = 4 * 1024 * 1024
    }
}

private const val PREVIEW_PORT = 8554

fun goProFrames(http: HttpClient, url: String): Flow<ByteArray> = channelFlow {
    val a = CameraAddress(url, 80)
    val camera = GoPro(http, a.host, a.port)
    withUdp(PREVIEW_PORT, 0) { socket ->
        val ts = TsVideo()
        val pictures = VideoPictures()
        var last = 0L
        camera.preview(true)
        RtspJpegActivity.mark(url)
        try {
            watchingPictures({ last }, firstMs = 15_000) {
                val alive = launch {
                    val to = InetSocketAddress(a.host, PREVIEW_PORT)
                    while (true) {
                        socket.sendBytes("_GPHD_:0:0:2:0.000000\n".encodeToByteArray(), to)
                        runCatchingCancellable { camera.keepAlive() }
                        delay(2_500)
                    }
                }
                try {
                    while (true) ts.feed(socket.receive().packet.readByteArray()).forEach { unit ->
                        if (ts.lost) { ts.lost = false; pictures.lost() }
                        pictures.feed(unit).forEach { last = currentTimeMillis(); RtspJpegActivity.mark(url); send(it) }
                    }
                    @Suppress("UNREACHABLE_CODE") Unit
                } finally {
                    alive.cancel()
                }
            }
        } finally {
            withContext(NonCancellable) { pictures.close(); withTimeoutOrNull(1_000) { runCatchingCancellable { camera.preview(false) } } }
        }
    }
}
