package com.camhub.app.integration.camera

import com.camhub.app.integration.net.TcpConnection
import com.camhub.app.platform.secureRandomBytes
import io.ktor.utils.io.readByte
import io.ktor.utils.io.readByteArray
import io.ktor.utils.io.writeByteArray
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** Head of an HTTP answer read by hand: what follows on the connection is not HTTP. */
internal class RawHttpHead(val status: Int, val headers: List<Pair<String, String>>) {
    fun header(name: String) = headers.firstOrNull { it.first == name }?.second
}

internal suspend fun TcpConnection.readHead(): RawHttpHead {
    val sb = StringBuilder()
    while (!sb.endsWith("\r\n\r\n")) {
        if (sb.length > 8_192) throw CameraHttpException("Unexpected answer")
        sb.append((input.readByte().toInt() and 0xFF).toChar())
    }
    val lines = sb.lines()
    return RawHttpHead(
        lines.first().split(' ').getOrNull(1)?.toIntOrNull() ?: throw CameraHttpException("Unexpected answer"),
        lines.drop(1).filter { ':' in it }.map { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() },
    )
}

/**
 * Sends one request and gives [block] the open connection behind the answer's head. On a 401 once more with the login of
 * [a], Digest or Basic. [headers] are whole lines. A [body] goes out only with the login: some hang up on one from a stranger.
 */
internal suspend fun <T> rawHttp(a: CameraAddress, method: String, path: String, headers: List<String> = emptyList(), body: String? = null, block: suspend (TcpConnection, RawHttpHead) -> T): T {
    suspend fun <R> once(authorization: String?, body: String?, block: suspend (TcpConnection, RawHttpHead) -> R): R = withTcp(a.host, a.port) { c ->
        val lines = listOf("$method $path HTTP/1.1", "Host: ${a.host}:${a.port}") + headers + listOfNotNull(body?.let { "Content-Length: ${it.encodeToByteArray().size}" }, authorization?.let { "Authorization: $it" })
        c.output.writeByteArray((lines.joinToString("\r\n") + "\r\n\r\n" + body.orEmpty()).encodeToByteArray())
        c.output.flush()
        block(c, withTimeoutOrNull(if (body == null) 5_000 else 15_000) { c.readHead() } ?: throw CameraHttpException("Camera not answering"))
    }
    var challenge: List<String>? = null
    var result: Result<T>? = null
    val held = body != null && a.user.isNotEmpty()
    once(null, if (held) "" else body) { c, h -> if (h.status == 401 && a.user.isNotEmpty()) challenge = h.headers.filter { it.first == "www-authenticate" }.map { it.second } else if (!held) result = Result.success(block(c, h)) }
    // It wants no login at all.
    if (held && challenge == null) return once(null, body, block)
    result?.let { return it.getOrThrow() }
    val address = "${a.host}:${a.port}"
    DigestHosts.check(address, "${a.user}:${a.password}")
    return once(authorizationFor(challenge.orEmpty(), a, method, path), body) { c, h -> DigestHosts.onAnswer(address, "${a.user}:${a.password}", h.status, path); block(c, h) }
}

@OptIn(ExperimentalEncodingApi::class)
internal fun basicAuthorization(user: String, password: String) = "Basic " + Base64.encode("$user:$password".encodeToByteArray())

private fun authorizationFor(challenges: List<String>, a: CameraAddress, method: String, path: String): String =
    challenges.firstNotNullOfOrNull(DigestAuth::parseChallenge)?.let { DigestAuth.authorization(it, a.user, a.password, method, path, secureRandomBytes(8).toHex()) }
        ?: basicAuthorization(a.user, a.password).also { DigestHosts.checkBasic("${a.host}:${a.port}") }

/** The whole body of a small answer with a length, or in chunks. */
internal suspend fun TcpConnection.readText(h: RawHttpHead): String {
    if (h.header("transfer-encoding")?.lowercase() == "chunked") return withTimeoutOrNull(5_000) {
        suspend fun line(): String { val sb = StringBuilder(); while (!sb.endsWith("\n")) { if (sb.length > 200) throw CameraHttpException("Unexpected answer"); sb.append((input.readByte().toInt() and 0xFF).toChar()) }; return sb.trim().toString() }
        var all = ByteArray(0)
        while (true) {
            val n = line().substringBefore(';').trim().toIntOrNull(16) ?: throw CameraHttpException("Unexpected answer")
            if (n == 0) break
            if (n < 0 || all.size + n > 262_144) throw CameraHttpException("Answer too long")
            all += input.readByteArray(n)
            line()
        }
        all.decodeToString()
    } ?: throw CameraHttpException("Camera not answering")
    val n = h.header("content-length")?.toIntOrNull() ?: 0
    if (n !in 0..262_144) throw CameraHttpException("Unexpected answer")
    return withTimeoutOrNull(5_000) { input.readByteArray(n).decodeToString() } ?: throw CameraHttpException("Camera not answering")
}

internal fun RawHttpHead.ok(): RawHttpHead = when (status) {
    in 200..299 -> this
    401 -> throw LoginRefusedException()
    else -> throw CameraHttpException("Camera answered HTTP $status")
}
