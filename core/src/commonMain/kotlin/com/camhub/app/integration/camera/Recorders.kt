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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** One camera of a recorder. [network]: an IP camera behind it, and not one on its own video sockets. */
internal data class RecorderChannel(val id: Int, val name: String, val hasPicture: Boolean, val network: Boolean = false)

/**
 * A recorder (DVR, NVR) that tells over HTTP what is connected to it: one CAMERA per channel that has a picture.
 * RTSP for live view, stills for the overview, photos and automatic recording.
 */
abstract class RecorderIntegration(config: IntegrationConfig, logger: DebugLogger, protected val http: HttpClient) : PollingIntegration(config, logger, intervalMs = 20_000) {
    protected val address = "${config.host}:${config.port}"
    /** Null until the recorder let us in. */
    private var model: String? = null
    /** Channels that had a picture once: they are shown as offline and do not vanish. */
    private val seen = mutableSetOf<Int>()
    /** Channels shown in the small picture. */
    private val small = MutableStateFlow(emptySet<Int>())
    private val extras = mutableMapOf<String, ExtraCamera>()
    private val movable = mutableMapOf<String, CameraPtz>()
    private var offered = false
    private var talk: Pair<String, CameraTalk>? = null

    /** The model; throws when this is no such recorder. */
    internal abstract suspend fun hello(): String?
    internal abstract suspend fun channels(): List<RecorderChannel>
    internal abstract fun stream(c: Int, small: Boolean): String
    internal abstract fun still(c: RecorderChannel): String
    internal open suspend fun ptz(all: List<RecorderChannel>): Map<Int, CameraPtz> = emptyMap()
    /** The loudspeaker of a single camera. */
    internal open suspend fun talk(): CameraTalk? = null

    protected fun withLogin(url: String) = withCredentials(url, config.username, config.password, config.host)
    protected suspend fun get(path: String) = fetchText(http, withLogin("http://$address$path"), config.host)

    /** [before] where it says no: recorders without that kind of camera do, and busy ones. */
    protected suspend fun <T> orElse(before: T, ask: suspend () -> T): T =
        try { ask() } catch (e: LoginRefusedException) { throw e } catch (e: CameraHttpException) { before }

    final override suspend fun poll(): List<SmartDevice> {
        // An empty login would only count as a wrong one.
        if (config.username.isBlank()) throw LoginRefusedException("The recorder asks for a password")
        if (model == null) { DigestHosts.addRecorder(address); model = hello() ?: "" }
        val all = channels().distinctBy { it.id }.sortedBy { it.id }
        if (all.isEmpty()) throw CameraHttpException("No cameras on this recorder, or this user may not see them")
        all.filter { it.hasPicture }.forEach { seen += it.id }
        if (!offered) {
            runCatchingCancellable { ptz(all) }.getOrNull()?.forEach { (c, p) -> idOf(c).let { id -> movable[id] = p; PtzCameras.register(id, p) } }
            if (all.size == 1) runCatchingCancellable { talk() }.getOrNull()?.let { t -> talk = idOf(all[0].id) to t; CameraTalks.register(idOf(all[0].id), t) }
            offered = true
        }
        return all.filter { it.id in seen }.map(::camera).onEach { offerQuality(it.id) }
    }

    private fun idOf(c: Int) = config.deviceId("$c")

    private fun camera(c: RecorderChannel) = SmartDevice(
        id = idOf(c.id), name = c.name, nameAr = c.name, room = RoomId.OTHER, isOnline = c.hasPicture, ipAddress = config.host,
        streamUrl = withLogin(stream(c.id, c.id in small.value)), streamKind = CameraStreamKind.RTSP, snapshotUrl = withLogin(still(c)), model = model?.ifEmpty { null },
    )

    private fun offerQuality(deviceId: String) {
        if (deviceId in extras) return
        val c = deviceId.substringAfterLast(':').toInt()
        fun controls() = listOf(ExtraControl.Choice("quality", "Picture quality", "جودة الصورة", listOf(0 to "HD", 1 to "SD"), if (c in small.value) 1 else 0))
        extras[deviceId] = ExtraCamera(controls(), read = ::controls) { _, v ->
            small.update { if (v == 1) it + c else it - c }
            _devices.update { l -> l.map { if (it.id == deviceId) it.copy(streamUrl = withLogin(stream(c, v == 1))) else it } }
        }.also { CameraExtras.register(deviceId, it) }
    }

    override suspend fun stop() {
        super.stop()
        extras.forEach { (id, c) -> CameraExtras.unregister(id, c) }
        extras.clear()
        movable.forEach { (id, p) -> PtzCameras.unregister(id, p) }
        movable.clear()
        talk?.let { (id, t) -> CameraTalks.unregister(id, t) }
        talk = null
        offered = false
    }

    override suspend fun send(device: SmartDevice, command: DeviceCommand): Result<Unit> = Result.failure(UnsupportedOperationException("Not supported"))

    override suspend fun ping(): Result<Long> = runCatchingCancellable {
        val t = currentTimeMillis()
        hello()
        currentTimeMillis() - t
    }
}

/** Dahua's HTTP API, also in the recorders of Amcrest, many of Lorex and other names. */
internal object Dahua {
    const val TYPE = "/cgi-bin/magicBox.cgi?action=getDeviceType"
    const val NAMES = "/cgi-bin/configManager.cgi?action=getConfig&name=ChannelTitle"
    const val NO_SIGNAL = "/cgi-bin/eventManager.cgi?action=getEventIndexes&code=VideoLoss"

    /** Counted from 0 there, from 1 in addresses. */
    fun names(text: String): Map<Int, String> = Regex("""ChannelTitle\[(\d+)]\.Name=(.*)""").findAll(text).associate { it.groupValues[1].toInt() + 1 to it.groupValues[2].trim() }
    fun withoutSignal(text: String): Set<Int> = Regex("""channels\[\d+]=(\d+)""").findAll(text).mapTo(mutableSetOf()) { it.groupValues[1].toInt() + 1 }

    /** Whether it looks like one without a login, by what it asks the login for. */
    suspend fun looksLike(host: String, port: Int): Boolean =
        rawHttp(CameraAddress("http://$host:$port", port), "GET", TYPE, listOf("Connection: close")) { _, h -> h.status == 401 && h.headers.any { it.first == "www-authenticate" && "realm=\"Login to " in it.second } }
}

class DahuaIntegration(config: IntegrationConfig, logger: DebugLogger, http: HttpClient) : RecorderIntegration(config, logger, http) {
    override suspend fun hello(): String? = get(Dahua.TYPE).let { if ("type=" in it) it.substringAfter("type=").trim() else throw CameraHttpException("Not a Dahua device") }

    override suspend fun channels(): List<RecorderChannel> {
        val names = Dahua.names(get(Dahua.NAMES))
        // "No events" is an error there.
        val dark = orElse(emptySet()) { Dahua.withoutSignal(get(Dahua.NO_SIGNAL)) }
        return names.map { (c, name) -> RecorderChannel(c, name.ifEmpty { "Camera $c" }, c !in dark) }
    }

    override fun stream(c: Int, small: Boolean) = "rtsp://${config.host}:${CameraPaths.RTSP_PORT}/cam/realmonitor?channel=$c&subtype=${if (small) 1 else 0}"
    override fun still(c: RecorderChannel) = "http://$address/cgi-bin/snapshot.cgi?channel=${c.id}"
}

/** Where recorders of the various makers keep camera [n] (from 1) in RTSP. Community lists, not the makers' papers. */
internal object RecorderPaths {
    fun all(user: String, password: String): List<(Int) -> String> {
        val u = user.encodeURLParameter()
        val p = password.encodeURLParameter()
        fun two(n: Int) = n.toString().padStart(2, '0')
        return listOf(
            { n -> "/Streaming/Channels/${n}01" }, // Hikvision, HiLook, Annke, newer Swann, Night Owl
            { n -> "/cam/realmonitor?channel=$n&subtype=0" }, // Dahua, Amcrest, Lorex, CP Plus, Honeywell
            { n -> "/unicast/c$n/s0/live" }, // Uniview
            { n -> "/chID=$n&streamType=main&linkType=tcp" }, // TVT and its many names
            { n -> "/h264Preview_${two(n)}_main" }, { n -> "/Preview_${two(n)}_main" }, // Reolink
            { n -> "/ch${two(n)}/0" }, { n -> "/ch$n/0" }, // Raysharp, older Swann
            { n -> "/user=$u&password=$p&channel=$n&stream=0.sdp?real_stream" }, { n -> "/user=${u}_password=${p}_channel=${n}_stream=0.sdp" }, // Xiongmai, Longse
            { n -> "/LiveChannel/${n - 1}/media.smp" }, // Hanwha, Samsung
            { n -> "/axis-media/media.amp?camera=$n" }, // Axis
            { n -> "/CH${n.toString().padStart(3, '0')}.sdp" }, // GeoVision
        )
    }

    /**
     * The cameras behind [base] (`rtsp://user:pass@host:port`), number to address; empty when no known address works.
     * [own]: only this one, with `{n}` for the number.
     */
    suspend fun find(base: String, own: String? = null): Map<Int, String> {
        val a = CameraAddress(base, CameraPaths.RTSP_PORT)
        suspend fun there(path: String) = runCatchingCancellable { rtspAnswers(base + path) }.getOrElse { if (it is LoginRefusedException) throw it; false }
        // One that says yes to everything says nothing.
        if (there("/camhub-no-such-video")) return emptyMap()
        val pattern = own?.let { o -> { n: Int -> "/" + o.trimStart('/').replace("{n}", "$n") } }
            ?: all(a.user, a.password).firstOrNull { p -> there(p(1)) || there(p(2)) } ?: return emptyMap()
        // Alone first: a wrong login then counts once.
        there(pattern(1))
        val found = mutableMapOf<Int, String>()
        for (group in (1..MAX).chunked(8)) {
            val hits = coroutineScope { group.map { n -> async { n.takeIf { there(pattern(n)) } } }.awaitAll() }.filterNotNull()
            hits.forEach { found[it] = base + pattern(it) }
            if (hits.isEmpty() && group.first() > 1) break
        }
        return found
    }

    private const val MAX = 64
}
