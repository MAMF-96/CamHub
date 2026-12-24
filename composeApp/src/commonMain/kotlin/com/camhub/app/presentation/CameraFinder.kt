package com.camhub.app.presentation

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CancellationException
import com.camhub.app.storage.PreferencesStorage
import com.camhub.app.platform.CameraHotspot
import com.camhub.app.platform.HotspotSearch
import com.camhub.app.platform.HotspotState
import com.camhub.app.platform.NearbyHotspot
import com.camhub.app.platform.factoryHotspotPassword
import com.camhub.app.platform.isCameraHotspot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/** The phone's Wi-Fi as far as [CameraFinder] needs it. */
interface CameraWifi {
    val mayLook: Boolean
    suspend fun nearby(ask: Boolean): HotspotSearch
    suspend fun join(ssid: String, password: String): Boolean
    fun leave()
}

private object PhoneWifi : CameraWifi {
    override val mayLook get() = CameraHotspot.mayLook
    override suspend fun nearby(ask: Boolean) = CameraHotspot.nearby(ask)
    override suspend fun join(ssid: String, password: String): Boolean {
        CameraHotspot.join(ssid, password, exact = true)
        try {
            return CameraHotspot.state.first { it != HotspotState.JOINING } == HotspotState.JOINED
        } catch (e: CancellationException) {
            // Or the phone would still change its Wi-Fi seconds after "Cancel".
            leave()
            throw e
        }
    }
    override fun leave() = CameraHotspot.leave()
}

/**
 * "Add camera" without a form: looks on the network the phone is on, then for the hotspots of cameras nearby, joins one and
 * looks again. Asks only what it cannot find out: which of several cameras, or the password of a hotspot. Main thread only.
 */
class CameraFinder(
    private val storage: PreferencesStorage,
    /** Searches the network and adds the cameras there; with true also ones the user removed earlier. */
    private val look: suspend (removedToo: Boolean) -> Outcome,
    private val wifi: CameraWifi = PhoneWifi,
) {
    /** [cameras]: ids of the added cameras that are on this network, [added] of them just now. */
    data class Outcome(val added: Int, val cameras: Set<String>)

    /** A hotspot joined before, and which cameras were there. */
    private data class Known(val password: String, val cameras: Set<String> = emptySet())

    enum class Problem { NOTHING_FOUND, NO_PERMISSION, WIFI_OR_LOCATION_OFF, UNSUPPORTED, NOT_JOINED, NO_ANSWER }

    sealed interface State {
        data object Idle : State
        data object Searching : State
        data class Choose(val hotspots: List<NearbyHotspot>) : State
        data class AskPassword(val hotspot: NearbyHotspot, val wrong: Boolean) : State
        data class Joining(val ssid: String) : State
        data class Failed(val problem: Problem) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()
    private var job: Job? = null

    private fun run(scope: CoroutineScope, block: suspend CoroutineScope.() -> State) {
        val before = job
        job = scope.launch { before?.cancelAndJoin(); _state.value = block() }
    }

    fun close() { job?.cancel(); job = null; _state.value = State.Idle }

    fun start(scope: CoroutineScope) = search(scope, wanted = null)

    /** For an added camera that does not answer: only that one counts. */
    fun reach(scope: CoroutineScope, cameraId: String) = search(scope, cameraId)

    private fun search(scope: CoroutineScope, wanted: String?) = run(scope) {
        _state.value = State.Searching
        val search = coroutineScope {
            // Without the permission yet: ask for it only when it is needed.
            val nearby = if (wifi.mayLook) async { wifi.nearby(ask = false) } else null
            if (look(wanted == null).let { if (wanted == null) it.added > 0 else wanted in it.cameras }) { nearby?.cancel(); null } else nearby?.await() ?: wifi.nearby(ask = true)
        }
        when (search) {
            null -> State.Idle
            HotspotSearch.NoPermission -> State.Failed(Problem.NO_PERMISSION)
            HotspotSearch.Off -> State.Failed(Problem.WIFI_OR_LOCATION_OFF)
            HotspotSearch.Unsupported -> State.Failed(Problem.UNSUPPORTED)
            is HotspotSearch.Found -> search.hotspots.filter { isCameraHotspot(it.ssid) }.let { near ->
                val its = remembered().filterValues { wanted in it.cameras }.keys
                val cameras = near.filter { it.ssid in its }.ifEmpty { near }
                when (cameras.size) {
                    0 -> State.Failed(Problem.NOTHING_FOUND)
                    1 -> connect(cameras.single(), null)
                    else -> State.Choose(cameras)
                }
            }
        }
    }

    /** [password]: what the user typed; null = use what is known. */
    fun join(scope: CoroutineScope, hotspot: NearbyHotspot, password: String?) = run(scope) { connect(hotspot, password) }

    /** Goes back to the hotspot of one of [cameras], if there is one near and nothing has to be asked. */
    fun rejoin(scope: CoroutineScope, cameras: Set<String>) {
        val known = remembered().filterValues { k -> k.cameras.any { it in cameras } }
        if (_state.value != State.Idle || known.isEmpty() || !wifi.mayLook) return
        run(scope) {
            (wifi.nearby(ask = false) as? HotspotSearch.Found)?.hotspots?.firstOrNull { it.ssid in known }?.let {
                if (wifi.join(it.ssid, known.getValue(it.ssid).password) && look(false).cameras.isEmpty()) wifi.leave()
            }
            State.Idle
        }
    }

    private suspend fun connect(hotspot: NearbyHotspot, typed: String?): State {
        val password = if (!hotspot.secured) "" else typed ?: remembered()[hotspot.ssid]?.password ?: factoryHotspotPassword(hotspot.ssid) ?: return State.AskPassword(hotspot, wrong = false)
        _state.value = State.Joining(hotspot.ssid)
        if (!wifi.join(hotspot.ssid, password)) return if (hotspot.secured) State.AskPassword(hotspot, wrong = true) else State.Failed(Problem.NOT_JOINED)
        remember(hotspot.ssid, Known(password, remembered()[hotspot.ssid]?.cameras.orEmpty()))
        _state.value = State.Searching
        // Some take a moment after the Wi-Fi is up.
        repeat(2) { i -> if (i > 0) delay(3_000); look(false).let { if (it.cameras.isNotEmpty()) { remember(hotspot.ssid, Known(password, it.cameras)); return State.Idle } } }
        // Nothing to stay for: back to the phone's own Wi-Fi.
        wifi.leave()
        return State.Failed(Problem.NO_ANSWER)
    }

    private fun remember(ssid: String, known: Known) =
        storage.writeBlob(KEY, Json.encodeToString(MAP, (remembered() + (ssid to known)).mapValues { (_, k) -> listOf(k.password) + k.cameras }))
    private fun remembered(): Map<String, Known> = storage.readBlob(KEY)?.let { runCatching { Json.decodeFromString(MAP, it) }.getOrNull() }.orEmpty()
        .filterValues { it.isNotEmpty() }.mapValues { (_, l) -> Known(l.first(), l.drop(1).toSet()) }

    private companion object {
        const val KEY = "camera_hotspots_json"
        /** Per hotspot its password, then the cameras there. */
        val MAP = MapSerializer(String.serializer(), ListSerializer(String.serializer()))
    }
}
