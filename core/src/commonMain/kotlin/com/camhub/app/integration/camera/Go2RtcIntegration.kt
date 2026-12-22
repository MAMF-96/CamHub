package com.camhub.app.integration.camera

import com.camhub.app.debug.DebugLogger
import com.camhub.app.integration.PollingIntegration
import com.camhub.app.integration.deviceId
import com.camhub.app.model.CameraStreamKind
import com.camhub.app.model.DeviceCommand
import com.camhub.app.model.IntegrationConfig
import com.camhub.app.model.RoomId
import com.camhub.app.model.SmartDevice
import com.camhub.app.platform.currentTimeMillis
import io.ktor.client.HttpClient
import io.ktor.http.encodeURLParameter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** go2rtc's default RTSP port; a server configured with another one is not detected. */
private const val GO2RTC_RTSP_PORT = 8554

/**
 * A go2rtc server (also the one inside Frigate): one CAMERA per entry of `GET /api/streams`.
 * RTSP for live view, `/api/frame.jpeg` for stills.
 */
class Go2RtcIntegration(
    config: IntegrationConfig,
    logger: DebugLogger,
    private val http: HttpClient,
) : PollingIntegration(config, logger, intervalMs = 20_000) {

    private fun url(scheme: String, port: Int, path: String) =
        withCredentials("$scheme://${config.host}:$port/$path", config.username, config.password, config.host)

    private suspend fun streamNames(): List<String> {
        val body = fetchText(http, url("http", config.port, "api/streams"), config.host)
        val streams = runCatching { Json.parseToJsonElement(body) as JsonObject }.getOrNull()
            ?: throw CameraHttpException("Not a go2rtc server")
        return streams.keys.toList()
    }

    override suspend fun poll(): List<SmartDevice> = streamNames().map { name ->
        val encoded = name.encodeURLParameter()
        SmartDevice(
            id = config.deviceId(name), name = name, nameAr = name, room = RoomId.OTHER, isOnline = true, ipAddress = config.host,
            streamUrl = url("rtsp", GO2RTC_RTSP_PORT, encoded),
            snapshotUrl = url("http", config.port, "api/frame.jpeg?src=$encoded"),
            streamKind = CameraStreamKind.RTSP,
        )
    }

    override suspend fun send(device: SmartDevice, command: DeviceCommand): Result<Unit> =
        Result.failure(UnsupportedOperationException("Not supported"))

    override suspend fun ping(): Result<Long> = runCatchingCancellable {
        val t = currentTimeMillis()
        streamNames()
        currentTimeMillis() - t
    }
}
