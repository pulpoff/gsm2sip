package com.callagent.gateway.sip

import java.security.MessageDigest

/**
 * SIP Digest Authentication (RFC 2617).
 * Ported from the Python SIP implementation.
 */
object SipAuth {

    /** Parse WWW-Authenticate header parameters */
    fun parseChallenge(msg: SipMessage): AuthParams? {
        val authHeader = msg.header("www-authenticate") ?: msg.header("proxy-authenticate")
            ?: return null

        if (!authHeader.trimStart().lowercase().startsWith("digest")) return null

        val digestIdx = authHeader.lowercase().indexOf("digest")
        if (digestIdx < 0) return null
        val params = parseParams(authHeader.substring(digestIdx + 6))

        val realm = params["realm"] ?: return null
        val nonce = params["nonce"] ?: return null
        return AuthParams(realm, nonce, params["opaque"], params["qop"])
    }

    /** Split `key=value, key="quoted, value"` into a map.  A comma inside a
     *  quoted string (a nonce, a qop list) belongs to the value, so this walks
     *  the text instead of splitting on commas.  Keys are lower-cased. */
    internal fun parseParams(text: String): Map<String, String> {
        val out = mutableMapOf<String, String>()
        var i = 0
        val n = text.length
        while (i < n) {
            while (i < n && (text[i] == ',' || text[i].isWhitespace())) i++
            val keyStart = i
            while (i < n && text[i] != '=' && text[i] != ',') i++
            if (i >= n || text[i] != '=') continue
            val key = text.substring(keyStart, i).trim().lowercase()
            i++ // '='
            while (i < n && text[i].isWhitespace()) i++
            val value = StringBuilder()
            if (i < n && text[i] == '"') {
                i++
                while (i < n && text[i] != '"') {
                    if (text[i] == '\\' && i + 1 < n) i++
                    value.append(text[i]); i++
                }
                i++ // closing quote
            } else {
                while (i < n && text[i] != ',') { value.append(text[i]); i++ }
            }
            if (key.isNotEmpty()) out[key] = value.toString().trim()
        }
        return out
    }

    private val random = java.security.SecureRandom()

    private fun newCnonce(): String {
        val b = ByteArray(8)
        random.nextBytes(b)
        return b.joinToString("") { "%02x".format(it) }
    }

    /** True when the server's qop list offers plain "auth" (RFC 2617 §3.2.1). */
    private fun offersQopAuth(qop: String?): Boolean =
        qop?.split(',', ' ')?.any { it.trim().equals("auth", ignoreCase = true) } == true

    /** Build Authorization header.  Each challenge is answered once, so the
     *  nonce count is always 00000001 and the client nonce is fresh. */
    fun buildAuthHeader(
        method: String,
        uri: String,
        username: String,
        password: String,
        params: AuthParams,
        cnonce: String = newCnonce()
    ): String {
        val useQop = offersQopAuth(params.qop)
        val nc = "00000001"
        val ha1 = md5("$username:${params.realm}:$password")
        val ha2 = md5("$method:$uri")
        val response = if (useQop) md5("$ha1:${params.nonce}:$nc:$cnonce:auth:$ha2")
                       else md5("$ha1:${params.nonce}:$ha2")

        return buildString {
            append("Authorization: Digest username=\"$username\", ")
            append("realm=\"${params.realm}\", ")
            append("nonce=\"${params.nonce}\", ")
            append("uri=\"$uri\", ")
            append("response=\"$response\", ")
            append("algorithm=MD5")
            if (params.opaque != null) append(", opaque=\"${params.opaque}\"")
            if (useQop) append(", qop=auth, nc=$nc, cnonce=\"$cnonce\"")
            append("\r\n")
        }
    }

    /** Build Authorization header for INVITE */
    fun buildInviteAuthHeader(
        uri: String,
        username: String,
        password: String,
        params: AuthParams
    ): String = buildAuthHeader("INVITE", uri, username, password, params)

    private fun md5(input: String): String {
        val digest = MessageDigest.getInstance("MD5")
        val bytes = digest.digest(input.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    data class AuthParams(
        val realm: String,
        val nonce: String,
        val opaque: String?,
        val qop: String?
    )
}
