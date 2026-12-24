package com.camhub.app

import com.camhub.app.debug.DebugLogger
import com.camhub.app.model.CameraAction
import com.camhub.app.model.CameraProtocol
import com.camhub.app.model.DeviceCommand
import com.camhub.app.model.IntegrationConfig
import com.camhub.app.model.IntegrationHealth
import com.camhub.app.model.IntegrationKind
import com.camhub.app.model.PictureLook
import com.camhub.app.model.RoomId
import com.camhub.app.storage.PreferencesStorage
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

private class HubPrefs : PreferencesStorage {
    val blobs = mutableMapOf<String, String>()
    override val languageCode: StateFlow<String> = MutableStateFlow("en")
    override val isDarkTheme: StateFlow<Boolean> = MutableStateFlow(true)
    override fun setLanguageCode(code: String) = Unit
    override fun setDarkTheme(dark: Boolean) = Unit
    override fun readBlob(key: String): String? = blobs[key]
    override fun writeBlob(key: String, value: String) { blobs[key] = value }
}

/** Snapshot camera behind a mock engine: answers every request with a minimal JPEG. */
private fun cameraHttp() = HttpClient(MockEngine) {
    engine {
        addHandler {
            respond(
                byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()),
                headers = io.ktor.http.headersOf(io.ktor.http.HttpHeaders.ContentType, "image/jpeg"),
            )
        }
    }
}

private fun snapshotCam(id: String = "") = IntegrationConfig(
    id, IntegrationKind.CAMERA, "Door", "10.0.0.2", username = "admin", password = "s3cret",
    snapshotPath = "/snap.jpg", cameraProtocol = CameraProtocol.SNAPSHOT,
)

/** Real dispatcher: the engine answers off the test scheduler, so virtual time would expire the hub's timeouts. */
private fun hubTest(block: suspend (CoroutineScope) -> Unit) = runTest {
    withContext(Dispatchers.Default) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try { block(scope) } finally { scope.cancel() }
    }
}

class CameraHubTest {
    private fun CoroutineScope.hub(prefs: HubPrefs, logger: DebugLogger = DebugLogger()) = CameraHub(this, logger, prefs, cameraHttp())

    @Test
    fun integrationsAndOverridesSurviveARestart() = hubTest { scope ->
        val prefs = HubPrefs()
        val logger = DebugLogger()
        val first = scope.hub(prefs, logger)
        val cfg = first.addIntegration(snapshotCam())
        assertTrue(cfg.id.startsWith("camera") && cfg.id.length > "camera".length, cfg.id)
        assertNotEquals(cfg.id, first.addIntegration(snapshotCam()).id)
        first.updateDevice("${cfg.id}:camera", "Porch", RoomId.KITCHEN).getOrThrow()
        first.updateDevice("${cfg.id}:camera", " ", null).getOrThrow() // blank / null keep the current values
        first.setLook("${cfg.id}:camera", PictureLook().turned().copy(mirror = true).turned())

        val second = scope.hub(prefs, logger)
        assertEquals(cfg, second.integrations.value.first().config)
        second.connect()
        val cam = second.cameras.first { list -> list.any { it.id == "${cfg.id}:camera" } }.first { it.id == "${cfg.id}:camera" }
        assertEquals("Porch", cam.name)
        assertEquals("Porch", cam.nameAr)
        assertEquals(RoomId.KITCHEN, cam.room)
        assertEquals(PictureLook(turn = 0, mirror = true), cam.look, "a quarter forward, and mirrored: forward again is back")
        second.disconnect()
        assertFalse(logger.entries.value.any { "s3cret" in it.summary || "s3cret" in it.payload.orEmpty() })
    }

    @Test
    fun addUpdateDisableAndRemove() = hubTest { scope ->
        val prefs = HubPrefs()
        val hub = scope.hub(prefs)
        hub.connect()
        val cfg = hub.addIntegration(snapshotCam())
        hub.integrations.first { it.singleOrNull()?.health == IntegrationHealth.Online }
        hub.cameras.first { it.size == 1 }

        hub.addIntegration(cfg.copy(name = "Garage"))
        assertEquals("Garage", hub.cameras.first { it.singleOrNull()?.name == "Garage" }.single().name)

        hub.setIntegrationEnabled(cfg.id, false)
        hub.integrations.first { it.singleOrNull()?.let { s -> !s.config.enabled && s.health == IntegrationHealth.Stopped } == true }
        hub.cameras.first { it.isEmpty() }
        hub.setIntegrationEnabled(cfg.id, true)
        hub.cameras.first { it.size == 1 }

        hub.updateDevice("${cfg.id}:camera", "Porch", null).getOrThrow()
        hub.removeIntegration(cfg.id)
        hub.integrations.first { it.isEmpty() }
        hub.cameras.first { it.isEmpty() }
        assertFalse(cfg.id in prefs.blobs.getValue(CameraHub.KEY), "config and overrides are gone")
        hub.disconnect()
    }

    @Test
    fun pairAddsTheCameraInTheChosenRoom() = hubTest { scope ->
        val hub = scope.hub(HubPrefs())
        hub.connect()
        // AUTO protocol against the mock: the snapshot answer is enough.
        val cam = hub.pair("camera://10.0.0.3", "Camera · Hall", RoomId.BEDROOM).getOrThrow()
        assertEquals("Hall", cam.name)
        assertEquals(RoomId.BEDROOM, cam.room)
        assertTrue(hub.pair("nonsense", "x").isFailure)
        hub.disconnect()
    }

    @Test
    fun commandsToUnknownOrOfflineCamerasFail() = hubTest { scope ->
        val hub = scope.hub(HubPrefs())
        val unknown = hub.sendCommand(DeviceCommand("nope:camera", CameraAction.IR_ON))
        assertEquals("Unknown device nope:camera", unknown.exceptionOrNull()?.message)

        // An IP camera has no actions: an online one still reports the failure.
        hub.connect()
        val cfg = hub.addIntegration(snapshotCam())
        hub.cameras.first { it.size == 1 }
        assertTrue(hub.sendCommand(DeviceCommand("${cfg.id}:camera", CameraAction.REBOOT)).isFailure)
        hub.disconnect()
        hub.cameras.first { it.isEmpty() }
        assertTrue(hub.sendCommand(DeviceCommand("${cfg.id}:camera", CameraAction.REBOOT)).isFailure)
    }

    @Test
    fun corruptBlobStartsEmpty() = hubTest { scope ->
        val prefs = HubPrefs().also { it.blobs[CameraHub.KEY] = "{not json" }
        val hub = scope.hub(prefs)
        hub.connect()
        assertTrue(hub.integrations.value.isEmpty())
        hub.addIntegration(snapshotCam("cam1"))
        assertEquals("{not json", prefs.blobs[CameraHub.KEY + "_bad"], "the unreadable copy is kept")
        assertEquals("cam1", scope.hub(prefs).integrations.value.single().config.id)
        hub.disconnect()
    }
}
