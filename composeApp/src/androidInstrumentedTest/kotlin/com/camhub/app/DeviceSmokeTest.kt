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
import com.camhub.app.model.IntegrationKind
import java.io.File
import java.util.regex.Pattern
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Uses the installed app like a person: sees a camera connect by itself, adds the other simulated ones by hand, watches
 * them, takes photos, records, switches to Arabic, relaunches. Needs an emulator and `tools/camera-sim/fake_cameras.py` on its host (10.0.2.2 from the emulator).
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

    /** The test film has coloured bars: a decoder that got the size wrong shows one colour. */
    private fun colourful() {
        val shot = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()!!
        // The middle of the picture, which is as wide as the screen and 16:9.
        val y = desc("Back").visibleBounds.bottom + shot.width * 9 / 32
        val row = (0 until shot.width step 10).map { shot.getPixel(it, y) }
        assertTrue(row.distinctBy { (it shr 6) and 0x030303 }.size >= 5, "the picture has its colours")
    }

    /** The test's own copy of the screen can be out of date: it misses new things and still finds old ones. */
    private fun lookAgain() { if (Build.VERSION.SDK_INT >= 34) instrumentation.uiAutomation.clearCache() }

    private fun find(sel: BySelector, what: String, timeoutMs: Long = 20_000): UiObject2 {
        val end = SystemClock.uptimeMillis() + timeoutMs
        var o: UiObject2?
        do {
            lookAgain()
            o = device.wait(Until.findObject(sel), minOf(timeoutMs, 3_000))
        } while (o == null && SystemClock.uptimeMillis() < end)
        if (o == null) screenshot("missing")
        return assertNotNull(o, "not on screen: $what")
    }

    private fun text(s: String, timeoutMs: Long = 20_000) = find(By.text(s), s, timeoutMs)
    private fun startsWith(s: String, timeoutMs: Long = 20_000) = find(By.text(Pattern.compile(Pattern.quote(s) + ".*", Pattern.DOTALL)), s, timeoutMs)

    /** Live pictures and arriving cameras redraw the screen: what was found may be gone a moment later. */
    private fun steady(act: () -> Unit) {
        repeat(9) { try { return act() } catch (_: StaleObjectException) { Thread.sleep(300) } }
        act()
    }
    private fun tap(what: () -> UiObject2) = steady { what().click() }

    private fun scroll(d: Direction, part: Float) {
        try { device.findObjects(By.scrollable(true)).maxByOrNull { it.visibleBounds.height() }?.scroll(d, part) } catch (_: StaleObjectException) { }
    }

    private fun launch() {
        context.startActivity(context.packageManager.getLaunchIntentForPackage(context.packageName)!!.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** Fields in the dialog, top to bottom: name, host, port, then what the camera kind needs. */
    private fun addCamera(kind: String, name: String, vararg more: Pair<Int, String>, check: () -> Unit = {}) {
        tab("Settings")
        tap { scrollTo(By.text("Add by hand"), "Add by hand") }
        tap { scrollTo(By.text(kind), kind) }
        text("Save & connect")
        fun fill(i: Int, v: String) = steady { device.wait(Until.findObjects(By.clazz("android.widget.EditText")), 10_000)[i].text = v }
        fill(0, name)
        fill(1, "10.0.2.2")
        more.forEach { (i, v) -> fill(i, v) }
        screenshot("add_$name")
        check()
        tap { text("Save & connect") }
        assertTrue(device.wait(Until.gone(By.text("Save & connect")), 10_000), "dialog closes")
        tab("Cameras")
    }

    /** The bar at the bottom: the name can be a heading too. */
    private fun tab(name: String) = tap { text(name); device.findObjects(By.text(name)).maxBy { it.visibleBounds.bottom } }

    /** Only the app's own: the phone's navigation bar has a "Back" too. */
    private fun desc(s: String, timeoutMs: Long = 20_000) = find(By.desc(s).pkg(context.packageName), s, timeoutMs)

    /** Something in the list below the picture; a title folds its group out. */
    private fun option(name: String) {
        desc("Photo")
        tap { scrollTo(By.text(name), name) }
    }

    private fun back() = tap { desc("Back") }

    /** Only works with a real picture on the screen: "no picture yet" fails the photo. */
    private fun photo(name: String) {
        val end = SystemClock.uptimeMillis() + 40_000
        do { tap { desc("Photo") } } while (device.wait(Until.hasObject(By.textStartsWith("Photo saved")), 2_000) != true && SystemClock.uptimeMillis() < end)
        startsWith("Photo saved", 2_000)
        screenshot(name)
    }

    private fun record(name: String) {
        tap { desc("Record") }
        desc("Stop recording")
        Thread.sleep(3_000)
        tap { desc("Stop recording") }
        startsWith("Video saved")
        screenshot(name)
    }

    /** Nothing entered, nothing asked: the first start finds a simulated camera and connects; "Add camera" brings it back. */
    private fun connectsByItself() {
        text("1 online of 1", 120_000)
        screenshot("connected_by_itself")
        remove()
        tap { text("Add camera") }
        startsWith("Searching")
        text("1 online of 1", 120_000)
        screenshot("add_camera")
        // Shown while the search still runs; removed now, the search would end with nothing and go on to hotspots.
        text("Add camera", 60_000)
        remove()
    }

    private fun remove() {
        tab("Settings")
        tap { scrollTo(By.descStartsWith("Remove "), "Remove") }
        tap { text("Remove") }
        tab("Cameras")
        text("No cameras yet")
    }

    private fun scrollTo(sel: BySelector, what: String): UiObject2 {
        // Pages keep their place: it can be above too.
        for (d in listOf(Direction.DOWN, Direction.UP)) repeat(8) {
            lookAgain()
            device.findObject(sel)?.let { return it }
            scroll(d, 0.6f)
        }
        return find(sel, what, 3_000)
    }

    private fun shell(cmd: String) = device.executeShellCommand(cmd)

    /** Pan/tilt; motion alert and time-lapse with the app off the screen. */
    private fun watchesInTheBackground() {
        tap { text("Porch") }
        option("Move")
        tap { scrollTo(By.text("Door"), "saved position") }
        screenshot("pan_tilt")
        option("Automatic")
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
        option("Automatic")
        tap { scrollTo(By.text("Save now"), "Save now") }
        startsWith("Time-lapse saved")
        screenshot("timelapse_saved")
        tap { scrollTo(By.text("Time-lapse"), "Time-lapse") }
        // Up again: the list is at its end.
        repeat(3) { scroll(Direction.UP, 0.4f) }
        tap { scrollTo(By.text("Motion alerts"), "Motion alerts") }
        Thread.sleep(3_000)
        assertTrue("WatchService" !in shell("dumpsys activity services ${context.packageName}"), "nothing left to watch: the service ends")
        back()
    }

    @Test
    fun camerasOnARealAndroid() {
        launch()
        text("Add camera", 60_000)
        screenshot("first_launch")
        connectsByItself()

        addCamera("IP camera or other recorder", "Porch", 2 to "8084", 3 to "admin", 4 to "cam123")
        text("MJPEG", 40_000)
        screenshot("ip_online")
        tap { text("Porch") }
        photo("ip_camera")
        record("ip_recorded")
        option("Night boost")
        screenshot("night_boost")
        tap { desc("Fullscreen") }
        desc("Exit fullscreen")
        screenshot("fullscreen")
        back()
        desc("Fullscreen")
        back()
        watchesInTheBackground()

        addCamera("IP camera or other recorder", "Phone", 2 to "8092")
        text("2 online of 2", 40_000)
        tap { text("Phone") }
        option("Torch")
        Thread.sleep(1_500)
        screenshot("phone_controls")
        back()

        addCamera("V720 camera (AP)", "Pocket") { text("Join camera Wi-Fi") }
        text("V720", 40_000)
        tap { text("Pocket") }
        desc("Camera battery 88%")
        screenshot("v720_camera")
        option("Night")
        tap { scrollTo(By.text("Night IR"), "Night IR") }
        tap { scrollTo(By.text("Day (color)"), "Day (color)") }
        screenshot("v720_night")
        option("Image")
        scrollTo(By.text("Flip image"), "Flip image")
        screenshot("v720_image")
        tap { desc("Camera settings") }
        tap { scrollTo(By.text("Turn off"), "Turn off") }
        text("Stop in app")
        screenshot("v720_turn_off")
        tap { text("Cancel") }
        back()

        addCamera("PV camera (LawMate)", "Cup", 2 to "8085")
        text("RTSP", 40_000)
        tap { text("Cup") }
        option("Camera")
        screenshot("pv_controls")
        back()

        addCamera("Z-IoT camera (AP)", "Mini") { text("Join camera Wi-Fi") }
        tap { scrollTo(By.text("Mini"), "Mini") }
        photo("ziot_camera")
        tap { desc("Listen") }
        repeat(2) { option("Rotate") }
        record("ziot_turned_with_sound")
        // Off in the app, and on again with the switch.
        tap { desc("Camera settings") }
        tap { scrollTo(By.text("Turn off"), "Turn off") }
        text("Stop in app")
        screenshot("turn_off")
        tap { text("Stop in app") }
        text("Add camera")
        tap { scrollTo(By.desc("Mini enabled").checked(false), "switch of the paused camera") }
        repeat(2) { scroll(Direction.UP, 0.8f) }
        tap { scrollTo(By.text("Mini"), "Mini") }
        desc("Photo")
        back()

        h264Cameras()

        tap { text("Media") }
        Thread.sleep(2_000)
        screenshot("media")

        tab("Settings")
        scrollTo(By.text("Date and time stamp"), "stamp setting")
        screenshot("recording_settings")
        tap { scrollTo(By.text("العربية"), "Arabic") }
        tab("الكاميرات")
        screenshot("arabic")

        // Saved cameras and the language survive a new start of the activity.
        launch()
        text("الكاميرات", 40_000)
        text("Porch", 40_000)
        screenshot("relaunched")
    }

    /** Their video goes through Android's own decoder, which only a real system has. */
    private fun h264Cameras() {
        // Without the password it asks for just that.
        addCamera(IntegrationKind.DVRIP.label, "Shop")
        repeat(3) { scroll(Direction.UP, 0.8f) }
        tap { scrollTo(By.text("Enter password"), "Enter password") }
        text("Connect")
        steady { device.wait(Until.findObjects(By.clazz("android.widget.EditText")), 10_000).last().text = "cam123" }
        screenshot("password_only")
        tap { text("Connect") }
        device.wait(Until.gone(By.text("Connect")), 10_000)
        openLast("Shop")
        photo("xmeye")
        back()
        addCamera(IntegrationKind.REOLINK.label, "Gate", 3 to "admin", 4 to "cam123")
        openLast("Gate")
        photo("reolink")
        back()
        addCamera(IntegrationKind.GOPRO.label, "Helmet", 2 to "8093")
        openLast("Helmet")
        desc("Camera battery 81%")
        photo("gopro")
        colourful()
        record("gopro_recorded")
        back()
        // Over the network: an emulator has no Bluetooth to find one with.
        addCamera(IntegrationKind.HTC_RE.label, "Tube", 2 to "9100")
        openLast("Tube")
        desc("Camera battery 79%")
        photo("htc_re")
        back()
        addCamera(IntegrationKind.ESEE.label, "Yard", 2 to "8097")
        openLast("Yard")
        photo("esee")
        back()
        // The one ear scope with video instead of single pictures; the types are chips.
        addCamera(IntegrationKind.SCOPE.label, "Ear", 2 to "1000") { text("WIFI TOOL") }
        openLast("Ear")
        photo("scope")
        back()
        recorder()
    }

    /** The phone's own player shows this one: photos and videos come out of it, live and from a recording. */
    private fun recorder() {
        addCamera(IntegrationKind.HIKVISION.label, "Home", 2 to "8100", 3 to "admin", 4 to "cam123")
        openLast("Gate & yard")
        photo("recorder")
        colourful()
        record("recorder_recorded")
        option("Recordings")
        tap { scrollTo(By.textStartsWith("09:15"), "a recording") }
        startsWith("Recording ")
        photo("recorder_playback")
        colourful()
        tap { desc("Listen") }
        record("recorder_playback_recorded")
        tap { scrollTo(By.text("Back to live"), "Back to live") }
        back()
    }

    private fun openLast(name: String) {
        Thread.sleep(3_000)
        repeat(3) { scroll(Direction.UP, 0.8f) }
        tap { scrollTo(By.text(name), name) }
    }
}
