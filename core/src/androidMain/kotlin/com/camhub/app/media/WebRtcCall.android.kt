package com.camhub.app.media

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import org.webrtc.AudioTrack
import org.webrtc.AudioTrackSink
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStreamTrack
import org.webrtc.MediaStream
import org.webrtc.DataChannel
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoFrame
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

private val STUN = listOf("stun:stun.kinesisvideo.us-east-1.amazonaws.com:443", "stun:stun.l.google.com:19302", "stun:stun1.l.google.com:19302")
private const val PICTURE_GAP_NS = 66_000_000L
private const val WIDEST = 1280

private val factory: PeerConnectionFactory by lazy {
    PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(AndroidAppContext.context).createInitializationOptions())
    // The app plays the sound itself, like that of every other camera.
    val audio = JavaAudioDeviceModule.builder(AndroidAppContext.context).createAudioDeviceModule().apply { setSpeakerMute(true) }
    PeerConnectionFactory.builder().setAudioDeviceModule(audio).setVideoDecoderFactory(DefaultVideoDecoderFactory(null)).createPeerConnectionFactory()
}

actual fun webRtcCall(events: WebRtcEvents): WebRtcCall = AndroidWebRtcCall(events)

private class AndroidWebRtcCall(private val events: WebRtcEvents) : WebRtcCall {
    /** Compresses; also closes, as WebRTC must not be closed from its own threads. */
    private val worker = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean()
    private val closed = AtomicBoolean()
    private var last = 0L

    private val pc: PeerConnection = factory.createPeerConnection(
        PeerConnection.RTCConfiguration(listOf(PeerConnection.IceServer.builder(STUN).createIceServer())).apply { sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN },
        object : PeerConnection.Observer {
            override fun onIceCandidate(c: IceCandidate) = events.onCandidate(c.sdp, c.sdpMLineIndex)
            override fun onConnectionChange(s: PeerConnection.PeerConnectionState) { if (s == PeerConnection.PeerConnectionState.FAILED) events.onFailed() }
            override fun onTrack(t: RtpTransceiver) {
                when (val track = t.receiver.track()) {
                    is VideoTrack -> track.addSink(::picture)
                    is AudioTrack -> track.addSink(AudioTrackSink { data, bits, rate, channels, frames, _ -> if (bits == 16) sound(data, rate, channels, frames) })
                }
            }
            override fun onSignalingChange(s: PeerConnection.SignalingState) {}
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) {}
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) {}
            override fun onIceCandidatesRemoved(c: Array<out IceCandidate>) {}
            override fun onAddStream(s: MediaStream) {}
            override fun onRemoveStream(s: MediaStream) {}
            override fun onDataChannel(c: DataChannel) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(r: RtpReceiver, s: Array<out MediaStream>) {}
        },
    ) ?: error("No WebRTC on this phone")

    init {
        // "Send" without anything to send: Ring wants both ways.
        pc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV))
        pc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY))
    }

    override suspend fun offer(): String {
        val sdp = suspendCancellableCoroutine { k -> pc.createOffer(Answer({ k.resume(it!!) }, { k.resumeWithException(IllegalStateException(it)) }), MediaConstraints()) }
        suspendCancellableCoroutine { k -> pc.setLocalDescription(Answer({ k.resume(Unit) }, { k.resumeWithException(IllegalStateException(it)) }), sdp) }
        return sdp.description
    }

    override suspend fun answer(sdp: String) = suspendCancellableCoroutine { k ->
        pc.setRemoteDescription(Answer({ k.resume(Unit) }, { k.resumeWithException(IllegalStateException(it)) }), SessionDescription(SessionDescription.Type.ANSWER, sdp))
    }

    override fun candidate(candidate: String, line: Int) { pc.addIceCandidate(IceCandidate("", line, candidate)) }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        worker.execute { pc.dispose() }
        worker.shutdown()
    }

    private fun picture(f: VideoFrame) {
        if (closed.get() || f.timestampNs - last < PICTURE_GAP_NS || !busy.compareAndSet(false, true)) return
        last = f.timestampNs
        f.retain()
        runCatching { worker.execute { try { if (!closed.get()) runCatching { events.onPicture(jpeg(f)) } } finally { f.release(); busy.set(false) } } }.onFailure { f.release(); busy.set(false) }
    }

    private fun jpeg(f: VideoFrame): ByteArray {
        val b = f.buffer
        val by = if (b.width > WIDEST) WIDEST.toFloat() / b.width else 1f
        val w = (b.width * by).toInt() and 1.inv(); val h = (b.height * by).toInt() and 1.inv()
        val small = b.cropAndScale(0, 0, b.width, b.height, w, h)
        val i = small.toI420() ?: error("No picture")
        try {
            val nv21 = ByteArray(w * h * 3 / 2)
            for (y in 0 until h) { i.dataY.position(y * i.strideY); i.dataY.get(nv21, y * w, w) }
            var to = w * h
            for (y in 0 until h / 2) for (x in 0 until w / 2) { nv21[to++] = i.dataV.get(y * i.strideV + x); nv21[to++] = i.dataU.get(y * i.strideU + x) }
            return ByteArrayOutputStream(w * h / 6).also { YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), 80, it) }.toByteArray()
        } finally { i.release(); small.release() }
    }

    private fun sound(data: ByteBuffer, rate: Int, channels: Int, frames: Int) {
        if (rate % 8_000 != 0) return
        val step = rate / 8_000
        val s = data.duplicate().order(java.nio.ByteOrder.nativeOrder()).asShortBuffer()
        events.onSound(ShortArray(frames / step) { n -> var sum = 0; for (k in 0 until step) sum += s.get((n * step + k) * channels); (sum / step).toShort() })
    }

    private class Answer(private val good: (SessionDescription?) -> Unit, private val bad: (String?) -> Unit) : SdpObserver {
        override fun onCreateSuccess(d: SessionDescription) = good(d)
        override fun onSetSuccess() = good(null)
        override fun onCreateFailure(e: String?) = bad(e)
        override fun onSetFailure(e: String?) = bad(e)
    }
}
