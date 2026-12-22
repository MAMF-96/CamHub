package com.camhub.app

import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.view.View
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.unit.roundToIntRect
import com.camhub.app.storage.SettingsPreferencesStorage
import com.russhwolf.settings.SharedPreferencesSettings
import org.robolectric.RuntimeEnvironment
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.ServerSocket
import kotlin.concurrent.thread

/** The app's preferences on real SharedPreferences; Robolectric gives every test its own empty data folder. */
fun testStorage() = SettingsPreferencesStorage(SharedPreferencesSettings(RuntimeEnvironment.getApplication().getSharedPreferences("test", Context.MODE_PRIVATE)))

fun View.drawToBitmap(): Bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { draw(Canvas(it)) }

/** The node's pixels. Draws its view directly: captureToImage waits for a window redraw that Robolectric never delivers. */
fun SemanticsNodeInteraction.picture(): Bitmap {
    val node = fetchSemanticsNode()
    val all = (node.root as ViewRootForTest).view.drawToBitmap()
    return node.boundsInRoot.roundToIntRect().run { Bitmap.createBitmap(all, left, top, width, height) }
}

fun testJpeg(label: String, color: Int): ByteArray {
    val img = Bitmap.createBitmap(640, 360, Bitmap.Config.ARGB_8888)
    Canvas(img).apply {
        drawPaint(Paint().apply { shader = LinearGradient(0f, 0f, 640f, 360f, color, Color.rgb(12, 20, 36), Shader.TileMode.CLAMP) })
        drawText(label, 24f, 330f, Paint().apply { this.color = Color.WHITE; textSize = 28f; isAntiAlias = true })
    }
    return ByteArrayOutputStream().also { img.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
}

/** Minimal snapshot camera: every path in [pictures] serves its JPEG. */
class SnapshotServer(pictures: Map<String, ByteArray>) : AutoCloseable {
    private val server = ServerSocket(0)
    val port: Int get() = server.localPort

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val s = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    runCatching {
                        s.use {
                            val lines = it.getInputStream().bufferedReader()
                            val path = lines.readLine().split(' ')[1].substringBefore('?')
                            while (lines.readLine().isNotEmpty()) Unit
                            val body = pictures[path]
                            val head = "HTTP/1.1 ${if (body != null) "200 OK" else "404 Not Found"}\r\nContent-Type: image/jpeg\r\nContent-Length: ${body?.size ?: 0}\r\nConnection: close\r\n\r\n"
                            it.getOutputStream().run { write(head.toByteArray()); body?.let(::write); flush() }
                        }
                    }
                }
            }
        }
    }

    override fun close() = server.close()
}

/** The part of MediaStore that MediaSaver uses, on plain files: insert a row, stream its bytes, clear IS_PENDING. */
class FakeMediaStore : ContentProvider() {
    private var rows = 0L
    override fun onCreate() = true
    override fun insert(uri: Uri, values: ContentValues?): Uri = ContentUris.withAppendedId(uri, ++rows)
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        ParcelFileDescriptor.open(File(context!!.cacheDir, "media-${uri.lastPathSegment}"), ParcelFileDescriptor.parseMode(mode))
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?) = 1
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?) = 0
    override fun query(uri: Uri, projection: Array<String>?, selection: String?, selectionArgs: Array<String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
}
