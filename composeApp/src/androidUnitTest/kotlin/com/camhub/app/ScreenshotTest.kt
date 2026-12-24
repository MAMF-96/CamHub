package com.camhub.app

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.swipeUp
import com.camhub.app.di.AppContainer
import com.camhub.app.model.CameraProtocol
import com.camhub.app.model.IntegrationConfig
import com.camhub.app.model.IntegrationKind
import com.camhub.app.platform.NoOpSystemNotifier
import com.camhub.app.ui.App
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.test.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog

/** Renders the whole app to PNGs, only when CAMHUB_SCREENSHOT_DIR is set. */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
class ScreenshotTest {
    private val dir = System.getenv("CAMHUB_SCREENSHOT_DIR")?.let(::File)

    @Test fun phoneEnglish() = shots("phone_en", 412, 892, arabic = false)
    @Test fun phoneArabic() = shots("phone_ar", 412, 892, arabic = true)
    @Test fun tabletEnglish() = shots("tablet_en", 1280, 800, arabic = false)
    @Test fun tabletArabic() = shots("tablet_ar", 1280, 800, arabic = true)
    @Test fun phoneEnglishLight() = shots("phone_en_light", 412, 892, arabic = false, dark = false)
    @Test fun phoneArabicEmpty() = shots("phone_ar_empty", 412, 892, arabic = true, cameras = false)

    private fun shots(name: String, w: Int, h: Int, arabic: Boolean, dark: Boolean = true, cameras: Boolean = true) {
        val out = dir ?: return
        out.mkdirs()
        RuntimeEnvironment.setQualifiers("w${w}dp-h${h}dp-mdpi")
        val pictures = mapOf("/a.jpg" to testJpeg("Front door", Color.rgb(70, 120, 150)), "/b.jpg" to testJpeg("Garden", Color.rgb(80, 140, 90)), "/c.jpg" to testJpeg("Garage", Color.rgb(150, 110, 70)))
        fun t(en: String, ar: String) = if (arabic) ar else en
        SnapshotServer(pictures).use { server ->
            val storage = testStorage()
            storage.setLanguageCode(if (arabic) "ar" else "en"); storage.setDarkTheme(dark)
            val container = AppContainer(preferences = storage, systemNotifier = NoOpSystemNotifier)
            container.cameraDiscoveryStore.setAutoScan(false)
            try {
                if (cameras) runBlocking {
                    listOf(t("Front door", "الباب الأمامي") to "/a.jpg", t("Garden", "الحديقة") to "/b.jpg", t("Garage", "المرآب") to "/c.jpg").forEach { (n, path) ->
                        container.hub.addIntegration(IntegrationConfig("", IntegrationKind.CAMERA, n, "127.0.0.1", port = server.port, cameraProtocol = CameraProtocol.SNAPSHOT, snapshotPath = path))
                    }
                    // Nothing listens here: shows the failed state.
                    container.hub.addIntegration(IntegrationConfig("", IntegrationKind.V720, t("Pocket cam", "كاميرا الجيب"), "127.0.0.1", port = 9))
                    withTimeout(20_000) { container.hub.cameras.first { l -> l.count { it.isOnline } == 3 } }
                }
                runComposeUiTest {
                    setContent { App(container) }
                    settle(1_500)
                    shot(out, "${name}_cameras")
                    if (cameras) {
                        onAllNodesWithText(t("Front door", "الباب الأمامي")).onFirst().performClick()
                        settle(1_500); shot(out, "${name}_camera")
                        onAllNodesWithText(t("Automatic", "تلقائي")).onFirst().performClick()
                        settle(); shot(out, "${name}_camera_option")
                        repeat(2) { onAllNodesWithText(t("Rotate", "تدوير")).onFirst().performClick() }
                        settle(); shot(out, "${name}_camera_turned")
                        onAllNodesWithContentDescription(t("Camera settings", "إعدادات الكاميرا")).onFirst().performClick()
                        settle(); shot(out, "${name}_camera_settings")
                        onAllNodesWithText(t("Turn off", "إيقاف الكاميرا")).onFirst().performClick()
                        settle(); shot(out, "${name}_turn_off")
                        onAllNodesWithText(t("Cancel", "إلغاء")).onLast().performClick()
                        settle()
                        onAllNodesWithContentDescription(if (w > 900) t("Close", "إغلاق") else t("Back", "رجوع")).onFirst().performClick()
                        settle()
                    }
                    onAllNodesWithText(t("Settings", "الإعدادات")).onFirst().performClick()
                    settle(); shot(out, "${name}_settings")
                    onAllNodes(hasScrollAction()).onFirst().performTouchInput { swipeUp() }
                    settle(); shot(out, "${name}_settings_end")
                    onAllNodesWithText(t("Add by hand", "إضافة يدوية")).onFirst().performScrollTo().performClick()
                    settle(); shot(out, "${name}_add_kinds")
                    onAllNodesWithText(t(IntegrationKind.DVRIP.label, IntegrationKind.DVRIP.labelAr)).onLast().performClick()
                    settle(); shot(out, "${name}_add_by_hand")
                }
            } finally { container.appScope.cancel() }
        }
    }

    /**
     * Pictures arrive over real HTTP, so give them wall-clock time. Dialogs are drawn meanwhile: Compose finishes measuring
     * them in the draw pass, Robolectric never draws windows, and waitForIdle would wait for that measuring forever.
     */
    private fun ComposeUiTest.settle(ms: Long = 500) {
        val end = System.currentTimeMillis() + ms
        waitUntil(timeoutMillis = ms + 5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            ShadowDialog.getLatestDialog()?.window?.decorView?.takeIf { it.width > 0 }?.drawToBitmap()
            System.currentTimeMillis() >= end
        }
        waitForIdle()
    }

    /** The topmost root is the dialog when one is open. */
    private fun ComposeUiTest.shot(out: File, name: String) {
        val roots = onAllNodes(isRoot())
        val picture = roots[roots.fetchSemanticsNodes().size - 1].picture()
        File(out, "$name.png").outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
