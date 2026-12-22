package com.camhub.app.ui.camera

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/** No bundled RTSP/HLS decoder on this platform yet (no VLC/ffmpeg): snapshots or a hint instead. */
actual val nativeVideoSupported: Boolean = false

@Composable
actual fun NativeVideoPlayer(url: String, muted: Boolean, modifier: Modifier, fallbackSnapshotUrl: String?, paused: Boolean) =
    RtspFallback(url, fallbackSnapshotUrl, modifier)
