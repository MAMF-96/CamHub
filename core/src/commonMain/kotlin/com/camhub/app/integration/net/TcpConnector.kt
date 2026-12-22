package com.camhub.app.integration.net

import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel

/** An open raw TCP connection. [output] is not auto-flushed: call `flush()` after writing. */
interface TcpConnection {
    val input: ByteReadChannel
    val output: ByteWriteChannel
    fun close()
}

/**
 * Opens raw TCP connections (MQTT, ESPHome SSE, LAN port probes). Backed by ktor-network on
 * Android, iOS and Desktop. Browsers cannot open raw sockets, so the web actual throws
 * [UnsupportedOperationException] — cameras that need it require the desktop/mobile app.
 * One connector owns one selector: [close] it when done (closing it does not close open connections' sockets).
 */
expect class TcpConnector() {
    suspend fun connect(host: String, port: Int): TcpConnection
    fun close()
}

/** False on the web: browsers cannot open the raw TCP sockets some cameras need. */
expect val platformSupportsLocalHub: Boolean

const val RAW_TCP_UNSUPPORTED_MESSAGE =
    "Browsers cannot open raw TCP sockets — use the CamHub desktop or mobile app for this camera"
