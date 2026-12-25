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
import kotlinx.coroutines.awaitCancellation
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

    suspend fun call(url: String, body: String, authenticated: Boolean = true): String {
        // The WS-Security token (a salted hash of the password) only goes to the camera we were pointed at.
        val sameHost = hostPortOf(url)?.first.equals(serviceHost, ignoreCase = true)
        val security = if (authenticated && sameHost && username.isNotBlank()) {
            val created = Instant.fromEpochMilliseconds((currentTimeMillis() + clockOffsetMs) / 1000 * 1000).toString()
            Onvif.securityHeader(username, password, secureRandomBytes(16), created)
        } else ""
        val r = http.withoutRedirects().post(url) {
            contentType(ContentType("application", "soap+xml").withParameter("charset", "utf-8"))
            setBody(Onvif.envelope(body, security))
            timeout { requestTimeoutMillis = 5_000; connectTimeoutMillis = 3_000 }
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

    suspend fun resolve(): CameraEndpoints {
        syncClock()
        val capabilities = runCatchingCancellable { call(deviceServiceUrl, Onvif.GET_CAPABILITIES) }
            .onFailure { if (it is OnvifFault && it.notAuthorized) throw it }
            .getOrNull()
        val media = capabilities?.let(Onvif::parseMediaXAddr) ?: deviceServiceUrl
        val profiles = Onvif.parseProfiles(call(media, Onvif.GET_PROFILES))
        // Main stream = the biggest resolution.
        val profile = profiles.maxByOrNull { (it.width ?: 0) * (it.height ?: 0) } ?: throw OnvifFault("Camera has no media profiles", false)
        val stream = runCatchingCancellable { Onvif.parseUri(call(media, Onvif.getStreamUri(profile.token))) }.getOrNull()
        val snap = runCatchingCancellable { Onvif.parseUri(call(media, Onvif.getSnapshotUri(profile.token))) }.getOrNull()
        if (stream == null && snap == null) throw OnvifFault("Camera returned no stream or snapshot URI", false)
        return CameraEndpoints(
            streamUrl = stream?.let { withCredentials(it, username, password, serviceHost) },
            streamKind = if (stream != null) CameraStreamKind.RTSP else CameraStreamKind.SNAPSHOT,
            snapshotUrl = snap?.let { withCredentials(it, username, password, serviceHost) },
            hasAudio = if (stream != null) profile.hasAudio else false,
            model = profile.name,
            ptz = capabilities?.let(Onvif::parsePtzXAddr)?.let { url ->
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
    private val tcpProbe: suspend (host: String, port: Int) -> Boolean = ::defaultTcpProbe,
) : PollingIntegration(config, logger, intervalMs = 20_000) {

    private var endpoints: CameraEndpoints? = null
    private val deviceId = config.deviceId("camera")
    private val base = "http://${config.host}${if (config.port == 80) "" else ":${config.port}"}"

    private var extrasJob: Job? = null

    private suspend fun drop() {
        extrasJob?.cancelAndJoin()
        extrasJob = null
        endpoints?.ptz?.let { PtzCameras.unregister(deviceId, it) }
        endpoints = null
    }

    override suspend fun stop() {
        super.stop()
        drop()
    }

    override suspend fun poll(): List<SmartDevice> {
        val ep = endpoints ?: resolveEndpoints().also {
            endpoints = it
            log("${config.name}: ${it.streamKind} ${redactCredentials(it.streamUrl ?: it.snapshotUrl ?: "")}")
            it.ptz?.let { ptz -> PtzCameras.register(deviceId, ptz) }
        }
        // stop() may have run on another thread while we were registering.
        if (!currentCoroutineContext().isActive) { drop(); throw CancellationException() }
        if (!alive(ep)) { drop(); error("Camera not answering") }
        if (extrasJob.let { it == null || it.isCancelled }) extrasJob = detectExtras()
        return listOf(
            SmartDevice(
                id = deviceId, name = config.name, nameAr = config.name, room = RoomId.OTHER, isOnline = true, ipAddress = config.host,
                streamUrl = ep.streamUrl, snapshotUrl = ep.snapshotUrl, streamKind = ep.streamKind, hasAudio = ep.hasAudio,
            ),
        )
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

    private suspend fun onvif(): CameraEndpoints =
        OnvifClient(http, base + "/" + config.onvifPath.trim().trimStart('/'), config.username, config.password).resolve()

    private fun explicitStream(): String? = config.streamPath.trim().ifEmpty { null }
    private fun explicitSnapshot(): String? = config.snapshotPath.trim().ifEmpty { null }

    internal suspend fun resolveEndpoints(): CameraEndpoints {
        val snapshotCandidates = explicitSnapshot()?.let { listOf(it) } ?: CameraPaths.snapshot
        return when (config.cameraProtocol) {
            CameraProtocol.ONVIF -> onvif().let { o ->
                explicitSnapshot()?.let { o.copy(snapshotUrl = http(it)) } ?: o
            }
            CameraProtocol.MJPEG -> {
                val stream = explicitStream()?.let(::http) ?: firstMjpeg(CameraPaths.mjpeg) ?: nextPortStream() ?: error("No MJPEG stream found — set the stream path")
                CameraEndpoints(stream, CameraStreamKind.MJPEG, firstSnapshot(snapshotCandidates), hasAudio = false)
            }
            CameraProtocol.SNAPSHOT -> {
                val snap = firstSnapshot(snapshotCandidates) ?: error("No snapshot found — set the snapshot path")
                CameraEndpoints(null, CameraStreamKind.SNAPSHOT, snap, hasAudio = false)
            }
            CameraProtocol.RTSP -> {
                val stream = rtsp(explicitStream() ?: "/")
                val snap = explicitSnapshot()?.let(::http)
                CameraEndpoints(stream, if (stream.contains(".m3u8")) CameraStreamKind.HLS else CameraStreamKind.RTSP, snap, hasAudio = null)
            }
            CameraProtocol.AUTO -> autoResolve(snapshotCandidates)
        }
    }

    private suspend fun autoResolve(snapshotCandidates: List<String>): CameraEndpoints {
        // A wrong ONVIF password only matters if nothing else answers (MJPEG/snapshot are often open).
        var onvifAuthError: OnvifFault? = null
        val o = try { onvif() } catch (e: CancellationException) { throw e } catch (e: Exception) {
            if (e is OnvifFault && e.notAuthorized) onvifAuthError = e
            null
        }
        val explicit = explicitStream()
        // MJPEG allows photos and recording, so it wins over RTSP when both exist.
        val mjpeg = when {
            explicit != null && !explicit.startsWith("rtsp://") -> http(explicit).takeIf { looksLikeMjpeg(http, it, credentialHost = config.host) }
            // A camera with an ONVIF stream already answers: no extra probe for it.
            explicit == null -> firstMjpeg(CameraPaths.mjpeg) ?: if (o?.streamUrl == null) nextPortStream() else null
            else -> null
        }
        val snap = explicitSnapshot()?.let(::http) ?: o?.snapshotUrl ?: firstSnapshot(snapshotCandidates)
        return when {
            mjpeg != null -> CameraEndpoints(mjpeg, CameraStreamKind.MJPEG, snap, hasAudio = false, model = o?.model, ptz = o?.ptz)
            explicit?.startsWith("rtsp://") == true -> CameraEndpoints(rtsp(explicit), CameraStreamKind.RTSP, snap, hasAudio = o?.hasAudio, ptz = o?.ptz)
            o?.streamUrl != null -> o.copy(snapshotUrl = snap)
            snap != null -> CameraEndpoints(null, CameraStreamKind.SNAPSHOT, snap, hasAudio = false, ptz = o?.ptz)
            explicit == null && onvifAuthError != null -> throw onvifAuthError
            explicit == null && config.username.isBlank() && rtspWantsLogin(rtsp("/")) -> throw LoginRefusedException("The camera asks for a password")
            tcpProbe(config.host, CameraPaths.RTSP_PORT) -> CameraEndpoints(rtsp(explicit ?: "/"), CameraStreamKind.RTSP, null, hasAudio = null, ptz = o?.ptz)
            else -> throw onvifAuthError ?: IllegalStateException("No ONVIF, MJPEG, snapshot or RTSP answer from ${config.host}")
        }
    }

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

private suspend fun defaultTcpProbe(host: String, port: Int): Boolean {
    val c = TcpConnector()
    return try {
        withTimeoutOrNull(1_500) { runCatchingCancellable { c.connect(host, port).close(); true }.getOrDefault(false) } ?: false
    } finally { c.close() }
}
