package com.camhub.app.integration.camera

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Pan / tilt / zoom of one camera. */
interface CameraPtz {
    val canZoom: Boolean get() = true
    /** Whether [presets] and the calls below it work. */
    val hasPresets: Boolean get() = false
    /** Keeps turning until [stop]. Speeds are -1..1; up is positive tilt. */
    suspend fun move(pan: Float, tilt: Float, zoom: Float)
    suspend fun stop()
    suspend fun presets(): List<OnvifPreset> = emptyList()
    suspend fun gotoPreset(token: String) {}
    /** Saves the current position; returns the new preset's token. */
    suspend fun savePreset(name: String): String? = null
    suspend fun removePreset(token: String) {}
}

/** Fair lock around move and stop: a stop can never overtake the move it ends. */
internal class PtzMotion {
    private val lock = Mutex()
    suspend fun move(ask: suspend () -> Unit) = lock.withLock { ask() }

    /** A camera left turning is the worst outcome: not cancellable, and retried before giving up. */
    suspend fun stop(ask: suspend () -> Unit): Unit = withContext(NonCancellable) {
        lock.withLock {
            var attempt = 1
            while (runCatchingCancellable { ask() }.onFailure { if (attempt == STOP_ATTEMPTS) throw it }.isFailure) {
                attempt++
                delay(STOP_RETRY_MS)
            }
        }
    }

    private companion object {
        const val STOP_ATTEMPTS = 3
        const val STOP_RETRY_MS = 200L
    }
}

/** Pan / tilt / zoom and saved positions of one ONVIF camera. */
class OnvifPtz(private val client: OnvifClient, private val url: String, private val profileToken: String) : CameraPtz {
    override val hasPresets get() = true
    private val motion = PtzMotion()

    private suspend fun call(body: String) = client.call(url, body)

    override suspend fun move(pan: Float, tilt: Float, zoom: Float) {
        if (pan == 0f && tilt == 0f && zoom == 0f) return stop()
        motion.move { call(Onvif.continuousMove(profileToken, pan, tilt, zoom)) }
    }

    override suspend fun stop() = motion.stop { call(Onvif.ptzStop(profileToken)) }

    override suspend fun presets(): List<OnvifPreset> = Onvif.parsePresets(call(Onvif.getPresets(profileToken)))
    override suspend fun gotoPreset(token: String) { call(Onvif.gotoPreset(profileToken, token)) }
    override suspend fun savePreset(name: String): String? = Onvif.parsePresetToken(call(Onvif.setPreset(profileToken, name)))
    override suspend fun removePreset(token: String) { call(Onvif.removePreset(profileToken, token)) }
}

/** Process-wide lookup from a camera device id to its PTZ control (like [com.camhub.app.integration.camera.v720.V720Streams]). */
object PtzCameras {
    private val cams = MutableStateFlow<Map<String, CameraPtz>>(emptyMap())
    fun get(deviceId: String): CameraPtz? = cams.value[deviceId]
    fun observe(deviceId: String): Flow<CameraPtz?> = cams.map { it[deviceId] }.distinctUntilChanged()
    internal fun register(deviceId: String, p: CameraPtz) = cams.update { it + (deviceId to p) }
    internal fun unregister(deviceId: String, p: CameraPtz) = cams.update { if (it[deviceId] === p) it - deviceId else it }
}
