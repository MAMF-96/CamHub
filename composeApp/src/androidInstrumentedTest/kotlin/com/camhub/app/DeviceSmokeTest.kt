package com.camhub.app

import android.Manifest
import android.content.Intent
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Configurator
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import java.io.File
import java.util.regex.Pattern
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Uses the installed app like a person: adds the simulated cameras, watches them, takes a photo, records, switches to
 * Arabic, relaunches. Needs an emulator and `tools/camera-sim/fake_cameras.py` on its host (10.0.2.2 from the emulator).
 */
class DeviceSmokeTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val context = instrumentation.targetContext
    private var shot = 0

    init {
        // Live video never lets the UI go idle.
        Configurator.getInstance().waitForIdleTimeout = 0
        // Asked when the first camera is found, over whatever the test is doing.
        if (Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun screenshot(name: String) {
        val dir = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir") ?: return
        device.takeScreenshot(File(dir, "%02d_%s.png".format(++shot, name)))
    }

    private fun find(sel: BySelector, what: String, timeoutMs: Long = 20_000): UiObject2 {
        val o = device.wait(Until.findObject(sel), timeoutMs)
        if (o == null) screenshot("missing")
        return assertNotNull(o, "not on screen: $what")
    }

    private fun text(s: String, timeoutMs: Long = 20_000) = find(By.text(s), s, timeoutMs)
    private fun startsWith(s: String, timeoutMs: Long = 20_000) = find(By.text(Pattern.compile(Pattern.quote(s) + ".*", Pattern.DOTALL)), s, timeoutMs)

    private fun launch() {
        context.startActivity(context.packageManager.getLaunchIntentForPackage(context.packageName)!!.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** Fields in the dialog, top to bottom: name, host, port, then what the camera kind needs. */
    private fun addCamera(kind: String, name: String, vararg more: Pair<Int, String>, check: () -> Unit = {}) {
        text("Add camera").click()
        text(kind).click()
        text("Save & connect")
        fun field(i: Int) = device.wait(Until.findObjects(By.clazz("android.widget.EditText")), 10_000)[i]
        field(0).text = name
        field(1).text = "10.0.2.2"
        more.forEach { (i, v) -> field(i).text = v }
        screenshot("add_$name")
        check()
        text("Save & connect").click()
        assertTrue(device.wait(Until.gone(By.text("Save & connect")), 10_000), "dialog closes")
    }

    private fun scrollTo(sel: BySelector, what: String): UiObject2 {
        repeat(8) {
            device.findObject(sel)?.let { return it }
            device.findObjects(By.scrollable(true)).maxByOrNull { it.visibleBounds.height() }?.scroll(Direction.DOWN, 0.6f)
        }
        return find(sel, what, 3_000)
    }

    private fun shell(cmd: String) = device.executeShellCommand(cmd)

    /** Pan/tilt; motion alert and time-lapse with the app off the screen. */
    private fun watchesInTheBackground() {
        text("Porch").click()
        scrollTo(By.text("Door"), "saved position").click()
        screenshot("pan_tilt")
        scrollTo(By.text("Motion alerts"), "Motion alerts").click()
        scrollTo(By.text("Time-lapse"), "Time-lapse").click()
        scrollTo(By.text("5 s"), "5 s").click()
        scrollTo(By.text("Save now"), "Save now")
        startsWith("Now: ")
        screenshot("watching")
        device.pressHome()
        assertTrue(shell("dumpsys activity services ${context.packageName}").let { "WatchService" in it && "isForeground=true" in it }, "service in the foreground")
        Thread.sleep(20_000)
        device.openNotification()
        startsWith("Motion: Porch")
        screenshot("motion_alert")
        device.pressBack()
        launch()
        text("Porch", 40_000).click()
        scrollTo(By.text("Save now"), "Save now").click()
        startsWith("Time-lapse saved")
        screenshot("timelapse_saved")
        scrollTo(By.text("Time-lapse"), "Time-lapse").click()
        // Up again: the list is at its end.
        repeat(3) { device.findObjects(By.scrollable(true)).maxByOrNull { it.visibleBounds.height() }?.scroll(Direction.UP, 0.4f) }
        scrollTo(By.text("Motion alerts"), "Motion alerts").click()
        Thread.sleep(3_000)
        assertTrue("WatchService" !in shell("dumpsys activity services ${context.packageName}"), "nothing left to watch: the service ends")
        find(By.desc("Back"), "Back").click()
    }

    @Test
    fun camerasOnARealAndroid() {
        launch()
        text("No cameras yet", 60_000)
        screenshot("first_launch")

        addCamera("IP camera", "Porch", 2 to "8084", 3 to "admin", 4 to "cam123")
        text("MJPEG", 40_000)
        screenshot("ip_online")
        text("Porch").click()
        text("Fullscreen")
        startsWith("Photo").click()
        startsWith("Photo saved")
        screenshot("ip_camera")
        text("Record").click()
        startsWith("Stop ")
        Thread.sleep(3_000)
        startsWith("Stop ").click()
        startsWith("Video saved")
        screenshot("ip_recorded")
        text("Night boost").click()
        text("Boost off")
        screenshot("night_boost")
        find(By.desc("Back"), "Back").click()
        watchesInTheBackground()

        addCamera("V720 camera (AP)", "Pocket") { text("Join camera Wi-Fi") }
        text("V720", 40_000)
        text("Pocket").click()
        text("Fullscreen")
        screenshot("v720_camera")
        scrollTo(By.text("Night IR"), "Night IR").click()
        Thread.sleep(1_500)
        screenshot("v720_controls")
        find(By.desc("Back"), "Back").click()

        addCamera("PV camera (LawMate)", "Cup", 2 to "8085")
        text("RTSP", 40_000)
        text("Cup").click()
        scrollTo(By.text("Record to SD"), "Record to SD")
        screenshot("pv_controls")
        find(By.desc("Back"), "Back").click()

        text("Media").click()
        Thread.sleep(2_000)
        screenshot("media")

        text("Settings").click()
        scrollTo(By.text("Date and time stamp"), "stamp setting")
        screenshot("recording_settings")
        scrollTo(By.text("العربية"), "Arabic").click()
        text("الكاميرات").click()
        screenshot("arabic")

        // Saved cameras and the language survive a new start of the activity.
        launch()
        text("الكاميرات", 40_000)
        text("Porch", 40_000)
        screenshot("relaunched")
    }
}
