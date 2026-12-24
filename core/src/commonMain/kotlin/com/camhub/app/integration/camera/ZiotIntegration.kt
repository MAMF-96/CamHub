package com.camhub.app.integration.camera

import com.camhub.app.debug.DebugLogger
import com.camhub.app.discovery.FoundCamera
import com.camhub.app.discovery.FoundCameraKind
import com.camhub.app.discovery.VendorCameraProbe
import com.camhub.app.integration.PollingIntegration
import com.camhub.app.integration.deviceId
import com.camhub.app.integration.net.TcpConnector
import com.camhub.app.model.CameraStreamKind
import com.camhub.app.model.DeviceCommand
import com.camhub.app.model.IntegrationConfig
import com.camhub.app.model.IntegrationKind
import com.camhub.app.model.RoomId
import com.camhub.app.model.SmartDevice
import com.camhub.app.platform.currentTimeMillis
import io.ktor.client.HttpClient
import kotlinx.coroutines.withTimeoutOrNull

/** `/webcam` is what a user of a real X5 reported; the other one is named in the firmware. */
private val PATHS = listOf("/webcam", "/webcam/jpeg_dvp")

private fun ziotUrls(host: String, port: Int) = PATHS.map { "rtsp://$host:$port$it" }

/** Address and video track of the first path that answers. */
private suspend fun findZiotVideo(host: String, port: Int): Pair<String, RtspVideo> {
    var error: Throwable? = null
    for (url in ziotUrls(host, port)) {
        runCatchingCancellable { rtspVideo(url) }.onSuccess { return url to it }.onFailure { error = error ?: it }
    }
    throw error!!
}

/**
 * A Z-IOT CAM camera (`ZIOT…` hotspot, X5 and similar) on its own hotspot, where it serves RTSP on 192.168.1.1:7070.
 * On home Wi-Fi it closes that port and only talks to the maker's cloud, which this app does not use.
 */
class ZiotIntegration(config: IntegrationConfig, logger: DebugLogger) : PollingIntegration(config, logger, intervalMs = 10_000) {
    private var found: Pair<String, RtspVideo>? = null

    override suspend fun poll(): List<SmartDevice> {
        val (url, video) = found?.takeIf { RtspJpegActivity.isActive(it.first) }
            ?: findZiotVideo(config.host, config.port).also { found = it }
        return listOf(
            SmartDevice(
                id = config.deviceId("camera"), name = config.name, nameAr = config.name, room = RoomId.OTHER, isOnline = true, ipAddress = config.host,
                // JPEG goes the MJPEG way (photos, recording, motion, iOS); anything else to the platform player.
                streamUrl = url, streamKind = if (video.isJpeg) CameraStreamKind.MJPEG else CameraStreamKind.RTSP,
                hasAudio = if (video.isJpeg) video.sound != null else null,
            ),
        )
    }

    override suspend fun send(device: SmartDevice, command: DeviceCommand): Result<Unit> =
        Result.failure(UnsupportedOperationException("Not supported"))

    override suspend fun ping(): Result<Long> = runCatchingCancellable {
        val t = currentTimeMillis()
        findZiotVideo(config.host, config.port)
        currentTimeMillis() - t
    }
}

class ZiotCameraProbe(private val port: Int = IntegrationKind.ZIOT.defaultPort, private val timeoutMs: Long = 700) : VendorCameraProbe {
    override suspend fun probe(host: String, selector: TcpConnector): FoundCamera? {
        // Already added and playing: a second connection could cut the picture.
        if (ziotUrls(host, port).any(RtspJpegActivity::isActive)) return null
        withTimeoutOrNull(timeoutMs) { runCatchingCancellable { selector.connect(host, port).close() }.getOrNull() } ?: return null
        return runCatchingCancellable { findZiotVideo(host, port) }.getOrNull()
            ?.let { FoundCamera.of(FoundCameraKind.ZIOT, host, port, "Z-IoT camera") }
    }
}
