package com.camhub.app.integration.camera

import com.camhub.app.platform.secureRandomBytes
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.basicAuth
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.utils.io.readRemaining
import kotlinx.io.readByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.fullPath
import io.ktor.http.isSuccess
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

open class CameraHttpException(message: String) : Exception(message)

/** [runCatching] that never swallows coroutine cancellation (use for anything wrapping suspend calls). */
inline fun <T> runCatchingCancellable(block: () -> T): Result<T> =
    try { Result.success(block()) } catch (e: CancellationException) { throw e } catch (e: Throwable) { Result.failure(e) }

private fun statusError(code: HttpStatusCode): Nothing =
    throw if (code == HttpStatusCode.Unauthorized) LoginRefusedException("Wrong camera username or password (HTTP 401)") else CameraHttpException("Camera answered HTTP ${code.value}")

// Copy-on-write list swapped with compare-and-set: safe from any thread, readers always see a complete list.
@OptIn(ExperimentalAtomicApi::class)
private val noRedirectClients = AtomicReference<List<Pair<HttpClient, HttpClient>>>(emptyList())

/**
 * [this] without redirect following (Ktor only has a client-wide switch). Derived clients share the
 * engine and are cached per source client, so this is cheap after the first call.
 */
@OptIn(ExperimentalAtomicApi::class)
internal fun HttpClient.withoutRedirects(): HttpClient {
    val source = this
    noRedirectClients.load().firstOrNull { it.first === source }?.let { return it.second }
    val derived = source.config { followRedirects = false }
    while (true) {
        val cur = noRedirectClients.load()
        // Another thread won the race: use its client (ours shares the engine and holds nothing of its own).
        cur.firstOrNull { it.first === source }?.let { return it.second }
        if (noRedirectClients.compareAndSet(cur, (cur + (source to derived)).takeLast(8))) return derived
    }
}

private class DigestRetry(val challenge: DigestChallenge)
private class Handled<T>(val value: T)

/**
 * GET [url] and run [block] on the response while it is open. [url] may carry `user:pass@`, sent as
 * preemptive Basic auth; on a 401 with a `WWW-Authenticate: Digest` challenge the request is retried
 * once with RFC 2617 Digest. Credentials are only used when the URL host equals [credentialHost]
 * (when given), and redirects are never followed, so a camera cannot bounce them to another host.
 */
internal suspend fun <T> authenticatedGet(
    http: HttpClient,
    url: String,
    credentialHost: String?,
    configure: HttpRequestBuilder.() -> Unit,
    block: suspend (HttpResponse) -> T,
): T {
    val c = splitCredentials(url)
    val user = c.username?.takeIf { credentialHost == null || hostPortOf(c.url)?.first.equals(credentialHost, ignoreCase = true) }
    val password = c.password ?: ""
    var digest: String? = null
    var attempt = 0
    while (true) {
        val authorization = digest
        val result: Any? = http.withoutRedirects().prepareGet(c.url) {
            configure()
            if (user != null) {
                if (authorization != null) header(HttpHeaders.Authorization, authorization) else basicAuth(user, password)
            }
        }.execute { r ->
            val challenge = if (attempt == 0 && user != null && r.status == HttpStatusCode.Unauthorized)
                r.headers.getAll(HttpHeaders.WWWAuthenticate).orEmpty().firstNotNullOfOrNull(DigestAuth::parseChallenge)
            else null
            if (challenge != null) DigestRetry(challenge) else Handled(block(r))
        }
        if (result is DigestRetry && user != null) {
            val uri = runCatching { Url(c.url).fullPath }.getOrNull() ?: "/"
            digest = DigestAuth.authorization(result.challenge, user, password, "GET", uri, secureRandomBytes(8).toHex())
            attempt++
            continue
        }
        @Suppress("UNCHECKED_CAST")
        return (result as Handled<T>).value
    }
}

/** Downloads one JPEG still. [url] may carry `user:pass@` (Basic, or Digest after a challenge). */
suspend fun fetchSnapshot(http: HttpClient, url: String, timeoutMs: Long = 6_000, credentialHost: String? = null): ByteArray =
    authenticatedGet(
        http, url, credentialHost,
        { timeout { requestTimeoutMillis = timeoutMs; connectTimeoutMillis = timeoutMs.coerceAtMost(4_000) } },
    ) { r ->
        if (!r.status.isSuccess()) statusError(r.status)
        val bytes = r.readRawBytes()
        // Whatever the answer calls itself: some routers and TVs send an icon or a page as "image" for every address.
        if (jpegWidth(bytes) == null) throw CameraHttpException("Not a picture")
        bytes
    }

/** GET of a small text / JSON answer; same credential rules as [fetchSnapshot]. */
internal suspend fun fetchText(http: HttpClient, url: String, credentialHost: String?, timeoutMs: Long = 4_000): String =
    authenticatedGet(http, url, credentialHost, { timeout { requestTimeoutMillis = timeoutMs; connectTimeoutMillis = timeoutMs } }) { r ->
        if (!r.status.isSuccess()) statusError(r.status)
        smallText(r)
    }

/** The body as text; an endless one is an error and not a full memory. */
internal suspend fun smallText(r: HttpResponse): String {
    val b = r.bodyAsChannel().readRemaining(MAX_TEXT + 1L).readByteArray()
    if (b.size > MAX_TEXT) throw CameraHttpException("Answer too long")
    return b.decodeToString()
}

private const val MAX_TEXT = 4 * 1024 * 1024

/**
 * Live JPEG frames from an MJPEG (`multipart/x-mixed-replace`) stream. Cold: the HTTP request
 * opens on collect and closes when the collector is cancelled (e.g. leaving composition).
 * An `rtsp://` address is motion-JPEG over RTSP, see [rtspJpegFrames]; other schemes are cameras with a protocol of their own.
 */
fun mjpegFrames(http: HttpClient, url: String, credentialHost: String? = null): Flow<ByteArray> = when (url.substringBefore("://")) {
    "rtsp" -> rtspJpegFrames(url)
    "pppp" -> ppppFrames(url)
    "jieli" -> jieliFrames(url)
    "dvrip" -> dvripFrames(url)
    "reolink" -> reolinkFrames(url)
    "gopro" -> goProFrames(http, url)
    "htc_re" -> htcReFrames(url)
    "scope" -> scopeFrames(url)
    "esee" -> eseeFrames(url)
    "doorbird" -> doorBirdFrames(http, url, credentialHost)
    "sony" -> sonyFrames(http, url)
    else -> httpMjpegFrames(http, url, credentialHost)
}

internal fun httpMjpegFrames(http: HttpClient, url: String, credentialHost: String?): Flow<ByteArray> = channelFlow {
    authenticatedGet(
        http, url, credentialHost,
        {
            timeout {
                requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                connectTimeoutMillis = 5_000
                socketTimeoutMillis = 15_000
            }
        },
    ) { r ->
        if (!r.status.isSuccess()) statusError(r.status)
        val ch = r.bodyAsChannel()
        val extractor = MjpegFrameExtractor()
        val chunk = ByteArray(32 * 1024)
        while (true) {
            val n = ch.readAvailable(chunk, 0, chunk.size)
            if (n < 0) break
            if (n == 0) { if (ch.isClosedForRead) break else continue }
            extractor.feed(chunk, n).forEach { send(it) }
        }
        throw CameraHttpException("Stream ended")
    }
}

/** True when [url] answers with a multipart / MJPEG content type — reads headers only. */
suspend fun looksLikeMjpeg(http: HttpClient, url: String, timeoutMs: Long = 3_000, credentialHost: String? = null): Boolean = runCatchingCancellable {
    authenticatedGet(http, url, credentialHost, { timeout { requestTimeoutMillis = timeoutMs; connectTimeoutMillis = timeoutMs } }) { r ->
        val ct = r.headers[HttpHeaders.ContentType]?.lowercase() ?: ""
        r.status.isSuccess() && (ct.contains("multipart") || ct.contains("mjpeg") || ct.contains("mjpg"))
    }
}.getOrDefault(false)
