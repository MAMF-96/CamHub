package com.camhub.app.ui.camera

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.camhub.app.integration.camera.CameraTalk
import com.camhub.app.integration.camera.CameraTalks
import com.camhub.app.integration.camera.v720.ALaw
import com.camhub.app.integration.camera.v720.V720Streams
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Why talk-back could not start or stopped. */
enum class TalkIssue { UNSUPPORTED, PERMISSION, NO_MIC, OFFLINE, FAILED }

/** Press this long before the mic opens, as the vendor app does (200 ms long-press). */
const val TALK_HOLD_MS = 200L

/**
 * Push-to-talk: while [talking], the mic's 80 ms chunks go to the camera's [CameraTalk].
 * Half-duplex: the UI mutes the camera's own audio while [talking].
 */
@Stable
class TalkController(private val scope: CoroutineScope, private val speaker: () -> CameraTalk?) {
    var talking by mutableStateOf(false); private set
    var issue by mutableStateOf<TalkIssue?>(null); private set
    var detail by mutableStateOf<String?>(null); private set
    private var job: Job? = null

    /** Checks platform + permission before a press counts; asks for RECORD_AUDIO when missing (then the user presses again). */
    fun prepare(): Boolean {
        issue = null; detail = null
        if (!micCaptureSupported) { issue = TalkIssue.UNSUPPORTED; return false }
        if (speaker() == null) { issue = TalkIssue.OFFLINE; return false }
        if (!micPermissionGranted()) { issue = TalkIssue.PERMISSION; requestMicPermission(); return false }
        return true
    }

    fun start() {
        if (job != null) return
        val to = speaker() ?: run { issue = TalkIssue.OFFLINE; return }
        talking = true; issue = null; detail = null
        // LAZY: [job] is assigned before the body can run, so the finally below always sees its own job.
        val j = scope.launch(start = CoroutineStart.LAZY) {
            try {
                to.speak(micChunks())
            } catch (e: CancellationException) {
                throw e
            } catch (e: MicUnavailableException) {
                issue = TalkIssue.NO_MIC
            } catch (e: Throwable) {
                issue = TalkIssue.FAILED; detail = e.message
            } finally {
                // Mic gone, send failed or cancelled: never leave the button stuck on "talking". A newer start() owns its own job.
                if (job === coroutineContext[Job]) { job = null; talking = false }
            }
        }
        job = j
        j.start()
    }

    fun stop() {
        job?.cancel(); job = null
        talking = false
    }
}

@Composable
fun rememberTalkController(deviceId: String): TalkController {
    val scope = rememberCoroutineScope()
    val controller = remember(deviceId) { TalkController(scope) {
        // V720: A-law as `cmd 4` frames of the running stream (docs/protocols/v720-talkback.md).
        V720Streams.get(deviceId)?.let { st -> CameraTalk { pcm -> pcm.collect { st.sendTalkFrame(ALaw.encodePcm16le(it)) } } } ?: CameraTalks.get(deviceId)
    } }
    androidx.compose.runtime.DisposableEffect(controller) { onDispose { controller.stop() } }
    return controller
}

/** Hold ≥ [TALK_HOLD_MS] to talk; release to stop. */
fun Modifier.holdToTalk(talk: TalkController, enabled: Boolean = true): Modifier = pointerInput(talk, enabled) {
    if (!enabled) return@pointerInput
    detectTapGestures(onPress = {
        if (!talk.prepare()) return@detectTapGestures
        try {
            coroutineScope {
                val starter = launch { delay(TALK_HOLD_MS); talk.start() }
                tryAwaitRelease()
                starter.cancel()
            }
        } finally {
            // Also runs when the gesture is cancelled (pointerInput restarts because `enabled` flipped, or the node leaves).
            talk.stop()
        }
    })
}

/** Localised one-line explanation of [TalkController.issue] (null when fine). */
fun TalkController.issueText(arabic: Boolean): String? = when (issue) {
    null -> null
    TalkIssue.UNSUPPORTED -> if (arabic) "التحدث غير مدعوم على هذه المنصة بعد" else "Talk-back isn't supported on this platform yet"
    TalkIssue.PERMISSION -> if (arabic) "اسمح بالميكروفون ثم اضغط مطولاً مرة أخرى" else "Allow the microphone, then hold the button again"
    TalkIssue.NO_MIC -> if (arabic) "تعذّر فتح الميكروفون" else "Couldn't open the microphone"
    TalkIssue.OFFLINE -> if (arabic) "الكاميرا غير متصلة" else "Camera not connected"
    TalkIssue.FAILED -> (if (arabic) "فشل الإرسال: " else "Sending failed: ") + (detail ?: "")
}

/** Hold-to-talk mic button. Red while talking. */
@Composable
fun HoldToTalkButton(talk: TalkController, arabic: Boolean, modifier: Modifier = Modifier, enabled: Boolean = true, compact: Boolean = false) {
    // Disabled mid-press (camera went offline, …): end the talk session rather than keep the mic open.
    LaunchedEffect(talk, enabled) { if (!enabled && talk.talking) talk.stop() }
    val label = if (talk.talking) (if (arabic) "جارٍ التحدث…" else "Talking…") else (if (arabic) "اضغط مطولاً للتحدث" else "Hold to talk")
    Surface(
        modifier.holdToTalk(talk, enabled).semantics { contentDescription = label },
        shape = RoundedCornerShape(if (compact) 20.dp else 16.dp),
        color = when {
            !enabled -> MaterialTheme.colorScheme.surfaceVariant
            talk.talking -> Color(0xFFE53935)
            else -> MaterialTheme.colorScheme.secondaryContainer
        },
        contentColor = if (talk.talking) Color.White else MaterialTheme.colorScheme.onSecondaryContainer,
    ) {
        Row(
            Modifier.padding(horizontal = if (compact) 12.dp else 18.dp, vertical = if (compact) 10.dp else 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Rounded.Mic, null, Modifier.size(if (compact) 20.dp else 22.dp))
            if (!compact) Text(label, style = MaterialTheme.typography.labelLarge)
        }
    }
}
