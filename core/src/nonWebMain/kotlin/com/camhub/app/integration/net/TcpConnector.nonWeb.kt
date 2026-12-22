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

actual class TcpConnector actual constructor() {
    private val selector = SelectorManager(Dispatchers.IO)

    actual suspend fun connect(host: String, port: Int): TcpConnection {
        val socket = aSocket(selector).tcp().connect(host, port)
        return KtorTcpConnection(socket)
    }

    actual fun close() = selector.close()
}

private class KtorTcpConnection(private val socket: Socket) : TcpConnection {
    override val input: ByteReadChannel = socket.openReadChannel()
    override val output: ByteWriteChannel = socket.openWriteChannel(autoFlush = false)
    override fun close() = socket.close()
}

actual val platformSupportsLocalHub: Boolean = true
