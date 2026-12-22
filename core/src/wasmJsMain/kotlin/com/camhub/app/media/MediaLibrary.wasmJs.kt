package com.camhub.app.media

/** Browser: files go straight to the download folder, there is nothing to list. */
actual object MediaLibrary {
    actual val supported: Boolean = false
    actual val canOpen: Boolean = false
    actual val canDelete: Boolean = false
    actual suspend fun list(): List<MediaItem> = emptyList()
    actual suspend fun delete(item: MediaItem): Boolean = false
    actual fun open(item: MediaItem): Boolean = false
}
