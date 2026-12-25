package com.camhub.app

import android.Manifest
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.platform.app.InstrumentationRegistry
import com.camhub.app.media.WebRtcEvents
import com.camhub.app.media.webRtcCall
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.JavaI420Buffer
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoFrame
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The other end of a call is a made-up camera here: does its picture and sound arrive? Needs a real Android for WebRTC's native code. */
class WebRtcCallTest {
    private open class Sdp : SdpObserver {
        override fun onCreateSuccess(d: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(e: String?) = error("create: $e")
        override fun onSetFailure(e: String?) = error("set: $e")
    }
    private fun set(how: (SdpObserver) -> Unit) { val l = CountDownLatch(1); how(object : Sdp() { override fun onSetSuccess() = l.countDown() }); assertTrue(l.await(10, TimeUnit.SECONDS)) }

    @Test
    fun pictureAndSoundArrive() = runBlocking {
        InstrumentationRegistry.getInstrumentation().run { uiAutomation.grantRuntimePermission(targetContext.packageName, Manifest.permission.RECORD_AUDIO) }
        val picture = CompletableDeferred<ByteArray>()
        val sound = CompletableDeferred<Int>()
        val toCamera = java.util.concurrent.LinkedBlockingQueue<IceCandidate>()
        val ours = webRtcCall(object : WebRtcEvents {
            override fun onCandidate(candidate: String, line: Int) { toCamera.add(IceCandidate("", line, candidate)) }
            override fun onPicture(jpeg: ByteArray) { picture.complete(jpeg) }
            override fun onSound(samples: ShortArray) { sound.complete(samples.size) }
            override fun onFailed() { picture.completeExceptionally(IllegalStateException("no connection")) }
        })
        val offer = ours.offer()
        assertTrue("m=audio" in offer && "m=video" in offer && "H264" in offer, offer)

        val factory = PeerConnectionFactory.builder().setVideoEncoderFactory(DefaultVideoEncoderFactory(null, true, true)).createPeerConnectionFactory()
        val toUs = java.util.concurrent.LinkedBlockingQueue<IceCandidate>()
        val camera = factory.createPeerConnection(PeerConnection.RTCConfiguration(emptyList()), object : PeerConnection.Observer {
            override fun onIceCandidate(c: IceCandidate) { toUs.add(c) }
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
            override fun onTrack(t: RtpTransceiver) {}
        })!!
        set { camera.setRemoteDescription(it, SessionDescription(SessionDescription.Type.OFFER, offer)) }
        val source = factory.createVideoSource(false)
        camera.addTrack(factory.createVideoTrack("v", source), listOf("s"))
        camera.addTrack(factory.createAudioTrack("a", factory.createAudioSource(MediaConstraints())), listOf("s"))
        val answer = CompletableDeferred<SessionDescription>()
        camera.createAnswer(object : Sdp() { override fun onCreateSuccess(d: SessionDescription) { answer.complete(d) } }, MediaConstraints())
        set { o -> camera.setLocalDescription(o, runBlocking { answer.await() }) }
        ours.answer(answer.await().description)

        var on = true
        val pump = thread {
            var n = 0L
            while (on) {
                toCamera.poll()?.let(camera::addIceCandidate)
                toUs.poll()?.let { ours.candidate(it.sdp, it.sdpMLineIndex) }
                // Red.
                val b = JavaI420Buffer.allocate(640, 360)
                for ((plane, v) in listOf(b.dataY to 81, b.dataU to 90, b.dataV to 240)) while (plane.hasRemaining()) plane.put(v.toByte())
                val f = VideoFrame(b, 0, System.nanoTime())
                source.capturerObserver.onFrameCaptured(f)
                f.release()
                n++; Thread.sleep(40)
            }
        }
        try {
            val p = withTimeout(40_000) { picture.await() }
            val bmp = BitmapFactory.decodeByteArray(p, 0, p.size)
            assertEquals(16f / 9, bmp.width.toFloat() / bmp.height, 0.05f)
            val c = bmp.getPixel(bmp.width / 2, bmp.height / 2)
            assertTrue(Color.red(c) > 180 && Color.green(c) < 80 && Color.blue(c) < 80, "red stays red: ${Integer.toHexString(c)}")
            assertTrue(withTimeout(20_000) { sound.await() } in 40..960)
        } finally {
            on = false; pump.join()
            ours.close(); ours.close()
            camera.dispose()
        }
    }
}
