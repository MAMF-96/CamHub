package com.camhub.app.integration

import com.camhub.app.integration.camera.LoginRefusedException
import com.camhub.app.integration.camera.OnvifFault
import com.camhub.app.debug.DebugLogger
import com.camhub.app.debug.LogChannel
import com.camhub.app.debug.LogDirection
import com.camhub.app.model.DeviceCommand
import com.camhub.app.model.IntegrationConfig
import com.camhub.app.model.IntegrationHealth
import com.camhub.app.model.SmartDevice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

/**
 * One device ecosystem spoken to directly by [com.camhub.app.CameraHub].
 * Device ids it publishes are prefixed with `"<config.id>:"` so the hub can route commands back.
 */
interface Integration {
    val config: IntegrationConfig
    val devices: StateFlow<List<SmartDevice>>
    val health: StateFlow<IntegrationHealth>
    fun start(scope: CoroutineScope)
    suspend fun stop()
    suspend fun send(device: SmartDevice, command: DeviceCommand): Result<Unit>
    suspend fun ping(): Result<Long>
    /** The user does not want to wait for the next attempt. */
    fun retry() {}
}

fun IntegrationConfig.deviceId(local: String) = "$id:$local"

/** Shared loop for HTTP devices that are polled (IP cameras): backoff, health, quick re-poll after a command. */
private const val LOGIN_REFUSED = 1_000

abstract class PollingIntegration(
    final override val config: IntegrationConfig,
    protected val logger: DebugLogger,
    private val intervalMs: Long = 5_000,
) : Integration {
    protected val _devices = MutableStateFlow<List<SmartDevice>>(emptyList())
    override val devices: StateFlow<List<SmartDevice>> = _devices.asStateFlow()
    protected val _health = MutableStateFlow<IntegrationHealth>(IntegrationHealth.Stopped)
    override val health: StateFlow<IntegrationHealth> = _health.asStateFlow()
    private var job: Job? = null
    private val wake = MutableStateFlow(0)

    protected abstract suspend fun poll(): List<SmartDevice>

    override fun start(scope: CoroutineScope) {
        job?.cancel()
        _health.value = IntegrationHealth.Connecting
        job = scope.launch {
            var failures = 0
            while (isActive) {
                runCatching { poll() }
                    // Stopped meanwhile (a timeout inside is only a failure).
                    .also { ensureActive() }
                    .onSuccess { list ->
                        if (_health.value !is IntegrationHealth.Online) log("${config.name} online · ${list.size} devices")
                        failures = 0; _devices.value = list; _health.value = IntegrationHealth.Online
                    }
                    .onFailure { e ->
                        failures++
                        val login = e is LoginRefusedException || (e as? OnvifFault)?.notAuthorized == true
                        _health.value = IntegrationHealth.Failed(e.message ?: e::class.simpleName ?: "error", login)
                        // Cameras lock the account after a few wrong logins: only seldom until the user enters another password.
                        if (login) failures = LOGIN_REFUSED
                        _devices.value = _devices.value.map { it.copy(isOnline = false) }
                    }
                val wait = if (failures == 0) intervalMs else if (failures >= LOGIN_REFUSED) 600_000 else (intervalMs * (1 shl failures.coerceAtMost(4))).coerceAtMost(60_000)
                val seen = wake.value
                var waited = 0L
                while (waited < wait && wake.value == seen) { delay(100); waited += 100 }
            }
        }
    }

    /** Re-poll right away (after a command) instead of waiting for the next tick. */
    protected fun pollSoon() { wake.value++ }

    override fun retry() {
        if (_health.value is IntegrationHealth.Failed) _health.value = IntegrationHealth.Connecting
        pollSoon()
    }

    override suspend fun stop() { job?.cancelAndJoin(); job = null; _health.value = IntegrationHealth.Stopped }

    protected fun log(msg: String, payload: String? = null) =
        logger.log(LogChannel.HTTP, LogDirection.INFO, msg, payload)
}

// ---- tiny JSON navigation helpers shared by the parsers ----

fun JsonElement?.prim(key: String): JsonPrimitive? = ((this as? JsonObject)?.get(key) as? JsonPrimitive)?.takeIf { it !is JsonNull }
fun JsonElement?.str(key: String): String? = prim(key)?.content
fun JsonElement?.int(key: String): Int? = prim(key)?.let { it.intOrNull ?: it.doubleOrNull?.toInt() }
