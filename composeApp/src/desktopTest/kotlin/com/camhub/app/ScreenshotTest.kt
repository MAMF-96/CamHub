package com.camhub.app

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.test.swipeUp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.camhub.app.di.AppContainer
import com.camhub.app.model.CameraProtocol
import com.camhub.app.model.IntegrationConfig
import com.camhub.app.model.IntegrationKind
import com.camhub.app.platform.NoOpSystemNotifier
import com.camhub.app.storage.SettingsPreferencesStorage
import com.camhub.app.ui.App
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.awt.Color
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test

/** Renders the whole app to PNGs, only when CAMHUB_SCREENSHOT_DIR is set. */
@OptIn(ExperimentalTestApi::class)
class ScreenshotTest {
    private val dir = System.getenv("CAMHUB_SCREENSHOT_DIR")?.let(::File)

    @Test fun phoneEnglish() = shots("phone_en", 412, 892, arabic = false)
    @Test fun phoneArabic() = shots("phone_ar", 412, 892, arabic = true)
    @Test fun desktopEnglish() = shots("desktop_en", 1280, 800, arabic = false)
    @Test fun desktopArabic() = shots("desktop_ar", 1280, 800, arabic = true)
    @Test fun phoneEnglishLight() = shots("phone_en_light", 412, 892, arabic = false, dark = false)
    @Test fun phoneArabicEmpty() = shots("phone_ar_empty", 412, 892, arabic = true, cameras = false)

    private fun shots(name: String, w: Int, h: Int, arabic: Boolean, dark: Boolean = true, cameras: Boolean = true) {
        val out = dir ?: return
        out.mkdirs()
        val pictures = mapOf("/a.jpg" to testJpeg("Front door", Color(70, 120, 150)), "/b.jpg" to testJpeg("Garden", Color(80, 140, 90)), "/c.jpg" to testJpeg("Garage", Color(150, 110, 70)))
        fun t(en: String, ar: String) = if (arabic) ar else en
        TempPrefs().use { prefs ->
            SnapshotServer(pictures).use { server ->
                val storage = SettingsPreferencesStorage(prefs.settings)
                storage.setLanguageCode(if (arabic) "ar" else "en"); storage.setDarkTheme(dark)
                val container = AppContainer(preferences = storage, systemNotifier = NoOpSystemNotifier)
                container.cameraDiscoveryStore.setAutoScan(false)
                val store = ViewModelStore()
                try {
                    if (cameras) runBlocking {
                        listOf(t("Front door", "الباب الأمامي") to "/a.jpg", t("Garden", "الحديقة") to "/b.jpg", t("Garage", "المرآب") to "/c.jpg").forEach { (n, path) ->
                            container.hub.addIntegration(IntegrationConfig("", IntegrationKind.CAMERA, n, "127.0.0.1", port = server.port, cameraProtocol = CameraProtocol.SNAPSHOT, snapshotPath = path))
                        }
                        // Nothing listens here: shows the failed state.
                        container.hub.addIntegration(IntegrationConfig("", IntegrationKind.V720, t("Pocket cam", "كاميرا الجيب"), "127.0.0.1", port = 9))
                        withTimeout(20_000) { container.hub.cameras.first { l -> l.count { it.isOnline } == 3 } }
                    }
                    runDesktopComposeUiTest(w, h) {
                        setContent {
                            val owner = remember { object : ViewModelStoreOwner { override val viewModelStore = store } }
                            // The window provides these in the real app.
                            val life = remember {
                                object : LifecycleOwner { override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED } }
                            }
                            CompositionLocalProvider(LocalViewModelStoreOwner provides owner, LocalLifecycleOwner provides life) { App(container) }
                        }
                        settle(1_500)
                        shot(out, "${name}_cameras")
                        onAllNodesWithText(t("Add camera", "إضافة كاميرا")).onFirst().performClick()
                        settle(); shot(out, "${name}_add_kinds")
                        onAllNodesWithText(t("V720 camera (AP)", IntegrationKind.V720.labelAr)).onLast().performClick()
                        settle(); shot(out, "${name}_add_v720")
                        onAllNodesWithText(t("Cancel", "إلغاء")).onLast().performClick()
                        settle()
                        onAllNodesWithText(t("Add camera", "إضافة كاميرا")).onFirst().performClick()
                        settle()
                        onAllNodesWithText(t(IntegrationKind.CAMERA.label, IntegrationKind.CAMERA.labelAr)).onLast().performClick()
                        settle(); shot(out, "${name}_add_ip")
                        onAllNodesWithText(t("Cancel", "إلغاء")).onLast().performClick()
                        settle()
                        if (cameras) {
                            onAllNodesWithText(t("Front door", "الباب الأمامي")).onFirst().performClick()
                            settle(1_500); shot(out, "${name}_camera")
                        }
                        onAllNodesWithText(t("Settings", "الإعدادات")).onFirst().performClick()
                        settle(); shot(out, "${name}_settings")
                        onAllNodes(hasScrollAction()).onFirst().performTouchInput { swipeUp() }
                        settle(); shot(out, "${name}_settings_end")
                    }
                } finally { store.clear(); container.appScope.cancel() }
            }
        }
    }

    /** Pictures arrive over real HTTP, so give them wall-clock time. */
    private fun ComposeUiTest.settle(ms: Long = 500) { waitForIdle(); Thread.sleep(ms); waitForIdle() }

    /** The topmost root is the dialog when one is open. */
    private fun ComposeUiTest.shot(out: File, name: String) {
        val roots = onAllNodes(isRoot())
        ImageIO.write(roots[roots.fetchSemanticsNodes().size - 1].captureToImage().toAwtImage(), "png", File(out, "$name.png"))
    }
}
