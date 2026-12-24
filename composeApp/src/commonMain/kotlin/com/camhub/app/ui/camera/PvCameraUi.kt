package com.camhub.app.ui.camera

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import com.camhub.app.ui.components.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.camhub.app.integration.camera.pv.NvtEventType
import com.camhub.app.integration.camera.pv.PvFile
import com.camhub.app.integration.camera.pv.PvTransfer
import com.camhub.app.integration.camera.CameraFiles
import com.camhub.app.integration.camera.pv.PvNotice
import com.camhub.app.integration.camera.runCatchingCancellable
import com.camhub.app.media.MediaSaver
import com.camhub.app.media.captureFileName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** App-snackbar text for a PV camera event, or null when it is not worth telling (our own record command, battery tick). */
fun pvNoticeText(n: PvNotice, arabic: Boolean): Pair<String, Boolean>? {
    val c = n.cameraName
    return when (n.event.type) {
        NvtEventType.RECORD_STARTED -> if (n.fromApp) null else (if (arabic) "$c: بدأ التسجيل من زر الكاميرا" else "$c: recording started on the camera") to false
        NvtEventType.RECORD_STOPPED -> if (n.fromApp) null else (if (arabic) "$c: توقف التسجيل على الكاميرا" else "$c: recording stopped on the camera") to false
        NvtEventType.SD_FULL -> (if (arabic) "$c: بطاقة SD ممتلئة" else "$c: SD card is full") to true
        NvtEventType.BATTERY_LOW -> (if (arabic) "$c: البطارية منخفضة — ستتوقف الكاميرا" else "$c: battery low — the camera is shutting down") to true
        NvtEventType.DISCONNECT -> (if (arabic) "$c: أغلقت الكاميرا الاتصال" else "$c: the camera closed the connection") to true
        NvtEventType.BATTERY_CHANGED, NvtEventType.OTHER -> null
    }
}

fun formatBytesShort(b: Long): String = when {
    b >= 1_073_741_824 -> "${(b * 10 / 1_073_741_824) / 10.0} GB"
    b >= 1_048_576 -> "${(b * 10 / 1_048_576) / 10.0} MB"
    b >= 1024 -> "${b / 1024} KB"
    else -> "$b B"
}

/** Battery level label for `cmd=3019`. */
fun pvBatteryLabel(level: Int?, arabic: Boolean): String = when (level) {
    0 -> if (arabic) "ممتلئة" else "full"
    1 -> if (arabic) "متوسطة" else "medium"
    2 -> if (arabic) "منخفضة" else "low"
    3 -> if (arabic) "فارغة" else "empty"
    4 -> if (arabic) "قيد الشحن" else "charging"
    null -> if (arabic) "غير معروف" else "unknown"
    else -> "#$level"
}

/**
 * Saves a downloaded SD file into the app's photos / movies, then deletes the temp file. The camera-supplied name is
 * sanitized by [captureFileName]; photos are loaded into memory only up to [PvTransfer.Done.MAX_IN_MEMORY].
 */
suspend fun savePvDownload(done: PvTransfer.Done, cameraName: String) = try {
    val f = done.file
    val leaf = f.name.substringAfterLast('/').substringAfterLast('\\')
    val base = leaf.substringBeforeLast('.')
    val ext = leaf.substringAfterLast('.', "bin").lowercase()
    if (f.isPhoto) MediaSaver.savePhoto(captureFileName(cameraName, "SD_$base", ext), done.readBytes(PvTransfer.Done.MAX_IN_MEMORY))
    else MediaSaver.saveVideo(captureFileName(cameraName, "SD_$base", ext), f.mime) { sink -> done.temp.readAll { b, n -> sink(b, 0, n) } }
} finally {
    done.temp.delete()
}

/**
 * A PV or GoPro camera's SD card: every file (`cmd=3015`), newest first, with size, locked badge and a thumbnail where the
 * firmware serves one (`cmd=4001`). Download streams the file over HTTP into the app's media folder; delete asks first.
 */
@Composable
fun PvSdCardDialog(cam: CameraFiles, cameraName: String, arabic: Boolean, onDismiss: () -> Unit, onNotice: (CaptureNotice) -> Unit) {
    val scope = rememberCoroutineScope()
    var files by remember { mutableStateOf<List<PvFile>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var downloading by remember { mutableStateOf<PvFile?>(null) }
    var progress by remember { mutableStateOf<PvTransfer.Progress?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    var confirmDelete by remember { mutableStateOf<PvFile?>(null) }
    // Thumbnails are optional (cmd=4001 is unverified): give up on all of them only after 3 failures in a row.
    var thumbsWork by remember { mutableStateOf(true) }
    var thumbFailures by remember { mutableIntStateOf(0) }
    val thumbGate = remember { Semaphore(2) }

    LaunchedEffect(reload) {
        files = null; error = null
        try { files = cam.listFiles() } catch (e: CancellationException) { throw e } catch (e: Throwable) { error = e.message ?: "SD error" }
    }

    fun download(f: PvFile) {
        if (downloading != null) return
        downloading = f; progress = null
        job = scope.launch {
            try {
                cam.download(f).collect { t ->
                    when (t) {
                        is PvTransfer.Progress -> progress = t
                        is PvTransfer.Done -> onNotice(runCatchingCancellable { savePvDownload(t, cameraName) }.toNotice(arabic, f.name))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                onNotice(CaptureNotice((if (arabic) "فشل التنزيل: " else "Download failed: ") + (e.message ?: ""), isError = true))
            } finally {
                downloading = null; progress = null; job = null
            }
        }
    }

    Dialog(onDismissRequest = { job?.cancel(); onDismiss() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.widthIn(max = 560.dp).fillMaxWidth(0.94f).heightIn(max = 680.dp), shape = RoundedCornerShape(24.dp)) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (arabic) "بطاقة SD في الكاميرا" else "Camera SD card", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    IconButton(enabled = downloading == null && files != null, onClick = { reload++ }) { Icon(Icons.Rounded.Refresh, if (arabic) "تحديث" else "Refresh") }
                    IconButton(onClick = { job?.cancel(); onDismiss() }) { Icon(Icons.Rounded.Close, if (arabic) "إغلاق" else "Close") }
                }
                Text(
                    if (arabic) "الصور ومقاطع الفيديو التي التقطتها الكاميرا. إن كانت الكاميرا تسجّل، يتوقف التسجيل لحظة قراءة القائمة ثم يُستأنف."
                    else "Photos and videos taken by the camera. If it is recording, recording pauses for a moment while the list is read.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val dl = downloading
                if (dl != null) {
                    val p = progress
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text((if (arabic) "تنزيل " else "Downloading ") + dl.name +
                            (p?.let { " · ${formatBytesShort(it.received)}" + (it.total?.let { t -> " / ${formatBytesShort(t)}" } ?: "") } ?: ""),
                            style = MaterialTheme.typography.bodyMedium)
                        val total = p?.total
                        if (p != null && total != null && total > 0) LinearProgressIndicator(progress = { (p.received.toFloat() / total).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                        else LinearProgressIndicator(Modifier.fillMaxWidth())
                        TextButton(onClick = { job?.cancel() }) { Text(if (arabic) "إلغاء التنزيل" else "Cancel download") }
                    }
                }
                val list = files
                when {
                    error != null -> Text((if (arabic) "تعذّرت قراءة البطاقة: " else "Couldn't read the card: ") + error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                    list == null -> Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(32.dp)) }
                    list.isEmpty() -> Text(if (arabic) "لا توجد ملفات على البطاقة" else "No files on the card", style = MaterialTheme.typography.bodyMedium)
                    else -> {
                        Text((if (arabic) "الملفات: " else "Files: ") + list.size, style = MaterialTheme.typography.labelMedium)
                        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(list, key = { it.path }) { f ->
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    var thumb by remember(f.path) { mutableStateOf<ImageBitmap?>(null) }
                                    LaunchedEffect(f.path, thumbsWork) {
                                        if (!thumbsWork || thumb != null) return@LaunchedEffect
                                        val bytes = thumbGate.withPermit { cam.thumbnail(f) }
                                        val img = bytes?.let { decodeJpeg(it) }
                                        if (img == null) {
                                            thumbFailures++
                                            if (thumbFailures >= 3) thumbsWork = false
                                        } else {
                                            thumbFailures = 0; thumb = img
                                        }
                                    }
                                    Box(Modifier.size(56.dp).clip(RoundedCornerShape(10.dp)).background(Color.Black), contentAlignment = Alignment.Center) {
                                        val t = thumb
                                        if (t != null) Image(t, null, Modifier.size(56.dp), contentScale = ContentScale.Crop)
                                        else Icon(if (f.isPhoto) Icons.Rounded.Image else Icons.Rounded.Movie, null, tint = Color.White.copy(alpha = 0.7f))
                                    }
                                    Column(Modifier.weight(1f)) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Text(f.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                                            if (f.locked) Icon(Icons.Rounded.Lock, if (arabic) "محمي" else "Locked", Modifier.padding(start = 4.dp).size(16.dp), tint = MaterialTheme.colorScheme.tertiary)
                                        }
                                        Text(listOf(f.time, formatBytesShort(f.size)).filter { it.isNotBlank() }.joinToString(" · ") +
                                            if (f.locked) (if (arabic) " · محمي" else " · locked") else "",
                                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    IconButton(enabled = downloading == null, onClick = { download(f) }) { Icon(Icons.Rounded.Download, if (arabic) "تنزيل" else "Download") }
                                    IconButton(enabled = downloading == null && !f.locked, onClick = { confirmDelete = f }) { Icon(Icons.Rounded.DeleteOutline, if (arabic) "حذف" else "Delete") }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    confirmDelete?.let { f ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text(if (arabic) "حذف الملف من بطاقة الكاميرا؟" else "Delete from the camera's card?") },
            text = { Text(f.name + "\n" + (if (arabic) "لا يمكن التراجع عن الحذف." else "This can't be undone.")) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = null
                    scope.launch {
                        runCatchingCancellable { cam.deleteFile(f) }
                            .onSuccess { files = files?.filterNot { it.path == f.path }; onNotice(CaptureNotice((if (arabic) "تم حذف " else "Deleted ") + f.name)) }
                            .onFailure { onNotice(CaptureNotice((if (arabic) "تعذّر الحذف: " else "Couldn't delete: ") + (it.message ?: ""), isError = true)) }
                    }
                }) { Text(if (arabic) "حذف" else "Delete", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text(if (arabic) "إلغاء" else "Cancel") } },
        )
    }
}
