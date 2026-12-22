package com.camhub.app.media

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import platform.Foundation.NSDate
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileModificationDate
import platform.Foundation.NSFileSize
import platform.Foundation.NSNumber
import platform.Foundation.NSUserDomainMask
import platform.Foundation.timeIntervalSince1970

/** iOS: the app's `Documents/CamHub/{Photos,Videos}` (see [MediaSaver]). Opening needs a share sheet, so it is not offered. */
@OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
actual object MediaLibrary {
    actual val supported: Boolean = true
    actual val canOpen: Boolean = false
    actual val canDelete: Boolean = true

    private fun root(): String? {
        val docs = NSFileManager.defaultManager.URLsForDirectory(NSDocumentDirectory, NSUserDomainMask).firstOrNull()
            ?.let { (it as platform.Foundation.NSURL).path } ?: return null
        return "$docs/CamHub"
    }

    actual suspend fun list(): List<MediaItem> = withContext(Dispatchers.IO) {
        val root = root() ?: return@withContext emptyList()
        val fm = NSFileManager.defaultManager
        listOf("Photos" to false, "Videos" to true).flatMap { (kind, video) ->
            val dir = "$root/$kind"
            (fm.contentsOfDirectoryAtPath(dir, null) ?: emptyList<Any?>()).mapNotNull { n ->
                val name = n as? String ?: return@mapNotNull null
                if (name.startsWith(".")) return@mapNotNull null
                val path = "$dir/$name"
                val attrs = fm.attributesOfItemAtPath(path, null)
                val size = (attrs?.get(NSFileSize) as? NSNumber)?.longLongValue ?: 0L
                val modified = (attrs?.get(NSFileModificationDate) as? NSDate)?.timeIntervalSince1970?.times(1000)?.toLong() ?: 0L
                val ext = name.substringAfterLast('.', "").lowercase()
                val mime = when (ext) { "jpg", "jpeg" -> "image/jpeg"; "avi" -> "video/x-msvideo"; "mp4" -> "video/mp4"; else -> if (video) "video/*" else "image/*" }
                MediaItem(name, path, mime, video, size, modified, "Documents/CamHub/$kind/$name")
            }
        }.sortedByDescending { it.modifiedMs }
    }

    actual suspend fun delete(item: MediaItem): Boolean = withContext(Dispatchers.IO) {
        NSFileManager.defaultManager.removeItemAtPath(item.ref, null)
    }

    actual fun open(item: MediaItem): Boolean = false
}
