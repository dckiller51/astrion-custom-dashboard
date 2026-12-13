package com.custom.astrion.musiccast

import java.net.HttpURLConnection
import java.net.URL

/**
 * A MusicCast device's web API at [host] (1.6.6): plain GETs under
 * [MusicCastProtocol.BASE], JSON back. Blocking; never throws: null when it doesn't answer.
 */
class MusicCastClient(private val host: String) {
    fun get(path: String): String? = runCatching {
        val c = URL("http://$host${MusicCastProtocol.BASE}$path").openConnection() as HttpURLConnection
        c.connectTimeout = TIMEOUT_MS
        c.readTimeout = TIMEOUT_MS
        try {
            if (c.responseCode !in HTTP_OK) null else c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }.getOrNull()

    /** A request whose answer only says done or not (`response_code` 0). */
    fun send(path: String): Boolean = MusicCastProtocol.done(get(path))

    companion object {
        private const val TIMEOUT_MS = 3000
        private val HTTP_OK = 200..299

        /** What answers at [host]: its model and zones; null when no MusicCast device does. */
        fun check(host: String): Pair<String, List<String>>? {
            val c = MusicCastClient(host)
            val model = MusicCastProtocol.model(c.get("system/getDeviceInfo")) ?: return null
            val zones = MusicCastProtocol.features(c.get("system/getFeatures"))?.zones?.map { it.id } ?: listOf(MusicCastProtocol.MAIN)
            return model to zones
        }
    }
}
