package com.camhub.app

import androidx.test.platform.app.InstrumentationRegistry
import com.camhub.app.platform.httpEngineFactory
import io.ktor.client.HttpClient
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.readByte
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlin.test.Test

/** A page that is left in the middle of a camera's answer: only a real Android forbids network on its main thread. */
class GivenUpRequestTest {
    @Test fun leavingInTheMiddleOfAnAnswer() {
        val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            runCatching { while (true) server.accept().getOutputStream().apply { write("HTTP/1.1 200 OK\r\nContent-Length: 900000\r\n\r\nhalf".toByteArray()); flush() } }
        }
        val client = HttpClient(httpEngineFactory())
        repeat(5) {
            val begun = CompletableDeferred<Unit>()
            val page: Job = CoroutineScope(Dispatchers.Main).launch {
                client.prepareGet("http://127.0.0.1:${server.localPort}/").execute { it.bodyAsChannel().readByte(); begun.complete(Unit); awaitCancellation() }
            }
            runBlocking { withTimeout(20_000) { begun.await() } }
            InstrumentationRegistry.getInstrumentation().runOnMainSync { page.cancel() }
            runBlocking { withTimeout(20_000) { page.join() } }
        }
        client.close(); server.close()
    }
}
