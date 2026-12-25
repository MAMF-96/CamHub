package com.camhub.app.ui.camera

import android.graphics.Bitmap
import android.view.TextureView
import android.graphics.Paint
import android.graphics.ColorMatrixColorFilter
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import androidx.annotation.OptIn
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.ui.PlayerView
import com.camhub.app.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt


/**
 * One ExoPlayer (= one RTSP session) per URL, shared by every view that shows it. Many cameras (Novatek PV cameras in
 * particular) accept a single RTSP client: a second player for the fullscreen dialog hung in "loading" while the inline
 * one still held the session. Views attach to the shared player instead; the player is released [RELEASE_GRACE_MS]
 * after its last view goes away, so handing over inline → fullscreen → inline never reconnects. Main thread only.
 */
@OptIn(UnstableApi::class)
private object SharedPlayers {
    private const val RELEASE_GRACE_MS = 2_000L
    private class Entry(val player: ExoPlayer) { var refs = 0; var pendingRelease: Runnable? = null }
    private val entries = HashMap<String, Entry>()
    private val main = Handler(Looper.getMainLooper())

    fun acquire(context: Context, url: String): ExoPlayer {
        val e = entries.getOrPut(url) { Entry(build(context.applicationContext, url)) }
        e.pendingRelease?.let { main.removeCallbacks(it) }; e.pendingRelease = null
        e.refs++
        return e.player
    }

    fun release(url: String, player: ExoPlayer) {
        val e = entries[url]?.takeIf { it.player === player } ?: run { player.release(); return }
        e.refs--
        if (e.refs > 0) return
        val r = Runnable { if (e.refs <= 0 && entries[url] === e) { entries.remove(url); e.player.release() } }
        e.pendingRelease = r
        main.postDelayed(r, RELEASE_GRACE_MS)
    }

    private fun build(context: Context, url: String) = ExoPlayer.Builder(context).build().apply {
        val item = MediaItem.fromUri(url)
        if (url.startsWith("rtsp://", ignoreCase = true)) {
            // RTSP over TCP: far more reliable through Wi-Fi/NAT than UDP.
            setMediaSource(RtspMediaSource.Factory().setForceUseRtpTcp(true).setTimeoutMs(8_000).setSocketFactory(PlaybackSockets).createMediaSource(item))
        } else {
            setMediaItem(item)
        }
        playWhenReady = true
        prepare()
    }
}

@OptIn(UnstableApi::class)
@Composable
actual fun NativeVideoPlayer(url: String, muted: Boolean, modifier: Modifier, fallbackSnapshotUrl: String?, paused: Boolean, onPosition: ((Long) -> Unit)?, feed: CameraFeed?) {
    val context = LocalContext.current
    var error by remember(url) { mutableStateOf<String?>(null) }
    var buffering by remember(url) { mutableStateOf(true) }
    var attempt by remember(url) { mutableIntStateOf(0) }
    var player by remember(url) { mutableStateOf<ExoPlayer?>(null) }
    DisposableEffect(url) {
        val p = SharedPlayers.acquire(context, url)
        player = p
        buffering = p.playbackState != Player.STATE_READY
        val listener = object : Player.Listener {
            override fun onPlayerError(e: PlaybackException) { error = e.errorCodeName.removePrefix("ERROR_CODE_").replace('_', ' ').lowercase() }
            override fun onPlaybackStateChanged(state: Int) {
                buffering = state == Player.STATE_BUFFERING || state == Player.STATE_IDLE
                if (state == Player.STATE_READY) error = null
            }
        }
        p.addListener(listener)
        onDispose { p.removeListener(listener); player = null; SharedPlayers.release(url, p) }
    }
    val p = player
    val boost = LocalNightBoost.current
    // Background / screen off: stop pulling video (and playing camera audio); resume when visible again.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(p, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> p?.pause()
                Lifecycle.Event.ON_START -> p?.play()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(p, muted) { p?.volume = if (muted) 0f else 1f }
    // The camera asked for its RTSP session to be closed (mode change, record / photo command): stop, then reconnect.
    LaunchedEffect(p, paused) {
        val pl = p ?: return@LaunchedEffect
        if (paused) { pl.stop(); error = null }
        else if (pl.playbackState == Player.STATE_IDLE) { pl.prepare(); pl.play() }
    }
    val tell by rememberUpdatedState(onPosition)
    LaunchedEffect(p, onPosition != null) { while (p != null && onPosition != null) { if (p.playbackState == Player.STATE_READY) tell?.invoke(p.currentPosition); delay(500) } }
    // Auto-retry after network hiccups (camera rebooted, Wi-Fi roam…).
    LaunchedEffect(p, error, attempt, paused) {
        if (p != null && error != null && !paused) { delay(5_000); p.prepare(); attempt++ }
    }
    var view by remember { mutableStateOf<TextureView?>(null) }
    DisposableEffect(feed, p, view) {
        val v = view
        val grab: (suspend (Int, Int) -> ByteArray?)? = if (p == null || v == null) null else { w, h -> jpegOf(v, p, w, h) }
        feed?.grab = grab
        onDispose { if (feed?.grab === grab) feed?.grab = null }
    }
    Box(modifier, contentAlignment = Alignment.Center) {
        if (p != null) AndroidView(
            factory = { ctx ->
                (LayoutInflater.from(ctx).inflate(R.layout.camera_player, null) as PlayerView).also { it.player = p; view = it.videoSurfaceView as? TextureView }
            },
            update = {
                it.player = p
                (it.videoSurfaceView as? TextureView)?.setLayerPaint(if (boost) Paint().apply { colorFilter = ColorMatrixColorFilter(NightBoostMatrix.values) } else null)
            },
            onRelease = { it.player = null; view = null },
            modifier = Modifier.look(LocalPictureLook.current).fillMaxSize(),
        )
        if (error != null && fallbackSnapshotUrl != null) SnapshotView(fallbackSnapshotUrl, 1_000, Modifier.fillMaxSize())
        when {
            paused -> CircularProgressIndicator(color = Color.White.copy(alpha = 0.6f), strokeWidth = 2.dp)
            error != null -> Text(
                "RTSP: $error", color = Color.White,
                modifier = Modifier.align(Alignment.BottomCenter).padding(8.dp),
            )
            buffering -> CircularProgressIndicator(color = Color.White, strokeWidth = 2.dp)
        }
    }
}

/** The picture on [view] as a JPEG of [w] x [h], or as large as the camera sends it; null before the first one. Main thread, except for the packing. */
private suspend fun jpegOf(view: TextureView, player: ExoPlayer, w: Int, h: Int): ByteArray? {
    val v = player.videoSize
    if (v.width <= 0 || v.height <= 0 || !view.isAvailable) return null
    // A video only while it moves, not with the app in the background; a photo also of the last picture of a recording.
    if (if (w > 0) !player.isPlaying else player.playbackState != Player.STATE_READY && player.playbackState != Player.STATE_ENDED) return null
    // Many recorders send a picture squeezed to half its width.
    val picture = if (w > 0) view.getBitmap(w, h) else view.getBitmap((v.width * v.pixelWidthHeightRatio).roundToInt(), v.height)
    return picture?.let { b -> withContext(Dispatchers.Default) { ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 90, it); b.recycle() }.toByteArray() } }
}
