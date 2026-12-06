package com.custom.astrion.radio

import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request

/** A radio station from radio-browser.info: its stream, name, logo, country, codec. */
data class RadioStation(
    val id: String,
    val name: String,
    val url: String,
    val logo: String? = null,
    val country: String = "",
    val codec: String = "",
    val bitrate: Int = 0,
    val tags: String = ""
) {
    /** The stream's MIME type, from its codec. */
    val mime: String
        get() = when (codec.uppercase()) {
            "AAC", "AAC+" -> "audio/aac"
            "OGG" -> "audio/ogg"
            "FLAC" -> "audio/flac"
            else -> "audio/mpeg"
        }
}

/**
 * Radios from radio-browser.info (1.6.5): a free, open directory of more than 50 000 stations, no
 * account nor key. Used for the Google Cast devices' Browse (the most listened-to stations of the
 * remote's country) and Search (by name or genre), and answered as Home Assistant's
 * `browse_media` / `search_media`. The answers are read here, pure, so they are unit-tested;
 * [stations] does the asking, blocking.
 */
object RadioBrowser {
    const val ROOT = "radios://"
    const val TOP = "radios://top"
    private const val LIMIT = 40
    private const val TIMEOUT_S = 8L

    /** Its mirrors, tried in turn (the project asks clients to spread over them). */
    private val SERVERS = listOf("de1.api.radio-browser.info", "nl1.api.radio-browser.info", "at1.api.radio-browser.info")

    private val json = Json { ignoreUnknownKeys = true }

    private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

    /** `/json/stations/…`'s answer: the stations that have a stream, broken ones left out. */
    fun parse(text: String): List<RadioStation> {
        val array = runCatching { json.parseToJsonElement(text) as? JsonArray }.getOrNull() ?: return emptyList()
        return array.mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            if ((o["lastcheckok"] as? JsonPrimitive)?.intOrNull == 0) return@mapNotNull null
            val url = o.str("url_resolved") ?: o.str("url") ?: return@mapNotNull null
            if (!url.startsWith("http://") && !url.startsWith("https://")) return@mapNotNull null
            RadioStation(
                id = o.str("stationuuid") ?: url,
                name = o.str("name") ?: url,
                url = url,
                logo = o.str("favicon")?.takeIf { it.startsWith("http") },
                country = o.str("countrycode").orEmpty(),
                codec = o.str("codec").orEmpty(),
                bitrate = (o["bitrate"] as? JsonPrimitive)?.intOrNull ?: 0,
                tags = o.str("tags").orEmpty()
            )
        }.distinctBy { it.url }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    /** The path of the most listened-to stations in [country] (an ISO code: FR, NL…). */
    fun topPath(country: String) =
        "/json/stations/search?countrycode=${enc(country)}&order=clickcount&reverse=true&hidebroken=true&limit=$LIMIT"

    /** The path of the stations whose name, else genre, holds [query]. */
    fun searchPath(query: String, byTag: Boolean = false) =
        "/json/stations/search?${if (byTag) "tag" else "name"}=${enc(query)}&order=clickcount&reverse=true&hidebroken=true&limit=$LIMIT"

    private val http by lazy { OkHttpClient.Builder().callTimeout(TIMEOUT_S, TimeUnit.SECONDS).build() }

    /** Asks the directory for [path], on its mirrors in turn; empty when none answers. Blocking. */
    fun stations(path: String, userAgent: String): List<RadioStation> {
        for (server in SERVERS) {
            val text =
                runCatching {
                    val r = Request.Builder().url("https://$server$path").header("User-Agent", userAgent).build()
                    http.newCall(r).execute().use { if (it.isSuccessful) it.body?.string() else null }
                }.getOrNull() ?: continue
            return parse(text)
        }
        return emptyList()
    }

    /** By name, else by genre ("jazz", "rock"…) when no name matches. Blocking. */
    fun search(query: String, userAgent: String): List<RadioStation> =
        stations(searchPath(query), userAgent).ifEmpty { stations(searchPath(query.lowercase(), byTag = true), userAgent) }

    // ---- as Home Assistant's media browser ----------------------------------------------------

    /** A station as a browse / search item; played by its stream's address. */
    fun item(s: RadioStation): JsonObject = buildJsonObject {
        put("title", s.name)
        put("media_class", "channel")
        put("media_content_id", s.url)
        put("media_content_type", s.mime)
        s.logo?.let { put("thumbnail", it) }
        put("can_play", true)
        put("can_expand", false)
    }

    private fun folder(title: String, id: String, children: List<JsonObject>? = null): JsonObject = buildJsonObject {
        put("title", title)
        put("media_class", "directory")
        put("media_content_id", id)
        put("media_content_type", "radios")
        put("can_play", false)
        put("can_expand", true)
        children?.let { put("children", JsonArray(it)) }
    }

    /** The Browse root: the radios of [country], and a hint to search for others. */
    fun root(topTitle: String): JsonObject = folder("Radios", ROOT, listOf(folder(topTitle, TOP)))

    fun topFolder(topTitle: String, stations: List<RadioStation>): JsonObject = folder(topTitle, TOP, stations.map { item(it) })

    /** `media_player/search_media`'s `result`, as Home Assistant answers it. */
    fun searchResult(stations: List<RadioStation>): JsonObject = JsonObject(
        mapOf(
            "result" to JsonArray(stations.map { item(it) as JsonElement })
        )
    )
}
