package com.camhub.app.discovery

import com.camhub.app.integration.LanScanner
import com.camhub.app.model.IntegrationConfig
import com.camhub.app.model.IntegrationKind
import com.camhub.app.storage.PreferencesStorage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** How a camera was recognised. [priority]: higher wins when several probes hit the same host. */
enum class FoundCameraKind(val label: String, val priority: Int) {
    ONVIF("ONVIF", 5),
    MJPEG("MJPEG", 4),
    SNAPSHOT("Snapshot", 3),
    RTSP("RTSP", 2),
    /** LawMate PV / Novatek (`cmd=3012` firmware string names a known model). Its own family, like V720. */
    PV("PV/LawMate", 7),
    V720("V720", 6),
    ZIOT("Z-IoT", 8),
}

/** A camera seen on the network that is not (yet) one of the user's integrations. */
data class FoundCamera(
    /** Stable per camera: `camera://host` or `v720://host` (several probes of one host collapse into one id). */
    val id: String,
    val kind: FoundCameraKind,
    val host: String,
    val port: Int,
    val label: String,
    val detail: String,
    /** ONVIF device-service path when it is not the default. */
    val path: String? = null,
) {
    val isV720: Boolean get() = kind == FoundCameraKind.V720
    val isPv: Boolean get() = kind == FoundCameraKind.PV

    /** Address in the form [LanScanner.parseAddress] / `CameraHub.pair()` understands. */
    val pairAddress: String
        get() = when {
            isV720 -> LanScanner.address(IntegrationKind.V720, LanScanner.targetOf(host, port, null))
            isPv -> LanScanner.address(IntegrationKind.PV_NOVATEK, LanScanner.targetOf(host, port, null))
            kind == FoundCameraKind.ZIOT -> LanScanner.address(IntegrationKind.ZIOT, LanScanner.targetOf(host, port, null))
            // RTSP-only cameras keep the integration's default (HTTP) port: the camera integration finds RTSP on 554 itself.
            else -> LanScanner.address(IntegrationKind.CAMERA, LanScanner.targetOf(host, if (kind == FoundCameraKind.RTSP) null else port, path))
        }

    companion object {
        fun idOf(kind: FoundCameraKind, host: String) = when (kind) {
            FoundCameraKind.V720 -> "v720://"
            FoundCameraKind.PV -> "pv://"
            FoundCameraKind.ZIOT -> "ziot://"
            else -> "camera://"
        } + host
        fun of(kind: FoundCameraKind, host: String, port: Int, label: String, detail: String = kind.label, path: String? = null) =
            FoundCamera(idOf(kind, host), kind, host, port, label, detail, path)
    }
}

/**
 * Collapses raw probe hits: one camera per [FoundCamera.id] (host + V720-or-not). The strongest probe supplies
 * port / path / label; [FoundCamera.detail] lists every probe that answered, e.g. `ONVIF + RTSP`.
 */
fun mergeFoundCameras(hits: List<FoundCamera>): List<FoundCamera> =
    hits.groupBy { it.id }.values.map { group ->
        val best = group.maxBy { it.kind.priority }
        val kinds = group.map { it.kind }.distinct().sortedByDescending { it.priority }.joinToString(" + ") { it.label }
        val label = group.firstOrNull { it.kind == FoundCameraKind.ONVIF && !it.label.isGenericCameraLabel() }?.label ?: best.label
        best.copy(label = label, detail = "$kinds · ${best.host}:${best.port}")
    }.sortedWith(compareBy({ it.host.split('.').mapNotNull(String::toIntOrNull).fold(0L) { a, b -> a * 256 + b } }, { it.id }))

private fun String.isGenericCameraLabel() = isBlank() || startsWith("ONVIF camera")

/** True when [c] is already one of [integrations] (same host, same family: V720, PV, or every other camera). */
fun isAlreadyAdded(c: FoundCamera, integrations: List<IntegrationConfig>): Boolean = integrations.any {
    it.host.equals(c.host, ignoreCase = true) && it.kind == when {
        c.isV720 -> IntegrationKind.V720
        c.isPv -> IntegrationKind.PV_NOVATEK
        c.kind == FoundCameraKind.ZIOT -> IntegrationKind.ZIOT
        else -> IntegrationKind.CAMERA
    }
}

/** What the user should still be offered: not added as an integration and not dismissed. */
fun filterFoundCameras(found: List<FoundCamera>, integrations: List<IntegrationConfig>, dismissed: Set<String>): List<FoundCamera> =
    found.filter { it.id !in dismissed && !isAlreadyAdded(it, integrations) }

val CAMERA_SCAN_INTERVALS_MINUTES = listOf(5, 15, 30, 60)

/** Persisted discovery preferences plus the ids the user dismissed / was already told about. */
@Serializable
data class CameraDiscoverySettings(
    val autoScan: Boolean = true,
    val intervalMinutes: Int = 15,
    val notifications: Boolean = true,
    val dismissed: Set<String> = emptySet(),
    /** Cameras a notification was already considered for: only unseen ones notify. */
    val notified: Set<String> = emptySet(),
)

class CameraDiscoveryStore(private val storage: PreferencesStorage) {
    private val json = Json { ignoreUnknownKeys = true }
    private val state = MutableStateFlow(
        storage.readBlob(KEY)?.let { runCatching { json.decodeFromString(CameraDiscoverySettings.serializer(), it) }.getOrNull() }
            ?: CameraDiscoverySettings()
    )
    val settings: StateFlow<CameraDiscoverySettings> = state.asStateFlow()

    fun update(f: (CameraDiscoverySettings) -> CameraDiscoverySettings) {
        val next = state.updateAndGet(f)
        storage.writeBlob(KEY, json.encodeToString(CameraDiscoverySettings.serializer(), next))
    }

    fun setAutoScan(on: Boolean) = update { it.copy(autoScan = on) }
    fun setIntervalMinutes(m: Int) = update { it.copy(intervalMinutes = m.takeIf { v -> v in CAMERA_SCAN_INTERVALS_MINUTES } ?: 15) }
    fun setNotifications(on: Boolean) = update { it.copy(notifications = on) }
    fun dismiss(id: String) = update { it.copy(dismissed = it.dismissed + id) }
    fun resetDismissed() = update { it.copy(dismissed = emptySet()) }

    companion object { const val KEY = "camera_discovery_json" }
}

private fun <T> MutableStateFlow<T>.updateAndGet(f: (T) -> T): T {
    while (true) {
        val prev = value
        val next = f(prev)
        if (compareAndSet(prev, next)) return next
    }
}
