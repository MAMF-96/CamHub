package com.camhub.app

import com.camhub.app.debug.DebugLogger
import com.camhub.app.integration.camera.Go2RtcIntegration
import com.camhub.app.integration.camera.fetchSnapshot
import com.camhub.app.model.CameraStreamKind
import com.camhub.app.model.IntegrationConfig
import com.camhub.app.model.IntegrationHealth
import com.camhub.app.model.IntegrationKind
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private class FakeGo2Rtc(var body: String = """{"porch":{"producers":[],"consumers":[]},"Back yard/2":{}}""") {
    var status = HttpStatusCode.OK
    val urls = mutableListOf<String>()
    val auth = mutableListOf<String?>()
    val http = HttpClient(MockEngine) {
        engine {
            addHandler { request ->
                urls += request.url.toString()
                auth += request.headers[HttpHeaders.Authorization]
                if (request.url.encodedPath == "/api/streams") respond(body, status)
                else respond(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()), headers = headersOf(HttpHeaders.ContentType, "image/jpeg"))
            }
        }
    }
}

private fun config(user: String = "") =
    IntegrationConfig("g", IntegrationKind.GO2RTC, "go2rtc", "10.0.0.5", 1984, username = user, password = if (user.isEmpty()) "" else "p@ss")

private fun go2rtcTest(fake: FakeGo2Rtc, c: IntegrationConfig = config(), block: suspend (Go2RtcIntegration) -> Unit) = runTest {
    withContext(Dispatchers.Default) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val i = Go2RtcIntegration(c, DebugLogger(), fake.http)
        try { i.start(scope); block(i) } finally { i.stop(); scope.cancel() }
    }
}

class Go2RtcTest {
    @Test fun publishesOneCameraPerStreamWithEncodedNames() {
        val fake = FakeGo2Rtc()
        go2rtcTest(fake) { i ->
            val list = withTimeout(5_000) { i.devices.first { it.isNotEmpty() } }
            assertEquals(listOf("g:porch", "g:Back yard/2"), list.map { it.id })
            val yard = list[1]
            assertEquals("Back yard/2", yard.name)
            assertEquals("rtsp://10.0.0.5:8554/Back%20yard%2F2", yard.streamUrl)
            assertEquals("http://10.0.0.5:1984/api/frame.jpeg?src=Back%20yard%2F2", yard.snapshotUrl)
            assertEquals(CameraStreamKind.RTSP, yard.streamKind)
            assertEquals("10.0.0.5", yard.ipAddress)
            fetchSnapshot(fake.http, yard.snapshotUrl!!, credentialHost = "10.0.0.5")
            assertEquals("http://10.0.0.5:1984/api/frame.jpeg?src=Back%20yard%2F2", fake.urls.last())
        }
    }

    @Test fun sendsBasicAuthAndPutsItInTheUrls() {
        val fake = FakeGo2Rtc()
        go2rtcTest(fake, config("admin")) { i ->
            val cam = withTimeout(5_000) { i.devices.first { it.isNotEmpty() } }.first()
            assertEquals("rtsp://admin:p%40ss@10.0.0.5:8554/porch", cam.streamUrl)
            assertEquals("http://admin:p%40ss@10.0.0.5:1984/api/frame.jpeg?src=porch", cam.snapshotUrl)
            assertTrue(fake.auth.first()!!.startsWith("Basic "))
        }
    }

    @Test fun goesOfflineWhenTheServerStopsAnswering() {
        val fake = FakeGo2Rtc()
        go2rtcTest(fake) { i ->
            withTimeout(5_000) { i.devices.first { it.size == 2 } }
            fake.status = HttpStatusCode.Unauthorized
            assertTrue(i.ping().isFailure)
        }
        val refusing = FakeGo2Rtc().apply { status = HttpStatusCode.Unauthorized }
        go2rtcTest(refusing) { i ->
            val failed = withTimeout(5_000) { i.health.first { it is IntegrationHealth.Failed } } as IntegrationHealth.Failed
            assertTrue("401" in failed.message, failed.message)
        }
        go2rtcTest(FakeGo2Rtc("<html>")) { i -> withTimeout(5_000) { i.health.first { it is IntegrationHealth.Failed } } }
    }
}
