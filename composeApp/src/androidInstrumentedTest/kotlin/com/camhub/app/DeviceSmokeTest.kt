package com.camhub.app

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Configurator
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.StaleObjectException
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
        val end = SystemClock.uptimeMillis() + timeoutMs
        var o: UiObject2?
        do {
            o = device.wait(Until.findObject(sel), minOf(timeoutMs, 3_000))
            // The test's own copy of the screen can be out of date after everything changed at once (new language).
            if (o == null && Build.VERSION.SDK_INT >= 34) instrumentation.uiAutomation.clearCache()
        } while (o == null && SystemClock.uptimeMillis() < end)
        if (o == null) screenshot("missing")
        return assertNotNull(o, "not on screen: $what")
    }

    private fun text(s: String, timeoutMs: Long = 20_000) = find(By.text(s), s, timeoutMs)
    private fun startsWith(s: String, timeoutMs: Long = 20_000) = find(By.text(Pattern.compile(Pattern.quote(s) + ".*", Pattern.DOTALL)), s, timeoutMs)

    /** Live pictures and arriving cameras redraw the screen: what was found may be gone a moment later. */
    private fun tap(what: () -> UiObject2) {
        repeat(4) { try { return what().click() } catch (_: StaleObjectException) { Thread.sleep(300) } }
        what().click()
    }

    private fun scroll(d: Direction, part: Float) {
        try { device.findObjects(By.scrollable(true)).maxByOrNull { it.visibleBounds.height() }?.scroll(d, part) } catch (_: StaleObjectException) { }
    }

    private fun launch() {
        context.startActivity(context.packageManager.getLaunchIntentForPackage(context.packageName)!!.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** Fields in the dialog, top to bottom: name, host, port, then what the camera kind needs. */
    private fun addCamera(kind: String, name: String, vararg more: Pair<Int, String>, check: () -> Unit = {}) {
        tap { text("Add camera") }
        tap { text(kind) }
        text("Save & connect")
        fun field(i: Int) = device.wait(Until.findObjects(By.clazz("android.widget.EditText")), 10_000)[i]
        field(0).text = name
        field(1).text = "10.0.2.2"
        more.forEach { (i, v) -> field(i).text = v }
        screenshot("add_$name")
        check()
        tap { text("Save & connect") }
        assertTrue(device.wait(Until.gone(By.text("Save & connect")), 10_000), "dialog closes")
    }

    private fun scrollTo(sel: BySelector, what: String): UiObject2 {
        repeat(8) {
            device.findObject(sel)?.let { return it }
            scroll(Direction.DOWN, 0.6f)
        }
        return find(sel, what, 3_000)
    }

    private fun shell(cmd: String) = device.executeShellCommand(cmd)

    /** Pan/tilt; motion alert and time-lapse with the app off the screen. */
    private fun watchesInTheBackground() {
        tap { text("Porch") }
        tap { scrollTo(By.text("Door"), "saved position") }
        screenshot("pan_tilt")
        tap { scrollTo(By.text("Motion alerts"), "Motion alerts") }
        tap { scrollTo(By.text("Time-lapse"), "Time-lapse") }
        tap { scrollTo(By.text("5 s"), "5 s") }
        scrollTo(By.text("Save now"), "Save now")
        scrollTo(By.textStartsWith("Now: "), "Now:")
        screenshot("watching")
        device.pressHome()
        assertTrue(shell("dumpsys activity services ${context.packageName}").let { "WatchService" in it && "isForeground=true" in it }, "service in the foreground")
        Thread.sleep(20_000)
        device.openNotification()
        startsWith("Motion: Porch")
        screenshot("motion_alert")
        device.pressBack()
        launch()
        tap { text("Porch", 40_000) }
        tap { scrollTo(By.text("Save now"), "Save now") }
        startsWith("Time-lapse saved")
        screenshot("timelapse_saved")
        tap { scrollTo(By.text("Time-lapse"), "Time-lapse") }
        // Up again: the list is at its end.
        repeat(3) { scroll(Direction.UP, 0.4f) }
        tap { scrollTo(By.text("Motion alerts"), "Motion alerts") }
        Thread.sleep(3_000)
        assertTrue("WatchService" !in shell("dumpsys activity services ${context.packageName}"), "nothing left to watch: the service ends")
        tap { find(By.desc("Back"), "Back") }
    }

    @Test
    fun camerasOnARealAndroid() {
        launch()
        text("No cameras yet", 60_000)
        screenshot("first_launch")

        addCamera("IP camera", "Porch", 2 to "8084", 3 to "admin", 4 to "cam123")
        text("MJPEG", 40_000)
        screenshot("ip_online")
        tap { text("Porch") }
        text("Fullscreen")
        tap { startsWith("Photo") }
        startsWith("Photo saved")
        screenshot("ip_camera")
        tap { text("Record") }
        startsWith("Stop ")
        Thread.sleep(3_000)
        tap { startsWith("Stop ") }
        startsWith("Video saved")
        screenshot("ip_recorded")
        tap { text("Night boost") }
        text("Boost off")
        screenshot("night_boost")
        tap { find(By.desc("Back"), "Back") }
        watchesInTheBackground()

        addCamera("IP camera", "Phone", 2 to "8092")
        text("Phone", 40_000)
        text("2 online of 2", 40_000)
        tap { text("Phone") }
        tap { scrollTo(By.text("Torch"), "Torch") }
        Thread.sleep(1_500)
        screenshot("phone_controls")
        tap { find(By.desc("Back"), "Back") }

        addCamera("V720 camera (AP)", "Pocket") { text("Join camera Wi-Fi") }
        text("V720", 40_000)
        tap { text("Pocket") }
        text("Fullscreen")
        screenshot("v720_camera")
        tap { text("Night IR") }
        tap { text("Day (color)") }
        scrollTo(By.text("Rotate"), "Rotate")
        tap { text("Turn off") }
        text("Power off")
        screenshot("v720_turn_off")
        tap { text("Cancel") }
        scrollTo(By.text("Flip image"), "Flip image")
        Thread.sleep(1_500)
        screenshot("v720_controls")
        tap { find(By.desc("Back"), "Back") }

        addCamera("PV camera (LawMate)", "Cup", 2 to "8085")
        text("RTSP", 40_000)
        tap { text("Cup") }
        scrollTo(By.text("Record to SD"), "Record to SD")
        screenshot("pv_controls")
        tap { find(By.desc("Back"), "Back") }

        addCamera("Z-IoT camera (AP)", "Mini") { text("Join camera Wi-Fi") }
        tap { text("Mini", 40_000) }
        text("Fullscreen")
        tap { startsWith("Photo") }
        startsWith("Photo saved")
        screenshot("ziot_camera")
        tap { text("Listen") }
        repeat(2) { tap { text("Rotate") } }
        tap { text("Record") }
        startsWith("Stop ")
        Thread.sleep(3_000)
        tap { startsWith("Stop ") }
        startsWith("Video saved")
        screenshot("ziot_turned_with_sound")
        // Off in the app, and on again with the switch.
        tap { text("Turn off") }
        text("Stop in app")
        screenshot("turn_off")
        tap { text("Stop in app") }
        text("Add camera")
        tap { scrollTo(By.desc("Mini enabled").checked(false), "switch of the paused camera") }
        tap { text("Mini", 40_000) }
        text("Listen")
        tap { find(By.desc("Back"), "Back") }

        tap { text("Media") }
        Thread.sleep(2_000)
        screenshot("media")

        tap { text("Settings") }
        scrollTo(By.text("Date and time stamp"), "stamp setting")
        screenshot("recording_settings")
        tap { scrollTo(By.text("العربية"), "Arabic") }
        tap { text("الكاميرات") }
        screenshot("arabic")

        // Saved cameras and the language survive a new start of the activity.
        launch()
        text("الكاميرات", 40_000)
        text("Porch", 40_000)
        screenshot("relaunched")
    }
}
