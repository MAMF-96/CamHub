package com.camhub.app.integration.camera.v720

import com.camhub.app.debug.DebugLogger
import com.camhub.app.debug.LogChannel
import com.camhub.app.debug.LogDirection
import com.camhub.app.integration.Integration
import com.camhub.app.integration.camera.runCatchingCancellable
import com.camhub.app.integration.deviceId
import com.camhub.app.integration.int
import com.camhub.app.integration.net.TcpConnection
import com.camhub.app.integration.net.TcpConnector
import com.camhub.app.integration.str
import com.camhub.app.media.MediaSaver
import com.camhub.app.media.TempMediaFile
import com.camhub.app.model.CameraAction
import com.camhub.app.model.CameraStreamKind
import com.camhub.app.model.DeviceCommand
import com.camhub.app.model.IntegrationConfig
import com.camhub.app.model.IntegrationHealth
import com.camhub.app.model.RoomId
import com.camhub.app.model.SmartDevice
import com.camhub.app.model.normalizeV720DeviceId
import com.camhub.app.platform.currentTimeMillis
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeByteArray
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject

/** Live media + SD card of one V720 camera. Collecting [frames] or [audio] makes the camera stream; no collectors = stopped. */
interface V720Stream {
    /**
     * Complete JPEG frames (≈ 640×480, 10–15 fps). Hot; replays the latest frame to a new collector (so a second
     * viewer — e.g. fullscreen — shows a picture at once); slow collectors drop frames.
     */
    val frames: SharedFlow<ByteArray>
    /** 16-bit PCM, 8 kHz mono, decoded from the camera's G.711 A-law microphone. */
    val audio: SharedFlow<ShortArray>
    /** SD card presence / camera-side recording, from base info and `502/218` replies; [V720SdState.busy] during SD transfers. */
    val sdState: StateFlow<V720SdState>
    /** Asks the camera for its SD status (`502/{code:218}`); the answer lands in [sdState]. */
    suspend fun refreshSdStatus()
    /** Recordings on the SD card (`400` dates → `402` + XML catalogue per date), newest first. Live view pauses meanwhile. */
    suspend fun listSdFiles(): List<V720SdFile>
    /**
     * Downloads one recording (`404` size → `406` start → cmd-7 chunks → `408` stop). Emits progress, then [V720SdTransfer.Done].
     * The camera pauses its own SD recording and the live view while this runs.
     */
    fun downloadSdFile(file: V720SdFile): Flow<V720SdTransfer>
    /** Camera-side continuous recording to SD on/off (`502/{code:209, sdCardReco}`), unverified in AP mode. */
    suspend fun setSdRecording(on: Boolean)

    /** Every flat field the camera reported (base info + later `502` replies), so toggles can show the current state. */
    val info: StateFlow<V720CameraState>
    /** Last accelerometer sample (`cmd 10`), null until the camera sends one. */
    val accel: StateFlow<V720Accel?>
    /** What the next `start live` asks for (`502/{code:1|2|3}`). */
    val liveMode: StateFlow<V720LiveMode>
    suspend fun setLiveMode(mode: V720LiveMode)
    /** Sends a settings command through the `502` wrapper; the changed fields are applied at once and confirmed by a base-info refresh. */
    suspend fun command(c: V720Command)
    /** `502/{code:211}` → decoded `scanWifiBase64`; throws on timeout. */
    suspend fun scanWifi(): List<V720WifiNetwork>
    /**
     * Talk-back: one `cmd 4` frame of [V720.TALK_FRAME_BYTES] A-law bytes (80 ms). The caller paces them in real time
     * (the mic read does); no start/stop message exists in AP mode.
     */
    suspend fun sendTalkFrame(alaw: ByteArray)
}

data class V720SdState(val present: Boolean? = null, val recording: Boolean? = null, val busy: Boolean = false)

sealed interface V720SdTransfer {
    data class Progress(val received: Long, val total: Long?) : V720SdTransfer
    /** The downloaded file, streamed into [temp]; the receiver owns it and must [TempMediaFile.delete] it when done. */
    class Done(val file: V720SdFile, val temp: TempMediaFile) : V720SdTransfer {
        /** Whole file in memory (tests / small files only). */
        fun readBytes(): ByteArray {
            var out = ByteArray(temp.size.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()); var at = 0
            temp.readAll { b, n -> b.copyInto(out, at, 0, n); at += n }
            return if (at == out.size) out else out.copyOf(at)
        }
    }
}

/**
 * Process-wide lookup from a CAMERA device id to its live V720 stream: [SmartDevice] is a flat serialisable
 * model, so the UI finds the in-process media here. Integrations register on start and unregister on stop.
 */
object V720Streams {
    private val streams = MutableStateFlow<Map<String, V720Stream>>(emptyMap())
    fun get(deviceId: String): V720Stream? = streams.value[deviceId]
    fun observe(deviceId: String): Flow<V720Stream?> = streams.map { it[deviceId] }.distinctUntilChanged()
    internal fun register(deviceId: String, s: V720Stream) = streams.update { it + (deviceId to s) }
    internal fun unregister(deviceId: String, s: V720Stream) = streams.update { if (it[deviceId] === s) it - deviceId else it }
}

/** Opens a TCP connection; the returned connection owns (and closes) its connector. */
typealias V720Dialer = suspend (host: String, port: Int) -> TcpConnection

private val defaultDialer: V720Dialer = { host, port ->
    val connector = TcpConnector()
    try {
        val c = connector.connect(host, port)
        object : TcpConnection by c {
            override fun close() { runCatching { c.close() }; runCatching { connector.close() } }
        }
    } catch (e: Throwable) {
        connector.close(); throw e
    }
}

/**
 * Experimental Naxclow V720 / A9 camera in AP mode (the phone/PC joins the camera's `Nax_<ID>` hotspot).
 *
 * Session, as in intx82/a9-v720 `v720_ap.py` and its real-camera capture, all on TCP [V720.PORT]:
 *  1. optional probe connection: `cmd 114` → `{"devId","devName","devModel","battery"}`;
 *  2. control connection: `cmd 115`, `{"code":501,…}` connect, `{"code":502,"content":{"code":4}}` base info;
 *  3. `{"code":502,"content":{"code":3}}` starts JPEG (`cmd 1`) + G.711 (`cmd 4`) on the same socket; `code 0` stops;
 *  4. heartbeat `cmd 100` every 5 s; the camera's own heartbeats are echoed.
 * Health is Online while the socket is up and the camera keeps talking.
 */
class V720Integration(
    override val config: IntegrationConfig,
    private val logger: DebugLogger,
    private val dial: V720Dialer = defaultDialer,
    private val heartbeatMs: Long = 5_000,
    private val silenceTimeoutMs: Long = 20_000,
    /** No-viewer time before `stop live` is sent: a viewer handing over to another (inline → fullscreen) never stops the camera. */
    private val stopGraceMs: Long = 1_500,
    /** While someone watches but no frame arrived for this long, `start live` is re-sent (the vendor app repeats it too). */
    private val liveRetryMs: Long = 3_000,
    /** SD transfers: give up when the camera sends nothing for this long. */
    private val sdIdleTimeoutMs: Long = 10_000,
) : Integration, V720Stream {

    private val _devices = MutableStateFlow<List<SmartDevice>>(emptyList())
    override val devices: StateFlow<List<SmartDevice>> = _devices.asStateFlow()
    private val _health = MutableStateFlow<IntegrationHealth>(IntegrationHealth.Stopped)
    override val health: StateFlow<IntegrationHealth> = _health.asStateFlow()

    private val _frames = MutableSharedFlow<ByteArray>(replay = 1, extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val frames: SharedFlow<ByteArray> = _frames.asSharedFlow()
    private val _audio = MutableSharedFlow<ShortArray>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val audio: SharedFlow<ShortArray> = _audio.asSharedFlow()

    private val _sd = MutableStateFlow(V720SdState())
    override val sdState: StateFlow<V720SdState> = _sd.asStateFlow()
    private val sdMutex = Mutex()

    private val _info = MutableStateFlow(V720CameraState())
    override val info: StateFlow<V720CameraState> = _info.asStateFlow()
    private val _accel = MutableStateFlow<V720Accel?>(null)
    override val accel: StateFlow<V720Accel?> = _accel.asStateFlow()
    private val _liveMode = MutableStateFlow(V720LiveMode.AUDIO_VIDEO)
    override val liveMode: StateFlow<V720LiveMode> = _liveMode.asStateFlow()
    @kotlin.concurrent.Volatile private var pendingScan: CompletableDeferred<List<V720WifiNetwork>>? = null

    private val cameraDeviceId = config.deviceId("camera")
    private var job: Job? = null
    @kotlin.concurrent.Volatile private var session: Session? = null
    @kotlin.concurrent.Volatile private var lastRttMs: Long? = null

    override fun start(scope: CoroutineScope) {
        val old = job
        _health.value = IntegrationHealth.Connecting
        job = scope.launch {
            // Wait for the previous session to finish its own cleanup first, so its finally can't null the new session
            // or unregister the stream registry entry we are about to publish.
            old?.cancelAndJoin()
            V720Streams.register(cameraDeviceId, this@V720Integration)
            var failures = 0
            try {
                while (isActive) {
                    try {
                        runSession { failures = 0 }
                        error("Camera closed the connection")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        failures++
                        session = null
                        _health.value = IntegrationHealth.Failed(e.message ?: e::class.simpleName ?: "error")
                        _devices.update { l -> l.map { it.copy(isOnline = false) } }
                        log(LogDirection.INFO, "${config.name}: ${e.message}")
                    }
                    delay((2_000L * (1 shl failures.coerceAtMost(4))).coerceAtMost(30_000))
                }
            } finally {
                session = null
                V720Streams.unregister(cameraDeviceId, this@V720Integration)
            }
        }
    }

    override suspend fun stop() {
        job?.cancelAndJoin(); job = null
        session = null
        V720Streams.unregister(cameraDeviceId, this)
        _health.value = IntegrationHealth.Stopped
    }

    override suspend fun send(device: SmartDevice, command: DeviceCommand): Result<Unit> = runCatchingCancellable {
        val action = command.cameraAction ?: throw UnsupportedOperationException("Only IR / flip / reboot are supported")
        val s = session ?: error("Camera offline")
        s.write(
            when (action) {
                CameraAction.IR_ON -> V720Messages.irLed(s.target, true)
                CameraAction.IR_OFF -> V720Messages.irLed(s.target, false)
                CameraAction.FLIP_ON -> V720Messages.flip(s.target, true)
                CameraAction.FLIP_OFF -> V720Messages.flip(s.target, false)
                CameraAction.REBOOT -> V720Messages.reboot(s.target)
            },
        )
        log(LogDirection.OUT, "${config.name}: $action")
        _devices.update { l -> l.map { d -> if (action == CameraAction.REBOOT) d.copy(isOnline = false) else d.copy(irLedOn = d.applyIr(action), imageFlipped = d.applyFlip(action)) } }
    }

    override suspend fun ping(): Result<Long> = runCatchingCancellable {
        session ?: error("Camera offline")
        lastRttMs ?: 0L
    }

    // ------------------------------------------------------------------ settings / talk-back

    override suspend fun setLiveMode(mode: V720LiveMode) {
        _liveMode.value = mode
        val s = session ?: return
        if (s.liveOn) { s.write(V720Messages.startLive(s.target, mode)); log(LogDirection.OUT, "${config.name}: live mode $mode") }
    }

    override suspend fun command(c: V720Command) {
        val s = session ?: error("Camera offline")
        s.write(V720Messages.command(s.target, c))
        log(LogDirection.OUT, "${config.name}: ${c.code} ${c.fields.keys.filter { it != "p" && it != "setApPwd" }.joinToString()}")
        if (c.ends || c.code == V720.CODE_WIFI_SCAN) return
        if (c.stateFields.isNotEmpty()) {
            _info.update { it.with(c.stateFields) }
            // The camera's own answer (base info) is the truth: ask for it so a rejected setting flips back.
            s.write(V720Messages.baseInfo(s.target, currentTimeMillis() / 1000))
        }
    }

    override suspend fun scanWifi(): List<V720WifiNetwork> {
        val s = session ?: error("Camera offline")
        val reply = CompletableDeferred<List<V720WifiNetwork>>()
        pendingScan = reply
        try {
            s.write(V720Messages.command(s.target, V720Commands.wifiScan()))
            return withTimeoutOrNull(WIFI_SCAN_TIMEOUT_MS) { reply.await() } ?: error("The camera did not answer the Wi-Fi scan")
        } finally {
            if (pendingScan === reply) pendingScan = null
        }
    }

    override suspend fun sendTalkFrame(alaw: ByteArray) {
        val s = session ?: error("Camera offline")
        s.write(V720Messages.talkFrame(alaw))
    }

    // ------------------------------------------------------------------ SD card

    override suspend fun refreshSdStatus() {
        val s = session ?: error("Camera offline")
        s.write(V720Messages.sdStatus(s.target))
    }

    override suspend fun setSdRecording(on: Boolean) {
        val s = session ?: error("Camera offline")
        s.write(V720Messages.sdRecord(s.target, on))
        log(LogDirection.OUT, "${config.name}: SD recording ${if (on) "on" else "off"}")
        _sd.update { it.copy(recording = on) }
        // The camera answers with a new status (fake_server.md); ask for base info too so [sdState] reflects what it really did.
        s.write(V720Messages.baseInfo(s.target, currentTimeMillis() / 1000))
    }

    override suspend fun listSdFiles(): List<V720SdFile> = withSd { s ->
        val dates = V720Sd.parseDates(s.sdRequest(V720Messages.sdDateList(s.target), V720.CODE_SD_DATE_LIST_RSP))
        val files = mutableListOf<V720SdFile>()
        for (date in dates) {
            val r = s.sdRequest(V720Messages.sdConfig(s.target, date), V720.CODE_SD_CONFIG_RSP)
            if (V720Sd.status(r) != V720.STATUS_OK) continue
            // 403 announces the XML size; the catalogue itself follows as a cmd-8 packet.
            val xml = withTimeoutOrNull(sdIdleTimeoutMs) { s.sdNext { it.cmd == V720.CMD_XML } } ?: continue
            files += V720Sd.parseCatalogue(xml.payload.decodeToString(), date)
        }
        log(LogDirection.IN, "${config.name}: SD ${dates.size} day(s), ${files.size} file(s)")
        files
    }

    override fun downloadSdFile(file: V720SdFile): Flow<V720SdTransfer> = flow {
        withSd { s ->
            val info = s.sdRequest(V720Messages.sdMediaInfo(s.target, file), V720.CODE_SD_MEDIA_INFO_RSP)
            val size = V720Sd.parseFileSize(info) ?: error("File ${file.path} not found on the SD card")
            emit(V720SdTransfer.Progress(0, size))
            val started = s.sdRequest(V720Messages.sdStartStream(s.target, file), V720.CODE_SD_START_STREAM_RSP)
            if (V720Sd.status(started) != V720.STATUS_OK) error("Camera refused the download (status ${V720Sd.status(started)})")
            log(LogDirection.OUT, "${config.name}: SD download ${file.path} ($size B)")
            // Chunks stream into a temp file (nothing is allocated from the camera-announced size); MAX_SD_FILE only guards the stream.
            val temp = MediaSaver.newTempFile()
            var got = 0L
            var lastEmit = 0L
            try {
                try {
                    while (got < size) {
                        // Python (`v720_ap.get_file`) reads until the socket goes quiet; we stop at the announced size,
                        // on a 411 stream-end, or after [sdIdleTimeoutMs] of silence.
                        val p = withTimeoutOrNull(sdIdleTimeoutMs) {
                            s.sdNext { it.cmd == V720.CMD_AVI || it.json()?.int("code") == V720.CODE_SD_STREAM_END }
                        } ?: if (got > 0) break else error("Camera sent no data")
                        if (p.cmd != V720.CMD_AVI) break
                        if (got + p.payload.size > MAX_SD_FILE) error("File too large")
                        temp.append(p.payload, 0, p.payload.size)
                        got += p.payload.size
                        val now = currentTimeMillis()
                        if (now - lastEmit > 200) { lastEmit = now; emit(V720SdTransfer.Progress(got, size)) }
                    }
                } finally {
                    withContext(NonCancellable) {
                        runCatching { s.write(V720Messages.sdStopStream(s.target)) }
                        withTimeoutOrNull(2_000) { s.sdNext { it.json()?.int("code") == V720.CODE_SD_STOP_STREAM_RSP } }
                    }
                }
                emit(V720SdTransfer.Progress(got, size))
                log(LogDirection.IN, "${config.name}: SD ${file.path} $got/$size B")
                emit(V720SdTransfer.Done(file.copy(size = size), temp))
            } catch (e: Throwable) {
                temp.delete(); throw e
            }
        }
    }

    /** Runs one SD exchange at a time on the live session; live view is stopped meanwhile (as the vendor app does). */
    private suspend fun <T> withSd(block: suspend (Session) -> T): T = sdMutex.withLock {
        val s = session ?: error("Camera offline")
        _sd.update { it.copy(busy = true) }
        try {
            s.stopLive()
            while (s.sd.tryReceive().isSuccess) Unit // stale replies
            s.sdOpen = true
            block(s)
        } finally {
            s.sdOpen = false
            _sd.update { it.copy(busy = false) }
        }
    }

    // ------------------------------------------------------------------ session

    private class Probe(val devId: String?, val name: String?, val model: String?, val battery: Int?)

    /** `cmd 114` on its own connection, as the reference client does. Best effort. */
    private suspend fun probe(): Probe? = withTimeoutOrNull(4_000) {
        val c = dial(config.host, config.port)
        try {
            c.output.writeByteArray(V720Messages.directMotion().encode()); c.output.flush()
            val dec = V720StreamDecoder()
            val buf = ByteArray(2048)
            var found: Probe? = null
            while (found == null) {
                val n = c.input.readAvailable(buf, 0, buf.size)
                if (n < 0) break
                found = dec.feed(buf, n).firstOrNull { it.cmd == V720.CMD_DIRECT_MOTION }?.json()
                    ?.let { j -> Probe(j.str("devId"), j.str("devName"), j.str("devModel"), j.int("battery")) }
            }
            found
        } finally {
            c.close()
        }
    }

    private inner class Session(private val conn: TcpConnection, @kotlin.concurrent.Volatile var target: String) {
        private val writeLock = Mutex()
        suspend fun write(p: V720Packet) = writeLock.withLock {
            conn.output.writeByteArray(p.encode()); conn.output.flush()
        }

        @kotlin.concurrent.Volatile var liveOn = false
        @kotlin.concurrent.Volatile var lastFrameAt = 0L
        @kotlin.concurrent.Volatile var lastAudioAt = 0L

        /** SD replies (JSON 400–413, cmd 8 XML, cmd 7 file data) while [sdOpen]; the reader routes them here. */
        val sd = Channel<V720Packet>(Channel.UNLIMITED)
        @kotlin.concurrent.Volatile var sdOpen = false

        suspend fun startLive() {
            liveOn = true; lastFrameAt = currentTimeMillis(); lastAudioAt = lastFrameAt
            write(V720Messages.startLive(target, _liveMode.value))
            log(LogDirection.OUT, "${config.name}: start live")
        }

        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) // resetReplayCache
        suspend fun stopLive() {
            if (!liveOn) return
            liveOn = false
            write(V720Messages.stopLive(target))
            _frames.resetReplayCache() // a later viewer must not get a stale picture
            log(LogDirection.OUT, "${config.name}: stop live")
        }

        suspend fun sdNext(match: (V720Packet) -> Boolean): V720Packet {
            while (true) { val p = sd.receive(); if (match(p)) return p }
        }

        /** Sends [req] and waits for the JSON reply carrying [replyCode] (other SD packets in between are skipped). */
        suspend fun sdRequest(req: V720Packet, replyCode: Int): JsonObject {
            write(req)
            val p = withTimeoutOrNull(sdIdleTimeoutMs) { sdNext { it.json()?.int("code") == replyCode } }
                ?: error("Camera did not answer SD request ${replyCode - 1}")
            return p.json()!!
        }
    }

    private suspend fun runSession(onOnline: () -> Unit) {
        val configured = normalizeV720DeviceId(config.v720DeviceId).ifEmpty { null }
        val probe = runCatchingCancellable { probe() }.getOrNull()
        val target = configured ?: probe?.devId ?: V720.DEFAULT_TARGET
        val conn = withTimeout(6_000) { dial(config.host, config.port) }
        try {
            val s = Session(conn, target)
            coroutineScope {
                val clock = SessionClock()
                val answered = CompletableDeferred<Unit>()
                val assembler = V720FrameAssembler()
                var device = SmartDevice(
                    id = cameraDeviceId, name = config.name, nameAr = config.name, room = RoomId.OTHER,
                    isOnline = true, ipAddress = config.host,
                    streamUrl = "v720://${config.host}:${config.port}/$target", streamKind = CameraStreamKind.V720, hasAudio = true,
                    batteryPercent = probe?.battery, model = listOfNotNull(probe?.model, probe?.name).joinToString(" · ").ifEmpty { null },
                )

                /** IR and flip are also set by [send]; a camera message that does not mention them must not undo that. */
                fun latest() = _devices.value.firstOrNull()?.let { device.copy(irLedOn = it.irLedOn ?: device.irLedOn, imageFlipped = it.imageFlipped ?: device.imageFlipped) } ?: device

                fun handleJson(j: JsonObject) {
                    if (j.int("code") == V720.CODE_AP_CONNECT) {
                        j.str("target")?.takeIf { configured == null && s.target == V720.DEFAULT_TARGET && it.isNotBlank() }?.let { s.target = it }
                        answered.complete(Unit)
                    }
                    val content = j["content"] as? JsonObject ?: return
                    if (j.int("code") == V720.CODE_AP_COMMAND) {
                        if (content.int("code") == V720.CODE_WIFI_SCAN) pendingScan?.complete(V720Wifi.parseScan(content))
                        _info.update { it.with(V720CameraState.fieldsOf(content)) }
                        // Battery replies (223) carry the level like base info does.
                        if (content.int("code") != V720.CODE_BASE_INFO) content.int("devPower")?.let { b ->
                            device = latest().copy(batteryPercent = b); _devices.value = listOf(device)
                        }
                    }
                    if (j.int("code") == V720.CODE_AP_COMMAND && content.int("code") == V720.CODE_SDCARD_STATUS) {
                        content.int("sdDevStatus")?.let { st -> _sd.update { it.copy(present = st > 0) } }
                    }
                    if (j.int("code") == V720.CODE_AP_COMMAND && content.int("code") == V720.CODE_BASE_INFO) {
                        val info = V720BaseInfo.parse(content)
                        _sd.update { it.copy(present = info.sdCard ?: it.present, recording = info.sdRecording ?: it.recording) }
                        device = latest().copy(
                            irLedOn = info.irLed ?: device.irLedOn, batteryPercent = info.battery ?: device.batteryPercent,
                            imageFlipped = info.mirrorFlip?.let { it != 0 } ?: device.imageFlipped, firmwareVersion = info.version ?: device.firmwareVersion,
                            streamUrl = "v720://${config.host}:${config.port}/${s.target}",
                        )
                        _devices.value = listOf(device)
                        answered.complete(Unit)
                    }
                }

                val reader = launch {
                    val dec = V720StreamDecoder()
                    val buf = ByteArray(16 * 1024)
                    while (isActive) {
                        val n = conn.input.readAvailable(buf, 0, buf.size)
                        if (n < 0) break
                        if (n == 0) continue
                        clock.lastRx = currentTimeMillis()
                        for (p in dec.feed(buf, n)) when (p.cmd) {
                            // Frames still in flight after `stop live` are dropped, so the replay cache stays empty while stopped.
                            V720.CMD_JPEG -> assembler.accept(p)?.let { if (s.liveOn) { s.lastFrameAt = currentTimeMillis(); _frames.tryEmit(it) } }
                            V720.CMD_G711 -> v720AudioPayload(p)?.takeIf { it.isNotEmpty() }?.let { s.lastAudioAt = currentTimeMillis(); _audio.tryEmit(ALaw.decode(it)) }
                            V720.CMD_GSENSOR -> V720Accel.parse(p.payload)?.let { _accel.value = it }
                            V720.CMD_HEARTBEAT -> {
                                val sentAt = clock.heartbeatSentAt
                                if (sentAt > 0) { lastRttMs = currentTimeMillis() - sentAt; clock.heartbeatSentAt = 0 }
                                else s.write(V720Messages.heartbeat())
                            }
                            V720.CMD_JSON -> p.json()?.let { j ->
                                if (s.sdOpen && j.int("code") in V720.CODE_SD_DATE_LIST..V720.CODE_SD_STOP_STREAM_RSP + 4) s.sd.trySend(p) else handleJson(j)
                            }
                            V720.CMD_XML, V720.CMD_AVI -> if (s.sdOpen) s.sd.trySend(p)
                            V720.CMD_LIVE_MOTION -> answered.complete(Unit)
                            else -> Unit
                        }
                    }
                    error("Camera closed the connection")
                }

                val now = currentTimeMillis() / 1000
                s.write(V720Messages.liveMotion())
                s.write(V720Messages.connect(s.target, now))
                s.write(V720Messages.baseInfo(s.target, now))
                withTimeoutOrNull(8_000) { answered.await() } ?: error("No answer from a V720 camera at ${config.host}:${config.port}")
                // compareAndSet: the reader may be storing the base info right now, and that newer copy must win.
                val prev = _devices.value
                if (prev.isEmpty() || !prev.first().isOnline) _devices.compareAndSet(prev, listOf(device))
                session = s
                _health.value = IntegrationHealth.Online
                onOnline()
                log(LogDirection.IN, "${config.name} online · V720 ${s.target}${device.firmwareVersion?.let { " fw $it" } ?: ""}")

                // Stream only while someone watches or listens, and not during SD transfers. Losing the last viewer stops the
                // camera only after [stopGraceMs], so handing the stream from one view to another (inline → fullscreen dialog)
                // never sends `stop` + `start` back to back — real cameras can drop a start that follows a stop at once.
                launch {
                    combine(_frames.subscriptionCount, _audio.subscriptionCount, _sd) { f, a, sd ->
                        when { sd.busy -> LiveDemand.SD; f + a > 0 -> LiveDemand.ON; else -> LiveDemand.OFF }
                    }
                        .distinctUntilChanged()
                        .collectLatest { want ->
                            when (want) {
                                LiveDemand.ON -> {
                                    if (!s.liveOn) s.startLive()
                                    while (true) {
                                        delay(liveRetryMs)
                                        // Audio-only live has no frames: its liveness is the audio packets.
                                        val last = if (_liveMode.value.video) s.lastFrameAt else s.lastAudioAt
                                        if (currentTimeMillis() - last > liveRetryMs) s.startLive()
                                    }
                                }
                                LiveDemand.OFF -> { delay(stopGraceMs); s.stopLive() }
                                LiveDemand.SD -> s.stopLive()
                            }
                        }
                }

                while (isActive && reader.isActive) {
                    delay(heartbeatMs)
                    if (currentTimeMillis() - clock.lastRx > silenceTimeoutMs) error("Camera stopped answering")
                    clock.heartbeatSentAt = currentTimeMillis()
                    s.write(V720Messages.heartbeat())
                }
                reader.join()
            }
        } finally {
            session = null
            conn.close()
        }
    }

    private fun log(dir: LogDirection, msg: String) = logger.log(LogChannel.SYSTEM, dir, msg)
}

private enum class LiveDemand { ON, OFF, SD }

private const val WIFI_SCAN_TIMEOUT_MS = 10_000L

/** Upper bound for one downloaded SD recording (a one-minute file is ≈ 12 MB). */
private const val MAX_SD_FILE = 256L * 1024 * 1024

/** Timestamps shared between a session's reader coroutine (writes RX time) and its heartbeat loop (writes send time). */
private class SessionClock {
    @kotlin.concurrent.Volatile var lastRx: Long = currentTimeMillis()
    @kotlin.concurrent.Volatile var heartbeatSentAt: Long = 0L
}

private fun SmartDevice.applyIr(a: CameraAction) = when (a) { CameraAction.IR_ON -> true; CameraAction.IR_OFF -> false; else -> irLedOn }
private fun SmartDevice.applyFlip(a: CameraAction) = when (a) { CameraAction.FLIP_ON -> true; CameraAction.FLIP_OFF -> false; else -> imageFlipped }
