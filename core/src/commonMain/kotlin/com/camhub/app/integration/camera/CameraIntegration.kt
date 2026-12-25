package com.camhub.app.integration.camera

import com.camhub.app.debug.DebugLogger
import com.camhub.app.integration.PollingIntegration
import com.camhub.app.integration.deviceId
import com.camhub.app.integration.net.TcpConnector
import com.camhub.app.debug.LogChannel
import com.camhub.app.debug.LogDirection
import com.camhub.app.model.CameraProtocol
import com.camhub.app.model.CameraStreamKind
import com.camhub.app.model.DeviceCommand
import com.camhub.app.model.IntegrationConfig
import com.camhub.app.model.RoomId
import com.camhub.app.model.SmartDevice
import com.camhub.app.platform.currentTimeMillis
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.Instant
import com.camhub.app.platform.secureRandomBytes

/** Where a camera's pictures come from, once resolved. URLs carry credentials as userinfo. */
data class CameraEndpoints(
    val streamUrl: String?,
    val streamKind: CameraStreamKind,
    val snapshotUrl: String?,
    val hasAudio: Boolean?,
    val model: String? = null,
    val ptz: OnvifPtz? = null,
    /** Which camera of a recorder, from 1. */
    val number: Int = 1,
    val events: OnvifEvents? = null,
)

/** Common paths used by cheap Wi-Fi cameras, ESP32-CAM, IP Webcam (Android), Foscam, Hikvision, Dahua… */
object CameraPaths {
    val mjpeg = listOf("/video", "/mjpeg", "/videostream.cgi", "/stream", "/cgi-bin/mjpg/video.cgi", "/mjpg/video.mjpg")
    val snapshot = listOf("/snapshot.jpg", "/snap.jpg", "/image.jpg", "/cgi-bin/snapshot.cgi", "/tmpfs/auto.jpg", "/shot.jpg", "/capture")
    val rtsp = listOf("/live", "/h264", "/11", "/stream1")
    const val RTSP_PORT = 554
}

/** Minimal ONVIF client: device + media services over HTTP SOAP with WS-UsernameToken digest auth. */
class OnvifClient(
    private val http: HttpClient,
    private val deviceServiceUrl: String,
    private val username: String,
    private val password: String,
) {
    private var clockOffsetMs = 0L

    private val serviceHost = hostPortOf(deviceServiceUrl)?.first

    suspend fun call(url: String, body: String, authenticated: Boolean = true, header: String = "", waitMs: Long = 5_000): String {
        // The WS-Security token (a salted hash of the password) only goes to the camera we were pointed at.
        val sameHost = hostPortOf(url)?.first.equals(serviceHost, ignoreCase = true)
        val security = if (authenticated && sameHost && username.isNotBlank()) {
            val created = Instant.fromEpochMilliseconds((currentTimeMillis() + clockOffsetMs) / 1000 * 1000).toString()
            Onvif.securityHeader(username, password, secureRandomBytes(16), created)
        } else ""
        val r = http.withoutRedirects().post(url) {
            contentType(ContentType("application", "soap+xml").withParameter("charset", "utf-8"))
            setBody(Onvif.envelope(body, security + header))
            timeout { requestTimeoutMillis = waitMs; socketTimeoutMillis = waitMs; connectTimeoutMillis = 3_000 }
        }
        val text = r.bodyAsText()
        Onvif.checkFault(text)
        if (r.status == HttpStatusCode.Unauthorized) throw OnvifFault("Wrong username or password", notAuthorized = true)
        if (r.status.value >= 400) throw OnvifFault("ONVIF HTTP ${r.status.value}", notAuthorized = false)
        return text
    }

    /** Learns the camera's clock first: digests are rejected when `Created` is far from the camera's time. */
    private suspend fun syncClock() {
        runCatchingCancellable { call(deviceServiceUrl, Onvif.GET_SYSTEM_DATE_AND_TIME, authenticated = false) }.getOrNull()
            ?.let(Onvif::parseUtcDateTime)
            ?.let { runCatching { Instant.parse(it).toEpochMilliseconds() }.getOrNull() }
            ?.let { clockOffsetMs = it - currentTimeMillis() }
    }

    /** One per camera: recorders have several. */
    suspend fun resolve(): List<CameraEndpoints> {
        syncClock()
        val capabilities = runCatchingCancellable { call(deviceServiceUrl, Onvif.GET_CAPABILITIES) }
            .onFailure { if (it is OnvifFault && it.notAuthorized) throw it }
            .getOrNull()
        val media = capabilities?.let(Onvif::parseMediaXAddr) ?: deviceServiceUrl
        val profiles = Onvif.parseProfiles(call(media, Onvif.GET_PROFILES))
        if (profiles.isEmpty()) throw OnvifFault("Camera has no media profiles", false)
        val ptzUrl = capabilities?.let(Onvif::parsePtzXAddr)
        val sources = profiles.groupBy { it.source }.let { m -> if (m.size > 1) m - null else m }.values.toList()
        suspend fun of(i: Int) = runCatchingCancellable { endpoints(media, sources[i], ptzUrl).copy(number = i + 1) }
        val first = sources.indices.chunked(4).flatMap { some -> coroutineScope { some.map { async { of(it) } }.awaitAll() } }
        // Once more, alone, unless it said no: busy recorders leave some out.
        val all = first.mapIndexed { i, r -> if (r.isSuccess || sources.size == 1 || r.exceptionOrNull() is OnvifFault) r else of(i) }
        val found = all.mapNotNull { it.getOrNull() }.ifEmpty { throw all.first().exceptionOrNull()!! }
        if (found.size > 1) found.mapNotNullTo(mutableSetOf()) { e -> e.snapshotUrl?.let(::hostPortOf) }.forEach { (h, p) -> DigestHosts.addRecorder("$h:$p"); DigestHosts.forgetRefusal("$h:$p") }
        // Which camera of a recorder an event is about is told in too many ways.
        val events = capabilities?.let(Onvif::parseEventsXAddr)?.takeIf { found.size == 1 } ?: return found
        val bell = runCatchingCancellable { call(events, Onvif.GET_EVENT_PROPERTIES) }.getOrNull()?.let { t -> listOf("visitor", "doorbell").any { it in t.lowercase() } } == true
        return listOf(found[0].copy(events = OnvifEvents(this, events, bell)))
    }

    private suspend fun endpoints(media: String, profiles: List<OnvifProfile>, ptzUrl: String?): CameraEndpoints {
        // Main stream = the biggest resolution.
        val profile = profiles.maxBy { (it.width ?: 0) * (it.height ?: 0) }
        val stream = runCatchingCancellable { Onvif.parseUri(call(media, Onvif.getStreamUri(profile.token))) }.getOrNull()
        val snap = runCatchingCancellable { Onvif.parseUri(call(media, Onvif.getSnapshotUri(profile.token))) }.getOrNull()
        if (stream == null && snap == null) throw OnvifFault("Camera returned no stream or snapshot URI", false)
        return CameraEndpoints(
            streamUrl = stream?.let { withCredentials(it, username, password, serviceHost) },
            streamKind = if (stream != null) CameraStreamKind.RTSP else CameraStreamKind.SNAPSHOT,
            snapshotUrl = snap?.let { withCredentials(it, username, password, serviceHost) },
            hasAudio = if (stream != null) profile.hasAudio else false,
            model = profile.name,
            ptz = ptzUrl?.let { url ->
                (profile.takeIf { it.hasPtz } ?: profiles.firstOrNull { it.hasPtz })?.let { OnvifPtz(this, url, it.token) }
            },
        )
    }
}

/**
 * A Wi-Fi IP camera talking ONVIF, RTSP, MJPEG or plain HTTP snapshots. Exposes one CAMERA
 * device; health = the camera still answers (snapshot / stream headers / RTSP port).
 */
class CameraIntegration(
    config: IntegrationConfig,
    logger: DebugLogger,
    private val http: HttpClient,
    private val tcpProbe: suspend (host: String, port: Int) -> Boolean = ::tcpAnswers,
) : PollingIntegration(config, logger, intervalMs = 20_000) {

    private var endpoints: List<CameraEndpoints>? = null
    private val deviceId = config.deviceId("camera")
    private fun idOf(e: CameraEndpoints) = if (e.number == 1) deviceId else deviceId + e.number
    private val base = "http://${config.host}${if (config.port == 80) "" else ":${config.port}"}"

    private var extrasJob: Job? = null
    private var alarms: AlarmSource? = null

    private suspend fun drop() {
        extrasJob?.cancelAndJoin()
        extrasJob = null
        endpoints?.forEach { e -> e.ptz?.let { PtzCameras.unregister(idOf(e), it) } }
        alarms?.let { CameraAlarms.unregister(deviceId, it) }
        alarms = null
        endpoints = null
    }

    override suspend fun stop() {
        super.stop()
        drop()
    }

    override suspend fun poll(): List<SmartDevice> {
        val ep = endpoints ?: run { hostPortOf(base)?.let { (h, p) -> DigestHosts.addProbed("$h:$p") }; resolveEndpoints() }.also {
            endpoints = it
            it.forEach { e ->
                log("${config.name}: ${e.streamKind} ${redactCredentials(e.streamUrl ?: e.snapshotUrl ?: "")}")
                e.ptz?.let { ptz -> PtzCameras.register(idOf(e), ptz) }
                e.events?.let { ev -> alarms = AlarmLine { said -> ev.listen { said(1, it) } }.of(1, ev.rings).also { CameraAlarms.register(deviceId, it) } }
            }
        }
        // stop() may have run on another thread while we were registering.
        if (!currentCoroutineContext().isActive) { drop(); throw CancellationException() }
        if (!alive(ep)) { drop(); error("Camera not answering") }
        if (extrasJob.let { it == null || it.isCancelled }) extrasJob = detectExtras()
        return ep.map { e ->
            val name = if (ep.size == 1) config.name else if (config.name == "Camera ${config.host}") "Camera ${e.number}" else "${config.name} ${e.number}"
            SmartDevice(
                id = idOf(e), name = name, nameAr = name, room = RoomId.OTHER, isOnline = true, ipAddress = config.host,
                streamUrl = e.streamUrl, snapshotUrl = e.snapshotUrl, streamKind = e.streamKind, hasAudio = e.hasAudio,
            )
        }
    }

    /** In the background, as a child of the poll loop: it never delays or fails the camera, and ends with it. */
    private suspend fun detectExtras(): Job = CoroutineScope(currentCoroutineContext()).launch {
        val url = withCredentials(base, config.username, config.password)
        launch {
            if (config.username.isBlank()) return@launch
            val talk = runCatchingCancellable { hikvisionTalk(url) }.onFailure { logger.log(LogChannel.HTTP, LogDirection.INFO, "${config.name}: talking not offered", it.message) }.getOrNull() ?: return@launch
            CameraTalks.register(deviceId, talk)
            try { awaitCancellation() } finally { CameraTalks.unregister(deviceId, talk) }
        }
        val extras = detectCameraExtras(http, url, config.host) ?: return@launch
        CameraExtras.register(deviceId, extras)
        try { awaitCancellation() } finally { CameraExtras.unregister(deviceId, extras) }
    }

    override suspend fun send(device: SmartDevice, command: DeviceCommand): Result<Unit> =
        Result.failure(UnsupportedOperationException("Not supported"))

    override suspend fun ping(): Result<Long> = runCatchingCancellable {
        val t = currentTimeMillis()
        val ep = endpoints ?: error("Camera not resolved yet")
        if (!alive(ep)) error("Camera not answering")
        currentTimeMillis() - t
    }

    private fun url(pathOrUrl: String): String =
        if (pathOrUrl.contains("://")) pathOrUrl else base + "/" + pathOrUrl.trimStart('/')

    private fun http(pathOrUrl: String) = withCredentials(url(pathOrUrl), config.username, config.password, config.host)

    private fun rtsp(pathOrUrl: String): String = withCredentials(
        if (pathOrUrl.startsWith("rtsp://")) pathOrUrl else "rtsp://${config.host}:${CameraPaths.RTSP_PORT}/${pathOrUrl.trimStart('/')}",
        config.username, config.password, config.host,
    )

    private suspend fun firstSnapshot(candidates: List<String>): String? =
        candidates.map(::http).firstOrNull { u -> runCatchingCancellable { fetchSnapshot(http, u, 3_000, config.host) }.isSuccess }

    private suspend fun firstMjpeg(candidates: List<String>): String? =
        candidates.map(::http).firstOrNull { looksLikeMjpeg(http, it, credentialHost = config.host) }

    /** ESP32-CAM serves `/stream` one port above its web page; only asked when the web port has no MJPEG. */
    private suspend fun nextPortStream(): String? {
        if (config.port >= 65535) return null
        val url = http("http://${config.host}:${config.port + 1}/stream")
        return url.takeIf { looksLikeMjpeg(http, it, 2_000, config.host) }
    }

    private suspend fun onvif(): List<CameraEndpoints> =
        OnvifClient(http, base + "/" + config.onvifPath.trim().trimStart('/'), config.username, config.password).resolve()

    private fun explicitStream(): String? = config.streamPath.trim().ifEmpty { null }
    private fun explicitSnapshot(): String? = config.snapshotPath.trim().ifEmpty { null }

    /**
     * Everything RTSP has, for a camera or recorder that says nothing else about itself. [path] may have `{n}` for the number
     * of the camera, and may be a whole address with a port of its own.
     */
    private suspend fun rtspCameras(path: String?): List<CameraEndpoints> {
        val whole = path?.startsWith("rtsp://") == true
        val pattern = (if (whole) path!!.substringAfter("://").substringAfter('/', "") else path)?.ifEmpty { null }
        val single = if (whole || path != null) rtsp(path!!) else if (!tcpProbe(config.host, CameraPaths.RTSP_PORT) && tcpProbe(config.host, 8554)) rtsp("rtsp://${config.host}:8554/") else rtsp("/")
        if (pattern != null && "{n}" !in pattern) return listOf(CameraEndpoints(single, CameraStreamKind.RTSP, null, hasAudio = null))
        val base = single.substringBefore("://") + "://" + single.substringAfter("://").substringBefore('/')
        val found = RecorderPaths.find(base, pattern)
        if (found.isEmpty() && pattern != null) error("No camera at $pattern")
        return found.ifEmpty { mapOf(1 to single) }.map { (n, url) -> CameraEndpoints(url, CameraStreamKind.RTSP, null, hasAudio = null, number = n) }
    }

    internal suspend fun resolveEndpoints(): List<CameraEndpoints> {
        val snapshotCandidates = explicitSnapshot()?.let { listOf(it) } ?: CameraPaths.snapshot
        return when (config.cameraProtocol) {
            CameraProtocol.ONVIF -> onvif().let { o ->
                explicitSnapshot()?.let { listOf(o.first().copy(snapshotUrl = http(it))) + o.drop(1) } ?: o
            }
            CameraProtocol.MJPEG -> {
                val stream = explicitStream()?.let(::http) ?: firstMjpeg(CameraPaths.mjpeg) ?: nextPortStream() ?: error("No MJPEG stream found — set the stream path")
                listOf(CameraEndpoints(stream, CameraStreamKind.MJPEG, firstSnapshot(snapshotCandidates), hasAudio = false))
            }
            CameraProtocol.SNAPSHOT -> {
                val snap = firstSnapshot(snapshotCandidates) ?: error("No snapshot found — set the snapshot path")
                listOf(CameraEndpoints(null, CameraStreamKind.SNAPSHOT, snap, hasAudio = false))
            }
            CameraProtocol.RTSP -> {
                val path = explicitStream()
                if (path == null || "{n}" in path || Regex("^rtsp://[^/]+/?$").matches(path)) return rtspCameras(path).let { l -> explicitSnapshot()?.let { s -> listOf(l.first().copy(snapshotUrl = http(s))) + l.drop(1) } ?: l }
                val stream = rtsp(path)
                val snap = explicitSnapshot()?.let(::http)
                listOf(CameraEndpoints(stream, if (stream.contains(".m3u8")) CameraStreamKind.HLS else CameraStreamKind.RTSP, snap, hasAudio = null))
            }
            CameraProtocol.AUTO -> autoResolve(snapshotCandidates)
        }
    }

    private suspend fun autoResolve(snapshotCandidates: List<String>): List<CameraEndpoints> {
        if ("{n}" in config.streamPath) return rtspCameras(explicitStream())
        // A wrong ONVIF password only matters if nothing else answers (MJPEG/snapshot are often open).
        var onvifAuthError: OnvifFault? = null
        val all = try { onvif() } catch (e: CancellationException) { throw e } catch (e: Exception) {
            if (e is OnvifFault && e.notAuthorized) onvifAuthError = e
            null
        }
        val explicit = explicitStream()
        if (all != null && all.size > 1 && explicit == null) return explicitSnapshot()?.let { listOf(all.first().copy(snapshotUrl = http(it))) + all.drop(1) } ?: all
        val o = all?.first()
        // MJPEG allows photos and recording, so it wins over RTSP when both exist.
        val mjpeg = when {
            explicit != null && !explicit.startsWith("rtsp://") -> http(explicit).takeIf { looksLikeMjpeg(http, it, credentialHost = config.host) }
            // A camera with an ONVIF stream already answers: no extra probe for it.
            explicit == null -> firstMjpeg(CameraPaths.mjpeg) ?: if (o?.streamUrl == null) nextPortStream() else null
            else -> null
        }
        val snap = explicitSnapshot()?.let(::http) ?: o?.snapshotUrl ?: firstSnapshot(snapshotCandidates)
        return listOf(when {
            mjpeg != null -> CameraEndpoints(mjpeg, CameraStreamKind.MJPEG, snap, hasAudio = false, model = o?.model, ptz = o?.ptz, events = o?.events)
            explicit?.startsWith("rtsp://") == true -> CameraEndpoints(rtsp(explicit), CameraStreamKind.RTSP, snap, hasAudio = o?.hasAudio, ptz = o?.ptz, events = o?.events)
            o?.streamUrl != null -> o.copy(snapshotUrl = snap)
            snap != null -> CameraEndpoints(null, CameraStreamKind.SNAPSHOT, snap, hasAudio = false, ptz = o?.ptz, events = o?.events)
            explicit == null && onvifAuthError != null -> throw onvifAuthError
            explicit == null && config.username.isBlank() && rtspWantsLogin(rtsp("/")) -> throw LoginRefusedException("The camera asks for a password")
            tcpProbe(config.host, CameraPaths.RTSP_PORT) || explicit == null && tcpProbe(config.host, 8554) -> return rtspCameras(explicit)
            else -> throw onvifAuthError ?: IllegalStateException("No ONVIF, MJPEG, snapshot or RTSP answer from ${config.host}")
        })
    }

    /** A recorder is there as long as its video server is, whichever cameras are off. */
    private suspend fun alive(all: List<CameraEndpoints>): Boolean =
        if (all.size > 1) all.any { it.streamKind == CameraStreamKind.RTSP } && hostPortOf(all.first { it.streamUrl != null }.streamUrl!!)?.let { (h, p) -> tcpProbe(h, p) } == true || alive(all.first())
        else alive(all.first())

    private suspend fun alive(ep: CameraEndpoints): Boolean {
        ep.snapshotUrl?.let { if (runCatchingCancellable { fetchSnapshot(http, it, 5_000, config.host) }.isSuccess) return true }
        val s = ep.streamUrl ?: return false
        return when (ep.streamKind) {
            CameraStreamKind.MJPEG -> looksLikeMjpeg(http, s, 5_000, config.host)
            CameraStreamKind.RTSP -> hostPortOf(s)?.let { (h, p) -> tcpProbe(h, p) } ?: false
            CameraStreamKind.HLS -> true
            CameraStreamKind.SNAPSHOT, CameraStreamKind.V720 -> false
        }
    }
}

internal suspend fun tcpAnswers(host: String, port: Int): Boolean {
    val c = TcpConnector()
    return try {
        withTimeoutOrNull(1_500) { runCatchingCancellable { c.connect(host, port).close(); true }.getOrDefault(false) } ?: false
    } finally { c.close() }
}
