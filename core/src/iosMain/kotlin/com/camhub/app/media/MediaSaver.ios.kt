package com.camhub.app.media

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSHomeDirectory
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUserDomainMask
import platform.posix.FILE
import platform.posix.SEEK_END
import platform.posix.SEEK_SET
import platform.posix.fclose
import platform.posix.fflush
import platform.posix.fileno
import platform.posix.fopen
import platform.posix.fread
import platform.posix.fseek
import platform.posix.ftell
import platform.posix.ftruncate
import platform.posix.fwrite
import platform.posix.remove
import kotlinx.cinterop.CPointer

@OptIn(ExperimentalForeignApi::class)
actual object MediaSaver {
    actual val canOpen: Boolean = false

    private fun dir(kind: String): String {
        val fm = NSFileManager.defaultManager
        val docs = fm.URLsForDirectory(NSDocumentDirectory, NSUserDomainMask).firstOrNull()
            ?.let { (it as platform.Foundation.NSURL).path } ?: NSTemporaryDirectory()
        val d = "$docs/CamHub/$kind"
        fm.createDirectoryAtPath(d, withIntermediateDirectories = true, attributes = null, error = null)
        return d
    }

    private fun unique(dir: String, name: String): String {
        val fm = NSFileManager.defaultManager
        var p = "$dir/$name"; var n = 1
        while (fm.fileExistsAtPath(p)) p = "$dir/${name.substringBeforeLast('.')}-${n++}.${name.substringAfterLast('.')}"
        return p
    }

    actual fun newTempFile(): TempMediaFile = PosixTempFile("${NSTemporaryDirectory().trimEnd('/')}/camhub-rec-${kotlin.random.Random.nextLong().toULong()}.movi")

    actual fun keptFile(name: String): TempMediaFile {
        val dir = NSHomeDirectory() + "/Library/Application Support"
        NSFileManager.defaultManager.createDirectoryAtPath(dir, withIntermediateDirectories = true, attributes = null, error = null)
        return PosixTempFile("$dir/$name", keep = true)
    }

    actual suspend fun savePhoto(fileName: String, jpeg: ByteArray): SavedMedia = withContext(Dispatchers.IO) {
        val p = unique(dir("Photos"), fileName)
        writeFile(p) { sink -> sink(jpeg, 0, jpeg.size) }
        SavedMedia("Documents/CamHub/Photos/${p.substringAfterLast('/')}", p, "image/jpeg")
    }

    actual suspend fun saveVideo(fileName: String, mime: String, write: ((ByteArray, Int, Int) -> Unit) -> Unit): SavedMedia = withContext(Dispatchers.IO) {
        val p = unique(dir("Videos"), fileName)
        writeFile(p, write)
        SavedMedia("Documents/CamHub/Videos/${p.substringAfterLast('/')}", p, mime)
    }

    private fun writeFile(path: String, write: ((ByteArray, Int, Int) -> Unit) -> Unit) {
        val f = fopen(path, "wb") ?: error("Cannot create $path")
        try {
            write { b, o, n -> if (n > 0) b.usePinned { pin -> if (fwrite(pin.addressOf(o), 1u, n.toULong(), f).toInt() != n) error("Write failed") } }
        } catch (e: Throwable) {
            fclose(f); remove(path); throw e
        }
        fclose(f)
    }

    actual fun open(media: SavedMedia): Boolean = false
}

@OptIn(ExperimentalForeignApi::class)
private class PosixTempFile(private val path: String, keep: Boolean = false) : TempMediaFile {
    private val f: CPointer<FILE> = (if (keep) fopen(path, "r+b") else null) ?: fopen(path, "w+b") ?: error("Cannot create $path")
    private var len = run { fseek(f, 0, SEEK_END); ftell(f) }
    override val size: Long get() = len
    override fun append(b: ByteArray, off: Int, len: Int) {
        if (len <= 0) return
        fseek(f, 0, SEEK_END)
        val written = b.usePinned { pin -> fwrite(pin.addressOf(off), 1u, len.toULong(), f).toLong() }
        if (written != len.toLong()) error("Write failed (disk full?)")
        this.len += len
    }
    override fun truncate(size: Long) { fflush(f); ftruncate(fileno(f), size); len = size }
    override fun readAll(block: (ByteArray, Int) -> Unit) {
        fflush(f)
        fseek(f, 0, SEEK_SET)
        val buf = ByteArray(256 * 1024)
        while (true) {
            val n = buf.usePinned { pin -> fread(pin.addressOf(0), 1u, buf.size.toULong(), f).toInt() }
            if (n <= 0) break
            block(buf, n)
        }
        fseek(f, 0, SEEK_END)
        check(ftell(f) >= 0)
    }
    override fun delete() { fclose(f); remove(path) }
}
