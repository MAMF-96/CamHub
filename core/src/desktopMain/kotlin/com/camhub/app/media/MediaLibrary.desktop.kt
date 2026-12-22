package com.camhub.app.media

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

actual object MediaLibrary {
    actual val supported: Boolean = true
    actual val canOpen: Boolean get() = MediaSaver.canOpen
    actual val canDelete: Boolean = true

    private fun dir(kind: String): File {
        val base = System.getProperty("camhub.media.dir")?.let(::File) ?: File(System.getProperty("user.home"))
        return File(base, "$kind/CamHub")
    }

    actual suspend fun list(): List<MediaItem> = withContext(Dispatchers.IO) {
        runCatching {
            listOf("Pictures" to false, "Videos" to true).flatMap { (kind, video) ->
                dir(kind).listFiles { f -> f.isFile && !f.name.startsWith(".") }.orEmpty().map { f ->
                    MediaItem(
                        f.name, f.absolutePath, mimeOf(f.name, video), video, f.length(), f.lastModified(), f.absolutePath,
                    )
                }
            }.sortedByDescending { it.modifiedMs }
        }.getOrDefault(emptyList())
    }

    private fun mimeOf(name: String, video: Boolean) = when (name.substringAfterLast('.').lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"; "png" -> "image/png"; "avi" -> "video/x-msvideo"; "mp4" -> "video/mp4"
        else -> if (video) "video/*" else "image/*"
    }

    actual suspend fun delete(item: MediaItem): Boolean = withContext(Dispatchers.IO) { runCatching { File(item.ref).delete() }.getOrDefault(false) }

    actual fun open(item: MediaItem): Boolean = MediaSaver.open(SavedMedia(item.location, item.ref, item.mime))
}
