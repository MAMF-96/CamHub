package com.camhub.app.media

import android.Manifest
import android.content.ContentUris
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Size
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File

/** Android: MediaStore `Pictures/CamHub` + `Movies/CamHub` (API 29+), else the plain folders [MediaSaver] used. */
actual object MediaLibrary {
    actual val canOpen: Boolean = true

    private val ctx get() = AndroidAppContext.context

    actual suspend fun list(): List<MediaItem> = withContext(Dispatchers.IO) {
        runCatching {
            (if (Build.VERSION.SDK_INT >= 29) queryStore() else listFiles()).sortedByDescending { it.modifiedMs }
        }.getOrDefault(emptyList())
    }

    private fun queryStore(): List<MediaItem> {
        val out = mutableListOf<MediaItem>()
        for ((collection, dirType, video) in listOf(
            Triple(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), Environment.DIRECTORY_PICTURES, false),
            Triple(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), Environment.DIRECTORY_MOVIES, true),
        )) {
            val cols = arrayOf(
                MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.MIME_TYPE,
                MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.DATE_ADDED,
            )
            ctx.contentResolver.query(
                collection, cols, "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?", arrayOf("$dirType/CamHub%"), null,
            )?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    val name = c.getString(1) ?: continue
                    val secs = c.getLong(4).takeIf { it > 0 } ?: c.getLong(5)
                    out += MediaItem(
                        name, ContentUris.withAppendedId(collection, id).toString(), c.getString(2) ?: if (video) "video/*" else "image/*",
                        video, c.getLong(3), secs * 1000, "$dirType/CamHub/$name",
                    )
                }
            }
        }
        return out
    }

    @Suppress("DEPRECATION")
    private fun listFiles(): List<MediaItem> {
        val granted = ctx.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        return listOf(Environment.DIRECTORY_PICTURES to false, Environment.DIRECTORY_MOVIES to true).flatMap { (dirType, video) ->
            val base = if (granted) Environment.getExternalStoragePublicDirectory(dirType) else ctx.getExternalFilesDir(dirType) ?: ctx.filesDir
            File(base, "CamHub").listFiles { f -> f.isFile }.orEmpty().map { f ->
                MediaItem(f.name, f.absolutePath, if (video) "video/x-msvideo" else "image/jpeg", video, f.length(), f.lastModified(), f.absolutePath)
            }
        }
    }

    actual suspend fun thumbnail(item: MediaItem): ByteArray? = withContext(Dispatchers.IO) {
        runCatching {
            val bitmap = when {
                item.ref.startsWith("content://") -> if (Build.VERSION.SDK_INT >= 29) ctx.contentResolver.loadThumbnail(Uri.parse(item.ref), Size(256, 256), null) else null
                item.isVideo -> null
                else -> BitmapFactory.decodeFile(item.ref, BitmapFactory.Options().apply { inSampleSize = 4 })
            }
            bitmap?.let { b -> ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray() }
        }.getOrNull()
    }

    actual suspend fun delete(item: MediaItem): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            if (item.ref.startsWith("content://")) ctx.contentResolver.delete(Uri.parse(item.ref), null, null) > 0
            else File(item.ref).delete()
        }.getOrDefault(false)
    }

    actual fun open(item: MediaItem): Boolean = MediaSaver.open(SavedMedia(item.location, item.ref, item.mime))
}
