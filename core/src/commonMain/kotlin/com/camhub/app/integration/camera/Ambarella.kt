package com.camhub.app.integration.camera

import com.camhub.app.integration.int
import com.camhub.app.integration.net.TcpConnection
import com.camhub.app.integration.str
import io.ktor.utils.io.readByte
import io.ktor.utils.io.writeByteArray
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Action cameras with an Ambarella chip (SJCAM SJ8 Pro, Xiaomi Yi…) on their own Wi-Fi, 192.168.42.1: JSON commands on TCP
 * 7878, the picture over RTSP, which only runs as long as the command session is open.
 */
internal object Ambarella {
    const val PORT = 7878
    const val EVENT = 7
    const val DEVICE_INFO = 11
    const val POWER_OFF = 12
    const val BATTERY = 13
    const val START = 257
    const val STOP = 258
    const val VIEW = 259
    const val RECORD = 513
    const val RECORD_STOP = 514
    const val PHOTO = 769

    suspend fun answers(host: String, port: Int): Boolean = withTcp(host, port) { c -> AmbarellaSession(c).let { it.open(); it.ask(STOP); true } }
}

internal class AmbarellaRefusal(code: Int) : CameraHttpException("The camera refused ($code)")

internal class AmbarellaSession(private val conn: TcpConnection, recording: Boolean = false) {
    private var token = 0
    private val mutex = Mutex()
    var recording = recording
        private set
    /** 0..100, null while it does not say. */
    var battery: Int? = null
        private set

    /** One JSON object: they come glued together, without any mark between them. */
    private suspend fun read(): JsonObject {
        val bytes = ArrayList<Byte>()
        var depth = 0
        var quoted = false
        var escaped = false
        while (true) {
            val b = conn.input.readByte()
            if (depth == 0 && b != '{'.code.toByte()) continue
            bytes += b
            if (bytes.size > 65_536) throw CameraHttpException("Unexpected answer")
            when {
                escaped -> escaped = false
                quoted -> if (b == '\\'.code.toByte()) escaped = true else if (b == '"'.code.toByte()) quoted = false
                b == '"'.code.toByte() -> quoted = true
                b == '{'.code.toByte() -> depth++
                b == '}'.code.toByte() -> if (--depth == 0) return runCatching { Json.parseToJsonElement(bytes.toByteArray().decodeToString()) as JsonObject }.getOrElse { throw CameraHttpException("Unexpected answer") }
            }
        }
    }

    private fun event(o: JsonObject) {
        when (o.str("type")) {
            // Yi says "video_record_complete" instead of "stop".
            "start_video_record", "start_normal_record" -> recording = true
            "video_record_complete", "stop_normal_record" -> recording = false
            "battery", "adapter" -> battery = o.int("param")?.takeIf { it in 0..100 } ?: battery
        }
    }

    suspend fun ask(id: Int, vararg more: Pair<String, String>): JsonObject = mutex.withLock {
        val o = JsonObject(mapOf<String, JsonElement>("msg_id" to JsonPrimitive(id), "token" to JsonPrimitive(token)) + more.associate { it.first to JsonPrimitive(it.second) })
        conn.output.writeByteArray(o.toString().encodeToByteArray())
        conn.output.flush()
        val reply = withTimeoutOrNull(6_000) {
            var r = read()
            while (r.int("msg_id") != id) { if (r.int("msg_id") == Ambarella.EVENT) event(r); r = read() }
            r
        } ?: throw CameraHttpException("Camera not answering")
        val value = reply.int("rval") ?: 0
        if (value < 0) throw AmbarellaRefusal(value)
        reply
    }

    suspend fun open() { token = ask(Ambarella.START).int("param") ?: throw CameraHttpException("Unexpected answer") }

    suspend fun refreshBattery() {
        // Refused: it does not tell, and is there all the same.
        val r = try { ask(Ambarella.BATTERY) } catch (_: AmbarellaRefusal) { return }
        r.int("param")?.takeIf { it in 0..100 }?.let { battery = it }
    }

    suspend fun startView() {
        // SJCAM has another one switched on at first; Yi does not know the setting.
        runCatchingCancellable { ask(2, "type" to "stream_out_type", "param" to "rtsp") }
        ask(Ambarella.VIEW, "param" to "none_force")
    }

    suspend fun record(on: Boolean) {
        // Refuses to stop: it had stopped by itself.
        try { ask(if (on) Ambarella.RECORD else Ambarella.RECORD_STOP) } catch (e: AmbarellaRefusal) { if (on) throw e }
        recording = on
    }
}
