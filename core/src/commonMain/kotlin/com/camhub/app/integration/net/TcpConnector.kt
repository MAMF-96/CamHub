package com.camhub.app.integration.net

import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext

/** An open raw TCP connection. [output] is not auto-flushed: call `flush()` after writing. */
interface TcpConnection {
    val input: ByteReadChannel
    val output: ByteWriteChannel
    fun close()
}

/**
 * Opens raw TCP connections (camera protocols, LAN port probes) with ktor-network.
 * One connector owns one selector: [close] it when done (closing it does not close open connections' sockets).
 */
class TcpConnector {
    private val selector = SelectorManager(Dispatchers.IO)

    /** Never on the caller's thread: Android forbids it on the one that draws, with an error that says nothing. */
    suspend fun connect(host: String, port: Int): TcpConnection {
        var made: TcpConnection? = null
        try {
            withContext(Dispatchers.IO) { made = KtorTcpConnection(aSocket(selector).tcp().connect(host, port)) }
            return made!!
        } catch (e: Throwable) {
            // Given up on just as it was there.
            made?.close()
            throw e
        }
    }

    fun close() = selector.close()
}

private class KtorTcpConnection(private val socket: Socket) : TcpConnection {
    override val input: ByteReadChannel = socket.openReadChannel()
    override val output: ByteWriteChannel = socket.openWriteChannel(autoFlush = false)
    override fun close() = socket.close()
}
