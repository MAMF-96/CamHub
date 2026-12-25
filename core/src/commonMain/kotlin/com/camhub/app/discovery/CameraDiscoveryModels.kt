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
enum class FoundCameraKind(val label: String, val priority: Int, val integration: IntegrationKind = IntegrationKind.CAMERA) {
    ONVIF("ONVIF", 5),
    MJPEG("MJPEG", 4),
    SNAPSHOT("Snapshot", 2),
    RTSP("RTSP", 1),
    /** LawMate PV / Novatek (`cmd=3012` firmware string names a known model). Its own family, like V720. */
    PV("PV/LawMate", 7, IntegrationKind.PV_NOVATEK),
    V720("V720", 6, IntegrationKind.V720),
    ZIOT("Z-IoT", 8, IntegrationKind.ZIOT),
    PPPP("P2P", 8, IntegrationKind.PPPP),
    JIELI("Jieli", 8, IntegrationKind.JIELI),
    GOPRO("GoPro", 9, IntegrationKind.GOPRO),
    // Below ONVIF: where the open standard is on, it also brings saved positions.
    DVRIP("XMEye", 3, IntegrationKind.DVRIP),
    REOLINK("Reolink", 3, IntegrationKind.REOLINK),
    ESEE("EseeCloud", 3, IntegrationKind.ESEE),
    // Above ONVIF: that is off in most of its recorders, and wants a login of its own.
    HIKVISION("Hikvision", 6, IntegrationKind.HIKVISION),
    DAHUA("Dahua", 3, IntegrationKind.DAHUA),
    SCOPE("Scope", 8, IntegrationKind.SCOPE),
    DOORBIRD("DoorBird", 8, IntegrationKind.DOORBIRD),
    AMBARELLA("Action camera", 9, IntegrationKind.AMBARELLA),
    SONY("Sony", 9, IntegrationKind.SONY),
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
    /** The camera's own ID where the search learns it: it stays when the address changes. */
    val uid: String? get() = label.takeIf { kind == FoundCameraKind.PPPP && it.count { c -> c == '-' } == 2 }
    val isPv: Boolean get() = kind == FoundCameraKind.PV

    /** Address in the form [LanScanner.parseAddress] / `CameraHub.pair()` understands. */
    val pairAddress: String
        // RTSP-only cameras keep the integration's default (HTTP) port: the camera integration finds RTSP on 554 itself.
        get() = LanScanner.address(kind.integration, LanScanner.targetOf(host, if (kind == FoundCameraKind.RTSP) null else port, path))

    companion object {
        // "pv" is what older versions stored for dismissed cameras.
        fun idOf(kind: FoundCameraKind, host: String) = (if (kind == FoundCameraKind.PV) "pv" else kind.integration.name.lowercase()) + "://" + host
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

/**
 * What there is to connect: per address the best way to talk to the camera there, unless one of [integrations] stands for
 * that address already or the user dismissed a camera there.
 */
fun filterFoundCameras(found: List<FoundCamera>, integrations: List<IntegrationConfig>, dismissed: Set<String>): List<FoundCamera> {
    val gone = dismissed.map { it.substringAfter("://") }
    val taken = integrations.map { it.host.lowercase() } + gone
    val ids = integrations.filter { it.kind == IntegrationKind.PPPP }.map { it.name } + gone
    return found.filter { it.host.lowercase() !in taken && it.uid !in ids }
        .groupBy { it.host }.values.map { same -> same.maxBy { it.kind.priority } }.distinctBy { it.uid ?: it.host }
}

val CAMERA_SCAN_INTERVALS_MINUTES = listOf(5, 15, 30, 60)

/** Persisted discovery preferences plus the ids the user dismissed / was already told about. */
@Serializable
data class CameraDiscoverySettings(
    val autoScan: Boolean = true,
    val intervalMinutes: Int = 15,
    val notifications: Boolean = true,
    /** New cameras are added without asking. */
    val autoConnect: Boolean = true,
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
    fun setAutoConnect(on: Boolean) = update { it.copy(autoConnect = on) }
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
