package com.camhub.app.guard

import com.camhub.app.integration.camera.CameraAlarm
import com.camhub.app.integration.camera.CameraAlarms
import com.camhub.app.integration.camera.CameraFrame
import com.camhub.app.integration.camera.runCatchingCancellable
import com.camhub.app.media.AVI_MIME
import com.camhub.app.media.AviMjpegWriter
import com.camhub.app.media.JpegTools
import com.camhub.app.media.MediaLibrary
import com.camhub.app.media.MediaSaver
import com.camhub.app.media.SavedMedia
import com.camhub.app.media.TempMediaFile
import com.camhub.app.media.captureFileName
import com.camhub.app.media.captureStamp
import com.camhub.app.media.dateStamp
import com.camhub.app.media.finishedJpeg
import com.camhub.app.media.localTime
import com.camhub.app.media.saveAvi
import com.camhub.app.model.IntegrationConfig
import com.camhub.app.model.PictureLook
import com.camhub.app.model.SmartDevice
import com.camhub.app.platform.SystemNotifier
import com.camhub.app.platform.currentTimeMillis
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** What the guard is doing with one camera right now. */
data class GuardStatus(
    val motionClip: Boolean = false,
    val timedClip: Boolean = false,
    /** Why something could not be saved. */
    val problem: String? = null,
    /** Why there is no picture at the moment. */
    val noPicture: String? = null,
)

/**
 * Watches cameras without anybody looking: motion alerts with a clip, recording at set hours, time-lapse, and deleting
 * old automatic videos. Works as long as the app's process lives (a foreground service keeps it alive while [active]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CameraGuard(
    private val scope: CoroutineScope,
    private val store: GuardStore,
    private val cameras: StateFlow<List<SmartDevice>>,
    private val configs: StateFlow<List<IntegrationConfig>>,
    /** Pictures of a camera, or null when it has none to watch. */
    private val frames: (SmartDevice) -> Flow<CameraFrame>?,
    /** Microphone of a camera, or null when it has none. */
    private val sounds: (SmartDevice) -> Flow<ShortArray>? = { null },
    private val notifier: SystemNotifier,
    private val arabic: () -> Boolean,
    private val times: GuardTimes = GuardTimes(),
) {
    private val _status = MutableStateFlow<Map<String, GuardStatus>>(emptyMap())
    val status: StateFlow<Map<String, GuardStatus>> = _status.asStateFlow()

    /** Cameras that are added, not paused, and have something to do. */
    private fun busy(s: GuardSettings, c: List<IntegrationConfig>): Map<String, CameraWatch> {
        val on = c.filter { it.enabled }.map { it.id }.toSet()
        return s.cameras.filter { (id, w) -> w.active && id.substringBefore(':') in on }
    }
    private val busy: StateFlow<Map<String, CameraWatch>> = combine(store.settings, configs, ::busy)
        .stateIn(scope, SharingStarted.Eagerly, busy(store.settings.value, configs.value))

    /** True while any camera is watched. Right from the first read: a restarted service decides by it whether to stay. */
    val active: StateFlow<Boolean> = busy.map { it.isNotEmpty() }.stateIn(scope, SharingStarted.Eagerly, busy.value.isNotEmpty())

    private val lapses = LapseRecorder(store)

    fun start() {
        each({ it.watches }, ::watch) { id -> _status.update { it - id } }
        each({ it.listens }, ::listen)
        // A time-lapse switched off, or whose camera was removed (maybe while the app was closed), becomes a video.
        scope.launch {
            combine(store.settings, configs) { s, c ->
                val added = c.map { it.id }.toSet()
                store.lapses.keys.filter { s.cameras[it]?.timelapse != true || it.substringBefore(':') !in added }
            }.distinctUntilChanged().collect { it.forEach { id -> finishTimelapse(id) } }
        }
        scope.launch { while (true) { deleteOld(); delay(3_600_000) } }
    }

    /** Runs [work] for the cameras that [want] it, as long as they do. */
    private fun each(want: (CameraWatch) -> Boolean, work: suspend (String) -> Unit, ended: (String) -> Unit = {}) = scope.launch {
        val jobs = HashMap<String, Job>()
        busy.map { m -> m.filterValues(want).keys }.distinctUntilChanged().collect { ids ->
            (jobs.keys - ids).forEach { id -> jobs.remove(id)?.cancelAndJoin(); ended(id) }
            (ids - jobs.keys).forEach { id -> jobs[id] = scope.launch { work(id) } }
        }
    }

    /** What the camera tells by itself. No pictures are fetched until it does. */
    private suspend fun listen(id: String) {
        val last = HashMap<CameraAlarm, Long>()
        CameraAlarms.observe(id).flatMapLatest { it?.alarms ?: emptyFlow() }.collect { alarm ->
            val cfg = store.settings.value.cameras[id] ?: return@collect
            val now = currentTimeMillis()
            if (!(if (alarm == CameraAlarm.RING) cfg.ring else cfg.told) || now - (last[alarm] ?: 0) < (if (alarm == CameraAlarm.RING) times.ringEveryMs else times.alertEveryMs)) return@collect
            last[alarm] = now
            scope.launch { runCatchingCancellable { told(id, alarm, now) } }
        }
    }

    private suspend fun told(id: String, alarm: CameraAlarm, now: Long) {
        val d = cameras.value.firstOrNull { it.id == id }
        val name = d?.name ?: "camera"
        val ar = arabic()
        val time = dateStamp(now).substringAfter(' ')
        fun show(picture: ByteArray?) = notifier.notify(
            if (alarm == CameraAlarm.RING) (if (ar) "شخص عند الباب: $name" else "Somebody at the door: $name") else if (ar) "حركة: $name" else "Motion: $name",
            if (ar) "الساعة $time" else "At $time", tag = (if (alarm == CameraAlarm.RING) "ring:" else "motion:") + id, image = picture,
        )
        // Nobody waits at the door for a picture.
        if (alarm == CameraAlarm.RING) show(null)
        val shot = d?.let(frames)?.let { f -> withTimeoutOrNull(8_000) { f.filterIsInstance<CameraFrame.Picture>().first() } }?.jpeg
        if (shot != null) show(finishedJpeg(shot, lookOf(id), now.takeIf { store.settings.value.stamp }))
        else if (alarm != CameraAlarm.RING) show(null)
    }

    /** Turns the pictures collected so far into a video; the next picture starts a new one. Null when there was nothing to save. */
    suspend fun finishTimelapse(id: String): Result<SavedMedia>? = lapses.finish(id)?.onFailure { problem(id, it) }

    private fun problem(id: String, e: Throwable?) = _status.update { it + (id to (it[id] ?: GuardStatus()).copy(problem = e?.let { x -> x.message ?: x::class.simpleName })) }

    /** An error (out of memory, a picture the codec chokes on…) must neither end the app nor the watching. */
    private suspend fun watch(id: String) {
        while (true) { runCatchingCancellable { Watcher(id).run() }.onFailure { problem(id, it) }; delay(5_000) }
    }

    private fun lookOf(id: String) = cameras.value.firstOrNull { it.id == id }?.look ?: PictureLook()

    private suspend fun deleteOld() = runCatchingCancellable {
        val s = store.settings.value
        if (s.keepDays > 0 || s.keepGb > 0) expiredRecordings(MediaLibrary.list(), currentTimeMillis(), s.keepDays, s.keepGb).forEach { MediaLibrary.delete(it) }
    }

    private sealed interface Event { val at: Long }
    private class Sound(val pcm: ShortArray, override val at: Long) : Event
    private inner class Shot(val jpeg: ByteArray, override val at: Long, val look: PictureLook) : Event {
        /** As it goes into a video; drawn once however many videos take it, and not at all when none does. */
        val stamped: ByteArray by lazy { finishedJpeg(jpeg, look, at.takeIf { store.settings.value.stamp }) }
    }

    private class Clip(val fileName: String, val startedAt: Long) {
        private val temp: TempMediaFile = MediaSaver.newTempFile()
        private val writer = AviMjpegWriter(temp, withAudio = true)
        val full: Boolean get() = writer.bytesWritten > AviMjpegWriter.MAX_BYTES
        fun add(e: Event) = when (e) { is Shot -> writer.addVideoFrame(e.stamped, e.at); is Sound -> writer.addAudio(e.pcm, e.at) }
        suspend fun save(): Result<SavedMedia> = try { runCatchingCancellable { MediaSaver.saveAvi(fileName, writer) } } finally { temp.delete() }
    }

    private inner class Watcher(private val id: String) {
        private val detector = MotionDetector()
        private val before = ArrayDeque<Event>()
        private var motionClip: Clip? = null
        private var timedClip: Clip? = null
        private var lastKept = 0L
        private var lastLook = 0L
        private var lastMotion = 0L
        private var lastAlert = 0L
        private var lastLapse = 0L
        /** After a failed write (disk full…): no new video before this time. */
        private var retryAt = 0L
        private var name = "camera"
        private var look: PictureLook? = null

        suspend fun run() = coroutineScope {
            val inbox = Channel<Event>(128, BufferOverflow.DROP_OLDEST)
            launch {
                cameras.map { l -> l.firstOrNull { it.id == id } }
                    .distinctUntilChanged { a, b -> a?.isOnline == b?.isOnline && a?.name == b?.name && a?.streamUrl == b?.streamUrl && a?.snapshotUrl == b?.snapshotUrl && a?.streamKind == b?.streamKind && a?.hasAudio == b?.hasAudio }
                    .collectLatest { d -> coroutineScope {
                        name = d?.name ?: name
                        val on = d?.takeIf { it.isOnline } ?: return@coroutineScope
                        val pictures = frames(on) ?: return@coroutineScope
                        launch { sounds(on)?.collect { if (store.settings.value.sound) inbox.trySend(Sound(it, currentTimeMillis())) } }
                        pictures.collect { f ->
                            when (f) { is CameraFrame.Picture -> { inbox.trySend(Shot(f.jpeg, currentTimeMillis(), lookOf(id))); noPicture(null) }; is CameraFrame.Problem -> noPicture(f.message) }
                        }
                    } }
            }
            try {
                // The timeout ends clips on time when the camera went away.
                while (true) step(withTimeoutOrNull(1_000) { inbox.receive() })
            } finally {
                close(motionClip); motionClip = null
                close(timedClip); timedClip = null
            }
        }

        private fun noPicture(why: String?) = _status.update { m -> val old = m[id] ?: GuardStatus(); if (old.noPicture == why) m else m + (id to old.copy(noPicture = why)) }

        private suspend fun step(event: Event?) {
            val shot = event as? Shot
            val cfg = store.settings.value.cameras[id] ?: return
            val now = currentTimeMillis()
            if (event is Sound) {
                motionClip = write(motionClip, event)
                timedClip = write(timedClip, event)
                if (cfg.motion) { before.addLast(event); forgetOld(now) }
            }
            if (shot != null && look != shot.look) {
                // Turned meanwhile: one video cannot hold pictures of two shapes.
                if (look != null) {
                    close(motionClip); motionClip = null
                    close(timedClip); timedClip = null
                    before.clear()
                }
                look = shot.look
            }
            if (shot != null && now - lastKept >= KEEP_EVERY_MS) {
                lastKept = now
                if (cfg.motion && now - lastLook >= LOOK_EVERY_MS) {
                    lastLook = now
                    val moved = JpegTools.luma(shot.jpeg, MotionDetector.W, MotionDetector.H)?.let { detector.accept(it, cfg.sensitivity) } == true
                    if (moved) { lastMotion = now; if (motionClip == null) motionStarted(shot, now) }
                }
                if (timedClip == null && now >= retryAt && cfg.recordsAt(localTime(now).run { hour * 60 + minute })) timedClip = open(AutoKind.TIMED, now)
                motionClip = write(motionClip, shot)
                timedClip = write(timedClip, shot)
                before.addLast(shot)
                forgetOld(now)
                if (cfg.timelapse && now - lastLapse >= cfg.timelapseSeconds * 1000L && now >= retryAt) {
                    lastLapse = now
                    lapses.add(id, name, shot.look, shot.stamped, now).onFailure { retryAt = now + RETRY_MS; problem(id, it) }
                }
            }
            motionClip?.let { if (!cfg.motion || it.full || now - lastMotion > times.afterMotionMs || now - it.startedAt > times.longestMotionMs) { close(it); motionClip = null } }
            timedClip?.let { if (it.full || now - it.startedAt > times.partMs || !cfg.recordsAt(localTime(now).run { hour * 60 + minute })) { close(it); timedClip = null } }
            _status.update { m ->
                val old = m[id] ?: GuardStatus()
                val new = old.copy(motionClip = motionClip != null, timedClip = timedClip != null)
                if (new == m[id]) m else m + (id to new)
            }
        }

        private fun forgetOld(now: Long) { while (before.isNotEmpty() && now - before.first().at > times.beforeMotionMs) before.removeFirst() }

        private fun motionStarted(shot: Shot, now: Long) {
            if (now >= retryAt) motionClip = open(AutoKind.MOTION, now)
            for (s in before) motionClip = write(motionClip, s)
            if (now - lastAlert < times.alertEveryMs) return
            lastAlert = now
            val ar = arabic()
            val time = dateStamp(now).substringAfter(' ')
            notifier.notify(if (ar) "حركة: $name" else "Motion: $name", if (ar) "الساعة $time" else "At $time", tag = "motion:$id", image = shot.stamped)
        }

        private fun open(kind: AutoKind, now: Long): Clip? = runCatching { Clip(captureFileName(name, captureStamp(now) + "-" + kind.tag, "avi"), now) }
            .onFailure { retryAt = now + RETRY_MS; problem(id, it) }.getOrNull()

        /** Adds [e]; on a write error saves what is there and gives up on the clip. */
        private fun write(clip: Clip?, e: Event): Clip? {
            if (clip == null) return null
            return runCatching { clip.add(e); clip }.getOrElse { retryAt = e.at + RETRY_MS; problem(id, it); close(clip); null }
        }

        /** Saving a long clip takes seconds: done on the side, so no picture is missed and a stopped watcher still saves. */
        private fun close(clip: Clip?) {
            if (clip == null) return
            scope.launch { clip.save().let { problem(id, it.exceptionOrNull()) }; deleteOld() }
        }
    }

    private companion object {
        /** 5 pictures a second are enough to see what happened, at a third of the size. */
        const val KEEP_EVERY_MS = 190L
        const val LOOK_EVERY_MS = 300L
        const val RETRY_MS = 60_000L
    }
}

/** How long the pieces are; shorter in tests. */
class GuardTimes(
    val beforeMotionMs: Long = 3_000,
    val afterMotionMs: Long = 10_000,
    val longestMotionMs: Long = 300_000,
    val alertEveryMs: Long = 60_000,
    val ringEveryMs: Long = 10_000,
    /** Timed recording is cut into parts, so a phone switched off loses minutes, not the day. */
    val partMs: Long = 600_000,
)

/**
 * Collects time-lapse pictures, one video per camera and day. They go to a file that outlives the process, and are picked
 * up again on the next start.
 */
internal class LapseRecorder(private val store: GuardStore) {
    private class Open(val file: TempMediaFile, val writer: AviMjpegWriter)
    private val open = HashMap<String, Open>()
    private val lock = Mutex()

    private fun file(id: String): Open = open.getOrPut(id) {
        val f = MediaSaver.keptFile("timelapse-" + id.map { if (it.isLetterOrDigit()) it else '_' }.joinToString("") + ".movi")
        Open(f, AviMjpegWriter(f, withAudio = false).apply { resume(FRAME_MS) })
    }

    suspend fun add(id: String, camera: String, look: PictureLook, jpeg: ByteArray, now: Long): Result<Unit> = lock.withLock {
        runCatchingCancellable {
            store.lapses[id]?.let { if (it.look != look || localTime(it.startedMs).date != localTime(now).date || file(id).writer.bytesWritten > AviMjpegWriter.MAX_BYTES) save(id) }
            if (id !in store.lapses) store.lapses += id to OpenLapse(camera, now, look)
            file(id).writer.run { addVideoFrame(jpeg, videoFrames * FRAME_MS) }
        }
    }

    suspend fun finish(id: String): Result<SavedMedia>? = lock.withLock { runCatchingCancellable { save(id) }.let { r -> if (r.isSuccess && r.getOrNull() == null) null else r.map { it!! } } }

    /** The pictures are only let go once the video is written. */
    private suspend fun save(id: String): SavedMedia? {
        val info = store.lapses[id] ?: return null
        val o = file(id)
        val saved = if (o.writer.videoFrames < 2) null
        else MediaSaver.saveAvi(captureFileName(info.camera, captureStamp(info.startedMs) + "-" + AutoKind.TIMELAPSE.tag, "avi"), o.writer)
        open.remove(id)
        o.file.delete()
        store.lapses -= id
        return saved
    }

    private companion object { const val FRAME_MS = 40L }
}
