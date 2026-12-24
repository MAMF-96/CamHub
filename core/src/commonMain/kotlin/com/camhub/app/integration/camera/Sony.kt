package com.camhub.app.integration.camera

import com.camhub.app.integration.int
import com.camhub.app.integration.str
import com.camhub.app.platform.currentTimeMillis
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.isSuccess
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readByteArray
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

internal class SonyError(val code: Int, message: String) : CameraHttpException(message)

internal data class SonyStatus(val battery: Int?, val recording: Boolean, val mode: String?)

/**
 * Sony cameras with the "Camera Remote API" (Alpha, RX, HX, QX, Action Cam) on their own Wi-Fi, 192.168.122.1: JSON calls
 * over HTTP, and a stream of JPEG pictures with short headers.
 */
internal class Sony(private val http: HttpClient, private val host: String, private val port: Int) {
    private val endpoint = "http://$host:$port/sony/camera"
    private var methods: Set<String> = emptySet()
    private var eventVersion: String? = null

    suspend fun call(method: String, vararg params: JsonElement, version: String = "1.0", timeoutMs: Long = 8_000): JsonArray {
        val body = JsonObject(mapOf("method" to JsonPrimitive(method), "params" to JsonArray(params.toList()), "id" to JsonPrimitive(1), "version" to JsonPrimitive(version)))
        val text = http.withoutRedirects().preparePost(endpoint) { setBody(body.toString()); timeout { requestTimeoutMillis = timeoutMs; socketTimeoutMillis = timeoutMs; connectTimeoutMillis = 3_000 } }.execute { r ->
            if (!r.status.isSuccess()) throw CameraHttpException("Camera answered HTTP ${r.status.value}")
            smallText(r)
        }
        val o = Json.parseToJsonElement(text) as? JsonObject ?: throw CameraHttpException("Unexpected answer")
        (o["error"] as? JsonArray)?.let { e -> throw SonyError((e.getOrNull(0) as? JsonPrimitive)?.intOrNull ?: 0, "Camera says: " + ((e.getOrNull(1) as? JsonPrimitive)?.contentOrNull ?: "error")) }
        return o["result"] as? JsonArray ?: o["results"] as? JsonArray ?: throw CameraHttpException("Unexpected answer")
    }

    /** What it can do right now; also proves what it is. */
    suspend fun open(): Set<String> {
        methods = available()
        // Many offer nothing more before this.
        if ("startRecMode" in methods && "startLiveview" !in methods) {
            runCatchingCancellable { call("startRecMode") }
            for (i in 0 until 5) { delay(1_000); methods = available(); if ("startLiveview" in methods) break }
        }
        return methods
    }

    private suspend fun available() = (call("getAvailableApiList").firstOrNull() as? JsonArray ?: throw CameraHttpException("Not a Sony camera")).mapNotNullTo(mutableSetOf()) { (it as? JsonPrimitive)?.contentOrNull }

    suspend fun status(): SonyStatus {
        // Newer versions of the call also tell the battery.
        val known = eventVersion
        for (v in listOfNotNull(known).ifEmpty { listOf("1.3", "1.2", "1.0") }) {
            val events = try { call("getEvent", JsonPrimitive(false), version = v) } catch (e: SonyError) { if (v == "1.0" || v == known) { eventVersion = null; throw e } else continue }
            eventVersion = v
            return sonyStatus(events)
        }
        return SonyStatus(null, false, null)
    }

    /** Address of the picture stream. */
    suspend fun startPictures(): String {
        open()
        val url = (call("startLiveview").firstOrNull() as? JsonPrimitive)?.contentOrNull ?: throw CameraHttpException("The camera sends no picture")
        // The address is the camera's word: it has to lead to the camera.
        if (!url.startsWith("http://") || hostPortOf(url)?.first != host) throw CameraHttpException("Unexpected answer")
        return url
    }

    suspend fun stopPictures() { call("stopLiveview", timeoutMs = 2_000) }

    private suspend fun mode(m: String) {
        if (status().mode.let { it == null || it == m }) return
        call("setShootMode", JsonPrimitive(m))
        delay(1_500)
    }

    suspend fun photo() {
        mode("still")
        try {
            call("actTakePicture", timeoutMs = 20_000)
        } catch (e: SonyError) {
            // Long exposure: still at it.
            if (e.code != STILL_CAPTURING) throw e
            call("awaitTakePicture", timeoutMs = 40_000)
        }
    }

    suspend fun record(on: Boolean) { if (on) { mode("movie"); call("startMovieRec") } else call("stopMovieRec") }

    private companion object { const val STILL_CAPTURING = 40403 }
}

/** The answer is a list with an entry per subject, some empty, some lists themselves. */
internal fun sonyStatus(events: JsonArray): SonyStatus {
    val all = events.flatMap { if (it is JsonArray) it else listOf(it) }.filterIsInstance<JsonObject>()
    fun of(type: String) = all.firstOrNull { it.str("type") == type }
    val b = (of("batteryInfo")?.get("batteryInfo") as? JsonArray)?.firstOrNull { (it.int("levelDenom") ?: 0) > 0 && (it.int("levelNumer") ?: -1) >= 0 }
    return SonyStatus(
        battery = b?.let { (it.int("levelNumer")!! * 100 / it.int("levelDenom")!!).coerceIn(0, 100) },
        recording = of("cameraStatus").str("cameraStatus")?.startsWith("Movie") == true, mode = of("shootMode").str("currentShootMode"),
    )
}

/** Next JPEG of the stream; other kinds of parts (focus frames) are passed over. */
internal suspend fun readSonyPicture(ch: ByteReadChannel): ByteArray {
    while (true) {
        val common = ch.readByteArray(8)
        val head = ch.readByteArray(128)
        if (common.u8(0) != 0xFF || !head.startsWithBytes(0x24, 0x35, 0x68, 0x79)) throw CameraHttpException("Unexpected answer")
        val size = (head.u8(4) shl 16) or head.be16(5)
        val body = ch.readByteArray(size)
        ch.readByteArray(head.u8(7))
        // 0x11 is the same with a position in place of a time.
        if (common.u8(1).let { it == 0x01 || it == 0x11 } && isJpeg(body)) return body
    }
}

fun sonyFrames(http: HttpClient, url: String): Flow<ByteArray> = channelFlow {
    val a = CameraAddress(url, 8080)
    val camera = Sony(http, a.host, a.port)
    var last = 0L
    RtspJpegActivity.mark(url)
    try {
        val pictures = camera.startPictures()
        watchingPictures({ last }) {
            authenticatedGet(http, pictures, null, { timeout { requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS; connectTimeoutMillis = 5_000; socketTimeoutMillis = 15_000 } }) { r ->
                if (!r.status.isSuccess()) throw CameraHttpException("Camera answered HTTP ${r.status.value}")
                val ch = r.bodyAsChannel()
                while (true) { val p = readSonyPicture(ch); last = currentTimeMillis(); RtspJpegActivity.mark(url); send(p) }
                @Suppress("UNREACHABLE_CODE") Unit
            }
        }
    } finally {
        withContext(NonCancellable) { withTimeoutOrNull(2_000) { runCatching { camera.stopPictures() } } }
    }
}
