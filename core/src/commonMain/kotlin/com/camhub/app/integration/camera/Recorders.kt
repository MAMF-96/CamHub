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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime

/** One camera of a recorder. [network]: an IP camera behind it, and not one on its own video sockets. */
internal data class RecorderChannel(val id: Int, val name: String, val hasPicture: Boolean, val network: Boolean = false)

/**
 * A recorder (DVR, NVR) that tells over HTTP what is connected to it: one CAMERA per channel that has a picture.
 * RTSP for live view, stills for the overview, photos and automatic recording.
 */
abstract class RecorderIntegration(config: IntegrationConfig, logger: DebugLogger, protected val http: HttpClient) : PollingIntegration(config, logger, intervalMs = 20_000) {
    /** Where it is reached. [rtsp] = null: the port it tells. */
    private class Place(val host: String, val web: Int, val rtsp: Int?)
    private val home = Place(config.host, config.port, null)
    /** The same recorder from outside, by way of the router. */
    private val away = config.awayHost.takeIf { it.isNotBlank() }?.let { Place(it, config.awayPort, config.awayRtspPort) }
    private var place = home
    protected val host get() = place.host
    protected val address get() = "${place.host}:${place.web}"
    protected var ownRtsp: Int? = null
    protected val rtsp get() = place.rtsp ?: ownRtsp ?: CameraPaths.RTSP_PORT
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
    private val line = AlarmLine { listen(it) }
    /** Null while it is not known. */
    protected var rings: Boolean? = null
        private set
    private val known = mutableSetOf<String>()
    private val alarms = mutableMapOf<String, AlarmSource>()
    private val recorded = mutableMapOf<String, CameraRecordings>()

    /** The model; throws when this is no such recorder. */
    internal abstract suspend fun hello(host: String, port: Int): String?
    /** Whether it is of this make, without telling it the login. */
    internal abstract suspend fun looksLike(host: String, port: Int): Boolean
    internal abstract suspend fun channels(): List<RecorderChannel>
    internal abstract fun stream(c: Int, small: Boolean): String
    internal abstract fun still(c: RecorderChannel): String
    internal open suspend fun ptz(all: List<RecorderChannel>): Map<Int, CameraPtz> = emptyMap()
    /** The loudspeaker of a single camera. */
    internal open suspend fun talk(): CameraTalk? = null

    /** A door station with a bell. */
    internal open suspend fun hasBell(): Boolean = false
    /** Tells of motion and rings until the connection ends. */
    internal abstract suspend fun listen(said: (Int, CameraAlarm) -> Unit)
    internal abstract fun recordings(c: Int): CameraRecordings
    /** What can be set on the recorder for camera [c]. */
    internal abstract suspend fun settings(c: Int): List<ExtraControl>
    internal abstract suspend fun change(c: Int, key: String, value: Int)

    protected fun withLogin(url: String) = withCredentials(url, config.username, config.password, host)
    protected suspend fun get(path: String, host: String = this.host, port: Int = place.web) = fetchText(http, withCredentials("http://$host:$port$path", config.username, config.password, host), host)

    /** [before] where it says no: recorders without that kind of camera do, and busy ones. */
    protected suspend fun <T> orElse(before: T, ask: suspend () -> T): T =
        try { ask() } catch (e: LoginRefusedException) { throw e } catch (e: CameraHttpException) { before }

    final override suspend fun poll(): List<SmartDevice> {
        // An empty login would only count as a wrong one.
        if (config.username.isBlank()) throw LoginRefusedException("The recorder asks for a password")
        arrive()
        val all = channels().distinctBy { it.id }.sortedBy { it.id }
        if (all.isEmpty()) throw CameraHttpException("No cameras on this recorder, or this user may not see them")
        all.filter { it.hasPicture }.forEach { seen += it.id }
        if (!offered) {
            runCatchingCancellable { ptz(all) }.getOrNull()?.forEach { (c, p) -> idOf(c).let { id -> movable[id] = p; PtzCameras.register(id, p) } }
            if (all.size == 1) runCatchingCancellable { talk() }.getOrNull()?.let { t -> talk = idOf(all[0].id) to t; CameraTalks.register(idOf(all[0].id), t) }
            offered = true
        }
        // A door station that was only slow still has its bell.
        if (rings == null) rings = runCatchingCancellable { hasBell() }.getOrElse { if (it is CameraHttpException) false else null }
        return all.filter { it.id in seen }.map(::camera).onEach { offer(it.id) }
    }

    /** At home when it answers there, else from outside; asked again every time, as the phone moves about. */
    private suspend fun arrive() {
        if (away == null) { if (model == null) enter(home); return }
        var refused: LoginRefusedException? = null
        if (tcpAnswers(home.host, home.web)) {
            if (place === home && model != null) return
            // Another network may have something else at that address, which must not get the login.
            val ours = runCatchingCancellable { looksLike(home.host, home.web) }.getOrDefault(false)
            if (ours) runCatchingCancellable { enter(home) }.onSuccess { return }.onFailure { refused = it as? LoginRefusedException }
        }
        if (place !== away || model == null) runCatchingCancellable { enter(away) }.onFailure { throw refused ?: it }
    }

    /** Everything else keeps talking to the old place until the new one let us in. */
    private suspend fun enter(p: Place) {
        val at = "${p.host}:${p.web}"
        DigestHosts.addRecorder(at)
        if (known.add(at)) DigestHosts.forgetRefusal(at)
        if (away != null) DigestHosts.addOutside(at)
        val said = hello(p.host, p.web) ?: ""
        place = p
        if (away != null) DigestHosts.addOutside("$host:$rtsp")
        model = said
    }

    private fun idOf(c: Int) = config.deviceId("$c")

    private fun camera(c: RecorderChannel) = SmartDevice(
        id = idOf(c.id), name = c.name, nameAr = c.name, room = RoomId.OTHER, isOnline = c.hasPicture, ipAddress = host,
        streamUrl = withLogin(stream(c.id, c.id in small.value)), streamKind = CameraStreamKind.RTSP, snapshotUrl = withLogin(still(c)), model = model?.ifEmpty { null },
    )

    private fun offer(deviceId: String) {
        val c = deviceId.substringAfterLast(':').toInt()
        val bell = rings
        if (bell != null && deviceId !in alarms) alarms[deviceId] = line.of(c, bell).also { CameraAlarms.register(deviceId, it) }
        if (deviceId in extras) return
        fun quality() = ExtraControl.Choice("quality", "Picture quality", "جودة الصورة", listOf(0 to "HD", 1 to "SD"), if (c in small.value) 1 else 0)
        var own = emptyList<ExtraControl>()
        extras[deviceId] = ExtraCamera(
            listOf(quality()),
            // What this user may not see, or this model does not have, is left out.
            read = { own = runCatchingCancellable { settings(c) }.getOrElse { if (it is CameraHttpException) emptyList() else own }; listOf(quality()) + own },
        ) { key, v ->
            if (key != "quality") change(c, key, v) else {
                small.update { if (v == 1) it + c else it - c }
                _devices.update { l -> l.map { if (it.id == deviceId) it.copy(streamUrl = withLogin(stream(c, v == 1))) else it } }
            }
        }.also { CameraExtras.register(deviceId, it) }
        recorded[deviceId] = recordings(c).also { RecordedCameras.register(deviceId, it) }
    }

    override suspend fun stop() {
        super.stop()
        extras.forEach { (id, c) -> CameraExtras.unregister(id, c) }
        extras.clear()
        alarms.forEach { (id, a) -> CameraAlarms.unregister(id, a) }
        alarms.clear()
        recorded.forEach { (id, r) -> RecordedCameras.unregister(id, r) }
        recorded.clear()
        movable.forEach { (id, p) -> PtzCameras.unregister(id, p) }
        movable.clear()
        talk?.let { (id, t) -> CameraTalks.unregister(id, t) }
        talk = null
        offered = false
        known.clear()
    }

    override suspend fun send(device: SmartDevice, command: DeviceCommand): Result<Unit> = Result.failure(UnsupportedOperationException("Not supported"))

    override suspend fun ping(): Result<Long> = runCatchingCancellable {
        val t = currentTimeMillis()
        hello(place.host, place.web)
        currentTimeMillis() - t
    }

    protected companion object { val RESTART = ExtraControl.Action("reboot", "Restart recorder", "إعادة تشغيل المسجل") }
}

/** Dahua's HTTP API, also in the recorders of Amcrest, many of Lorex and other names. */
internal object Dahua {
    const val TYPE = "/cgi-bin/magicBox.cgi?action=getDeviceType"
    const val NAMES = "/cgi-bin/configManager.cgi?action=getConfig&name=ChannelTitle"
    const val ALARMS = "/cgi-bin/eventManager.cgi?action=attach&codes=%5BAll%5D&heartbeat=5"
    const val DISKS = "/cgi-bin/storageDevice.cgi?action=getDeviceAllInfo"
    const val MOTION = "/cgi-bin/configManager.cgi?action=getConfig&name=MotionDetect"
    const val NO_SIGNAL = "/cgi-bin/eventManager.cgi?action=getEventIndexes&code=VideoLoss"

    /** Counted from 0 there, from 1 in addresses. */
    fun names(text: String): Map<Int, String> = Regex("""ChannelTitle\[(\d+)]\.Name=(.*)""").findAll(text).associate { it.groupValues[1].toInt() + 1 to it.groupValues[2].trim() }
    fun withoutSignal(text: String): Set<Int> = Regex("""channels\[\d+]=(\d+)""").findAll(text).mapTo(mutableSetOf()) { it.groupValues[1].toInt() + 1 }

    fun recordings(text: String): List<RecordedPart> {
        val items = Regex("""items\[(\d+)]\.(\w+)(?:\[\d+])?=(.*)""").findAll(text).groupBy({ it.groupValues[1].toInt() }) { it.groupValues[2] to it.groupValues[3].trim() }
        return items.values.mapNotNull { f ->
            fun time(key: String) = f.firstOrNull { it.first == key }?.let { recorderTime(it.second) }
            RecordedPart(time("StartTime") ?: return@mapNotNull null, time("EndTime") ?: return@mapNotNull null, f.any { (k, v) -> k == "Events" || k == "Flags" && v != "Timing" && v != "Manual" })
        }
    }

    fun disks(text: String): List<RecorderDisk> = Regex("""info\[(\d+)]\.(\S+?)=(.*)""").findAll(text).groupBy({ it.groupValues[1] }) { it.groupValues[2] to it.groupValues[3].trim() }.values.map { f ->
        val bytes = f.filter { it.first.endsWith("TotalBytes") }.sumOf { it.second.toDoubleOrNull() ?: 0.0 }
        RecorderDisk((bytes / (1L shl 30)).toInt(), "Error".takeIf { f.any { (k, v) -> k.endsWith("IsError") && v == "true" || k == "State" && v == "Error" } })
    }

    /** Whether it looks like one without a login, by what it asks the login for. */
    suspend fun looksLike(host: String, port: Int): Boolean =
        rawHttp(CameraAddress("http://$host:$port", port), "GET", TYPE, listOf("Connection: close")) { _, h -> h.status == 401 && h.headers.any { it.first == "www-authenticate" && "realm=\"Login to " in it.second } }
}

class DahuaIntegration(config: IntegrationConfig, logger: DebugLogger, http: HttpClient) : RecorderIntegration(config, logger, http) {
    override suspend fun hello(host: String, port: Int): String? = get(Dahua.TYPE, host, port).let { if ("type=" in it) it.substringAfter("type=").trim() else throw CameraHttpException("Not a Dahua device") }

    override suspend fun looksLike(host: String, port: Int) = Dahua.looksLike(host, port)

    override suspend fun channels(): List<RecorderChannel> {
        val names = Dahua.names(get(Dahua.NAMES))
        // "No events" is an error there.
        val dark = orElse(emptySet()) { Dahua.withoutSignal(get(Dahua.NO_SIGNAL)) }
        return names.map { (c, name) -> RecorderChannel(c, name.ifEmpty { "Camera $c" }, c !in dark) }
    }

    override fun stream(c: Int, small: Boolean) = "rtsp://$host:$rtsp/cam/realmonitor?channel=$c&subtype=${if (small) 1 else 0}"
    override fun still(c: RecorderChannel) = "http://$address/cgi-bin/snapshot.cgi?channel=${c.id}"

    /** Door stations; the type is all they say about it. */
    override suspend fun hasBell() = get(Dahua.TYPE).substringAfter("type=").trim().uppercase().let { t -> listOf("VTO", "DHI-VTO", "AD1", "AD4", "DB").any { t.startsWith(it) } }

    override suspend fun listen(said: (Int, CameraAlarm) -> Unit) {
        val events = DahuaEvents()
        endlessText(http, withLogin("http://$address${Dahua.ALARMS}"), host, "\n") { l -> events.read(l)?.let { (c, a) -> said(c, a) } }
    }

    override fun recordings(c: Int) = object : CameraRecordings {
        override suspend fun of(day: LocalDate): List<RecordedPart> {
            val finder = "/cgi-bin/mediaFileFind.cgi?action="
            val id = get("${finder}factory.create").substringAfter("result=", "").trim().ifEmpty { throw CameraHttpException("Unexpected answer") }
            try {
                // "Nothing found" is an error there.
                val any = try { get("${finder}findFile&object=$id&condition.Channel=$c&condition.StartTime=$day%2000:00:00&condition.EndTime=$day%2023:59:59") } catch (e: HttpStatusException) { if (e.status == 400) "" else throw e }
                val all = mutableListOf<RecordedPart>()
                // Short pages are not the last ones; only an empty one is.
                if (any.trim() == "OK") for (page in 1..50) {
                    val some = Dahua.recordings(get("${finder}findNextFile&object=$id&count=100"))
                    if (some.isEmpty()) break
                    all += some
                }
                return all.on(day)
            } finally {
                withContext(NonCancellable) { for (end in listOf("close", "destroy")) runCatching { get("$finder$end&object=$id") } }
            }
        }

        override fun play(from: LocalDateTime, to: LocalDateTime) = withLogin("rtsp://$host:$rtsp/cam/playback?channel=$c&starttime=${from.packed("_", "_")}&endtime=${to.packed("_", "_")}")
        override suspend fun disks() = Dahua.disks(get(Dahua.DISKS))
    }

    override suspend fun settings(c: Int): List<ExtraControl> {
        val on = Regex("""MotionDetect\[${c - 1}]\.Enable=(\w+)""").find(get(Dahua.MOTION))?.groupValues?.get(1) ?: return listOf(RESTART)
        return listOf(ExtraControl.Toggle("motion", "Motion detection", "كشف الحركة", on == "true"), RESTART)
    }

    override suspend fun change(c: Int, key: String, value: Int) {
        val said = get(if (key == RESTART.key) "/cgi-bin/magicBox.cgi?action=reboot" else "/cgi-bin/configManager.cgi?action=setConfig&MotionDetect%5B${c - 1}%5D.Enable=${value == 1}")
        if ("OK" !in said) throw CameraHttpException("The recorder refused")
    }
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
