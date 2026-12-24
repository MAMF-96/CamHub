package com.camhub.app.discovery

import com.camhub.app.integration.camera.runCatchingCancellable
import com.camhub.app.model.IntegrationConfig
import com.camhub.app.platform.SystemNotifier
import com.camhub.app.platform.currentTimeMillis
import com.camhub.app.platform.networkChanges
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Looks for cameras on the Wi-Fi the device is on, and tells the user about new ones.
 *
 * Scans on [start], when the network changes and every `intervalMinutes` while the app is in the foreground.
 * It only runs while the app process is alive: there is no background service.
 * Cameras that are already integrations or that the user dismissed never show up in [found].
 */
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
class CameraAutoScanner(
    private val scope: CoroutineScope,
    private val store: CameraDiscoveryStore,
    private val integrations: StateFlow<List<IntegrationConfig>>,
    private val detector: CameraDetector,
    private val notifier: SystemNotifier,
    private val network: () -> Flow<String?> = ::networkChanges,
    private val arabic: () -> Boolean = { false },
    private val now: () -> Long = ::currentTimeMillis,
    /** Automatic triggers closer than this to the previous scan are skipped (manual / network-change scans are not). */
    private val minGapMs: Long = 20_000,
) {
    private val raw = MutableStateFlow<List<FoundCamera>>(emptyList())
    private val _scanning = MutableStateFlow(false)
    private val _lastScan = MutableStateFlow<Long?>(null)
    private val _foreground = MutableStateFlow(true)
    private val scanLock = Mutex()
    private var job: Job? = null

    /** Cameras to offer: seen on the last scan, not added, not dismissed. Updates as the user adds / dismisses. */
    val found: StateFlow<List<FoundCamera>> = combine(raw, integrations, store.settings.map { it.dismissed }.distinctUntilChanged()) { r, ints, d ->
        filterFoundCameras(r, ints, d)
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    /** All cameras of the last scan, added ones included. */
    val seen: List<FoundCamera> get() = raw.value

    /** Addresses that answered as a camera on the last scan, added ones included. */
    val seenHosts: Set<String> get() = raw.value.mapTo(mutableSetOf()) { it.host }

    /** Epoch millis of the last finished scan, or null if none yet this run. */
    val lastScan: StateFlow<Long?> = _lastScan.asStateFlow()

    /** Pauses the periodic and network-triggered scans while the app is in the background. */
    fun setForeground(foreground: Boolean) { _foreground.value = foreground }

    /** Starts the automatic scanning (idempotent). */
    fun start() {
        if (job != null) return
        job = scope.launch {
            val interval = combine(store.settings.map { it.autoScan to it.intervalMinutes }.distinctUntilChanged(), _foreground) { (auto, mins), fg ->
                if (auto && fg) mins else null
            }.distinctUntilChanged()
            interval.flatMapLatest { mins -> if (mins == null) emptyFlow() else triggers(mins) }
                .collect { forced -> scanNow(force = forced) }
        }
    }

    fun stop() { job?.cancel(); job = null }

    /** `true` = the network changed (always scan), `false` = start / periodic (rate-limited). */
    private fun triggers(minutes: Int): Flow<Boolean> = merge(
        flowOf(false),
        network().distinctUntilChanged().drop(1).debounce(1_500).map { true },
        flow { while (true) { delay(minutes * 60_000L); emit(false) } },
    )

    /**
     * One scan now. Returns what the user should be offered. A scan already in progress is not duplicated
     * (the current list is returned). New cameras trigger one system notification (if enabled).
     */
    suspend fun scanNow(force: Boolean = true, timeoutMs: Long = 60_000): List<FoundCamera> {
        if (!scanLock.tryLock()) return visible(raw.value)
        try {
            val last = _lastScan.value
            if (!force && last != null && now() - last < minGapMs) return visible(raw.value)
            _scanning.value = true
            val hits = mutableListOf<FoundCamera>()
            runCatchingCancellable { withTimeoutOrNull(timeoutMs) { detector.detect().collect { hits += it } } }
            val merged = mergeFoundCameras(hits)
            raw.value = merged
            _lastScan.value = now()
            return visible(merged).also { announce(it) }
        } finally {
            _scanning.value = false
            scanLock.unlock()
        }
    }

    private fun visible(all: List<FoundCamera>) = filterFoundCameras(all, integrations.value, store.settings.value.dismissed)

    private fun announce(list: List<FoundCamera>) {
        val s = store.settings.value
        val fresh = list.filter { it.id !in s.notified }
        if (fresh.isEmpty()) return
        store.update { it.copy(notified = it.notified + fresh.map { c -> c.id }) }
        if (s.notifications) {
            val (title, body) = notificationText(fresh, arabic(), s.autoConnect)
            notifier.notify(title, body)
        }
    }

    companion object {
        fun notificationText(fresh: List<FoundCamera>, arabic: Boolean, added: Boolean = false): Pair<String, String> {
            val names = fresh.take(3).joinToString(", ") { it.label.ifBlank { it.host } }
            val more = if (fresh.size > 3) (if (arabic) " +${fresh.size - 3}" else " +${fresh.size - 3} more") else ""
            return if (added) (if (arabic) "أُضيفت كاميرا جديدة" to "$names$more على شبكة Wi-Fi — افتح CamHub لمشاهدتها" else (if (fresh.size == 1) "New camera added" else "New cameras added") to "$names$more on your Wi-Fi — open CamHub to watch")
            else if (arabic) "تم العثور على كاميرات جديدة" to "$names$more على شبكة Wi-Fi — افتح CamHub لإضافتها"
            else (if (fresh.size == 1) "New camera found" else "New cameras found") to "$names$more on your Wi-Fi — open CamHub to add"
        }
    }
}
