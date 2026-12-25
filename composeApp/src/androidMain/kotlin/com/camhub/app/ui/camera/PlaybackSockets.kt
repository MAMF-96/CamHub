package com.camhub.app.ui.camera

import java.io.FilterInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.Socket
import javax.net.SocketFactory

/**
 * Recorders name the time of a recording by the clock ("range:clock=20260131T080000Z-"). ExoPlayer only knows seconds
 * and gives up. It reads on when the line has another name, of the same length as no length may change.
 */
internal class ClockFreeInput(input: InputStream) : FilterInputStream(input) {
    private var held = ByteArray(0)
    private var ended = false

    override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xFF }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        while (true) {
            // What may be the beginning of the word waits for the rest.
            val ready = if (ended) held.size else held.size - tail()
            if (ready > 0) {
                val n = minOf(ready, len)
                held.copyInto(b, off, 0, n)
                held = held.copyOfRange(n, held.size)
                return n
            }
            if (ended) return -1
            val more = ByteArray(8 * 1024)
            val n = super.`in`.read(more, 0, more.size)
            if (n < 0) ended = true else { held += more.copyOf(n); rename() }
        }
    }

    override fun available(): Int = if (ended) held.size else held.size - tail()

    private fun at(i: Int) = held[i].toInt().toChar().lowercaseChar()
    private fun matches(from: Int, word: String): Boolean = word.indices.all { from + it >= held.size || at(from + it) == word[it] }

    private fun rename() {
        for (i in held.indices) if (at(i) == 'r') for (w in WORDS) if (i + w.length <= held.size && matches(i, w)) held[i] = 'x'.code.toByte()
    }

    private fun tail(): Int = (minOf(held.size, WORDS.maxOf { it.length } - 1) downTo 1).firstOrNull { n -> WORDS.any { n < it.length && matches(held.size - n, it) } } ?: 0

    private companion object { val WORDS = listOf("range:clock=", "range: clock=") }
}

internal object PlaybackSockets : SocketFactory() {
    private class Quiet : Socket() {
        private val clean by lazy { ClockFreeInput(super.getInputStream()) }
        override fun getInputStream(): InputStream = clean
    }
    override fun createSocket(): Socket = Quiet()
    override fun createSocket(host: String, port: Int): Socket = Quiet().apply { connect(java.net.InetSocketAddress(host, port), 8_000) }
    override fun createSocket(host: InetAddress, port: Int): Socket = Quiet().apply { connect(java.net.InetSocketAddress(host, port), 8_000) }
    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = createSocket(host, port)
    override fun createSocket(host: InetAddress, port: Int, localHost: InetAddress, localPort: Int): Socket = createSocket(host, port)
}
