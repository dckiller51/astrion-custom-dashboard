package com.custom.astrion.plex

import com.custom.astrion.cards.impl.PlexCompanion
import com.custom.astrion.cards.impl.PlexPlayer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/** What a Plex player plays, as the server's sessions say it (1.6.5). Times in milliseconds. */
data class PlexPlaying(
    val playerName: String,
    val playerId: String,
    val product: String,
    val state: String,
    val type: String,
    val ratingKey: String?,
    val title: String?,
    val series: String?,
    val season: Int?,
    val episode: Int?,
    val artist: String?,
    val album: String?,
    val thumb: String?,
    val durationMs: Long?,
    val offsetMs: Long?
)

/** A remote-control command to a Plex player: its path under `/player/playback/` and its query. */
data class PlexCommand(val path: String, val params: Map<String, String> = emptyMap())

/**
 * A Plex player followed without Home Assistant (1.6.5): played on from the remote ("Play with › A
 * Plex player"), what it plays then comes from the server's sessions (`/status/sessions`), as Home
 * Assistant's Plex integration reads it: a film started or changed on the TV itself shows too.
 * Pure, so it is unit-tested.
 */
object PlexPlayerState {
    private val json = Json { ignoreUnknownKeys = true }

    /** Pause, seek, previous, next, stop, play. */
    const val FEATURES = 1 or 2 or 16 or 32 or 4096 or 16384

    private const val MS = 1000.0

    /** Every session in a `/status/sessions` answer, with the player it plays on. */
    fun parse(body: String): List<PlexPlaying> {
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return emptyList()
        val items = ((root["MediaContainer"] as? JsonObject)?.get("Metadata") as? JsonArray).orEmpty()
        return items.mapNotNull { it as? JsonObject }.mapNotNull { m ->
            val p = m["Player"] as? JsonObject ?: return@mapNotNull null
            val id = p.str("machineIdentifier") ?: return@mapNotNull null
            val type = m.str("type") ?: "movie"
            val episode = type == "episode"
            val track = type == "track"
            PlexPlaying(
                playerName = p.str("title") ?: id,
                playerId = id,
                product = p.str("product").orEmpty(),
                state = p.str("state") ?: "playing",
                type = type,
                ratingKey = m.str("ratingKey"),
                title = m.str("title"),
                series = m.str("grandparentTitle").takeIf { episode },
                season = m.int("parentIndex").takeIf { episode },
                episode = m.int("index").takeIf { episode },
                artist = m.str("grandparentTitle").takeIf { track },
                album = m.str("parentTitle").takeIf { track },
                // A series' poster rather than its episode's still, an album's cover for a song.
                thumb = coverOf(m, episode, track),
                durationMs = m.long("duration"),
                offsetMs = m.long("viewOffset")
            )
        }
    }

    /**
     * The session of the player [wanted] (its name as typed on the web page, its id, or HA's entity
     * of it), or of the player [knownId] (the one a play found under that name: a session may name
     * the player otherwise).
     */
    fun of(sessions: List<PlexPlaying>, wanted: String, knownId: String? = null): PlexPlaying? {
        knownId?.let { id -> sessions.firstOrNull { it.playerId == id }?.let { return it } }
        val player = PlexCompanion.find(sessions.map { PlexPlayer(it.playerName, it.playerId, it.product, emptyList()) }, wanted)
        return player?.let { p -> sessions.firstOrNull { it.playerId == p.id } }
    }

    /** The sessions, for the log: "TV 2025 [Plex for Samsung] playing 41632". */
    fun describe(sessions: List<PlexPlaying>): String =
        sessions.joinToString { "${it.playerName} [${it.product}] ${it.state} ${it.ratingKey}" }.ifEmpty { "none" }

    /** The entity the remote makes of the player [name]: `media_player.astrion_plex_<name>`. */
    fun entityId(name: String): String {
        val slug =
            java.text.Normalizer
                .normalize(name.trim().lowercase(), java.text.Normalizer.Form.NFD)
                .replace(Regex("\\p{M}+"), "")
                .replace(Regex("[^a-z0-9]+"), "_")
                .trim('_')
        return "media_player.astrion_plex_" + slug.ifEmpty { "player" }
    }

    /** playing, paused, buffering; idle when it plays nothing. */
    fun stateOf(p: PlexPlaying?): String = when (p?.state) {
        null -> "idle"
        "paused" -> "paused"
        "buffering" -> "buffering"
        else -> "playing"
    }

    /**
     * The entity's attributes: what plays as Home Assistant's media players say it, the picture
     * through [artUrl] (the remote's own `/plex-art`, which adds the token), the position as of
     * [positionAt].
     */
    fun attributes(name: String, p: PlexPlaying?, positionAt: String?, artUrl: (String) -> String): Map<String, Any?> {
        val a = linkedMapOf<String, Any?>("friendly_name" to name, "supported_features" to FEATURES, "device_class" to "tv")
        p ?: return a
        a["app_name"] = "Plex"
        a["media_title"] = p.title
        a["media_series_title"] = p.series
        a["media_season"] = p.season
        a["media_episode"] = p.episode
        a["media_artist"] = p.artist
        a["media_album_name"] = p.album
        a["media_content_id"] = p.ratingKey
        a["media_content_type"] =
            when (p.type) {
                "episode" -> "tvshow"
                "track" -> "music"
                else -> "movie"
            }
        a["entity_picture"] = p.thumb?.let(artUrl)
        p.durationMs?.let { a["media_duration"] = (it / MS).toLong() }
        p.offsetMs?.let {
            a["media_position"] = (it / MS).toLong()
            a["media_position_updated_at"] = positionAt
        }
        return a.filterValues { it != null }
    }

    /** A `media_player` service for the player, as Plex's remote control says it; null when not one. */
    fun command(service: String, data: Map<String, JsonElement>, p: PlexPlaying?): PlexCommand? {
        val type = if (p?.type == "track") "music" else "video"
        val path =
            when (service) {
                "media_play" -> "play"
                "media_pause" -> "pause"
                "media_play_pause" -> if (p?.state == "paused") "play" else "pause"
                "media_stop", "turn_off" -> "stop"
                "media_next_track" -> "skipNext"
                "media_previous_track" -> "skipPrevious"
                "media_seek" -> {
                    val s = (data["seek_position"] as? JsonPrimitive)?.doubleOrNull ?: return null
                    return PlexCommand("seekTo", mapOf("type" to type, "offset" to (s * MS).toLong().coerceAtLeast(0L).toString()))
                }
                else -> return null
            }
        return PlexCommand(path, mapOf("type" to type))
    }

    /** [p] as the command left it, until the server says it (a pause shows at once). */
    fun after(p: PlexPlaying, command: PlexCommand): PlexPlaying? = when (command.path) {
        "play" -> p.copy(state = "playing")
        "pause" -> p.copy(state = "paused")
        "stop" -> null
        "seekTo" -> p.copy(offsetMs = command.params["offset"]?.toLongOrNull() ?: p.offsetMs)
        else -> p
    }

    private fun coverOf(m: JsonObject, episode: Boolean, track: Boolean): String? = when {
        episode -> m.str("grandparentThumb")
        track -> m.str("parentThumb")
        else -> null
    } ?: m.str("thumb")

    private fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun JsonObject.int(key: String) = (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.long(key: String) = (this[key] as? JsonPrimitive)?.longOrNull
}
