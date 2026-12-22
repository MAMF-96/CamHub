package com.camhub.app.media

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

actual object MediaSaver {
    actual val supportsRecording: Boolean = true
    actual val canOpen: Boolean get() = runCatching { java.awt.Desktop.isDesktopSupported() && java.awt.Desktop.getDesktop().isSupported(java.awt.Desktop.Action.OPEN) }.getOrDefault(false)

    private val home get() = File(System.getProperty("user.home"))

    /** Overridable for tests: `camhub.media.dir` puts Pictures/Videos under that folder. */
    private fun dir(kind: String): File {
        val base = System.getProperty("camhub.media.dir")?.let(::File) ?: home
        return File(base, "$kind/CamHub").apply { mkdirs() }
    }

    /** Dedicated scratch folder; leftovers from a crashed run are swept on first use. */
    private val tempDir: File by lazy {
        File(System.getProperty("java.io.tmpdir"), "camhub-media").apply {
            mkdirs()
            val cutoff = System.currentTimeMillis() - 60_000
            listFiles()?.forEach { if (it.isFile && it.lastModified() < cutoff) it.delete() }
        }
    }

    actual fun newTempFile(): TempMediaFile = JvmTempFile(File.createTempFile("camhub-rec", ".movi", tempDir))

    actual suspend fun savePhoto(fileName: String, jpeg: ByteArray): SavedMedia = withContext(Dispatchers.IO) {
        val f = unique(dir("Pictures"), fileName)
        f.writeBytes(jpeg)
        SavedMedia(f.absolutePath, f.absolutePath, "image/jpeg")
    }

    actual suspend fun saveVideo(fileName: String, mime: String, write: ((ByteArray, Int, Int) -> Unit) -> Unit): SavedMedia = withContext(Dispatchers.IO) {
        val f = unique(dir("Videos"), fileName)
        try {
            FileOutputStream(f).buffered(256 * 1024).use { os -> write { b, o, n -> os.write(b, o, n) } }
        } catch (e: Throwable) {
            f.delete(); throw e
        }
        SavedMedia(f.absolutePath, f.absolutePath, mime)
    }

    actual fun open(media: SavedMedia): Boolean = runCatching { java.awt.Desktop.getDesktop().open(File(media.ref)); true }.getOrDefault(false)
}

internal fun unique(dir: File, name: String): File {
    var f = File(dir, name)
    var n = 1
    val base = name.substringBeforeLast('.'); val ext = name.substringAfterLast('.', "")
    while (f.exists()) f = File(dir, "$base-${n++}${if (ext.isEmpty()) "" else ".$ext"}")
    return f
}

internal class JvmTempFile(private val file: File) : TempMediaFile {
    private val raf = RandomAccessFile(file, "rw")
    override val size: Long get() = raf.length()
    override fun append(b: ByteArray, off: Int, len: Int) { raf.seek(raf.length()); raf.write(b, off, len) }
    override fun readAll(block: (ByteArray, Int) -> Unit) {
        val buf = ByteArray(256 * 1024)
        raf.seek(0)
        while (true) { val n = raf.read(buf); if (n <= 0) break; block(buf, n) }
    }
    override fun delete() { runCatching { raf.close() }; file.delete() }
}
