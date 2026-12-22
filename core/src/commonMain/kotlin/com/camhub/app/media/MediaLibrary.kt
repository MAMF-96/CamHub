package com.camhub.app.media

/** A photo / video the app saved earlier. [ref] is a file path or content URI understood by [MediaLibrary]. */
class MediaItem(
    val name: String,
    val ref: String,
    val mime: String,
    val isVideo: Boolean,
    val sizeBytes: Long,
    val modifiedMs: Long,
    /** Where the user finds it (e.g. `Pictures/CamHub/…`). */
    val location: String = name,
)

/**
 * Lists, opens and deletes what [MediaSaver] stored (Android MediaStore Pictures/CamHub + Movies/CamHub,
 * desktop ~/Pictures/CamHub + ~/Videos/CamHub, iOS Documents/CamHub). The browser has no file system: [supported] = false.
 */
expect object MediaLibrary {
    val supported: Boolean
    val canOpen: Boolean
    val canDelete: Boolean
    /** Newest first. Never throws: unreadable folders are empty. */
    suspend fun list(): List<MediaItem>
    suspend fun delete(item: MediaItem): Boolean
    fun open(item: MediaItem): Boolean
}

/** Camera name a saved file belongs to, from `CamHub_<camera>_<stamp>.<ext>` (see [captureFileName]); "" when unknown. */
fun cameraOfFileName(fileName: String): String {
    val base = fileName.substringBeforeLast('.')
    if (!base.startsWith("CamHub_")) return ""
    val rest = base.removePrefix("CamHub_")
    val m = STAMP.find(rest)
    val cam = if (m != null) rest.substring(0, m.range.first) else rest.substringBeforeLast('_', "")
    return cam.trim('_').replace('_', ' ')
}

private val STAMP = Regex("_(?:SD_)?\\d{8}[-_]?\\d{4,6}")

/** Items grouped by camera (named group first, "" last), newest group first; each group newest first. */
fun groupMediaByCamera(items: List<MediaItem>): List<Pair<String, List<MediaItem>>> =
    items.groupBy { cameraOfFileName(it.name) }
        .map { (cam, list) -> cam to list.sortedByDescending { it.modifiedMs } }
        .sortedWith(compareBy<Pair<String, List<MediaItem>>> { it.first.isEmpty() }.thenByDescending { it.second.first().modifiedMs })
