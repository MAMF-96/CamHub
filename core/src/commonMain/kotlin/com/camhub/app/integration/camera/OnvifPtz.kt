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

/** Pan / tilt / zoom and saved positions of one ONVIF camera. */
class OnvifPtz(private val client: OnvifClient, private val url: String, private val profileToken: String) {
    // Fair lock around move and stop: a stop can never overtake the move it ends.
    private val motion = Mutex()

    private suspend fun call(body: String) = client.call(url, body)

    /** Keeps turning until [stop]. Speeds are -1..1. */
    suspend fun move(pan: Float, tilt: Float, zoom: Float) {
        if (pan == 0f && tilt == 0f && zoom == 0f) return stop()
        motion.withLock { call(Onvif.continuousMove(profileToken, pan, tilt, zoom)) }
    }

    /** A camera left turning is the worst outcome: not cancellable, and retried before giving up. */
    suspend fun stop(): Unit = withContext(NonCancellable) {
        motion.withLock {
            var attempt = 1
            while (runCatchingCancellable { call(Onvif.ptzStop(profileToken)) }.onFailure { if (attempt == STOP_ATTEMPTS) throw it }.isFailure) {
                attempt++
                delay(STOP_RETRY_MS)
            }
        }
    }

    suspend fun presets(): List<OnvifPreset> = Onvif.parsePresets(call(Onvif.getPresets(profileToken)))
    suspend fun gotoPreset(token: String) { call(Onvif.gotoPreset(profileToken, token)) }
    /** Saves the current position; returns the new preset's token. */
    suspend fun savePreset(name: String): String? = Onvif.parsePresetToken(call(Onvif.setPreset(profileToken, name)))
    suspend fun removePreset(token: String) { call(Onvif.removePreset(profileToken, token)) }

    private companion object {
        const val STOP_ATTEMPTS = 3
        const val STOP_RETRY_MS = 200L
    }
}

/** Process-wide lookup from a CAMERA device id to its PTZ control (like [com.camhub.app.integration.camera.v720.V720Streams]). */
object PtzCameras {
    private val cams = MutableStateFlow<Map<String, OnvifPtz>>(emptyMap())
    fun get(deviceId: String): OnvifPtz? = cams.value[deviceId]
    fun observe(deviceId: String): Flow<OnvifPtz?> = cams.map { it[deviceId] }.distinctUntilChanged()
    internal fun register(deviceId: String, p: OnvifPtz) = cams.update { it + (deviceId to p) }
    internal fun unregister(deviceId: String, p: OnvifPtz) = cams.update { if (it[deviceId] === p) it - deviceId else it }
}
