package com.custom.astrion.epson

import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import okhttp3.Authenticator
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route

/**
 * HTTP Digest (MD5) authentication for an Epson projector's web control,
 * pure enough to test without a projector. The projector answers 401 with a
 * `Digest` challenge; [parseChallenge] reads it and [authorization] builds
 * the retry's header. With `qop` the response hashes
 * `HA1:nonce:nc:cnonce:qop:HA2`, without it `HA1:nonce:HA2`. A blank
 * password leaves the trailing colon in HA1 (`username:realm:`), as RFC 2617
 * requires.
 */
object EpsonDigest {
    /** A parsed `WWW-Authenticate: Digest …` challenge. */
    data class Challenge(
        val realm: String,
        val nonce: String,
        val qop: String? = null,
        val algorithm: String = "MD5",
        val opaque: String? = null
    )

    /**
     * A Digest challenge header, in any field order and with quoted or
     * unquoted values; null when it is not a Digest challenge, has no realm
     * or nonce, or names an algorithm other than MD5. [Challenge.algorithm]
     * defaults to MD5 when the header omits it; `qop` is optional.
     */
    fun parseChallenge(header: String?): Challenge? {
        val text = header?.trim()?.takeIf { it.startsWith("Digest", ignoreCase = true) }?.substringAfter(' ') ?: return null
        val fields = HashMap<String, String>()
        FIELD.findAll(text).forEach { m ->
            val value = m.groupValues[2]
            fields[m.groupValues[1].lowercase(Locale.ROOT)] = if (value.startsWith("\"")) unquote(value) else value
        }
        val realm = fields["realm"]?.takeIf { it.isNotEmpty() } ?: return null
        val nonce = fields["nonce"]?.takeIf { it.isNotEmpty() } ?: return null
        val algorithm = fields["algorithm"]?.takeIf { it.isNotEmpty() } ?: "MD5"
        if (!algorithm.equals("MD5", ignoreCase = true)) return null
        return Challenge(
            realm = realm,
            nonce = nonce,
            qop = qopOf(fields["qop"]),
            algorithm = "MD5",
            opaque = fields["opaque"]?.takeIf { it.isNotEmpty() }
        )
    }

    /** The `qop` to answer: `auth` when offered (`"auth,auth-int"` lists several), else the one given. */
    private fun qopOf(raw: String?): String? {
        val offered = raw?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        return offered.firstOrNull { it.equals("auth", ignoreCase = true) } ?: offered.firstOrNull()
    }

    private fun unquote(value: String): String = value.removeSurrounding("\"").replace("\\\"", "\"").replace("\\\\", "\\")

    private val FIELD = Regex("""(\w+)\s*=\s*("(?:[^"\\]|\\.)*"|[^,\s]+)""")

    fun md5Hex(text: String): String =
        MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    /** MD5 of `username:realm:password` — a blank password keeps its colon. */
    fun ha1(username: String, password: String, realm: String): String = md5Hex("$username:$realm:$password")

    /** MD5 of `method:uri`, where [uri] is the request's encoded path and query. */
    fun ha2(method: String, uri: String): String = md5Hex("$method:$uri")

    /** A fresh client nonce (16 hex characters). */
    fun newCnonce(): String = UUID.randomUUID().toString().replace("-", "").substring(0, 16)

    /**
     * The `Authorization` header for [challenge]: `qop` form when the
     * challenge offered one, else the plain form. [nc] is the nonce count
     * (1 for a fresh nonce) and [cnonce] the client's nonce.
     */
    fun authorization(
        username: String,
        password: String,
        method: String,
        uri: String,
        challenge: Challenge,
        nc: Int = 1,
        cnonce: String = newCnonce()
    ): String {
        val ha1 = ha1(username, password, challenge.realm)
        val ha2 = ha2(method, uri)
        val response =
            if (challenge.qop != null) {
                md5Hex("$ha1:${challenge.nonce}:${nc.toString().padStart(8, '0')}:$cnonce:${challenge.qop}:$ha2")
            } else {
                md5Hex("$ha1:${challenge.nonce}:$ha2")
            }
        val out = StringBuilder("Digest username=\"").append(username)
            .append("\", realm=\"").append(challenge.realm)
            .append("\", nonce=\"").append(challenge.nonce)
            .append("\", uri=\"").append(uri)
            .append("\", response=\"").append(response).append('"')
        if (challenge.qop != null) {
            out.append(", qop=").append(challenge.qop)
                .append(", nc=").append(nc.toString().padStart(8, '0'))
                .append(", cnonce=\"").append(cnonce).append('"')
        }
        out.append(", algorithm=MD5")
        challenge.opaque?.let { out.append(", opaque=\"").append(it).append('"') }
        return out.toString()
    }
}

/**
 * An OkHttp [Authenticator] for one projector's credentials, created per
 * [EpsonClient] instance. Retry state rides on the request itself (its
 * `tag`), never on this authenticator, so concurrent requests do not share
 * it: the initial challenge earns one retry, a fresh (stale) nonce earns at
 * most one more, and the same nonce is never retried. The Digest `uri` is
 * the request's encoded path plus query.
 */
class EpsonDigestAuthenticator(private val username: String, private val password: String) : Authenticator {
    /** One request chain's Digest retries: how many were made, and the last nonce tried. */
    private data class RetryState(val retries: Int, val lastNonce: String)

    override fun authenticate(route: Route?, response: Response): Request? {
        if (response.code != 401) return null
        val prior = response.request.tag() as? RetryState
        if (prior != null && prior.retries >= MAX_RETRIES) return null
        val challenge =
            response.headers("WWW-Authenticate").firstNotNullOfOrNull { EpsonDigest.parseChallenge(it) } ?: return null
        if (challenge.nonce == prior?.lastNonce) return null
        val priorNonce =
            response.request.header("Authorization")
                ?.let { EpsonDigest.parseChallenge(it) }
                ?.let { if (it.nonce == challenge.nonce) it.nonce else null }
        if (priorNonce != null) return null
        val url = response.request.url
        val uri = url.encodedPath + if (url.encodedQuery.isNullOrEmpty()) "" else "?" + url.encodedQuery
        val header =
            EpsonDigest.authorization(
                username,
                password,
                response.request.method,
                uri,
                challenge,
                nc = 1,
                cnonce = EpsonDigest.newCnonce()
            )
        return response.request
            .newBuilder()
            .header("Authorization", header)
            .tag(RetryState((prior?.retries ?: 0) + 1, challenge.nonce))
            .build()
    }

    private companion object {
        /** The initial challenge plus one stale-fresh-nonce retry. */
        const val MAX_RETRIES = 2
    }
}
