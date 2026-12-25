package com.camhub.app.integration.camera

import com.camhub.app.platform.currentTimeMillis
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.isSuccess
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/** What a camera, or the recorder it is on, says by itself. */
enum class CameraAlarm { MOTION, RING }

/** [rings]: it has a bell button. [alarms] listens while it is collected, and may repeat an alarm that goes on. */
class AlarmSource(val rings: Boolean, val alarms: Flow<CameraAlarm>)

/** Process-wide lookup from a camera device id to its alarms (like [PtzCameras]). */
object CameraAlarms {
    private val cams = MutableStateFlow<Map<String, AlarmSource>>(emptyMap())
    fun observe(deviceId: String): Flow<AlarmSource?> = cams.map { it[deviceId] }.distinctUntilChanged()
    fun get(deviceId: String): AlarmSource? = cams.value[deviceId]
    fun register(deviceId: String, s: AlarmSource) = cams.update { it + (deviceId to s) }
    fun unregister(deviceId: String, s: AlarmSource) = cams.update { if (it[deviceId] === s) it - deviceId else it }
}

/** One connection for all cameras of a device, open while anybody listens to one of them, and opened again when it breaks. */
internal class AlarmLine(listen: suspend (said: (channel: Int, CameraAlarm) -> Unit) -> Unit) {
    private val all = channelFlow {
        var wait = 5_000L
        while (true) {
            val began = currentTimeMillis()
            val e = runCatchingCancellable { listen { c, a -> trySend(c to a) } }.exceptionOrNull()
            // A few wrong logins lock it.
            delay(if (e is LoginRefusedException || (e as? OnvifFault)?.notAuthorized == true) 600_000 else wait)
            // One that never lets us listen is not asked all day long.
            wait = if (currentTimeMillis() - began > 60_000 + wait) 5_000 else (wait * 2).coerceAtMost(300_000)
        }
    }.shareIn(scope, SharingStarted.WhileSubscribed())

    fun of(channel: Int, rings: Boolean) = AlarmSource(rings, all.filter { it.first == channel }.map { it.second })

    private companion object { val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default) }
}

/** Reads an answer that never ends, and hands on each piece up to and without [end]. */
internal suspend fun endlessText(http: HttpClient, url: String, credentialHost: String, end: String, onPiece: (String) -> Unit) = authenticatedGet(
    // They send a sign of life at least every few seconds.
    http, url, credentialHost, { timeout { requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS; connectTimeoutMillis = 5_000; socketTimeoutMillis = 90_000 } },
) { r ->
    if (r.status.value == 401) throw LoginRefusedException()
    if (!r.status.isSuccess()) throw CameraHttpException("Camera answered HTTP ${r.status.value}")
    val ch = r.bodyAsChannel()
    val chunk = ByteArray(8 * 1024)
    val text = StringBuilder()
    while (true) {
        val n = ch.readAvailable(chunk, 0, chunk.size)
        if (n < 0 || n == 0 && ch.isClosedForRead) break
        text.append(chunk.decodeToString(0, n))
        while (true) {
            val at = text.indexOf(end)
            if (at < 0) break
            onPiece(text.substring(0, at))
            text.deleteRange(0, at + end.length)
        }
        // Pictures some send along.
        if (text.length > 256 * 1024) text.clear()
    }
}

/** What Hikvision calls its events. */
internal object HikvisionEvents {
    const val END = "</EventNotificationAlert>"
    private val MOTION = setOf("vmd", "linedetection", "fielddetection", "regionentrance", "regionexiting", "pir", "facedetection", "videomotion")

    /** [known]: the cameras there are. IP cameras are numbered in a field of their own on some. */
    fun read(xml: String, known: Set<Int>): Pair<Int, CameraAlarm>? {
        fun value(tag: String) = Hikvision.value(xml, tag)
        if (value("eventState")?.lowercase() != "active") return null
        val kind = value("eventType")?.lowercase() ?: return null
        val alarm = if (kind in MOTION) CameraAlarm.MOTION else if ("callbutton" in kind || "doorbell" in kind) CameraAlarm.RING else return null
        val channel = listOf("dynChannelID", "channelID", "inputChannelID", "dynInputChannelID").mapNotNull { value(it)?.toIntOrNull() }.firstOrNull { it in known } ?: return null
        return channel to alarm
    }
}

/** What Dahua calls its events, line by line. */
internal class DahuaEvents {
    private var talking = false
    private val line = Regex("""Code=(\w+);action=(\w+);index=(\d+)""")

    fun read(text: String): Pair<Int, CameraAlarm>? {
        val m = line.find(text)
        if (m != null) {
            val (code, action, index) = m.destructured
            talking = code == "_DoTalkAction_"
            val on = action == "Start" || action == "Pulse"
            val channel = index.toInt() + 1
            if (on && code in MOTION) return channel to CameraAlarm.MOTION
            if (on && code in RINGS) return 1 to CameraAlarm.RING
        }
        if (talking && "\"Invite\"" in text) { talking = false; return 1 to CameraAlarm.RING }
        return null
    }

    private companion object {
        val MOTION = setOf("VideoMotion", "SmartMotionHuman", "SmartMotionVehicle", "CrossLineDetection", "CrossRegionDetection")
        val RINGS = setOf("CallNoAnswered", "Invite", "DoorbellPressed")
    }
}

/** ONVIF events: `true` only when something begins; what was already so when we asked is no news. */
internal fun onvifAlarms(xml: String): List<CameraAlarm> = Onvif.elements(xml, "NotificationMessage").mapNotNull { m ->
    val topic = Onvif.text(m.inner, "Topic")?.lowercase() ?: return@mapNotNull null
    if ("PropertyOperation=\"Initialized\"" in m.inner || !Regex("""Value\s*=\s*["'](true|1)["']""", RegexOption.IGNORE_CASE).containsMatchIn(Onvif.elements(m.inner, "Data").firstOrNull()?.inner.orEmpty())) return@mapNotNull null
    when {
        "visitor" in topic || "doorbell" in topic -> CameraAlarm.RING
        listOf("motion", "peopledetect", "humandetect", "vehicledetect", "linecross", "linedetector", "fielddetector", "facedetect").any { it in topic } -> CameraAlarm.MOTION
        else -> null
    }
}

/** Motion and rings of an ONVIF camera, fetched over and over. */
class OnvifEvents internal constructor(private val client: OnvifClient, private val url: String, val rings: Boolean) {
    suspend fun listen(said: (CameraAlarm) -> Unit) {
        val events = "http://www.onvif.org/ver10/events/wsdl"
        val answer = client.call(url, Onvif.SUBSCRIBE, header = Onvif.addressed(url, "$events/EventPortType/CreatePullPointSubscriptionRequest"))
        val at = Onvif.parseSubscription(answer) ?: throw CameraHttpException("No events")
        val mine = Onvif.subscriptionReference(answer)
        val until = currentTimeMillis() + 540_000
        try {
            // The subscription ends after ten minutes; the caller makes a new one.
            while (currentTimeMillis() < until) {
                val asked = currentTimeMillis()
                onvifAlarms(client.call(at, Onvif.PULL, header = Onvif.addressed(at, "$events/PullPointSubscription/PullMessagesRequest") + mine, waitMs = 20_000)).forEach(said)
                // Some answer at once instead of waiting.
                if (currentTimeMillis() - asked < 500) delay(1_000)
            }
        } finally {
            withContext(NonCancellable) { runCatching { client.call(at, Onvif.UNSUBSCRIBE, header = Onvif.addressed(at, "http://docs.oasis-open.org/wsn/bw-2/SubscriptionManager/UnsubscribeRequest") + mine) } }
        }
    }
}
