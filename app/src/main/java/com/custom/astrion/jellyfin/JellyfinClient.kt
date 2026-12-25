package com.custom.astrion.jellyfin

import java.net.HttpURLConnection
import java.net.URL

/**
 * A Jellyfin server's API at [host] (`http://…:8096`) with an API key (1.6.7). Blocking; never
 * throws: null (or false) when it doesn't answer.
 */
class JellyfinClient(host: String, private val key: String) {
    private val base = host.trim().trimEnd('/')

    /** Who asks: the remote, as Jellyfin's apps say it (`Authorization: MediaBrowser …`). */
    private val auth =
        "MediaBrowser Client=\"Astrion\", Device=\"Astrion remote\", DeviceId=\"$DEVICE_ID\", Version=\"1\", Token=\"$key\""

    fun get(path: String): String? = call("GET", path)

    /** A command (`/Sessions/…/Playing…`): true when the server took it. */
    fun send(request: JfRequest): Boolean = call(request.method, request.path) != null

    /** A picture (`/Items/{id}/Images/Primary`): its bytes and type. */
    fun image(id: String, tag: String, maxHeight: Int): Pair<ByteArray, String>? = runCatching {
        val c = open("GET", "/Items/$id/Images/Primary?maxHeight=$maxHeight&quality=85&tag=$tag")
        try {
            if (c.responseCode !in HTTP_OK) null else c.inputStream.use { it.readBytes() } to (c.contentType ?: "image/jpeg")
        } finally {
            c.disconnect()
        }
    }.getOrNull()

    private fun open(method: String, path: String): HttpURLConnection = (URL(base + path).openConnection() as HttpURLConnection).apply {
        requestMethod = method
        connectTimeout = TIMEOUT_MS
        readTimeout = TIMEOUT_MS
        setRequestProperty("Authorization", auth)
        setRequestProperty("Accept", "application/json")
        if (method == "POST") {
            doOutput = true
            setFixedLengthStreamingMode(0)
        }
    }

    private fun call(method: String, path: String): String? = runCatching {
        val c = open(method, path)
        try {
            if (method == "POST") c.outputStream.close()
            if (c.responseCode !in HTTP_OK) null else c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }.getOrNull()

    companion object {
        private const val TIMEOUT_MS = 5000
        private val HTTP_OK = 200..299

        /** The remote's own id with Jellyfin: its own session is left out of the clients. */
        const val DEVICE_ID = "astrion-remote"
    }
}
