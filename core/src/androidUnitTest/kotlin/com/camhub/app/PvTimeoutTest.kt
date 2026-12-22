package com.camhub.app

import com.camhub.app.debug.DebugLogger
import com.camhub.app.integration.camera.pv.NovatekClient
import com.camhub.app.integration.camera.pv.NvtException
import com.camhub.app.integration.camera.pv.PvIntegration
import com.camhub.app.model.IntegrationConfig
import com.camhub.app.model.IntegrationHealth
import com.camhub.app.model.IntegrationKind
import com.camhub.app.platform.httpEngineFactory
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A Novatek camera that answers slower than the client timeout must surface as a plain failure (NvtException), not as
 * coroutine cancellation: the PV session then reconnects instead of its start loop dying.
 */
class PvTimeoutTest {
    /**
     * Minimal Novatek HTTP sim: the next [stalls] heartbeat / firmware requests (`cmd=3016` / `3012`, the backend's
     * heartbeat and its fallback) never get an answer; everything else answers OK.
     */
    private class SlowCam(val stalls: AtomicInteger) : AutoCloseable {
        val server = ServerSocket(0)
        val port get() = server.localPort
        val firmwareCalls = AtomicInteger()

        init {
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val s = runCatching { server.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) { handle(s) }
                }
            }
        }

        private fun handle(s: Socket): Unit = s.use {
            val line = s.getInputStream().bufferedReader().readLine() ?: return
            val cmd = Regex("cmd=(\\d+)").find(line)?.groupValues?.get(1)?.toInt() ?: 0
            if ((cmd == 3016 || cmd == 3012) && stalls.getAndUpdate { if (it > 0) it - 1 else 0 } > 0) { drip(s); return }
            if (cmd == 3012) firmwareCalls.incrementAndGet()
            val body = "<?xml version=\"1.0\" encoding=\"UTF-8\" ?>\n<Function>\n<Cmd>$cmd</Cmd>\n<Status>0</Status>\n" +
                (if (cmd == 3012) "<String>PV-CC10W_V1.0</String>\n" else "<Value>0</Value>\n") + "</Function>\n"
            val bytes = body.toByteArray()
            s.getOutputStream().apply {
                write("HTTP/1.1 200 OK\r\nContent-Type: text/xml\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                write(bytes); flush()
            }
        }

        /** Headers, then one body byte every 100 ms: no socket timeout ever fires, only the overall request limit. */
        private fun drip(s: Socket) {
            runCatching {
                val out = s.getOutputStream()
                out.write("HTTP/1.1 200 OK\r\nContent-Type: text/xml\r\nContent-Length: 100000\r\nConnection: close\r\n\r\n".toByteArray()); out.flush()
                repeat(100) { out.write(' '.code); out.flush(); Thread.sleep(100) }
            }
        }

        override fun close() = server.close()
    }

    // No HttpTimeout plugin: the client's own coroutine timeout is the only limit, as on engines without one.
    private fun http() = HttpClient(httpEngineFactory()) { expectSuccess = false }

    @Test
    fun slowReplyIsAnNvtExceptionNotCancellation() = runBlocking {
        SlowCam(AtomicInteger(1)).use { cam ->
            http().use { http ->
                val c = NovatekClient(http, "127.0.0.1", cam.port, timeoutMs = 300)
                assertFailsWith<NvtException> { c.heartbeat() }
                c.heartbeat() // next request works again
            }
        }
    }

    @Test
    fun sessionSurvivesSlowHeartbeatAndReconnects() = runBlocking {
        SlowCam(AtomicInteger(0)).use { cam ->
            http().use { http ->
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val pv = PvIntegration(
                    IntegrationConfig("", IntegrationKind.PV_NOVATEK, "Slow Cup", "127.0.0.1", port = cam.port, pvEventPort = 1),
                    DebugLogger(), http, pollMs = 200, pauseSettleMs = 0, resumeDelayMs = 0,
                    dial = { _, _ -> throw java.io.IOException("no events in this test") }, phoneIp = { null },
                )
                try {
                    pv.start(scope)
                    withTimeout(10_000) { pv.health.first { it is IntegrationHealth.Online } }
                    cam.stalls.set(2)
                    // The stalled heartbeat and its firmware fallback (3 s client timeout each) fail the session…
                    withTimeout(15_000) { pv.health.first { it is IntegrationHealth.Failed } }
                    val identifiedBefore = cam.firmwareCalls.get()
                    // …and the loop keeps going: it detects the camera again and comes back online.
                    withTimeout(20_000) { pv.health.first { it is IntegrationHealth.Online } }
                    while (cam.firmwareCalls.get() <= identifiedBefore) delay(50)
                    assertTrue(pv.state.value.connected)
                } finally {
                    pv.stop(); scope.cancel()
                }
            }
        }
    }
}
