package com.camhub.app

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.camhub.app.ui.camera.LookPainter
import com.camhub.app.ui.camera.look
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.camhub.app.guard.CameraGuard
import com.camhub.app.guard.CameraWatch
import com.camhub.app.guard.GuardStore
import com.camhub.app.guard.GuardTimes
import com.camhub.app.integration.camera.AlarmSource
import com.camhub.app.integration.camera.CameraAlarm
import com.camhub.app.integration.camera.CameraAlarms
import com.camhub.app.integration.camera.CameraFrame
import com.camhub.app.integration.camera.CameraFrames
import com.camhub.app.media.JpegTools
import com.camhub.app.model.PictureLook
import com.camhub.app.model.CameraStreamKind
import com.camhub.app.model.IntegrationConfig
import com.camhub.app.model.IntegrationKind
import com.camhub.app.model.RoomId
import com.camhub.app.model.SmartDevice
import com.camhub.app.platform.SystemNotifier
import com.camhub.app.ui.camera.CameraFeed
import com.camhub.app.ui.camera.savePhoto
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The guard with a made-up camera, real JPEGs and files. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CameraGuardTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val id = "cam1:camera"
    private val cam = SmartDevice(id, "Porch", "Porch", RoomId.OTHER, streamUrl = "http://x/video", streamKind = CameraStreamKind.MJPEG)
    private val cams = MutableStateFlow(listOf(cam))
    private val config = IntegrationConfig("cam1", IntegrationKind.CAMERA, "Porch", "x")
    private val alerts = CopyOnWriteArrayList<Triple<String, String, ByteArray?>>()
    @Volatile private var walking = false

    @After fun stop() = scope.cancel()

    private fun picture(x: Int?): ByteArray {
        val b = Bitmap.createBitmap(320, 180, Bitmap.Config.ARGB_8888)
        Canvas(b).apply { drawColor(Color.rgb(70, 80, 90)); if (x != null) drawRect(x.toFloat(), 60f, x + 60f, 140f, Paint().apply { color = Color.WHITE }) }
        return ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
    }

    private fun guard(store: GuardStore, configs: MutableStateFlow<List<IntegrationConfig>> = MutableStateFlow(listOf(config))) = CameraGuard(
        scope, store, cams, configs,
        sounds = { flow { while (true) { emit(ShortArray(800) { 1000 }); delay(100) } } },
        frames = { flow { var i = 0; while (true) { emit(CameraFrame.Picture(picture(if (walking) (i++ * 25) % 260 else null))); delay(100) } } },
        notifier = object : SystemNotifier {
            override fun notify(title: String, body: String, tag: String, image: ByteArray?) { alerts += Triple(title, tag, image) }
            override fun requestPermission() = Unit
        },
        arabic = { false },
        times = GuardTimes(beforeMotionMs = 1_000, afterMotionMs = 1_000, partMs = 2_000),
    ).also { it.start() }

    private fun videos() = RuntimeEnvironment.getApplication().cacheDir.listFiles { f -> f.name.startsWith("media-") && f.length() > 0 }!!.toList()
    /** Pictures in an AVI, from its index. */
    private fun File.frames(): Int = readBytes().let { b -> String(b, Charsets.ISO_8859_1).substringAfterLast("idx1").windowed(16, 16, false) { it.contains("00dc") }.count { it } }
    private suspend fun until(what: String, ok: () -> Boolean) { try { withTimeout(15_000) { while (!ok()) delay(50) } } catch (e: Exception) { throw AssertionError(what, e) } }

    /** Named like the user sees it, and once however long it goes on; no picture is asked for before. */
    @Test
    fun whatTheRecorderTells() = runBlocking {
        val store = GuardStore(testStorage())
        val said = MutableSharedFlow<CameraAlarm>()
        val source = AlarmSource(true, said)
        CameraAlarms.register(id, source)
        store.updateCamera(id) { CameraWatch(told = true) }
        val g = guard(store)
        assertTrue(g.active.value)
        said.subscriptionCount.first { it > 0 }
        repeat(5) { said.emit(CameraAlarm.MOTION); said.emit(CameraAlarm.RING) }
        until("alert") { alerts.isNotEmpty() }
        assertEquals("Motion: Porch" to "motion:$id", alerts.single().let { it.first to it.second })
        assertNotNull(alerts.single().third)
        store.updateCamera(id) { it.copy(told = false, ring = true) }
        said.emit(CameraAlarm.MOTION); said.emit(CameraAlarm.RING)
        until("ring, then its picture") { alerts.size == 3 }
        assertEquals(listOf("ring:$id" to false, "ring:$id" to true), alerts.drop(1).map { it.second to (it.third != null) })
        store.updateCamera(id) { it.copy(ring = false) }
        withTimeout(5_000) { said.subscriptionCount.first { it == 0 } }
        CameraAlarms.unregister(id, source)
    }

    @Test
    fun motionAlertsOnceAndSavesAClipFromBeforeIt() = runBlocking {
        Robolectric.setupContentProvider(FakeMediaStore::class.java, "media")
        val store = GuardStore(testStorage())
        store.updateCamera(id) { CameraWatch(motion = true) }
        val g = guard(store)
        assertTrue(g.active.value)
        delay(2_000)
        assertTrue(alerts.isEmpty() && videos().isEmpty(), "nothing moved yet")
        walking = true
        until("alert") { alerts.isNotEmpty() }
        until("clip running") { g.status.value[id]?.motionClip == true }
        delay(1_000); walking = false
        until("clip saved") { videos().isNotEmpty() && g.status.value[id]?.motionClip == false }
        delay(500)
        assertEquals("Motion: Porch" to "motion:$id", alerts.single().let { it.first to it.second })
        assertNotNull(BitmapFactory.decodeByteArray(alerts[0].third, 0, alerts[0].third!!.size))
        val clip = videos().single()
        assertEquals("RIFF", String(clip.readBytes().copyOf(4)))
        assertTrue("01wb" in String(clip.readBytes(), Charsets.ISO_8859_1), "with sound")
        assertTrue(clip.frames() >= 10, "3 s at 5 a second, got ${clip.frames()}")
        store.updateCamera(id) { it.copy(motion = false) }
        withTimeout(2_000) { g.active.first { !it } }
        Unit
    }

    @Test
    fun timedRecordingComesInPartsAndEndsWhenSwitchedOff() = runBlocking {
        Robolectric.setupContentProvider(FakeMediaStore::class.java, "media")
        val store = GuardStore(testStorage())
        store.updateCamera(id) { CameraWatch(timed = true, fromMinute = 0, toMinute = 0) }
        val g = guard(store)
        until("first part") { videos().isNotEmpty() }
        until("second part running") { g.status.value[id]?.timedClip == true }
        store.updateCamera(id) { it.copy(timed = false) }
        until("last part saved") { videos().size == 2 }
    }

    @Test
    fun turningThePictureStartsANewVideoWithoutSoundWhenThatIsOff() = runBlocking {
        Robolectric.setupContentProvider(FakeMediaStore::class.java, "media")
        val store = GuardStore(testStorage())
        store.update { it.copy(sound = false) }
        store.updateCamera(id) { CameraWatch(timed = true, fromMinute = 0, toMinute = 0) }
        val g = guard(store)
        until("recording") { g.status.value[id]?.timedClip == true }
        delay(700)
        cams.value = listOf(cam.copy(look = PictureLook(90)))
        until("first video") { videos().size == 1 }
        delay(700)
        store.updateCamera(id) { it.copy(timed = false) }
        until("second video") { videos().size == 2 }
        val b = videos().map { it.readBytes() }
        assertTrue(b.none { "01wb" in String(it, Charsets.ISO_8859_1) })
        fun ByteArray.at(i: Int) = java.nio.ByteBuffer.wrap(this, i, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
        assertEquals(setOf(320 to 180, 180 to 320), b.map { it.at(64) to it.at(68) }.toSet())
    }

    /** What is saved, what is drawn, and how a video view is turned must all agree. */
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun picturesTurnTheSameWayEverywhere() {
        val corners = listOf(Color.RED, Color.GREEN, Color.BLUE, Color.WHITE) // top left, top right, bottom right, bottom left
        val plain = Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888)
        Canvas(plain).apply { listOf(0f to 0f, 100f to 0f, 100f to 50f, 0f to 50f).forEachIndexed { i, (x, y) -> drawRect(x, y, x + 100, y + 50, Paint().apply { color = corners[i] }) } }
        val jpeg = ByteArrayOutputStream().also { plain.compress(Bitmap.CompressFormat.JPEG, 100, it) }.toByteArray()
        fun seen(b: Bitmap, size: Pair<Int, Int>): List<Int> {
            assertEquals(size, b.width to b.height)
            val (w, h) = size
            return listOf(w / 4 to h / 4, w * 3 / 4 to h / 4, w * 3 / 4 to h * 3 / 4, w / 4 to h * 3 / 4).map { (x, y) -> corners.minBy { c -> val p = b.getPixel(x, y); listOf(16, 8, 0).sumOf { s -> kotlin.math.abs((p shr s and 255) - (c shr s and 255)) } } }
        }
        for (turn in listOf(0, 90, 180, 270)) for (mirror in listOf(false, true)) {
            val look = PictureLook(turn, mirror)
            val size = if (look.sideways) 100 to 200 else 200 to 100
            val turned = List(4) { corners[(it + 4 - turn / 90) % 4] }
            val want = if (mirror) listOf(turned[1], turned[0], turned[3], turned[2]) else turned
            val saved = JpegTools.draw(jpeg, null, look)
            assertEquals(want, seen(BitmapFactory.decodeByteArray(saved, 0, saved.size), size), "saved, $look")
            RuntimeEnvironment.setQualifiers("mdpi")
            runComposeUiTest {
                setContent {
                    Column {
                        Image(LookPainter(plain.asImageBitmap(), look), null, Modifier.testTag("drawn"))
                        Box(Modifier.requiredSize(size.first.dp, size.second.dp).testTag("view")) { Image(plain.asImageBitmap(), null, Modifier.look(look).fillMaxSize(), contentScale = ContentScale.FillBounds) }
                    }
                }
                waitForIdle()
                for (tag in listOf("drawn", "view")) assertEquals(want, seen(onNodeWithTag(tag).picture(), size), "$tag, $look")
            }
        }
    }

    @Test
    fun timelapseSurvivesARestartAndIsSavedWhenSwitchedOff() = runBlocking {
        Robolectric.setupContentProvider(FakeMediaStore::class.java, "media")
        val prefs = testStorage()
        val store = GuardStore(prefs)
        store.updateCamera(id) { CameraWatch(timelapse = true, timelapseSeconds = 1) }
        guard(store)
        delay(3_300)
        scope.coroutineContext[kotlinx.coroutines.Job]!!.children.forEach { it.cancel() } // the app is gone
        delay(200)
        assertTrue(videos().isEmpty())
        val again = GuardStore(prefs)
        guard(again)
        delay(2_300)
        again.updateCamera(id) { it.copy(timelapse = false) }
        until("saved") { videos().isNotEmpty() }
        assertTrue(videos().single().frames() in 5..8, "both runs in one video, got ${videos().single().frames()}")
    }

    @Test
    fun timelapseTurnedWhileTheAppWasClosedIsTwoVideos() = runBlocking {
        Robolectric.setupContentProvider(FakeMediaStore::class.java, "media")
        val prefs = testStorage()
        GuardStore(prefs).let { it.updateCamera(id) { CameraWatch(timelapse = true, timelapseSeconds = 1) }; guard(it) }
        delay(3_300)
        scope.coroutineContext[kotlinx.coroutines.Job]!!.children.forEach { it.cancel() }
        delay(200)
        cams.value = listOf(cam.copy(look = PictureLook(270)))
        guard(GuardStore(prefs))
        until("the first video is saved") { videos().size == 1 }
    }

    @Test
    fun stampWritesInTheLowerCornerOnly() {
        val before = picture(null)
        val after = JpegTools.draw(before, "2026-01-05 16:36:00", PictureLook())
        val a = BitmapFactory.decodeByteArray(before, 0, before.size); val b = BitmapFactory.decodeByteArray(after, 0, after.size)
        assertEquals(a.width to a.height, b.width to b.height)
        fun differs(xs: IntRange, ys: IntRange) = xs.any { x -> ys.any { y -> kotlin.math.abs(Color.red(a.getPixel(x, y)) - Color.red(b.getPixel(x, y))) > 40 } }
        assertTrue(differs(0..80, 165..179)); assertTrue(!differs(0..319, 0..150) && !differs(200..319, 165..179))
        val junk = byteArrayOf(1, 2, 3)
        assertTrue(JpegTools.draw(junk, "x", PictureLook()) === junk && JpegTools.luma(junk, 8, 8) == null)
    }

    @Test
    fun viewersShareOneConnection() = runBlocking {
        var asked = 0
        val http = HttpClient(MockEngine { asked++; delay(50); respond(picture(null)) })
        val d = cam.copy(streamUrl = null, streamKind = CameraStreamKind.SNAPSHOT, snapshotUrl = "http://x/s.jpg", ipAddress = "x")
        val readers = List(5) { async(Dispatchers.Default) { CameraFrames.of(http, d, CameraStreamKind.SNAPSHOT).take(1).toList() } }
        assertTrue(readers.all { it.await().single() is CameraFrame.Picture })
        assertEquals(1, asked)
    }

    @Test
    fun errorsDoNotShowThePassword() = runBlocking {
        val http = HttpClient(MockEngine { error("Timeout [url=http://admin:secret@x/s.jpg]") })
        val d = cam.copy(streamUrl = null, streamKind = CameraStreamKind.SNAPSHOT, snapshotUrl = "http://x/s.jpg", ipAddress = "x")
        val p = CameraFrames.of(http, d, CameraStreamKind.SNAPSHOT).first() as CameraFrame.Problem
        assertEquals("Timeout [url=http://x/s.jpg]", p.message)
    }

    @Test
    fun aPhotoWaitsForTheFirstPicture() = runBlocking {
        Robolectric.setupContentProvider(FakeMediaStore::class.java, "media")
        val feed = CameraFeed(CameraStreamKind.MJPEG)
        val saved = async { savePhoto(feed, "Porch", stamp = false) }
        delay(300)
        assertTrue(!saved.isCompleted)
        feed.latestJpeg = picture(null)
        assertTrue(withTimeout(5_000) { saved.await() }.location.endsWith(".jpg"))
    }
}
