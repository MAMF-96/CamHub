package com.camhub.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.camhub.app.guard.CameraGuard
import com.camhub.app.guard.CameraWatch
import com.camhub.app.guard.GuardStore
import com.camhub.app.guard.GuardTimes
import com.camhub.app.integration.camera.CameraFrame
import com.camhub.app.integration.camera.CameraFrames
import com.camhub.app.media.JpegTools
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
        scope, store, MutableStateFlow(listOf(cam)), configs,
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
    fun stampWritesInTheLowerCornerOnly() {
        val before = picture(null)
        val after = JpegTools.stamp(before, "2026-01-05 16:36:00")
        val a = BitmapFactory.decodeByteArray(before, 0, before.size); val b = BitmapFactory.decodeByteArray(after, 0, after.size)
        assertEquals(a.width to a.height, b.width to b.height)
        fun differs(xs: IntRange, ys: IntRange) = xs.any { x -> ys.any { y -> kotlin.math.abs(Color.red(a.getPixel(x, y)) - Color.red(b.getPixel(x, y))) > 40 } }
        assertTrue(differs(0..80, 165..179)); assertTrue(!differs(0..319, 0..150) && !differs(200..319, 165..179))
        val junk = byteArrayOf(1, 2, 3)
        assertTrue(JpegTools.stamp(junk, "x") === junk && JpegTools.luma(junk, 8, 8) == null)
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
