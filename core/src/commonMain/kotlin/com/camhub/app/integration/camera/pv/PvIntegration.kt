package com.camhub.app.integration.camera.pv

import com.camhub.app.debug.DebugLogger
import com.camhub.app.debug.LogChannel
import com.camhub.app.debug.LogDirection
import com.camhub.app.integration.Integration
import com.camhub.app.integration.camera.runCatchingCancellable
import com.camhub.app.integration.deviceId
import com.camhub.app.model.CameraStreamKind
import com.camhub.app.model.DeviceCommand
import com.camhub.app.model.IntegrationConfig
import com.camhub.app.model.IntegrationHealth
import com.camhub.app.model.RoomId
import com.camhub.app.model.SmartDevice
import com.camhub.app.platform.currentTimeMillis
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import com.camhub.app.platform.localIpv4
import kotlinx.datetime.Clock
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

/** Settings read from `cmd=3014` (null = the camera did not report it). */
data class PvSettings(
    val micOn: Boolean? = null,
    /** Index into [Nvt.RESOLUTIONS]. */
    val resolution: Int? = null,
    val fps: Int? = null,
    val datestampOn: Boolean? = null,
    val motionOn: Boolean? = null,
) {
    companion object {
        /** Mic / date stamp / motion are inverted on the wire: 0 = on. */
        fun from(m: Map<Int, Int>) = PvSettings(
            micOn = m[Nvt.CMD_MIC]?.let { it == 0 },
            resolution = m[Nvt.CMD_RESOLUTION],
            fps = m[Nvt.CMD_FPS],
            datestampOn = m[Nvt.CMD_DATESTAMP]?.let { it == 0 },
            motionOn = m[Nvt.CMD_MOTION]?.let { it == 0 },
        )
    }
}

/** What the camera last told us about itself. */
data class PvState(
    val connected: Boolean = false,
    val family: PvFamily? = null,
    val capabilities: PvCapabilities = PvCapabilities(),
    val model: String? = null,
    val firmware: String? = null,
    /** `cmd=3019`: 0 full, 1 medium, 2 low, 3 empty, 4 charging. */
    val batteryLevel: Int? = null,
    /** Percentage (HiSilicon reports it; Novatek levels are mapped roughly). */
    val batteryPercent: Int? = null,
    val charging: Boolean? = null,
    val sdPresent: Boolean? = null,
    /** HiSilicon status LED. */
    val ledOn: Boolean? = null,
    val freeBytes: Long? = null,
    val totalBytes: Long? = null,
    val sdFull: Boolean? = null,
    val recording: Boolean = false,
    /** Camera-side elapsed recording time at [recordingSampledAt] (`cmd=2016`). */
    val recordSeconds: Long? = null,
    val recordingSampledAt: Long = 0,
    val settings: PvSettings = PvSettings(),
    val eventsConnected: Boolean = false,
    /** A command is in flight (buttons disable meanwhile). */
    val busy: Boolean = false,
)

/** An event pushed by a PV camera, for app-wide notifications. [fromApp]: caused by a command we just sent. */
data class PvNotice(val deviceId: String, val cameraName: String, val event: NvtEvent, val fromApp: Boolean)

/** The UI-facing side of a connected PV camera (controls, SD card, the RTSP pause the player observes). */
interface PvCamera {
    val state: StateFlow<PvState>
    /**
     * True while a record / photo / mode command runs, and for ~1 s after: the RTSP player must close its session
     * meanwhile (Novatek allows one session and changes mode under it), then reconnect.
     */
    val streamPaused: StateFlow<Boolean>
    val events: SharedFlow<NvtEvent>
    suspend fun refresh()
    suspend fun setRecording(on: Boolean)
    suspend fun takePhoto()
    suspend fun setMic(on: Boolean)
    suspend fun setResolution(index: Int)
    suspend fun setFps(index: Int)
    suspend fun setLed(on: Boolean)
    suspend fun setDatestamp(on: Boolean)
    suspend fun setMotion(on: Boolean)
    suspend fun syncTime()
    suspend fun formatSd()
    /** Files on the card, newest first. Recording is paused while listing (the firmware does not list while recording). */
    suspend fun listFiles(): List<PvFile>
    fun download(file: PvFile): Flow<PvTransfer>
    suspend fun deleteFile(file: PvFile)
    /** `cmd=4001` thumbnail JPEG, or null when the firmware does not serve one. */
    suspend fun thumbnail(file: PvFile): ByteArray?
}

/** Process-wide lookup from CAMERA device id to its connected PV camera (like [com.camhub.app.integration.camera.v720.V720Streams]). */
object PvCameras {
    private val cams = MutableStateFlow<Map<String, PvCamera>>(emptyMap())
    private val _notices = MutableSharedFlow<PvNotice>(extraBufferCapacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    /** Events from every PV camera (SD full, battery low, recording started / stopped on the device…). */
    val notices: SharedFlow<PvNotice> = _notices.asSharedFlow()
    fun get(deviceId: String): PvCamera? = cams.value[deviceId]
    fun observe(deviceId: String): Flow<PvCamera?> = cams.map { it[deviceId] }.distinctUntilChanged()
    internal fun register(deviceId: String, c: PvCamera) = cams.update { it + (deviceId to c) }
    internal fun unregister(deviceId: String, c: PvCamera) = cams.update { if (it[deviceId] === c) it - deviceId else it }
    internal fun publish(n: PvNotice) { _notices.tryEmit(n) }
}

/**
 * LawMate PV-series camera (PV Cam Viewer) on its own Wi-Fi. The family is detected like the vendor app does:
 * Novatek (`cmd=3012` on [IntegrationConfig.host], 192.168.1.254 by default; PV-CC10W coffee cup and 32 more models),
 * then HiSilicon (`getdeviceattr.cgi` on the same host, or on the phone's gateway `.1` / 192.168.0.1 when the host is the
 * Novatek default). Health = heartbeat every [pollMs]; Novatek cameras also push events on :3333. Live view is RTSP.
 */
class PvIntegration(
    override val config: IntegrationConfig,
    private val logger: DebugLogger,
    private val http: HttpClient,
    private val pollMs: Long = 15_000,
    /** Time the player gets to close RTSP before a mode-changing command goes out. */
    private val pauseSettleMs: Long = 300,
    /** RTSP reopens this long after the command (the vendor app sleeps 1 s). */
    private val resumeDelayMs: Long = 1_000,
    private val eventPort: Int = config.pvEventPort,
    private val dial: NvtDialer = defaultNvtDialer,
    private val phoneIp: () -> String? = ::localIpv4,
) : Integration, PvCamera {

    private val _devices = MutableStateFlow<List<SmartDevice>>(emptyList())
    override val devices: StateFlow<List<SmartDevice>> = _devices.asStateFlow()
    private val _health = MutableStateFlow<IntegrationHealth>(IntegrationHealth.Stopped)
    override val health: StateFlow<IntegrationHealth> = _health.asStateFlow()
    private val _state = MutableStateFlow(PvState())
    override val state: StateFlow<PvState> = _state.asStateFlow()
    private val _paused = MutableStateFlow(false)
    override val streamPaused: StateFlow<Boolean> = _paused.asStateFlow()
    private val _events = MutableSharedFlow<NvtEvent>(extraBufferCapacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val events: SharedFlow<NvtEvent> = _events.asSharedFlow()

    private val cameraDeviceId = config.deviceId("camera")
    @kotlin.concurrent.Volatile private var backend: PvBackend? = null
    private var lastFamily: PvFamily? = null
    private var job: Job? = null
    private var scope: CoroutineScope? = null
    private val pauseLock = Mutex()
    private var pauses = 0
    @kotlin.concurrent.Volatile private var ownRecordCmdAt = 0L
    /** Bumped whenever recording state comes from an event or our own command; a poll started before that is stale. */
    @kotlin.concurrent.Volatile private var recordingVersion = 0L

    /** RTSP URL of the detected camera (Novatek default until detected). */
    val rtspUrl: String get() = backend?.rtspUrl ?: "rtsp://${config.host}/xxxx.mov"

    private fun onExchange(q: String, body: String) =
        logger.log(LogChannel.HTTP, LogDirection.IN, "${config.name} $q", body.take(400))

    private fun candidates(): List<PvBackend> {
        val nvt = NovatekBackend(NovatekClient(http, config.host, config.port, onExchange = ::onExchange), eventPort, dial)
        val hisiHosts = buildList {
            add(config.host)
            if (config.host == Nvt.DEFAULT_HOST) {
                phoneIp()?.let { ip -> ip.split('.').takeIf { it.size == 4 }?.let { add(it.take(3).joinToString(".") + ".1") } }
                add(Hisi.DEFAULT_HOST)
            }
        }.distinct()
        val hisi = hisiHosts.map { h -> HisiBackend(HisiClient(http, h, config.port, onExchange = ::onExchange)) }
        val all = listOf(nvt) + hisi
        return if (lastFamily == PvFamily.HISILICON) all.sortedByDescending { it.family == PvFamily.HISILICON } else all
    }

    private suspend fun detect(): Pair<PvBackend, Pair<String, String?>> {
        var last: Throwable? = null
        for (b in candidates()) {
            runCatchingCancellable { b.identify() }
                .onSuccess { return b to it }
                .onFailure { last = it }
        }
        throw NvtException("No PV camera answered at ${config.host}:${config.port}" + (last?.message?.let { " ($it)" } ?: ""))
    }

    private fun b(): PvBackend = backend ?: throw NvtException("Camera offline")

    override fun start(scope: CoroutineScope) {
        val old = job
        this.scope = scope
        _health.value = IntegrationHealth.Connecting
        job = scope.launch {
            old?.cancelAndJoin()
            PvCameras.register(cameraDeviceId, this@PvIntegration)
            var failures = 0
            try {
                while (isActive) {
                    try {
                        runSession { failures = 0 }
                    } catch (e: Throwable) {
                        // Only our own cancellation ends the loop; a stray CancellationException (e.g. a timeout) is a failed session.
                        if (e is CancellationException) currentCoroutineContext().ensureActive()
                        failures++
                        _health.value = IntegrationHealth.Failed(e.message ?: e::class.simpleName ?: "error")
                        _state.update { it.copy(connected = false, eventsConnected = false) }
                        _devices.update { l -> l.map { it.copy(isOnline = false) } }
                        log(LogDirection.INFO, "${config.name}: ${e.message}")
                    }
                    delay((2_000L * (1 shl failures.coerceAtMost(4))).coerceAtMost(30_000))
                }
            } finally {
                PvCameras.unregister(cameraDeviceId, this@PvIntegration)
            }
        }
    }

    override suspend fun stop() {
        backend?.let { b -> withContext(NonCancellable) { withTimeoutOrNull(2_000) { b.disconnecting(phoneIp()) } } }
        job?.cancelAndJoin(); job = null
        backend = null
        PvCameras.unregister(cameraDeviceId, this)
        _state.update { it.copy(connected = false, eventsConnected = false) }
        _health.value = IntegrationHealth.Stopped
    }

    override suspend fun send(device: SmartDevice, command: DeviceCommand): Result<Unit> =
        Result.failure(UnsupportedOperationException("Use the PV camera controls"))

    override suspend fun ping(): Result<Long> = runCatchingCancellable {
        val t = currentTimeMillis()
        b().heartbeat()
        currentTimeMillis() - t
    }

    // ------------------------------------------------------------------ session

    private suspend fun runSession(onOnline: () -> Unit) {
        val (be, id) = detect()
        val (fw, model) = id
        backend = be; lastFamily = be.family
        try {
            if (model == null) log(LogDirection.INFO, "${config.name}: firmware '$fw' names no known PV model; continuing as ${be.family.label}")
            _state.update { it.copy(connected = true, family = be.family, capabilities = be.capabilities(model), firmware = fw, model = model ?: it.model) }
            runCatchingCancellable { be.connected(phoneIp()) }
            publishDevice()
            _health.value = IntegrationHealth.Online
            onOnline()
            log(LogDirection.IN, "${config.name} online · ${be.family.label} ${model ?: "?"} fw $fw @ ${be.host}")
            runCatchingCancellable { syncTime() }.onFailure { log(LogDirection.INFO, "${config.name}: time sync failed: ${it.message}") }
            runCatchingCancellable { refreshAll() }
            coroutineScope {
                be.events { up -> _state.update { it.copy(eventsConnected = up) } }?.let { ev -> launch { ev.collect { onEvent(it) } } }
                while (isActive) {
                    delay(pollMs)
                    be.heartbeat()
                    runCatchingCancellable { refreshStatus() }
                }
            }
        } finally {
            backend = null
        }
    }

    private fun publishDevice() {
        val s = _state.value
        _devices.value = listOf(
            SmartDevice(
                id = cameraDeviceId, name = config.name, nameAr = config.name, room = RoomId.OTHER,
                isOnline = s.connected, ipAddress = backend?.host ?: config.host,
                streamUrl = rtspUrl, streamKind = CameraStreamKind.RTSP, hasAudio = false,
                batteryPercent = s.batteryPercent, firmwareVersion = s.firmware, model = s.model ?: s.family?.label,
            ),
        )
    }

    /**
     * Applies a poll result on top of the latest state: transient flags are kept, and recording fields are only taken
     * from the poll when no event / own command changed them after the poll began ([pollVersion]).
     */
    private fun mergePoll(next: PvState, pollVersion: Long) = _state.update { cur ->
        val stale = recordingVersion != pollVersion
        next.copy(
            busy = cur.busy, eventsConnected = cur.eventsConnected,
            recording = if (stale) cur.recording else next.recording,
            recordSeconds = if (stale) cur.recordSeconds else next.recordSeconds,
            recordingSampledAt = if (stale) cur.recordingSampledAt else currentTimeMillis(),
        )
    }

    private suspend fun refreshStatus() {
        val be = b()
        val version = recordingVersion
        val prev = _state.value
        val next = be.status(prev, full = false)
        val wasRecording = prev.recording
        if (recordingVersion != version) { mergePoll(next, version); publishDevice(); return }
        mergePoll(next, version)
        // Families without pushed events: report recording changed on the device itself, from polling.
        if (!_state.value.capabilities.events && wasRecording != next.recording && currentTimeMillis() - ownRecordCmdAt > 5_000) {
            onEvent(NvtEvent(if (next.recording) 1 else 2), local = true)
        }
        if (!_state.value.capabilities.events && prev.sdFull != true && next.sdFull == true) onEvent(NvtEvent(-11), local = true)
        publishDevice()
    }

    private suspend fun refreshAll() {
        val be = b()
        val version = recordingVersion
        val next = be.status(_state.value, full = true)
        mergePoll(next, version)
        publishDevice()
    }

    private suspend fun onEvent(e: NvtEvent, local: Boolean = false) {
        log(LogDirection.IN, "${config.name}: event ${e.code} (${e.type})")
        if (!local) when (e.type) {
            NvtEventType.RECORD_STARTED -> { recordingVersion++; _state.update { it.copy(recording = true, recordSeconds = 0, recordingSampledAt = currentTimeMillis()) } }
            NvtEventType.RECORD_STOPPED -> { recordingVersion++; _state.update { it.copy(recording = false, recordSeconds = null) } }
            NvtEventType.SD_FULL -> _state.update { it.copy(sdFull = true) }
            NvtEventType.BATTERY_CHANGED, NvtEventType.BATTERY_LOW -> runCatchingCancellable { refreshStatus() }
            else -> Unit
        }
        val fromApp = (e.type == NvtEventType.RECORD_STARTED || e.type == NvtEventType.RECORD_STOPPED) && currentTimeMillis() - ownRecordCmdAt < 5_000
        _events.tryEmit(e)
        PvCameras.publish(PvNotice(cameraDeviceId, config.name, e, fromApp))
    }

    // ------------------------------------------------------------------ commands

    private suspend fun <T> busy(block: suspend () -> T): T {
        _state.update { it.copy(busy = true) }
        try { return block() } finally { _state.update { it.copy(busy = false) } }
    }

    /** Closes the RTSP view around [block] and reopens it [resumeDelayMs] later (nested calls share one pause). */
    private suspend fun <T> withStreamPaused(block: suspend () -> T): T {
        pauseLock.withLock { pauses++; _paused.value = true }
        try {
            if (pauseSettleMs > 0) delay(pauseSettleMs)
            return block()
        } finally {
            val resume: suspend () -> Unit = {
                delay(resumeDelayMs)
                pauseLock.withLock { pauses--; if (pauses <= 0) { pauses = 0; _paused.value = false } }
            }
            scope?.launch { withContext(NonCancellable) { resume() } } ?: withContext(NonCancellable) { resume() }
        }
    }

    override suspend fun refresh() = refreshAll()

    override suspend fun setRecording(on: Boolean) = busy {
        withStreamPaused {
            ownRecordCmdAt = currentTimeMillis()
            b().setRecording(on)
            log(LogDirection.OUT, "${config.name}: record ${if (on) "start" else "stop"}")
            recordingVersion++
            _state.update { it.copy(recording = on, recordSeconds = if (on) 0 else null, recordingSampledAt = currentTimeMillis()) }
        }
        runCatchingCancellable { refreshStatus() }
        Unit
    }

    override suspend fun takePhoto() = busy {
        withStreamPaused {
            b().takePhoto()
            log(LogDirection.OUT, "${config.name}: photo")
        }
        runCatchingCancellable { refreshAll() }
        Unit
    }

    private suspend fun setting(local: (PvState) -> PvState, block: suspend (PvBackend) -> Unit) = busy {
        block(b())
        _state.update(local)
        runCatchingCancellable { refreshAll() }
        Unit
    }

    override suspend fun setMic(on: Boolean) = setting({ it.copy(settings = it.settings.copy(micOn = on)) }) { it.setMic(on) }
    override suspend fun setResolution(index: Int) = setting({ it.copy(settings = it.settings.copy(resolution = index)) }) { be -> withStreamPaused { be.setResolution(index) } }
    override suspend fun setFps(index: Int) = setting({ it.copy(settings = it.settings.copy(fps = index)) }) { be -> withStreamPaused { be.setFps(index, _state.value.settings.resolution) } }
    override suspend fun setDatestamp(on: Boolean) = setting({ it.copy(settings = it.settings.copy(datestampOn = on)) }) { it.setDatestamp(on) }
    override suspend fun setMotion(on: Boolean) = setting({ it.copy(settings = it.settings.copy(motionOn = on)) }) { it.setMotion(on) }
    override suspend fun setLed(on: Boolean) = setting({ it.copy(ledOn = on) }) { it.setLed(on) }

    override suspend fun syncTime() {
        val t = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
        b().setTime(t.year, t.monthNumber, t.dayOfMonth, t.hour, t.minute, t.second)
        log(LogDirection.OUT, "${config.name}: clock set to $t")
    }

    override suspend fun formatSd() = busy {
        b().formatSd()
        log(LogDirection.OUT, "${config.name}: SD formatted")
        runCatchingCancellable { refreshAll() }
        Unit
    }

    override suspend fun listFiles(): List<PvFile> = busy {
        val be = b()
        val wasRecording = runCatchingCancellable { be.isRecording() }.getOrDefault(_state.value.recording)
        if (wasRecording) withStreamPaused { ownRecordCmdAt = currentTimeMillis(); be.setRecording(false) }
        try {
            be.listFiles().also { log(LogDirection.IN, "${config.name}: ${it.size} file(s) on SD") }
        } finally {
            if (wasRecording) withContext(NonCancellable) {
                runCatchingCancellable { withStreamPaused { ownRecordCmdAt = currentTimeMillis(); be.setRecording(true) } }
            }
        }
    }

    override fun download(file: PvFile): Flow<PvTransfer> = b().download(file)

    override suspend fun deleteFile(file: PvFile) = busy {
        b().deleteFile(file)
        log(LogDirection.OUT, "${config.name}: deleted ${file.path}")
        runCatchingCancellable { refreshAll() }
        Unit
    }

    override suspend fun thumbnail(file: PvFile): ByteArray? = backend?.thumbnail(file)

    private fun log(dir: LogDirection, msg: String) = logger.log(LogChannel.SYSTEM, dir, msg)
}
