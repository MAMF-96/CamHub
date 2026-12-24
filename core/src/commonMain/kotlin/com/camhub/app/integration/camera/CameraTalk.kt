package com.camhub.app.integration.camera

import com.camhub.app.integration.camera.v720.ALaw
import io.ktor.http.encodeURLParameter
import io.ktor.utils.io.writeByteArray
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** A camera with a loudspeaker. */
fun interface CameraTalk {
    /** Plays [pcm] (8 kHz, one channel, 16-bit little-endian) as it comes, until it ends or the caller is cancelled. */
    suspend fun speak(pcm: Flow<ByteArray>)
}

/** Process-wide lookup from a camera device id to its loudspeaker (like [PtzCameras]). V720 has its own way. */
object CameraTalks {
    private val cams = MutableStateFlow<Map<String, CameraTalk>>(emptyMap())
    fun observe(deviceId: String): Flow<CameraTalk?> = cams.map { it[deviceId] }.distinctUntilChanged()
    fun get(deviceId: String): CameraTalk? = cams.value[deviceId]
    internal fun register(deviceId: String, c: CameraTalk) = cams.update { it + (deviceId to c) }
    internal fun unregister(deviceId: String, c: CameraTalk) = cams.update { if (it[deviceId] === c) it - deviceId else it }
}

/** 16-bit sample → G.711 µ-law byte. */
internal fun encodeULaw(sample: Int): Byte {
    val m = (if (sample < 0) -sample else sample).coerceAtMost(32_635) + 0x84
    val exponent = 24 - m.countLeadingZeroBits()
    return (((if (sample < 0) 0x80 else 0) or (exponent shl 4) or ((m shr (exponent + 3)) and 0x0F)).inv()).toByte()
}

private fun uLaw(pcm: ByteArray) = ByteArray(pcm.size / 2) { encodeULaw(pcm.le16(2 * it).toShort().toInt()) }

/**
 * Hikvision (and its many other names): the loudspeaker behind ISAPI, null when there is none we can feed.
 * [base] is the `http://user:pass@host:port` of the camera.
 */
internal suspend fun hikvisionTalk(base: String): CameraTalk? {
    val a = CameraAddress(base, 80)
    val channels = "/ISAPI/System/TwoWayAudio/channels"
    val xml = rawHttp(a, "GET", channels) { c, h -> if (h.status == 200) c.readText(h) else null } ?: return null
    val (id, aLaw) = hikvisionTalkChannel(xml) ?: return null
    suspend fun put(what: String) = rawHttp(a, "PUT", "$channels/$id/$what", listOf("Content-Length: 0")) { _, h -> h }
    return CameraTalk { pcm ->
        // It refuses to open what somebody left open.
        put("close")
        put("open").ok()
        try {
            // An empty request, and then the bare sound on the same connection.
            rawHttp(a, "PUT", "$channels/$id/audioData", listOf("Content-Type: application/octet-stream", "Content-Length: 0")) { c, h ->
                h.ok()
                pcm.collect { c.output.writeByteArray(if (aLaw) ALaw.encodePcm16le(it) else uLaw(it)); c.output.flush() }
            }
        } finally {
            withContext(NonCancellable) { withTimeoutOrNull(3_000) { runCatching { put("close") } } }
        }
    }
}

/** First channel with G.711 sound: its id, and whether that is A-law. */
internal fun hikvisionTalkChannel(xml: String): Pair<String, Boolean>? =
    xml.split("<TwoWayAudioChannel ", "<TwoWayAudioChannel>").drop(1).firstNotNullOfOrNull { ch ->
        val id = ch.substringAfter("<id>", "").substringBefore('<').trim().takeIf { it.isNotEmpty() && it.all(Char::isLetterOrDigit) }
        val aLaw = when (ch.substringAfter("<audioCompressionType>", "").substringBefore('<').trim()) { "G.711alaw" -> true; "G.711ulaw" -> false; else -> null }
        if (id != null && aLaw != null) id to aLaw else null
    }

/** DoorBird takes the login in the address and never ends the request. */
internal fun doorBirdTalk(url: String) = CameraTalk { pcm ->
    val a = CameraAddress(url, 80)
    withTcp(a.host, a.port) { c ->
        c.output.writeByteArray(
            ("POST /bha-api/audio-transmit.cgi?http-user=${a.user.encodeURLParameter()}&http-password=${a.password.encodeURLParameter()} HTTP/1.0\r\n" +
                "Content-Type: audio/basic\r\nContent-Length: 9999999\r\nConnection: Keep-Alive\r\nCache-Control: no-cache\r\n\r\n").encodeToByteArray(),
        )
        coroutineScope {
            // Usually it says nothing; a "no" has to be heard.
            val answer = launch { runCatchingCancellable { c.readHead() }.getOrNull()?.ok() }
            pcm.collect { c.output.writeByteArray(uLaw(it)); c.output.flush() }
            answer.cancel()
        }
    }
}
