package com.camhub.app.integration.camera

import com.camhub.app.debug.DebugLogger
import com.camhub.app.discovery.CameraProbeOptions
import com.camhub.app.discovery.FixedAddress
import com.camhub.app.discovery.FoundCamera
import com.camhub.app.discovery.FoundCameraKind
import com.camhub.app.discovery.VendorCameraProbe
import com.camhub.app.integration.PollingIntegration
import com.camhub.app.integration.camera.pv.PvFile
import com.camhub.app.integration.camera.pv.PvTransfer
import com.camhub.app.integration.deviceId
import com.camhub.app.integration.net.TcpConnector
import com.camhub.app.integration.str
import com.camhub.app.model.CameraStreamKind
import com.camhub.app.model.DeviceCommand
import com.camhub.app.model.IntegrationConfig
import com.camhub.app.model.IntegrationKind
import com.camhub.app.model.RoomId
import com.camhub.app.model.SmartDevice
import com.camhub.app.platform.currentTimeMillis
import io.ktor.client.HttpClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull

/** One camera with a protocol of its own, whose pictures arrive as JPEG through [mjpegFrames] at [url]. */
abstract class RawCameraIntegration(config: IntegrationConfig, logger: DebugLogger, private val scheme: String, intervalMs: Long = 10_000) : PollingIntegration(config, logger, intervalMs) {
    protected val cameraId = config.deviceId("camera")
    /** Cameras of a recorder, counted from 0, with their names; empty = a single camera. */
    protected var channels = emptyList<String>()
    /** Set by the "Picture quality" control of cameras with two videos; until the app restarts. */
    private val small = MutableStateFlow(emptySet<Int>())
    protected fun idOf(channel: Int) = if (channel == 0) cameraId else cameraId + (channel + 1)
    protected val url: String get() = url(0)
    protected fun url(channel: Int): String = withCredentials(
        "$scheme://${config.host}:${config.port}" + videoPath(channel, channel in small.value),
        // Most of these know no user name in their own app.
        config.username.ifBlank { if (config.password.isEmpty()) "" else "admin" }, config.password,
    )
    private val ptz = mutableMapOf<String, CameraPtz>()
    private val extras = mutableMapOf<String, ExtraCamera>()

    /** Makes sure the camera answers (and accepts the login). Not called while its picture runs: many serve one client only. */
    protected abstract suspend fun check()

    protected open fun camera() = SmartDevice(
        id = cameraId, name = config.name, nameAr = config.name, room = RoomId.OTHER, isOnline = true, ipAddress = config.host,
        streamUrl = url, streamKind = CameraStreamKind.MJPEG, hasAudio = false,
    )

    override suspend fun poll(): List<SmartDevice> {
        if (each.none { RtspJpegActivity.isActive(url(it)) }) check()
        return if (channels.size < 2) listOf(camera()) else channels.mapIndexed { i, name -> camera().copy(id = idOf(i), name = name, nameAr = name, streamUrl = url(i)) }
    }

    protected fun offer(p: CameraPtz, channel: Int = 0) { idOf(channel).let { id -> if (id !in ptz) { ptz[id] = p; PtzCameras.register(id, p) } } }
    protected fun offer(e: ExtraCamera, channel: Int = 0) { idOf(channel).let { id -> if (id !in extras) { extras[id] = e; CameraExtras.register(id, e) } } }
    private val alarms = mutableMapOf<String, AlarmSource>()
    protected fun offer(a: AlarmSource, channel: Int = 0) { idOf(channel).let { id -> if (id !in alarms) { alarms[id] = a; CameraAlarms.register(id, a) } } }
    protected val offered get() = cameraId in extras

    /** Names for [count] cameras, where the recorder has none. */
    protected fun numbered(count: Int, names: List<String> = emptyList()) =
        if (count < 2) emptyList() else List(count.coerceAtMost(64)) { i -> names.getOrNull(i)?.trim()?.ifEmpty { null } ?: "Camera ${i + 1}" }
    protected val each get() = 0..channels.lastIndex.coerceAtLeast(0)

    /** "Picture quality" for cameras with two videos. */
    protected fun offerQuality() = each.forEach { c ->
        if (idOf(c) in extras) return@forEach
        fun controls() = listOf(ExtraControl.Choice("quality", "Picture quality", "جودة الصورة", listOf(0 to "HD", 1 to "SD"), if (c in small.value) 1 else 0))
        offer(ExtraCamera(controls(), read = ::controls) { _, v ->
            small.update { if (v == 1) it + c else it - c }
            _devices.update { l -> l.map { if (it.id == idOf(c)) it.copy(streamUrl = url(c)) else it } }
        }, c)
    }

    override suspend fun stop() {
        super.stop()
        ptz.forEach { (id, p) -> PtzCameras.unregister(id, p) }; ptz.clear()
        extras.forEach { (id, e) -> CameraExtras.unregister(id, e) }; extras.clear()
        alarms.forEach { (id, a) -> CameraAlarms.unregister(id, a) }; alarms.clear()
    }

    override suspend fun send(device: SmartDevice, command: DeviceCommand): Result<Unit> = Result.failure(UnsupportedOperationException("Not supported"))

    override suspend fun ping(): Result<Long> = runCatchingCancellable {
        val t = currentTimeMillis()
        check()
        currentTimeMillis() - t
    }
}

/** Turns -1..1 speeds into one direction (0 up, 1 down, 2 left, 3 right, 4 nearer, 5 farther); null = stand still. */
internal fun ptzDirection(pan: Float, tilt: Float, zoom: Float): Int? = when {
    zoom != 0f -> if (zoom > 0) 4 else 5
    tilt != 0f -> if (tilt > 0) 0 else 1
    pan != 0f -> if (pan < 0) 2 else 3
    else -> null
}

class PpppIntegration(config: IntegrationConfig, logger: DebugLogger) : RawCameraIntegration(config, logger, "pppp", intervalMs = 20_000) {
    private var status: PpppStatus? = null
    private var asked = 0L
    /** The camera does not report this one. */
    private var white = false

    override suspend fun poll(): List<SmartDevice> {
        // Its battery changes slowly; a session just for that would only drain it.
        if (status == null || currentTimeMillis() - asked > 60_000) refresh()
        return listOf(camera())
    }

    override suspend fun check() = refresh()

    private suspend fun refresh() {
        val json = pppp(url) { status = it.status(); it.json }
        asked = currentTimeMillis()
        offer(object : CameraPtz {
            override val canZoom get() = false
            override suspend fun move(pan: Float, tilt: Float, zoom: Float) { ptzDirection(pan, tilt, 0f)?.let { d -> pppp(url) { it.turn(d) } } ?: stop() }
            override suspend fun stop() = pppp(url) { it.stopTurning() }
        })
        if (!offered) offer(ExtraCamera(controls(json), read = { controls(json) }) { key, v ->
            pppp(url) { link ->
                when (key) {
                    "light" -> link.light(v == 1)
                    "white" -> { link.whiteLight(v == 1); white = v == 1 }
                    "ir" -> link.ir(v == 1)
                    "reboot" -> link.reboot()
                }
                if (json && key != "reboot") status = status.let { s -> PpppStatus(s?.battery, if (key == "light") v == 1 else s?.light, if (key == "ir") v == 1 else s?.ir) }
            }
        })
    }

    private fun controls(json: Boolean): List<ExtraControl> = if (json) listOf(
        ExtraControl.Toggle("light", "Light", "الإضاءة", status?.light == true),
        ExtraControl.Toggle("white", "White light", "الضوء الأبيض", white),
        ExtraControl.Toggle("ir", "Night IR", "الرؤية الليلية", status?.ir == true),
        ExtraControl.Action("reboot", "Restart camera", "إعادة تشغيل الكاميرا"),
    ) else listOf(
        // This dialect only knows "the other way round" and does not say which way it is.
        ExtraControl.Action("light", "Light on / off", "تشغيل/إطفاء الإضاءة"),
        ExtraControl.Action("ir", "Night IR on / off", "تشغيل/إيقاف الرؤية الليلية"),
        ExtraControl.Action("reboot", "Restart camera", "إعادة تشغيل الكاميرا"),
    )

    override fun camera() = super.camera().copy(batteryPercent = status?.battery)
}

class JieliIntegration(config: IntegrationConfig, logger: DebugLogger) : RawCameraIntegration(config, logger, "jieli") {
    override suspend fun check() { if (!Jieli.answers(config.host, config.port)) throw CameraHttpException("Camera not answering") }
}

class DvripIntegration(config: IntegrationConfig, logger: DebugLogger) : RawCameraIntegration(config, logger, "dvrip", intervalMs = 15_000) {
    private val line = AlarmLine { said -> withDvrip(url) { it.listen(said) } }

    override suspend fun check() {
        channels = withDvrip(url) { l -> numbered(l.channels, if (l.channels > 1) l.channelNames() else emptyList()) }
        offerQuality()
        each.forEach { c -> offer(object : CameraPtz {
            private var moving: String? = null
            override suspend fun move(pan: Float, tilt: Float, zoom: Float) {
                val way = NAMES[ptzDirection(pan, tilt, zoom) ?: return stop()]
                moving = way
                withDvrip(url) { it.turn(way, start = true, channel = c) }
            }
            override suspend fun stop() { moving?.let { way -> withDvrip(url) { it.turn(way, start = false, channel = c) } } }
        }, c); offer(line.of(c, rings = false), c) }
    }

    // Whether it has a microphone only shows once it is heard.
    override fun camera() = super.camera().copy(hasAudio = true)

    private companion object { val NAMES = listOf("DirectionUp", "DirectionDown", "DirectionLeft", "DirectionRight", "ZoomTile", "ZoomWide") }
}

class ReolinkIntegration(config: IntegrationConfig, logger: DebugLogger) : RawCameraIntegration(config, logger, "reolink", intervalMs = 30_000) {
    private var model: String? = null
    private var bell = false
    private val line = AlarmLine { said -> withReolink(url) { it.listen(said) } }

    override suspend fun check() {
        withReolink(url) { model = it.name; bell = it.bell; channels = numbered(it.channels) }
        offerQuality()
        each.forEach { ch -> offer(object : CameraPtz {
            override suspend fun move(pan: Float, tilt: Float, zoom: Float) { NAMES[ptzDirection(pan, tilt, zoom) ?: return stop()].let { c -> withReolink(url) { it.turn(c, ch) } } }
            override suspend fun stop() = withReolink(url) { it.turn("stop", ch) }
        }, ch); offer(line.of(ch, bell), ch) }
    }

    override fun camera() = super.camera().copy(model = model)

    private companion object { val NAMES = listOf("up", "down", "left", "right", "zoomInc", "zoomDec") }
}

/** Process-wide lookup from a camera device id to the files on its SD card (like [PtzCameras]). */
object CameraFileCards {
    private val cams = MutableStateFlow<Map<String, CameraFiles>>(emptyMap())
    fun observe(deviceId: String): Flow<CameraFiles?> = cams.map { it[deviceId] }.distinctUntilChanged()
    fun get(deviceId: String): CameraFiles? = cams.value[deviceId]
    internal fun register(deviceId: String, c: CameraFiles) = cams.update { it + (deviceId to c) }
    internal fun unregister(deviceId: String, c: CameraFiles) = cams.update { if (it[deviceId] === c) it - deviceId else it }
}

class GoProIntegration(config: IntegrationConfig, logger: DebugLogger, http: HttpClient) : RawCameraIntegration(config, logger, "gopro", intervalMs = 5_000), CameraFiles {
    private val camera = GoPro(http, config.host, config.port)
    private var status: GoProStatus? = null
    private var locating = false

    // The control API stands beside the preview: ask it all the time.
    override suspend fun poll(): List<SmartDevice> { check(); return listOf(camera()) }

    override suspend fun check() {
        status = camera.status()
        val old = !camera.isOpen()
        CameraFileCards.register(cameraId, this)
        if (!offered) offer(ExtraCamera(controls(old), read = { status = camera.status(); controls(old) }) { key, v ->
            when (key) {
                "record" -> { if (v == 1 && status?.mode != 0) { camera.setMode(0); delay(1_000) }; camera.shutter(v == 1) }
                "photo" -> { if (status?.mode != 1) { camera.setMode(1); delay(1_000) }; camera.shutter(true) }
                "mode" -> camera.setMode(v)
                "locate" -> { camera.locate(v == 1); locating = v == 1 }
                "sleep" -> camera.sleep()
            }
            // It reports the new state a moment later.
            if (key != "sleep") delay(700)
        })
    }

    private fun controls(old: Boolean): List<ExtraControl> = listOfNotNull(
        ExtraControl.Toggle("record", "Record on GoPro", "التسجيل على GoPro", status?.recording == true),
        ExtraControl.Action("photo", "Photo on GoPro", "صورة على GoPro"),
        ExtraControl.Choice("mode", "Mode", "الوضع", listOf(0 to "Video", 1 to "Photo", 2 to "Time-lapse"), status?.mode ?: 0),
        if (old) ExtraControl.Toggle("locate", "Beep to find it", "صفير للعثور عليها", locating) else null,
        if (old) ExtraControl.Action("sleep", "Power off", "إطفاء الكاميرا") else null,
    )

    override fun camera() = super.camera().copy(
        batteryPercent = status?.battery, model = listOfNotNull(camera.model, status?.let { s -> if (s.sdMissing) "no SD card" else s.freeBytes?.let { "${it * 10 / 1_073_741_824 / 10.0} GB free" } }).joinToString(" · ").ifEmpty { null },
    )

    override suspend fun listFiles(): List<PvFile> = camera.files()
    override fun download(file: PvFile): Flow<PvTransfer> = camera.download(file)
    override suspend fun deleteFile(file: PvFile) = camera.delete(file)
    override suspend fun thumbnail(file: PvFile): ByteArray? = camera.thumbnail(file)

    override suspend fun stop() { super.stop(); CameraFileCards.unregister(cameraId, this) }
}

internal suspend fun findGoPro(http: HttpClient, host: String, port: Int): FoundCamera? =
    runCatchingCancellable { GoPro(http, host, port).let { it.isOpen(); FoundCamera.of(FoundCameraKind.GOPRO, host, port, it.model ?: IntegrationKind.GOPRO.label) } }.getOrNull()

/** Cameras with a TCP port of their own (XMEye, Reolink, Jieli), and those with their own kind of web server. */
class RawCameraProbe(private val o: CameraProbeOptions) : VendorCameraProbe {
    override suspend fun probe(host: String, selector: TcpConnector): FoundCamera? {
        fun CoroutineScope.open(port: Int) = async { withTimeoutOrNull(o.tcpTimeoutMs) { runCatchingCancellable { selector.connect(host, port).close() }.getOrNull() } != null }
        // Playing already: it serves one client.
        val playing = RtspJpegActivity.isActive("jieli://$host:${o.jieliPort}")
        val (dvrip, reolink, jieli, web) = coroutineScope { listOf(open(o.dvripPort), open(o.reolinkPort), if (playing) async { false } else open(o.jieliPort), open(o.webPort)).awaitAll() }
        return when {
            // Nothing is sent to it: the only way to make it speak is a login, and failed ones may lock it.
            dvrip -> FoundCamera.of(FoundCameraKind.DVRIP, host, o.dvripPort, "XMEye camera")
            reolink && runCatchingCancellable { withTcp(host, o.reolinkPort) { Reolink.nonce(it) } }.isSuccess -> FoundCamera.of(FoundCameraKind.REOLINK, host, o.reolinkPort, "Reolink camera")
            jieli && runCatchingCancellable { Jieli.answers(host, o.jieliPort) }.getOrDefault(false) -> FoundCamera.of(FoundCameraKind.JIELI, host, o.jieliPort, "Jieli camera")
            web && runCatchingCancellable { DoorBird.looksLike(host, o.webPort) }.getOrDefault(false) -> FoundCamera.of(FoundCameraKind.DOORBIRD, host, o.webPort, "DoorBird")
            web && runCatchingCancellable { Dahua.looksLike(host, o.webPort) }.getOrDefault(false) -> FoundCamera.of(FoundCameraKind.DAHUA, host, o.webPort, "Dahua $host")
            web && runCatchingCancellable { Hikvision.looksLike(host, o.webPort) }.getOrDefault(false) -> FoundCamera.of(FoundCameraKind.HIKVISION, host, o.webPort, "Hikvision $host")
            web && runCatchingCancellable { Esee.looksLike(CameraAddress("esee://$host:${o.webPort}", o.webPort)) }.getOrDefault(false) -> FoundCamera.of(FoundCameraKind.ESEE, host, o.webPort, "EseeCloud camera")
            else -> null
        }
    }
}

class ScopeIntegration(config: IntegrationConfig, logger: DebugLogger) : RawCameraIntegration(config, logger, "scope", intervalMs = 20_000) {
    override suspend fun check() {
        val a = scopeAnswer(config.host, config.port) ?: throw CameraHttpException("Camera not answering")
        a.battery?.let { ScopeBatteries.set(config.host, it) }
    }

    override fun camera() = super.camera().copy(batteryPercent = ScopeBatteries.get(config.host))
}

class EseeIntegration(config: IntegrationConfig, logger: DebugLogger) : RawCameraIntegration(config, logger, "esee", intervalMs = 20_000) {
    override suspend fun check() {
        channels = numbered(Esee.cameras(CameraAddress(url, Esee.PORT)) ?: throw CameraHttpException("No EseeCloud camera here"))
        offerQuality()
    }

    // Whether it has a microphone only shows once it is heard.
    override fun camera() = super.camera().copy(hasAudio = true)
}

class DoorBirdIntegration(config: IntegrationConfig, logger: DebugLogger, private val http: HttpClient) : RawCameraIntegration(config, logger, "doorbird", intervalMs = 30_000) {
    private var model: String? = null
    private var talk: CameraTalk? = null
    private val line = AlarmLine { said ->
        endlessText(http, DoorBird.base(url) + "/bha-api/monitor.cgi?ring=doorbell,motionsensor", config.host, "\n") { l ->
            if (l.trim() == "doorbell:H") said(0, CameraAlarm.RING) else if (l.trim() == "motionsensor:H") said(0, CameraAlarm.MOTION)
        }
    }

    override suspend fun check() {
        model = DoorBird.model(http, url, config.host)
        offer(line.of(0, rings = true))
        if (talk == null) talk = doorBirdTalk(url).also { CameraTalks.register(cameraId, it) }
        if (!offered) {
            val controls = listOf(ExtraControl.Action("light", "Night light", "الضوء الليلي"))
            offer(ExtraCamera(controls, read = { controls }) { _, _ -> fetchText(http, DoorBird.base(url) + "/bha-api/light-on.cgi", config.host) })
        }
    }

    override fun camera() = super.camera().copy(hasAudio = true, model = model)
    override suspend fun stop() { super.stop(); talk?.let { CameraTalks.unregister(cameraId, it) }; talk = null }
}

class SonyIntegration(config: IntegrationConfig, logger: DebugLogger, http: HttpClient) : RawCameraIntegration(config, logger, "sony", intervalMs = 5_000) {
    private val camera = Sony(http, config.host, config.port)
    private var status: SonyStatus? = null

    // Commands go beside the picture.
    override suspend fun poll(): List<SmartDevice> { check(); return listOf(camera()) }

    override suspend fun check() {
        if (!offered) {
            val can = camera.open()
            fun controls() = listOfNotNull(
                ExtraControl.Action("photo", "Photo on camera", "صورة على الكاميرا"),
                if ("startMovieRec" in can || "setShootMode" in can) ExtraControl.Toggle("record", "Record on camera", "التسجيل على الكاميرا", status?.recording == true) else null,
            )
            status = camera.status()
            offer(ExtraCamera(controls(), read = { status = camera.status(); controls() }) { key, v ->
                if (key == "photo") camera.photo() else camera.record(v == 1)
                delay(700)
            })
        } else status = camera.status()
    }

    override fun camera() = super.camera().copy(batteryPercent = status?.battery)
}

class AmbarellaIntegration(config: IntegrationConfig, logger: DebugLogger) : RawCameraIntegration(config, logger, "ambarella", intervalMs = 10_000) {
    private var session: AmbarellaSession? = null
    private var line: Job? = null
    private var model: String? = null

    /** The picture runs only while this one connection stays open, and it takes no second one. */
    private suspend fun session(): AmbarellaSession = session?.takeIf { line?.isActive == true } ?: run {
        val ready = CompletableDeferred<AmbarellaSession>()
        line = CoroutineScope(currentCoroutineContext()).launch {
            runCatchingCancellable {
                withTcp(config.host, config.port) { c ->
                    // It may have gone on recording while the line was down.
                    val s = AmbarellaSession(c, session?.recording == true)
                    try {
                        s.open()
                        model = runCatchingCancellable { s.ask(Ambarella.DEVICE_INFO) }.getOrNull()?.let { r -> listOfNotNull(r.str("brand"), r.str("model")).joinToString(" ").ifEmpty { null } }
                        s.startView()
                        ready.complete(s)
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) { withTimeoutOrNull(1_000) { runCatching { s.ask(Ambarella.STOP) } } }
                    }
                }
            }.onFailure { ready.completeExceptionally(it) }
        }
        ready.await().also { session = it }
    }

    override suspend fun poll(): List<SmartDevice> { check(); return listOf(camera()) }

    override suspend fun check() {
        val s = session()
        RtspJpegActivity.mark(url)
        // An error here is a dead line: begin again.
        runCatchingCancellable { s.refreshBattery() }.onFailure { line?.cancelAndJoin(); throw it }
        fun controls() = listOf(
            ExtraControl.Action("photo", "Photo on camera", "صورة على الكاميرا"),
            ExtraControl.Toggle("record", "Record on camera", "التسجيل على الكاميرا", session?.recording == true),
            ExtraControl.Action("sleep", "Power off", "إطفاء الكاميرا"),
        )
        if (!offered) offer(ExtraCamera(controls(), read = ::controls) { key, v ->
            val now = session ?: throw CameraHttpException("Camera not answering")
            when (key) {
                "photo" -> now.ask(Ambarella.PHOTO)
                "record" -> now.record(v == 1)
                "sleep" -> now.ask(Ambarella.POWER_OFF, "param" to "cam_off")
            }
        })
    }

    override fun camera() = super.camera().copy(
        streamUrl = "rtsp://${config.host}/live", streamKind = CameraStreamKind.RTSP, hasAudio = null, batteryPercent = session?.battery, model = model,
    )

    override suspend fun stop() { super.stop(); line?.cancelAndJoin(); session = null }
}

/** Cameras that always have the same address on their own Wi-Fi. */
internal val FIXED_ADDRESSES: List<FixedAddress> =
    ScopeKind.entries.map { FixedAddress(FoundCameraKind.SCOPE, it.host, it.port) } +
        // Action Cams and older ones answer on 10000.
        listOf(8080, 10_000).map { FixedAddress(FoundCameraKind.SONY, IntegrationKind.SONY.defaultHost, it) } +
        FixedAddress(FoundCameraKind.AMBARELLA, IntegrationKind.AMBARELLA.defaultHost, Ambarella.PORT)

internal suspend fun findAtFixedAddress(http: HttpClient, a: FixedAddress): FoundCamera? {
    // In use here already: most of them serve one client.
    if (RtspJpegActivity.isActive("${a.kind.integration.name.lowercase()}://${a.host}:${a.port}")) return null
    val label = runCatchingCancellable {
        when (a.kind) {
            FoundCameraKind.SCOPE -> scopeAnswer(a.host, a.port)?.let { ScopeKind.of(a.port).label }
            FoundCameraKind.SONY -> Sony(http, a.host, a.port).call("getAvailableApiList", timeoutMs = 3_000).let { "Sony camera" }
            FoundCameraKind.AMBARELLA -> "Action camera".takeIf { Ambarella.answers(a.host, a.port) }
            else -> null
        }
    }.getOrNull() ?: return null
    return FoundCamera.of(a.kind, a.host, a.port, label)
}
