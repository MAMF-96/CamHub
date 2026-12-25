package com.camhub.app.integration.camera

import com.camhub.app.debug.DebugLogger
import com.camhub.app.model.IntegrationConfig
import io.ktor.client.HttpClient
import kotlin.math.roundToInt

/** Hikvision's ISAPI, as far as finding the cameras of a recorder needs it. */
internal object Hikvision {
    const val INFO = "/ISAPI/System/deviceInfo"
    const val WIRED = "/ISAPI/System/Video/inputs/channels"
    const val NETWORK = "/ISAPI/ContentMgmt/InputProxy/channels"
    const val NETWORK_STATUS = "$NETWORK/status"
    const val PORTS = "/ISAPI/Security/adminAccesses"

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

    /** Whether it looks like one without a login: only its own path asks for a password. */
    suspend fun looksLike(host: String, port: Int): Boolean {
        val a = CameraAddress("http://$host:$port", port)
        suspend fun status(path: String) = rawHttp(a, "GET", path, listOf("Connection: close")) { _, h -> h.status }
        return status(INFO) == 401 && status("/camhub-no-such-page") != 401
    }
}

/** A Hikvision recorder (the ones of the Hik-Connect app, and other names of the same make) or camera. */
class HikvisionIntegration(config: IntegrationConfig, logger: DebugLogger, http: HttpClient) : RecorderIntegration(config, logger, http) {
    private var rtspPort = CameraPaths.RTSP_PORT
    private var wired = emptyList<RecorderChannel>()
    private var network = emptyList<RecorderChannel>()

    override suspend fun hello(): String? {
        val info = get(Hikvision.INFO)
        if (!Onvif.hasElement(info, "DeviceInfo")) throw CameraHttpException("Not a Hikvision device")
        rtspPort = orElse(null) { Hikvision.rtspPort(get(Hikvision.PORTS)) } ?: CameraPaths.RTSP_PORT
        return Hikvision.value(info, "model")
    }

    override suspend fun channels(): List<RecorderChannel> {
        wired = orElse(wired) { Hikvision.wired(get(Hikvision.WIRED)) }
        network = orElse(network) { Hikvision.network(get(Hikvision.NETWORK), get(Hikvision.NETWORK_STATUS)) }
        return network + wired
    }

    override fun stream(c: Int, small: Boolean) = "rtsp://${config.host}:$rtspPort/Streaming/Channels/${c}0${if (small) 2 else 1}"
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
            rawHttp(CameraAddress(withLogin("http://$address"), config.port), "PUT", path, listOf("Content-Type: application/xml"), body) { _, h -> h.ok() }
        }
    }
}
