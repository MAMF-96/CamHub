package com.camhub.app

import com.camhub.app.di.AppContainer
import com.camhub.app.discovery.FoundCamera
import com.camhub.app.discovery.FoundCameraKind
import com.camhub.app.discovery.filterFoundCameras
import com.camhub.app.model.CameraProtocol
import com.camhub.app.model.IntegrationConfig
import com.camhub.app.model.IntegrationKind
import com.camhub.app.presentation.AppTab
import com.camhub.app.presentation.CamHubViewModel
import com.camhub.app.platform.NoOpSystemNotifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class CamHubViewModelTest {
    private val camera = SnapshotServer(mapOf("/snap.jpg" to testJpeg("cam", android.graphics.Color.BLUE)))
    private lateinit var container: AppContainer
    private lateinit var vm: CamHubViewModel

    private fun container() = AppContainer(preferences = testStorage(), systemNotifier = NoOpSystemNotifier)
    private fun config(name: String) =
        IntegrationConfig("", IntegrationKind.CAMERA, name, "127.0.0.1", port = camera.port, cameraProtocol = CameraProtocol.SNAPSHOT, snapshotPath = "/snap.jpg")

    @BeforeTest fun setUp() { Dispatchers.setMain(Dispatchers.Unconfined); container = container(); vm = CamHubViewModel(container) }
    @AfterTest fun tearDown() { container.appScope.cancel(); camera.close(); Dispatchers.resetMain() }

    @Test fun removingTheOpenCameraClosesIt() = runBlocking<Unit> {
        vm.addIntegration(config("Porch"))
        vm.addIntegration(config("Yard"))
        val cams = withTimeout(15_000) { vm.cameras.first { l -> l.count { it.isOnline } == 2 } }
        val porch = cams.first { it.name == "Porch" }

        vm.selectDevice(porch.id)
        assertEquals(porch.id, withTimeout(5_000) { vm.selectedDevice.first { it != null } }?.id)
        vm.updateDevice(porch.id, "Front door", null)
        assertEquals("Front door", withTimeout(5_000) { vm.selectedDevice.first { it?.name == "Front door" } }?.name, "open camera follows live updates")

        // Removing another camera leaves it open; removing its own integration closes it.
        fun idOf(name: String) = vm.integrations.value.first { it.config.name == name }.config.id
        vm.removeIntegration(idOf("Yard"))
        withTimeout(5_000) { vm.cameras.first { it.size == 1 } }
        assertEquals(porch.id, vm.selectedDevice.value?.id)
        vm.removeIntegration(idOf("Porch"))
        withTimeout(5_000) { vm.cameras.first { it.isEmpty() } }
        assertNull(withTimeout(5_000) { vm.selectedDevice.first { it == null } })
    }

    @Test fun switchingTabsClosesTheCamera() = runBlocking<Unit> {
        vm.addIntegration(config("Porch"))
        val cam = withTimeout(15_000) { vm.cameras.first { it.isNotEmpty() } }.first()
        vm.selectDevice(cam.id)
        withTimeout(5_000) { vm.selectedDevice.first { it != null } }
        vm.selectTab(AppTab.SETTINGS)
        withTimeout(5_000) { vm.selectedDevice.first { it == null } }
    }

    @Test fun settingsAndCamerasSurviveARestart() = runBlocking<Unit> {
        vm.setLanguage("ar"); vm.setDarkTheme(false); vm.setCameraColumns(4)
        vm.addIntegration(config("Porch"))
        withTimeout(5_000) { vm.integrations.first { it.isNotEmpty() } }
        val second = container()
        try {
            val again = CamHubViewModel(second)
            assertEquals("ar", again.languageCode.value)
            assertFalse(again.isDarkTheme.value)
            assertEquals(4, again.cameraColumns.value)
            assertEquals(listOf("Porch"), withTimeout(5_000) { again.integrations.first { it.isNotEmpty() } }.map { it.config.name })
        } finally { second.appScope.cancel() }
    }

    @Test fun foundCamerasAreAddedOnceAndStayAwayWhenRemoved() = runBlocking<Unit> {
        val found = listOf(FoundCamera.of(FoundCameraKind.MJPEG, "127.0.0.1", 9, "Yard"))
        assertEquals(listOf("Yard"), container.hub.addFound(found).map { it.name })
        assertEquals(emptyList(), container.hub.addFound(found))
        vm.removeIntegration(container.hub.configs.single().id)
        withTimeout(5_000) { vm.integrations.first { it.isEmpty() } }
        assertEquals(emptyList(), filterFoundCameras(found, container.hub.configs, container.cameraDiscoveryStore.settings.value.dismissed))
    }
}
