package com.camhub.app.media

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile

/** Set by CamHubApplication.onCreate. */
object AndroidAppContext {
    @SuppressLint("StaticFieldLeak") // application context only
    lateinit var context: Context

    val isInitialized: Boolean get() = ::context.isInitialized
}

actual object MediaSaver {
    actual val canOpen: Boolean = true

    private val ctx get() = AndroidAppContext.context

    /** Recordings cut off when the process died: hundreds of MB that nothing else would remove. */
    private val sweepTemp by lazy { ctx.cacheDir.listFiles { f -> f.name.startsWith("camhub-rec") }?.forEach { it.delete() } }

    actual fun newTempFile(): TempMediaFile {
        if (AndroidAppContext.isInitialized) sweepTemp
        return AndroidTempFile(File.createTempFile("camhub-rec", ".movi", if (AndroidAppContext.isInitialized) ctx.cacheDir else null))
    }

    actual fun keptFile(name: String): TempMediaFile = AndroidTempFile(File(ctx.filesDir, name))

    actual suspend fun savePhoto(fileName: String, jpeg: ByteArray): SavedMedia =
        save(fileName, "image/jpeg", Environment.DIRECTORY_PICTURES) { it.write(jpeg) }

    actual suspend fun saveVideo(fileName: String, mime: String, write: ((ByteArray, Int, Int) -> Unit) -> Unit): SavedMedia =
        save(fileName, mime, Environment.DIRECTORY_MOVIES) { os -> write { b, o, n -> os.write(b, o, n) } }

    private val swept = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Rows left pending by a crash mid-save (API 29+), in our own folders only. */
    private fun sweepPending() {
        if (Build.VERSION.SDK_INT < 29 || !swept.compareAndSet(false, true)) return
        runCatching {
            val resolver = ctx.contentResolver
            for ((collection, dirType) in listOf(
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to Environment.DIRECTORY_PICTURES,
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to Environment.DIRECTORY_MOVIES,
            )) {
                val pendingQuery = Bundle().apply {
                    putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_ONLY)
                    putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?")
                    putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf("$dirType/CamHub%"))
                }
                val ids = mutableListOf<Long>()
                resolver.query(collection, arrayOf(MediaStore.MediaColumns._ID), pendingQuery, null)?.use { c ->
                    while (c.moveToNext()) ids += c.getLong(0)
                }
                ids.forEach { resolver.delete(ContentUris.withAppendedId(collection, it), null, null) }
            }
        }
    }

    private suspend fun save(name: String, mime: String, dirType: String, body: (OutputStream) -> Unit): SavedMedia = withContext(Dispatchers.IO) {
        sweepPending()
        if (Build.VERSION.SDK_INT >= 29) {
            val collection = if (dirType == Environment.DIRECTORY_PICTURES) MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            else MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "$dirType/CamHub")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val resolver = ctx.contentResolver
            val uri = resolver.insert(collection, values) ?: error("MediaStore refused $name")
            try {
                (resolver.openOutputStream(uri) ?: error("Cannot write $name")).buffered(256 * 1024).use(body)
                resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            } catch (e: Throwable) {
                resolver.delete(uri, null, null); throw e
            }
            SavedMedia("$dirType/CamHub/$name", uri.toString(), mime)
        } else {
            // API 26–28: public folder needs WRITE_EXTERNAL_STORAGE (manifest maxSdkVersion=28); without it, the app's own folder.
            @Suppress("DEPRECATION")
            val granted = ctx.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
            @Suppress("DEPRECATION")
            val base = if (granted) Environment.getExternalStoragePublicDirectory(dirType) else ctx.getExternalFilesDir(dirType) ?: ctx.filesDir
            val dir = File(base, "CamHub").apply { mkdirs() }
            var f = File(dir, name); var n = 1
            while (f.exists()) f = File(dir, name.substringBeforeLast('.') + "-${n++}." + name.substringAfterLast('.'))
            try { FileOutputStream(f).buffered(256 * 1024).use(body) } catch (e: Throwable) { f.delete(); throw e }
            if (granted) MediaScannerConnection.scanFile(ctx, arrayOf(f.absolutePath), arrayOf(mime), null)
            SavedMedia(f.absolutePath, f.absolutePath, mime)
        }
    }

    actual fun open(media: SavedMedia): Boolean = runCatching {
        // Legacy (API < 29) saves are plain paths: file:// URIs can't be shared on API 24+, so those aren't opened here.
        if (!media.ref.startsWith("content://")) return false
        ctx.startActivity(
            Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(media.ref), media.mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        true
    }.getOrDefault(false)
}

private class AndroidTempFile(private val file: File) : TempMediaFile {
    private val raf = RandomAccessFile(file, "rw")
    override val size: Long get() = raf.length()
    override fun append(b: ByteArray, off: Int, len: Int) { raf.seek(raf.length()); raf.write(b, off, len) }
    override fun truncate(size: Long) = raf.setLength(size)
    override fun readAll(block: (ByteArray, Int) -> Unit) {
        val buf = ByteArray(256 * 1024)
        raf.seek(0)
        while (true) { val n = raf.read(buf); if (n <= 0) break; block(buf, n) }
    }
    override fun delete() { runCatching { raf.close() }; file.delete() }
}
