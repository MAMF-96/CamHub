package com.camhub.app.media

/** What a [WebRtcCall] tells, from threads of its own. */
interface WebRtcEvents {
    fun onCandidate(candidate: String, line: Int)
    fun onPicture(jpeg: ByteArray)
    /** 16-bit, 8 kHz, one channel. */
    fun onSound(samples: ShortArray)
    fun onFailed()
}

/** One WebRTC connection that receives a picture and a sound. Sends nothing: the microphone stays closed. */
interface WebRtcCall {
    /** Our SDP offer. */
    suspend fun offer(): String
    suspend fun answer(sdp: String)
    fun candidate(candidate: String, line: Int)
    fun close()
}

expect fun webRtcCall(events: WebRtcEvents): WebRtcCall
