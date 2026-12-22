package com.camhub.app.integration.camera

import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.Datagram
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.aSocket
import io.ktor.utils.io.core.buildPacket
import io.ktor.utils.io.core.readText
import io.ktor.utils.io.core.writeText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withTimeoutOrNull

actual suspend fun wsDiscoveryExchange(message: String, timeoutMs: Long): List<String> {
    val selector = SelectorManager(Dispatchers.IO)
    val replies = mutableListOf<String>()
    try {
        aSocket(selector).udp().bind(InetSocketAddress("0.0.0.0", 0)).use { socket ->
            val target = InetSocketAddress(Onvif.WS_DISCOVERY_ADDRESS, Onvif.WS_DISCOVERY_PORT)
            // UDP is lossy: send the probe twice, as ONVIF Device Manager does.
            repeat(2) { socket.send(Datagram(buildPacket { writeText(message) }, target)) }
            withTimeoutOrNull(timeoutMs) {
                while (true) replies += socket.receive().packet.readText()
            }
        }
    } finally {
        selector.close()
    }
    return replies.distinct()
}
