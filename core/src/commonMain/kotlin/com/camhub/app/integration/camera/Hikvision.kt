package com.camhub.app.integration.camera

import com.camhub.app.debug.DebugLogger
import com.camhub.app.model.IntegrationConfig
import com.camhub.app.platform.secureRandomBytes
import io.ktor.client.HttpClient
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlin.math.roundToInt

/** Hikvision's ISAPI, as far as a recorder needs it. */
internal object Hikvision {
    const val INFO = "/ISAPI/System/deviceInfo"
    const val WIRED = "/ISAPI/System/Video/inputs/channels"
    const val NETWORK = "/ISAPI/ContentMgmt/InputProxy/channels"
    const val NETWORK_STATUS = "$NETWORK/status"
    const val PORTS = "/ISAPI/Security/adminAccesses"
    const val ALARMS = "/ISAPI/Event/notification/alertStream"
    const val CALL = "/ISAPI/VideoIntercom/callStatus?format=json"
    const val SEARCH = "/ISAPI/ContentMgmt/search"
    const val DISKS = "/ISAPI/ContentMgmt/Storage"
    fun motion(c: Int) = "$WIRED/$c/motionDetection"
    fun networkMotion(c: Int) = "/ISAPI/ContentMgmt/InputProxy/channels/$c/video/motionDetection"

    private fun blocks(xml: String, tag: String) = Onvif.elements(xml, tag).map { it.inner }
    fun value(xml: String, tag: String): String? = Onvif.text(xml, tag)?.trim()?.ifEmpty { null }

    fun wired(xml: String): List<RecorderChannel> = blocks(xml, "VideoInputChannel").mapNotNull { b ->
        val id = value(b, "id")?.toIntOrNull() ?: return@mapNotNull null
        RecorderChannel(id, value(b, "name") ?: "Camera $id", value(b, "videoInputEnabled") != "false" && value(b, "resDesc")?.contains("NO VIDEO", ignoreCase = true) != true)
    }

    fun network(xml: String, status: String): List<RecorderChannel> {
        val online = blocks(status, "InputProxyChannelStatus").associate { value(it, "id") to (value(it, "online") != "false") }
        return blocks(xml, "InputProxyChannel").mapNotNull { b ->
            val id = value(b, "id")?.toIntOrNull() ?: return@mapNotNull null
            RecorderChannel(id, value(b, "name") ?: "Camera $id", online[id.toString()] ?: true, network = true)
        }
    }

    fun rtspPort(xml: String): Int? = blocks(xml, "AdminAccessProtocol").firstOrNull { value(it, "protocol").equals("RTSP", ignoreCase = true) }
        ?.let { value(it, "portNo") }?.toIntOrNull()?.takeIf { it in 1..65535 }

    fun movable(xml: String): Set<Int> = blocks(xml, "PTZChannel").filter { value(it, "enabled") != "false" }.mapNotNullTo(mutableSetOf()) { value(it, "id")?.toIntOrNull() }

    /** "searchResultPostion" is how they spell it. */
    fun search(c: Int, day: LocalDate, id: String, from: Int) =
        """<?xml version="1.0" encoding="UTF-8"?><CMSearchDescription><searchID>$id</searchID><trackList><trackID>${c}01</trackID></trackList>""" +
            "<timeSpanList><timeSpan><startTime>${day}T00:00:00Z</startTime><endTime>${day}T23:59:59Z</endTime></timeSpan></timeSpanList>" +
            "<maxResults>40</maxResults><searchResultPostion>$from</searchResultPostion><metadataList><metadataDescriptor>//recordType.meta.std-cgi.com</metadataDescriptor></metadataList></CMSearchDescription>"

    fun recordings(xml: String): List<RecordedPart> = blocks(xml, "searchMatchItem").mapNotNull { b ->
        val kind = value(b, "metadataDescriptor")?.lowercase().orEmpty()
        RecordedPart(recorderTime(value(b, "startTime").orEmpty()) ?: return@mapNotNull null, recorderTime(value(b, "endTime").orEmpty()) ?: return@mapNotNull null, listOf("motion", "alarm", "event", "smart").any { it in kind.substringAfterLast('/') })
    }

    fun disks(xml: String): List<RecorderDisk> = blocks(xml, "hdd").map { b ->
        RecorderDisk((value(b, "capacity")?.toLongOrNull() ?: 0).div(1024).toInt(), value(b, "status")?.takeIf { it.lowercase() !in setOf("ok", "normal", "idle") })
    }

    /** [xml] with the first [tag] saying [value]. */
    fun changed(xml: String, tag: String, value: String) = xml.replaceFirst(Regex("<$tag>[^<]*</$tag>"), "<$tag>$value</$tag>")

    /** Whether it looks like one without a login: only its own path asks for a password. */
    suspend fun looksLike(host: String, port: Int): Boolean {
        val a = CameraAddress("http://$host:$port", port)
        suspend fun status(path: String) = rawHttp(a, "GET", path, listOf("Connection: close")) { _, h -> h.status }
        return status(INFO) == 401 && status("/camhub-no-such-page") != 401
    }
}

/** A Hikvision recorder (the ones of the Hik-Connect app, and other names of the same make) or camera. */
class HikvisionIntegration(config: IntegrationConfig, logger: DebugLogger, http: HttpClient) : RecorderIntegration(config, logger, http) {
    private var wired = emptyList<RecorderChannel>()
    private var network = emptyList<RecorderChannel>()

    override suspend fun hello(host: String, port: Int): String? {
        val info = get(Hikvision.INFO, host, port)
        if (!Onvif.hasElement(info, "DeviceInfo")) throw CameraHttpException("Not a Hikvision device")
        ownRtsp = orElse(null) { Hikvision.rtspPort(get(Hikvision.PORTS, host, port)) }
        return Hikvision.value(info, "model")
    }

    override suspend fun looksLike(host: String, port: Int) = Hikvision.looksLike(host, port)

    override suspend fun hasBell() = orElse(false) { "CallStatus" in get(Hikvision.CALL) }

    override suspend fun listen(said: (Int, CameraAlarm) -> Unit) = coroutineScope {
        // Door stations tell of a call only when asked.
        if (rings == true) launch {
            var before = false
            while (true) {
                val now = runCatchingCancellable { Regex(""""status"\s*:\s*"ring"""").containsMatchIn(get(Hikvision.CALL)) }.getOrElse { if (it is LoginRefusedException) return@launch; before }
                if (now && !before) (network + wired).firstOrNull()?.let { said(it.id, CameraAlarm.RING) }
                before = now
                delay(2_000)
            }
        }
        endlessText(http, withLogin("http://$address${Hikvision.ALARMS}"), host, HikvisionEvents.END) { xml ->
            HikvisionEvents.read(xml, (network + wired).mapTo(mutableSetOf()) { it.id })?.let { (c, a) -> said(c, a) }
        }
        // Without its stream the calls alone are not worth keeping: both start again.
        throw CameraHttpException("Stream ended")
    }

    override fun recordings(c: Int) = object : CameraRecordings {
        override suspend fun of(day: LocalDate): List<RecordedPart> {
            val h = secureRandomBytes(16).toHex().uppercase()
            val id = listOf(h.take(8), h.substring(8, 12), h.substring(12, 16), h.substring(16, 20), h.drop(20)).joinToString("-")
            val all = mutableListOf<RecordedPart>()
            var from = 0
            for (page in 1..25) {
                val xml = send("POST", Hikvision.SEARCH, Hikvision.search(c, day, id, from))
                if (!Onvif.hasElement(xml, "CMSearchResult")) throw CameraHttpException("Unexpected answer")
                all += Hikvision.recordings(xml)
                val n = Hikvision.value(xml, "numOfMatches")?.toIntOrNull() ?: 0
                from += n
                if (n == 0 || Hikvision.value(xml, "responseStatusStrg") != "MORE") break
            }
            return all.on(day)
        }

        // The Z is a must, and the time is still the recorder's own.
        override fun play(from: LocalDateTime, to: LocalDateTime) = withLogin("rtsp://$host:$rtsp/Streaming/tracks/${c}01/?starttime=${from.packed()}Z&endtime=${to.packed()}Z")
        override suspend fun disks() = Hikvision.disks(get(Hikvision.DISKS))
    }

    private suspend fun send(method: String, path: String, body: String?): String =
        rawHttp(CameraAddress(withLogin("http://$address"), 80), method, path, if (body == null) listOf("Content-Length: 0") else listOf("Content-Type: application/xml"), body) { conn, h -> h.ok(); conn.readText(h) }

    override suspend fun settings(c: Int): List<ExtraControl> {
        val (_, xml) = runCatchingCancellable { motion(c) }.getOrElse { if (it is CameraHttpException) null else throw it } ?: return listOf(RESTART)
        val on = Hikvision.value(xml, "enabled") ?: return listOf(RESTART)
        return listOfNotNull(
            ExtraControl.Toggle("motion", "Motion detection", "كشف الحركة", on == "true"),
            Hikvision.value(xml, "sensitivityLevel")?.toIntOrNull()?.let { ExtraControl.Slider("sensitivity", "Motion sensitivity", "حساسية الحركة", it.coerceIn(0, 100), 0, 100) },
            RESTART,
        )
    }

    /** Where it is, and what it says. IP cameras have it in one of two places. */
    private suspend fun motion(c: Int): Pair<String, String> =
        (if (network.any { it.id == c }) Hikvision.networkMotion(c).let { p -> orElse(null) { p to get(p) } } else null) ?: Hikvision.motion(c).let { it to get(it) }

    override suspend fun change(c: Int, key: String, value: Int) {
        if (key == RESTART.key) { send("PUT", "/ISAPI/System/reboot", null); return }
        // All of it goes back, or the area it watches would be lost.
        val (path, xml) = motion(c)
        send("PUT", path, if (key == "motion") Hikvision.changed(xml, "enabled", if (value == 1) "true" else "false") else Hikvision.changed(xml, "sensitivityLevel", "$value"))
    }

    override suspend fun channels(): List<RecorderChannel> {
        wired = orElse(wired) { Hikvision.wired(get(Hikvision.WIRED)) }
        network = orElse(network) { Hikvision.network(get(Hikvision.NETWORK), get(Hikvision.NETWORK_STATUS)) }
        return network + wired
    }

    override fun stream(c: Int, small: Boolean) = "rtsp://$host:$rtsp/Streaming/Channels/${c}0${if (small) 2 else 1}"
    override fun still(c: RecorderChannel) = "http://$address/ISAPI/${if (c.network) "ContentMgmt/StreamingProxy" else "Streaming"}/channels/${c.id}01/picture"

    override suspend fun ptz(all: List<RecorderChannel>): Map<Int, CameraPtz> {
        suspend fun of(path: String, network: Boolean): Map<Int, CameraPtz> {
            val can = orElse(emptySet()) { Hikvision.movable(get(path)) }
            return all.filter { it.network == network && it.id in can }.associate { it.id to Turning("$path/${it.id}/continuous") }
        }
        return of("/ISAPI/PTZCtrl/channels", false) + of("/ISAPI/ContentMgmt/PTZCtrlProxy/channels", true)
    }

    override suspend fun talk(): CameraTalk? = hikvisionTalk(withLogin("http://$address"))

    private inner class Turning(private val path: String) : CameraPtz {
        private val motion = PtzMotion()
        override suspend fun move(pan: Float, tilt: Float, zoom: Float) = if (pan == 0f && tilt == 0f && zoom == 0f) stop() else motion.move { put(pan, tilt, zoom) }
        override suspend fun stop() = motion.stop { put(0f, 0f, 0f) }
        private suspend fun put(pan: Float, tilt: Float, zoom: Float) {
            fun n(v: Float) = (v * 100).roundToInt().coerceIn(-100, 100)
            val body = """<?xml version="1.0" encoding="UTF-8"?><PTZData><pan>${n(pan)}</pan><tilt>${n(tilt)}</tilt><zoom>${n(zoom)}</zoom></PTZData>"""
            rawHttp(CameraAddress(withLogin("http://$address"), 80), "PUT", path, listOf("Content-Type: application/xml"), body) { _, h -> h.ok() }
        }
    }
}
