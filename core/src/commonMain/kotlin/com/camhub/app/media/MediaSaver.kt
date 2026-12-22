package com.camhub.app.media

/** A saved photo / video: [location] is what the user is shown; [ref] (file path or content URI) is what [MediaSaver.open] uses. */
class SavedMedia(val location: String, val ref: String, val mime: String)

/** Scratch file a recording is streamed into before the final AVI is written. */
interface TempMediaFile : AppendStore {
    fun delete()
}

/**
 * Where captures go, per platform:
 *  - Android: MediaStore `Pictures/CamHub`, `Movies/CamHub` (API 29+, no permission); on API 26–28 the public folders
 *    when WRITE_EXTERNAL_STORAGE is granted, else the app's own external Pictures/Movies folder.
 *  - iOS: the app's `Documents/CamHub` (Files app → On My iPhone → CamHub when file sharing is enabled).
 */
expect object MediaSaver {
    /** True where [open] can hand a saved file to the system viewer/player. */
    val canOpen: Boolean
    fun newTempFile(): TempMediaFile
    /** A scratch file that is still there, with its bytes, after the app was closed; the same [name] opens it again. */
    fun keptFile(name: String): TempMediaFile
    suspend fun savePhoto(fileName: String, jpeg: ByteArray): SavedMedia
    /** Saves a video under the platform's movies folder; [write] streams the file's bytes into the given sink. */
    suspend fun saveVideo(fileName: String, mime: String, write: ((ByteArray, Int, Int) -> Unit) -> Unit): SavedMedia
    fun open(media: SavedMedia): Boolean
}

const val AVI_MIME = "video/x-msvideo"

suspend fun MediaSaver.saveAvi(fileName: String, writer: AviMjpegWriter): SavedMedia {
    if (writer.videoFrames == 0) error("No frames were recorded")
    return saveVideo(fileName, AVI_MIME) { sink -> writer.finish(sink) }
}

suspend fun MediaSaver.saveVideoBytes(fileName: String, bytes: ByteArray): SavedMedia =
    saveVideo(fileName, AVI_MIME) { sink -> sink(bytes, 0, bytes.size) }

/**
 * "CamHub_<camera>_20260105-163600.jpg"-style name, file-system safe: every part is sanitized (no `/`, `\`, `..`,
 * control or other special characters), since the stamp / extension may come from a camera's file list.
 */
fun captureFileName(camera: String, stamp: String, ext: String): String {
    val safe = camera.map { if (it.isLetterOrDigit() || it == '-' || it == '_') it else '_' }.joinToString("").trim('_').take(40).ifEmpty { "camera" }
    val safeStamp = stamp.map { if (it.isLetterOrDigit() || it == '-' || it == '_' || it == '.') it else '_' }.joinToString("")
        .replace(Regex("\\.{2,}"), "_").trim('.').take(80).ifEmpty { "file" }
    val safeExt = ext.filter { it.isLetterOrDigit() && it.code < 128 }.take(8).ifEmpty { "bin" }
    return "CamHub_${safe}_$safeStamp.$safeExt"
}
