package com.custom.astrion.epson

import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Talks to one Epson projector's web control, over HTTP Digest. Blocking:
 * called from the registry's own threads, never the UI's. A fresh
 * [OkHttpClient] per instance — its [EpsonDigestAuthenticator] is bound to
 * this projector's credentials. Status polls use short timeouts; directsend
 * commands get a longer read timeout because power-on can take most of a minute.
 *
 * Every request carries `X-Requested-With: XMLHttpRequest` and a `Referer`
 * of this projector's own webconf page; without them the projector answers
 * 200 with `Could not get return location`, which [EpsonProtocol] rejects.
 */
class EpsonClient(
    private val host: String,
    private val port: Int = 80,
    private val username: String = "EPSONWEB",
    private val password: String = ""
) {
    private val http: OkHttpClient =
        OkHttpClient
            .Builder()
            .connectTimeout(TIMEOUT_S, TimeUnit.SECONDS)
            .readTimeout(TIMEOUT_S, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .authenticator(EpsonDigestAuthenticator(username, password))
            .build()

    /** Power-on can take longer than the 3-second status-query timeout. */
    private val commandHttp: OkHttpClient =
        http.newBuilder().readTimeout(COMMAND_TIMEOUT_S, TimeUnit.SECONDS).build()

    /** Sends one directsend command; false when the projector didn't take it. */
    fun send(command: String): Boolean {
        val body = get(EpsonProtocol.commandUrl(host, port, command), commandHttp) ?: return false
        // An HTTP 200 can still carry an error body.
        return "Could not get return location" !in body && "ERR" !in body
    }

    /** A `PWR?` answer that says whether the projector answered at all. */
    data class PowerResult(
        /** False only when the request itself failed (network or non-2xx). */
        val reachable: Boolean,
        /** The power, or null when a 200 answer was unparseable or an error. */
        val power: Boolean?
    )

    /** `PWR?` as a [PowerResult]: reachable-but-unparseable is not unreachable. */
    fun queryPowerResult(): PowerResult {
        val body = get(EpsonProtocol.queryUrl(host, port, EpsonProtocol.POWER_QUERY))
            ?: return PowerResult(reachable = false, power = null)
        return PowerResult(reachable = true, power = EpsonProtocol.parsePower(body))
    }

    /** The projector's power from `PWR?`; null when it doesn't answer or errors. */
    fun queryPower(): Boolean? = queryPowerResult().power

    /** The projector's input from `SOURCE?` (only meaningful while on); null when it doesn't answer. */
    fun querySource(): String? = get(EpsonProtocol.queryUrl(host, port, EpsonProtocol.SOURCE_QUERY))?.let(EpsonProtocol::parseSource)

    /** A `json_query` reply for [query]; null when it doesn't answer or errors. */
    fun query(query: String): String? = get(EpsonProtocol.queryUrl(host, port, query))?.let(EpsonProtocol::parseQuery)

    /** A GET's body, or null when it is not a successful answer; the response is always closed. */
    private fun get(url: String, client: OkHttpClient = http): String? = runCatching {
        client.newCall(
            Request
                .Builder()
                .url(url)
                .header("X-Requested-With", "XMLHttpRequest")
                .header("Referer", EpsonProtocol.url(host, port, EpsonProtocol.WEBCONF))
                .build()
        ).execute()
            .use { r -> if (r.isSuccessful) r.body?.string() else null }
    }.getOrNull()

    private companion object {
        const val TIMEOUT_S = 3L
        const val COMMAND_TIMEOUT_S = 35L
    }
}
