package com.camhub.app

import com.camhub.app.debug.DebugLogger
import com.camhub.app.debug.LogChannel
import com.camhub.app.debug.LogDirection
import com.camhub.app.integration.Integration
import com.camhub.app.discovery.FoundCamera
import com.camhub.app.discovery.FoundCameraKind
import com.camhub.app.discovery.filterFoundCameras
import com.camhub.app.integration.LanScanner
import com.camhub.app.integration.camera.AmbarellaIntegration
import com.camhub.app.integration.camera.CameraIntegration
import com.camhub.app.integration.camera.DahuaIntegration
import com.camhub.app.integration.camera.DoorBirdIntegration
import com.camhub.app.integration.camera.EseeIntegration
import com.camhub.app.integration.camera.ScopeIntegration
import com.camhub.app.integration.camera.SonyIntegration
import com.camhub.app.integration.camera.DvripIntegration
import com.camhub.app.integration.camera.Go2RtcIntegration
import com.camhub.app.integration.camera.GoProIntegration
import com.camhub.app.integration.camera.HikvisionIntegration
import com.camhub.app.integration.camera.HtcReIntegration
import com.camhub.app.integration.camera.HtcReLinks
import com.camhub.app.integration.camera.JieliIntegration
import com.camhub.app.integration.camera.PpppIntegration
import com.camhub.app.integration.camera.ReolinkIntegration
import com.camhub.app.integration.camera.RingIntegration
import com.camhub.app.integration.camera.RingSignIn
import com.camhub.app.integration.camera.ZiotIntegration
import com.camhub.app.integration.camera.pv.PvIntegration
import com.camhub.app.integration.camera.runCatchingCancellable
import com.camhub.app.integration.camera.v720.V720Integration
import com.camhub.app.model.CommandFailedException
import com.camhub.app.model.DEFAULT_ONVIF_PATH
import com.camhub.app.model.DeviceCommand
import com.camhub.app.model.DeviceOverride
import com.camhub.app.model.IntegrationConfig
import com.camhub.app.model.IntegrationHealth
import com.camhub.app.model.IntegrationKind
import com.camhub.app.model.IntegrationStatus
import com.camhub.app.model.LocalHubState
import com.camhub.app.model.PictureLook
import com.camhub.app.model.RoomId
import com.camhub.app.model.SmartDevice
import com.camhub.app.model.apply
import com.camhub.app.storage.PreferencesStorage
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlin.random.Random

/**
 * Runs the configured camera integrations and keeps them (plus the user's names / rooms) in [storage].
 * The camera part of HomeCore's `LocalHubRepository`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CameraHub(
    private val scope: CoroutineScope,
    private val logger: DebugLogger,
    private val storage: PreferencesStorage,
    private val http: HttpClient,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    private val state = MutableStateFlow(load())
    private val running = MutableStateFlow<Map<String, Integration>>(emptyMap())
    private val lifecycle = Mutex()
    private val adding = Mutex()
    private var hubScope: CoroutineScope? = null

    private val rawDevices: StateFlow<List<SmartDevice>> = running.flatMapLatest { m ->
        if (m.isEmpty()) flowOf(emptyList())
        else combine(m.values.map { it.devices }) { lists -> lists.flatMap { it } }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** Every camera of the running integrations, with the user's name / room applied. */
    val cameras: StateFlow<List<SmartDevice>> = combine(rawDevices, state) { list, st ->
        list.map { d ->
            val o = st.overrides[d.id] ?: return@map d
            d.copy(name = o.name ?: d.name, nameAr = o.name ?: d.nameAr, room = o.room ?: d.room, look = o.look)
        }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** Health of every configured integration (stopped ones included). */
    val integrations: StateFlow<List<IntegrationStatus>> = combine(
        state.map { it.integrations },
        running.flatMapLatest { m ->
            if (m.isEmpty()) flowOf(emptyMap())
            else combine(m.values.map { i -> combine(i.health, i.devices) { h, d -> i.config.id to (h to d.size) } }) { it.toMap() }
        },
    ) { configs, live ->
        configs.map { c -> live[c.id]?.let { (h, n) -> IntegrationStatus(c, h, n) } ?: IntegrationStatus(c, IntegrationHealth.Stopped, 0) }
    }.stateIn(scope, SharingStarted.Eagerly, state.value.integrations.map { IntegrationStatus(it, IntegrationHealth.Stopped, 0) })

    // ------------------------------------------------------------------ lifecycle

    suspend fun connect() = lifecycle.withLock {
        if (hubScope != null) return@withLock
        val hs = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext.job)).also { hubScope = it }
        state.value.integrations.filter { it.enabled }.forEach { startIntegration(it, hs) }
        log("Camera hub online · ${running.value.size} integrations")
    }

    suspend fun disconnect() = lifecycle.withLock {
        running.value.values.forEach { it.stop() }
        running.value = emptyMap()
        hubScope?.cancel(); hubScope = null
    }

    private fun create(c: IntegrationConfig): Integration = when (c.kind) {
        IntegrationKind.CAMERA -> CameraIntegration(c, logger, http)
        IntegrationKind.V720 -> V720Integration(c, logger)
        IntegrationKind.PV_NOVATEK -> PvIntegration(c, logger, http)
        IntegrationKind.ZIOT -> ZiotIntegration(c, logger)
        IntegrationKind.PPPP -> PpppIntegration(c, logger)
        IntegrationKind.JIELI -> JieliIntegration(c, logger)
        IntegrationKind.DVRIP -> DvripIntegration(c, logger)
        IntegrationKind.GOPRO -> GoProIntegration(c, logger, http)
        IntegrationKind.HTC_RE -> HtcReIntegration(c, logger)
        IntegrationKind.REOLINK -> ReolinkIntegration(c, logger)
        IntegrationKind.SCOPE -> ScopeIntegration(c, logger)
        IntegrationKind.AMBARELLA -> AmbarellaIntegration(c, logger)
        IntegrationKind.SONY -> SonyIntegration(c, logger, http)
        IntegrationKind.ESEE -> EseeIntegration(c, logger)
        IntegrationKind.DOORBIRD -> DoorBirdIntegration(c, logger, http)
        IntegrationKind.HIKVISION -> HikvisionIntegration(c, logger, http)
        IntegrationKind.DAHUA -> DahuaIntegration(c, logger, http)
        IntegrationKind.RING -> RingIntegration(c, logger, http, storage)
        IntegrationKind.GO2RTC -> Go2RtcIntegration(c, logger, http)
    }

    private fun startIntegration(c: IntegrationConfig, hs: CoroutineScope) {
        val i = create(c)
        running.update { it + (c.id to i) }
        i.start(hs)
    }

    private suspend fun stopIntegration(id: String) {
        running.value[id]?.stop()
        running.update { it - id }
    }

    // ------------------------------------------------------------------ integration management

    /** Adds [c], or replaces the integration with the same id (restarting it). A blank id is generated. */
    suspend fun addIntegration(c: IntegrationConfig): IntegrationConfig {
        val cfg = c.copy(id = c.id.ifBlank { newId(c.kind.name.lowercase()) })
        mutate { s -> s.copy(integrations = s.integrations.filterNot { it.id == cfg.id } + cfg) }
        lifecycle.withLock {
            stopIntegration(cfg.id)
            hubScope?.let { if (cfg.enabled) startIntegration(cfg, it) }
        }
        log("Integration ${cfg.kind.label} @ ${cfg.host} saved")
        return cfg
    }

    val configs: List<IntegrationConfig> get() = state.value.integrations

    /** Adds every camera of [found] whose address has none yet. */
    suspend fun addFound(found: List<FoundCamera>): List<IntegrationConfig> = adding.withLock {
        filterFoundCameras(found, configs, emptySet()).map { cam ->
            val t = LanScanner.parseTarget(cam.pairAddress.substringAfter("://"))
            val kind = cam.kind.integration
            addIntegration(IntegrationConfig("", kind, cam.label, t.host, port = t.port ?: if (cam.port == 80) 80 else kind.defaultPort, onvifPath = t.path ?: DEFAULT_ONVIF_PATH))
        }
    }

    /** The HTC RE is found from two places, and there is one. False = it was there already. */
    suspend fun addHtcRe(): Boolean = adding.withLock {
        val there = configs.firstOrNull { it.kind == IntegrationKind.HTC_RE && it.host == HtcReLinks.HOST }
        addIntegration(there?.copy(enabled = true) ?: IntegrationConfig("", IntegrationKind.HTC_RE, IntegrationKind.HTC_RE.label, HtcReLinks.HOST))
        there == null
    }

    /** [end]: where Ring's sign-in page ended. [id]: the account that has to sign in again, null = a new one. */
    suspend fun addRing(signIn: RingSignIn, end: String, id: String?): Result<Unit> = runCatchingCancellable {
        val token = signIn.finish(http, end)
        val old = configs.firstOrNull { it.id == id }
        val c = (old ?: IntegrationConfig("", IntegrationKind.RING, "Ring", IntegrationKind.RING.defaultHost)).copy(username = signIn.phone, enabled = true)
        storage.writeBlob(RingIntegration.tokenKey(c), token)
        addIntegration(c)
        if (old != null && old.username != c.username) storage.writeBlob(RingIntegration.tokenKey(old), "")
    }

    /** Cameras known by their ID that the router gave another address. */
    suspend fun followMoved(seen: List<FoundCamera>) = integrations.value.forEach { i ->
        val c = i.config
        val now = seen.filter { it.uid != null && it.uid == c.name && it.kind.integration == c.kind }
        if (i.health is IntegrationHealth.Failed && now.isNotEmpty() && now.none { it.host == c.host }) addIntegration(c.copy(host = now.first().host))
    }

    /**
     * Older versions took some routers and TVs for cameras. Removes what was added by itself (still named "Camera <address>",
     * no login), does not work, and is on this network ([answering]) without looking like a camera ([cameras]) any more.
     */
    suspend fun dropMistaken(answering: Set<String>, cameras: Set<String>) = integrations.value.filter { i ->
        val c = i.config
        c.addedByItself && i.health.let { it is IntegrationHealth.Failed && !it.wrongLogin } && c.host in answering && c.host !in cameras
    }.forEach { removeIntegration(it.config.id) }

    /** Versions before 1.9 took a recorder for one camera, which never worked without a login. Removes those; the search then adds the recorder. */
    suspend fun dropForRecorders(seen: List<FoundCamera>, dismissed: Set<String>) {
        val recorders = filterFoundCameras(seen, emptyList(), dismissed).filter { it.kind == FoundCameraKind.HIKVISION || it.kind == FoundCameraKind.DAHUA }.map { it.host }
        integrations.value.filter { i -> i.config.addedByItself && (i.health as? IntegrationHealth.Failed)?.wrongLogin == true && i.config.host in recorders && state.value.overrides.keys.none { it.startsWith("${i.config.id}:") } }
            .forEach { removeIntegration(it.config.id) }
    }

    /** Named by the search and never touched since. */
    private val IntegrationConfig.addedByItself get() =
        kind == IntegrationKind.CAMERA && name == "Camera $host" && username.isEmpty() && streamPath.isEmpty() && snapshotPath.isEmpty()

    suspend fun removeIntegration(id: String) {
        lifecycle.withLock { stopIntegration(id) }
        configs.firstOrNull { it.id == id && it.kind == IntegrationKind.RING }?.let { storage.writeBlob(RingIntegration.tokenKey(it), "") }
        mutate { s -> s.copy(integrations = s.integrations.filterNot { it.id == id }, overrides = s.overrides.filterKeys { !it.startsWith("$id:") }) }
    }

    fun retry(deviceId: String) { running.value.values.firstOrNull { deviceId.startsWith("${it.config.id}:") }?.retry() }

    suspend fun setIntegrationEnabled(id: String, enabled: Boolean) {
        val c = state.value.integrations.firstOrNull { it.id == id } ?: return
        addIntegration(c.copy(enabled = enabled))
    }

    // ------------------------------------------------------------------ cameras

    suspend fun sendCommand(command: DeviceCommand): Result<SmartDevice> = runCatchingCancellable {
        val device = cameras.value.firstOrNull { it.id == command.deviceId } ?: throw CommandFailedException("Unknown device ${command.deviceId}")
        if (!device.isOnline) throw CommandFailedException("${device.name} is offline")
        val integration = running.value[device.id.substringBefore(':')] ?: throw CommandFailedException("Integration for ${device.name} is stopped")
        integration.send(device, command).getOrElse { throw CommandFailedException("${device.name}: ${it.message}") }
        device.apply(command)
    }

    /**
     * Adds the camera at [address] (`camera://ip[:port][/path]`, `v720://…`, `pv_novatek://…`, as in
     * `FoundCamera.pairAddress`) and waits for it to answer. On a timeout the integration stays configured.
     */
    suspend fun pair(address: String, name: String, room: RoomId = RoomId.ALL): Result<SmartDevice> = runCatchingCancellable {
        val (kind, target) = LanScanner.parseAddress(address) ?: throw CommandFailedException("Unsupported device")
        // Cameras found by ONVIF WS-Discovery may live on a non-80 port / non-standard path: `camera://ip:port/path`.
        val t = LanScanner.parseTarget(target)
        val host = t.host
        val cfg = addIntegration(IntegrationConfig(
            id = "", kind = kind, name = name.substringAfter("· ").ifBlank { kind.label }, host = host,
            port = t.port ?: kind.defaultPort, onvifPath = t.path ?: DEFAULT_ONVIF_PATH,
        ))
        val first = withTimeoutOrNull(if (kind == IntegrationKind.CAMERA) 20_000 else 10_000) {
            rawDevices.first { list -> list.any { it.id.startsWith(cfg.id + ":") } }
        }?.filter { it.id.startsWith(cfg.id + ":") }
            ?: throw CommandFailedException("${kind.label} @ $host added, but no devices answered yet")
        if (room != RoomId.ALL) mutate { s -> s.copy(overrides = s.overrides + first.associate { it.id to (s.overrides[it.id] ?: DeviceOverride()).copy(room = room) }) }
        first.first().copy(room = room)
    }

    /** A null or blank [name] and a null [room] leave the current value. */
    suspend fun updateDevice(id: String, name: String?, room: RoomId?): Result<Unit> = runCatchingCancellable {
        mutate { s ->
            val cur = s.overrides[id] ?: DeviceOverride()
            s.copy(overrides = s.overrides + (id to cur.copy(name = name?.ifBlank { null } ?: cur.name, room = room ?: cur.room)))
        }
    }

    fun setLook(id: String, look: PictureLook) = mutate { s ->
        s.copy(overrides = s.overrides + (id to (s.overrides[id] ?: DeviceOverride()).copy(look = look)))
    }

    // ------------------------------------------------------------------ persistence

    private fun mutate(f: (LocalHubState) -> LocalHubState) {
        val next = state.updateAndGet(f)
        storage.writeBlob(KEY, json.encodeToString(LocalHubState.serializer(), next))
    }

    private fun load(): LocalHubState {
        val raw = storage.readBlob(KEY) ?: return LocalHubState()
        return runCatching { json.decodeFromString(LocalHubState.serializer(), raw) }.getOrElse {
            // The next save would overwrite every camera: keep the unreadable copy (never log it, it holds passwords).
            storage.writeBlob(KEY + "_bad", raw)
            logger.log(LogChannel.SYSTEM, LogDirection.ERROR, "Saved cameras could not be read; kept a copy")
            LocalHubState()
        }
    }

    private fun newId(prefix: String): String {
        val taken = state.value.integrations.map { it.id }.toSet()
        while (true) {
            val id = prefix + Random.nextLong(0, Long.MAX_VALUE).toString(36).take(8)
            if (id !in taken) return id
        }
    }

    private fun log(msg: String) = logger.log(LogChannel.SYSTEM, LogDirection.INFO, msg)

    companion object {
        const val KEY = "local_hub_state_json"
    }
}
