package com.camhub.app.media

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** Browser: no file system — files are handed to the browser as a download; live recording is not offered. */
actual object MediaSaver {
    actual val supportsRecording: Boolean = false
    actual val canOpen: Boolean = false

    actual fun newTempFile(): TempMediaFile = object : TempMediaFile {
        private val mem = MemoryAppendStore()
        override val size: Long get() = mem.size
        override fun append(b: ByteArray, off: Int, len: Int) = mem.append(b, off, len)
        override fun readAll(block: (ByteArray, Int) -> Unit) = mem.readAll(block)
        override fun delete() = Unit
    }

    actual suspend fun savePhoto(fileName: String, jpeg: ByteArray): SavedMedia = download(fileName, "image/jpeg", jpeg)

    actual suspend fun saveVideo(fileName: String, mime: String, write: ((ByteArray, Int, Int) -> Unit) -> Unit): SavedMedia {
        val mem = MemoryAppendStore()
        write { b, o, n ->
            if (mem.size + n > MAX_WEB_VIDEO) error("Video too large to save in the browser (limit 200 MB)")
            mem.append(b, o, n)
        }
        var all = ByteArray(0)
        mem.readAll { b, n -> all = b.copyOf(n) }
        return download(fileName, mime, all)
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun download(name: String, mime: String, bytes: ByteArray): SavedMedia {
        browserDownload(name, "data:$mime;base64," + Base64.encode(bytes))
        return SavedMedia("Downloads/$name", name, mime)
    }

    actual fun open(media: SavedMedia): Boolean = false

    private const val MAX_WEB_VIDEO = 200L * 1024 * 1024
}

private fun browserDownload(name: String, url: String): Unit =
    js("{ const a = document.createElement('a'); a.href = url; a.download = name; document.body.appendChild(a); a.click(); a.remove(); }")
