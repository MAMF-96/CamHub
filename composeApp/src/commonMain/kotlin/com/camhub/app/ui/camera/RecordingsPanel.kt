package com.camhub.app.ui.camera

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.camhub.app.integration.camera.CameraRecordings
import com.camhub.app.integration.camera.RecordedPart
import com.camhub.app.integration.camera.RecorderDisk
import com.camhub.app.integration.camera.runCatchingCancellable
import com.camhub.app.ui.components.FilledTonalButton
import com.camhub.app.ui.components.TextButton
import com.camhub.app.ui.theme.HomeColors
import kotlinx.datetime.Clock
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.datetime.todayIn

/** A recording on the screen in place of the live picture. */
/** What a recorder kept, from [from] on; [address] is where it plays from a given time. */
class Replay(val from: LocalDateTime, private val parts: List<RecordedPart>, val address: (LocalDateTime) -> String) {
    /** The time of day after [playedMs] of it: the recorder jumps over gaps without a word. */
    fun at(playedMs: Long): LocalDateTime {
        var now = from.time.toMillisecondOfDay().toLong()
        var left = playedMs
        for (p in parts) {
            val end = p.to.time.toMillisecondOfDay().toLong()
            if (end <= now) continue
            now = maxOf(now, p.from.time.toMillisecondOfDay().toLong())
            if (left <= end - now) return on(now + left)
            left -= end - now
            now = end
        }
        return on(now)
    }
    private fun on(ms: Long) = LocalDateTime(from.date, LocalTime.fromMillisecondOfDay(ms.coerceAtMost(86_399_000).toInt()))
}

private fun LocalTime.short() = "${hour.toString().padStart(2, '0')}:${minute.toString().padStart(2, '0')}"
private const val DAY = 86_400

/** What a day line touched at [second] plays: from there, or from the next piece when nothing was recorded then. */
internal fun startAt(parts: List<RecordedPart>, second: Int): LocalDateTime? =
    parts.firstOrNull { it.to.time.toSecondOfDay() > second }?.let { p -> if (p.from.time.toSecondOfDay() >= second) p.from else LocalDateTime(p.from.date, LocalTime.fromSecondOfDay(second)) }

/** The recorder's own recordings: a day, a line with what there is, and its pieces. [seconds]: how far the video on the screen is. */
@Composable
fun RecordingsPanel(recordings: CameraRecordings, playing: Replay?, seconds: Long, arabic: Boolean, onPlay: (Replay?) -> Unit) {
    val today = remember { Clock.System.todayIn(TimeZone.currentSystemDefault()) }
    var day by remember(recordings) { mutableStateOf(playing?.from?.date ?: today) }
    var again by remember { mutableIntStateOf(0) }
    var parts by remember(recordings) { mutableStateOf<List<RecordedPart>?>(null) }
    var error by remember(recordings) { mutableStateOf<String?>(null) }
    var disks by remember(recordings) { mutableStateOf(emptyList<RecorderDisk>()) }
    LaunchedEffect(recordings, day, again) {
        parts = null; error = null
        runCatchingCancellable { recordings.of(day) }.onSuccess { parts = it }.onFailure { error = it.message ?: it::class.simpleName ?: "?" }
    }
    LaunchedEffect(recordings) { disks = runCatchingCancellable { recordings.disks() }.getOrDefault(emptyList()) }
    val hint = MaterialTheme.colorScheme.onSurfaceVariant
    val list = parts
    fun play(from: LocalDateTime) { list?.lastOrNull()?.let { onPlay(Replay(from, list) { at -> recordings.play(at, it.to) }) } }
    val now = playing?.takeIf { it.from.date == day }?.let { it.at(seconds * 1000).time.toSecondOfDay() }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { day = day.minus(1, DateTimeUnit.DAY) }) { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowLeft, if (arabic) "اليوم السابق" else "Day before") }
            Text(if (day == today) (if (arabic) "اليوم" else "Today") else "$day", Modifier.weight(1f), textAlign = TextAlign.Center, fontWeight = FontWeight.SemiBold)
            IconButton(enabled = day < today, onClick = { day = day.plus(1, DateTimeUnit.DAY) }) { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, if (arabic) "اليوم التالي" else "Day after") }
        }
        when {
            error != null -> Row(verticalAlignment = Alignment.CenterVertically) {
                Text((if (arabic) "تعذّرت قراءة التسجيلات: " else "Couldn't read the recordings: ") + error, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { again++ }) { Text(if (arabic) "أعد المحاولة" else "Try again") }
            }
            list == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            list.isEmpty() -> Text(if (arabic) "لا تسجيلات في هذا اليوم" else "Nothing recorded on this day", style = MaterialTheme.typography.bodySmall, color = hint)
            else -> {
                DayLine(list, now, if (arabic) "خط اليوم: اضغط على وقت لتشغيله" else "The day as a line: tap a time to play it") { s -> startAt(list, s)?.let(::play) }
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    itemsIndexed(list) { _, p ->
                        val on = now != null && now >= p.from.time.toSecondOfDay() && now < p.to.time.toSecondOfDay()
                        FilterChip(selected = on, onClick = { play(p.from) }, label = {
                            Text("${p.from.time.short()}–${p.to.time.short()}" + if (p.event) (if (arabic) " · حركة" else " · motion") else "")
                        })
                    }
                }
            }
        }
        if (playing != null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            FilledTonalButton(onClick = { onPlay(null) }) { Text(if (arabic) "العودة إلى البث المباشر" else "Back to live") }
            if (now != null && list != null) {
                TextButton(onClick = { startAt(list, (now - 30).coerceAtLeast(0))?.let(::play) }) { Text(if (arabic) "−٣٠ ث" else "−30 s") }
                TextButton(onClick = { startAt(list, now + 30)?.let(::play) }) { Text(if (arabic) "+٣٠ ث" else "+30 s") }
            }
        }
        disks.takeIf { it.isNotEmpty() }?.let { l ->
            Text(
                l.joinToString(" · ") { d -> (if (arabic) "قرص المسجل " else "Recorder disk ") + "${d.totalGb} GB" + (d.problem?.let { ": $it" } ?: if (arabic) "، يعمل" else ", working") },
                style = MaterialTheme.typography.bodySmall, color = if (l.any { it.problem != null }) MaterialTheme.colorScheme.error else hint,
            )
        }
    }
}

/** Midnight to midnight, always left to right like a clock's digits. */
@Composable
private fun DayLine(parts: List<RecordedPart>, now: Int?, what: String, onTouch: (second: Int) -> Unit) {
    val plain = MaterialTheme.colorScheme.primary
    val muted = Color.White.copy(alpha = 0.12f)
    Column(Modifier.fillMaxWidth()) {
        Canvas(
            Modifier.fillMaxWidth().height(48.dp).semantics { contentDescription = what }
                .pointerInput(parts) { detectTapGestures { at -> onTouch((at.x / size.width * DAY).toInt().coerceIn(0, DAY - 1)) } },
        ) {
            val top = size.height * 0.25f
            val high = size.height * 0.5f
            drawRoundRect(muted, Offset(0f, top), Size(size.width, high), CornerRadius(6f))
            parts.forEach { p ->
                val x = p.from.time.toSecondOfDay() * size.width / DAY
                drawRect(if (p.event) HomeColors.Coral else plain, Offset(x, top), Size((p.to.time.toSecondOfDay() * size.width / DAY - x).coerceAtLeast(2f), high))
            }
            if (now != null) drawRect(Color.White, Offset(now * size.width / DAY - 1.5f, 0f), Size(3f, size.height))
        }
        androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalLayoutDirection provides androidx.compose.ui.unit.LayoutDirection.Ltr) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                listOf("0:00", "6:00", "12:00", "18:00", "24:00").forEach { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        }
    }
}
