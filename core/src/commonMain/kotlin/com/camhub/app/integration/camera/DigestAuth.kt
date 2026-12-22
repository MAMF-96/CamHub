package com.camhub.app.integration.camera

/** Parsed `WWW-Authenticate: Digest …` challenge (RFC 2617). */
data class DigestChallenge(
    val realm: String,
    val nonce: String,
    val opaque: String?,
    val algorithm: String,
    /** Offered quality-of-protection values (`auth`, `auth-int`); empty = legacy RFC 2069 digest. */
    val qop: List<String>,
)

object DigestAuth {
    private val param = Regex("""([A-Za-z][\w-]*)\s*=\s*(?:"((?:[^"\\]|\\.)*)"|([^\s,]*))""")

    /** Parses one `WWW-Authenticate` header value; null if it is not a Digest challenge we can answer (MD5 / MD5-sess). */
    fun parseChallenge(header: String): DigestChallenge? {
        val h = header.trim()
        if (!h.startsWith("Digest", ignoreCase = true) || h.length > 6 && !h[6].isWhitespace()) return null
        val p = param.findAll(h.substring(6)).associate { m ->
            m.groupValues[1].lowercase() to (m.groups[2]?.value?.replace(Regex("""\\(.)"""), "$1") ?: m.groupValues[3])
        }
        val nonce = p["nonce"] ?: return null
        val algorithm = p["algorithm"] ?: "MD5"
        if (!algorithm.equals("MD5", true) && !algorithm.equals("MD5-sess", true)) return null
        return DigestChallenge(
            realm = p["realm"].orEmpty(), nonce = nonce, opaque = p["opaque"], algorithm = algorithm,
            qop = p["qop"]?.split(',')?.map { it.trim().lowercase() }?.filter { it.isNotEmpty() }.orEmpty(),
        )
    }

    /**
     * `Authorization` header value answering [c] for [method] [uri] (path + query as sent on the
     * request line). `auth-int` is not supported: it needs the entity body hash, and for the GETs we
     * make it is the same as `auth` on the cameras that offer both.
     */
    fun authorization(c: DigestChallenge, username: String, password: String, method: String, uri: String, cnonce: String, nc: Int = 1): String {
        val sess = c.algorithm.equals("MD5-sess", true)
        var ha1 = md5Hex("$username:${c.realm}:$password")
        if (sess) ha1 = md5Hex("$ha1:${c.nonce}:$cnonce")
        val ha2 = md5Hex("$method:$uri")
        val useQop = "auth" in c.qop
        val ncHex = nc.toString(16).padStart(8, '0')
        val response = if (useQop) md5Hex("$ha1:${c.nonce}:$ncHex:$cnonce:auth:$ha2") else md5Hex("$ha1:${c.nonce}:$ha2")
        fun q(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        return buildString {
            append("Digest username=${q(username)}, realm=${q(c.realm)}, nonce=${q(c.nonce)}, uri=${q(uri)}")
            append(", algorithm=${c.algorithm}")
            if (useQop) append(", qop=auth, nc=$ncHex, cnonce=${q(cnonce)}")
            append(", response=${q(response)}")
            c.opaque?.let { append(", opaque=${q(it)}") }
        }
    }
}
