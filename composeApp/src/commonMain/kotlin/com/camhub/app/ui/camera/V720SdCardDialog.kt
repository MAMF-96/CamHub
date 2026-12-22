package com.camhub.app.ui.camera

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AssistChip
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.camhub.app.integration.camera.v720.V720SdFile
import com.camhub.app.integration.camera.v720.V720SdTransfer
import com.camhub.app.integration.camera.v720.V720Stream
import com.camhub.app.media.MediaSaver
import com.camhub.app.media.captureFileName
import com.camhub.app.media.AVI_MIME
import com.camhub.app.integration.camera.runCatchingCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Recordings grouped date → hour, newest first (for the SD card list). */
fun groupSdFiles(files: List<V720SdFile>): List<Pair<Int, List<Pair<Int, List<V720SdFile>>>>> =
    files.groupBy { it.date }.toList().sortedByDescending { it.first }.map { (date, inDay) ->
        date to inDay.groupBy { it.hour }.toList().sortedByDescending { it.first }.map { (h, l) -> h to l.sortedByDescending { it.minute } }
    }

private fun formatBytes(b: Long): String = when {
    b >= 1_048_576 -> "${(b * 10 / 1_048_576) / 10.0} MB"
    b >= 1024 -> "${b / 1024} KB"
    else -> "$b B"
}

/**
 * The V720's SD card: recordings listed via the camera's own protocol (one AVI per minute, `/YYYYMMDD/HH/MM.avi`),
 * tap one to download it to the app's movies folder. Live view and the camera's SD recording pause meanwhile.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun V720SdCardDialog(stream: V720Stream, cameraName: String, arabic: Boolean, onDismiss: () -> Unit, onNotice: (CaptureNotice) -> Unit) {
    val scope = rememberCoroutineScope()
    val sd by stream.sdState.collectAsState()
    var files by remember { mutableStateOf<List<V720SdFile>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var downloading by remember { mutableStateOf<V720SdFile?>(null) }
    var progress by remember { mutableStateOf<V720SdTransfer.Progress?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }

    LaunchedEffect(reload) {
        files = null; error = null
        try {
            runCatchingCancellable { stream.refreshSdStatus() }
            files = stream.listSdFiles()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            error = e.message ?: "SD error"
        }
    }

    fun download(f: V720SdFile) {
        if (downloading != null) return
        downloading = f; progress = null
        job = scope.launch {
            try {
                stream.downloadSdFile(f).collect { t ->
                    when (t) {
                        is V720SdTransfer.Progress -> progress = t
                        is V720SdTransfer.Done -> {
                            val saved = try {
                                runCatchingCancellable {
                                    MediaSaver.saveVideo(captureFileName(cameraName, "SD_${f.name}", "avi"), AVI_MIME) { sink -> t.temp.readAll { b, n -> sink(b, 0, n) } }
                                }
                            } finally {
                                t.temp.delete()
                            }
                            onNotice(saved.toNotice(arabic, if (arabic) "التسجيل ${f.dateLabel} ${f.timeLabel}" else "Recording ${f.dateLabel} ${f.timeLabel}"))
                        }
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
        Surface(Modifier.widthIn(max = 560.dp).fillMaxWidth(0.94f).heightIn(max = 640.dp), shape = RoundedCornerShape(24.dp)) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (arabic) "بطاقة SD في الكاميرا" else "Camera SD card", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    IconButton(enabled = downloading == null && files != null, onClick = { reload++ }) { Icon(Icons.Rounded.Refresh, if (arabic) "تحديث" else "Refresh") }
                    IconButton(onClick = { job?.cancel(); onDismiss() }) { Icon(Icons.Rounded.Close, if (arabic) "إغلاق" else "Close") }
                }
                Text(
                    when (sd.present) {
                        true -> if (arabic) "البطاقة: موجودة" else "Card: inserted"
                        false -> if (arabic) "البطاقة: غير موجودة أو غير مقروءة" else "Card: not detected"
                        null -> if (arabic) "البطاقة: غير معروف" else "Card: status unknown"
                    } + (sd.recording?.let { if (it) (if (arabic) " · التسجيل على البطاقة يعمل" else " · recording to card") else (if (arabic) " · التسجيل على البطاقة متوقف" else " · card recording off") } ?: ""),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    if (arabic) "أثناء تصفح البطاقة يتوقف البث المباشر، وأثناء التنزيل توقف الكاميرا تسجيلها على البطاقة مؤقتاً."
                    else "Live view pauses while the card is browsed, and the camera pauses its own SD recording while a file downloads.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val dl = downloading
                if (dl != null) {
                    val p = progress
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text((if (arabic) "تنزيل " else "Downloading ") + "${dl.dateLabel} ${dl.timeLabel}" +
                            (p?.let { " · ${formatBytes(it.received)}" + (it.total?.let { t -> " / ${formatBytes(t)}" } ?: "") } ?: ""),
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
                    list.isEmpty() -> Text(if (arabic) "لا توجد تسجيلات على البطاقة" else "No recordings on the card", style = MaterialTheme.typography.bodyMedium)
                    else -> {
                        val groups = remember(list) { groupSdFiles(list) }
                        Text((if (arabic) "التسجيلات: " else "Recordings: ") + list.size + (if (arabic) " (ملف لكل دقيقة)" else " (one file per minute)"), style = MaterialTheme.typography.labelMedium)
                        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            groups.forEach { (date, hours) ->
                                item(key = "d$date") {
                                    Text(hours.first().second.first().dateLabel, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 6.dp))
                                }
                                items(hours, key = { "h$date-${it.first}" }) { (hour, inHour) ->
                                    Column {
                                        Text("${hour.toString().padStart(2, '0')}:00", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            inHour.forEach { f ->
                                                AssistChip(enabled = downloading == null, onClick = { download(f) }, label = { Text(f.timeLabel) })
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
