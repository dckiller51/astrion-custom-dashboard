package com.custom.astrion.jellyfin

import java.net.URLEncoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** An item of the Jellyfin library: a film, a series, a season, an episode, a song, a folder… */
data class JfItem(
    val id: String,
    val name: String,
    val type: String,
    val isFolder: Boolean,
    val collectionType: String? = null,
    val series: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val year: Int? = null,
    val artist: String? = null,
    val album: String? = null,
    val durationS: Long? = null,
    /** The item whose primary picture shows it (a series' for an episode, an album's for a song), and that picture's tag. */
    val imageId: String? = null,
    val imageTag: String? = null
)

/** A Jellyfin client app (a TV's, a box's): what it plays, where it is in it. */
data class JfSession(
    val id: String,
    val deviceId: String,
    val deviceName: String,
    val client: String,
    val controllable: Boolean,
    val item: JfItem?,
    val positionS: Long?,
    val paused: Boolean
)

/** A Jellyfin user (the library is browsed as one). */
data class JfUser(val id: String, val name: String, val admin: Boolean)

/** A request to the server: its method and path (query included). */
data class JfRequest(val method: String, val path: String)

/**
 * Jellyfin (1.6.7), without Home Assistant: the server's API (an API key made in Jellyfin's
 * Dashboard › API Keys), as its phone app and Home Assistant's Jellyfin integration use it. Each
 * client app that can be remote-controlled (Jellyfin on a TV, a box, a Fire TV…) becomes a
 * `media_player`: what it plays (title, series, poster, progress) with play/pause, seek,
 * next/previous and stop; the library browsed and searched from the media player card, a film or
 * an episode played on that client. Pure, so it is unit-tested.
 */
object JellyfinProtocol {
    const val ROOT = "jellyfin:"
    const val RESUME = "jellyfin:resume"
    private const val PREFIX = "jellyfin:"

    /** Ticks per second (Jellyfin's times are in 100 ns). */
    const val TICKS = 10_000_000L

    private const val PAUSE = 1
    private const val SEEK = 2
    private const val PREVIOUS_TRACK = 16
    private const val NEXT_TRACK = 32
    private const val PLAY_MEDIA = 512
    private const val STOP = 4096
    private const val PLAY = 16384
    private const val BROWSE_MEDIA = 131072

    const val FEATURES = PAUSE or SEEK or PREVIOUS_TRACK or NEXT_TRACK or PLAY_MEDIA or STOP or PLAY or BROWSE_MEDIA

    private const val LIMIT = 300
    private const val SEARCH_LIMIT = 40
    private const val RESUME_LIMIT = 30
    private const val FIELDS = "PrimaryImageAspectRatio,ProductionYear"

    /** What can be played as it is (a series: its next episode, see [JellyfinRegistry]). */
    private val PLAYABLE = setOf("Movie", "Episode", "Audio", "MusicAlbum", "Playlist", "Series", "Season", "MusicVideo", "Video")

    private val json = Json { ignoreUnknownKeys = true }

    // ---- reading the server --------------------------------------------------------------------

    private fun parse(text: String?): JsonElement? = text?.let { runCatching { json.parseToJsonElement(it) }.getOrNull() }

    fun item(o: JsonObject): JfItem? {
        val id = o.str("Id") ?: return null
        val type = o.str("Type") ?: "Folder"
        val tags = o["ImageTags"] as? JsonObject
        val own = (tags?.get("Primary") as? JsonPrimitive)?.contentOrNull
        // An episode shows its series' poster, a song its album's cover, as Jellyfin's apps do.
        val (imageId, imageTag) =
            when {
                type == "Episode" && o.str("SeriesPrimaryImageTag") != null -> o.str("SeriesId") to o.str("SeriesPrimaryImageTag")
                type == "Audio" && o.str("AlbumPrimaryImageTag") != null -> o.str("AlbumId") to o.str("AlbumPrimaryImageTag")
                own != null -> id to own
                else -> null to null
            }
        return JfItem(
            id = id,
            name = o.str("Name") ?: id,
            type = type,
            isFolder = o.bool("IsFolder") == true,
            collectionType = o.str("CollectionType"),
            series = o.str("SeriesName"),
            season = o.int("ParentIndexNumber").takeIf { type == "Episode" },
            episode = o.int("IndexNumber").takeIf { type == "Episode" },
            year = o.int("ProductionYear"),
            artist =
            (o["Artists"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.joinToString(", ")?.ifEmpty { null }
                ?: o.str("AlbumArtist"),
            album = o.str("Album"),
            durationS = o.long("RunTimeTicks")?.let { it / TICKS },
            imageId = imageId,
            imageTag = imageTag
        )
    }

    /** `Items` of an answer (`/Users/{id}/Items`, `/Users/{id}/Views`), or a bare list. */
    fun items(text: String?): List<JfItem> {
        val list =
            when (val e = parse(text)) {
                is JsonArray -> e
                is JsonObject -> e["Items"] as? JsonArray
                else -> null
            }
        return list.orEmpty().mapNotNull { (it as? JsonObject)?.let(::item) }
    }

    /** One item's answer (`/Users/{id}/Items/{item}`). */
    fun single(text: String?): JfItem? = (parse(text) as? JsonObject)?.let(::item)

    fun sessions(text: String?): List<JfSession> = (parse(text) as? JsonArray).orEmpty().mapNotNull { e ->
        val o = e as? JsonObject ?: return@mapNotNull null
        val id = o.str("Id") ?: return@mapNotNull null
        val play = o["PlayState"] as? JsonObject
        JfSession(
            id = id,
            deviceId = o.str("DeviceId") ?: id,
            deviceName = o.str("DeviceName") ?: o.str("Client") ?: "Jellyfin",
            client = o.str("Client").orEmpty(),
            controllable = o.bool("SupportsRemoteControl") == true,
            item = (o["NowPlayingItem"] as? JsonObject)?.let(::item),
            positionS = play?.long("PositionTicks")?.let { it / TICKS },
            paused = play?.bool("IsPaused") == true
        )
    }

    fun users(text: String?): List<JfUser> = (parse(text) as? JsonArray).orEmpty().mapNotNull { e ->
        val o = e as? JsonObject ?: return@mapNotNull null
        val id = o.str("Id") ?: return@mapNotNull null
        JfUser(id, o.str("Name") ?: id, ((o["Policy"] as? JsonObject)?.bool("IsAdministrator")) == true)
    }

    /** `/System/Info`: the server's name, when a Jellyfin server answered. */
    fun serverName(text: String?): String? = (parse(text) as? JsonObject)?.let {
        it.str("ServerName")
            ?: it.str("Id")?.let { _ -> "Jellyfin" }
    }

    // ---- requests ------------------------------------------------------------------------------

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    fun viewsPath(user: String) = "/Users/$user/Views"

    fun childrenPath(user: String, parent: String) =
        "/Users/$user/Items?ParentId=${enc(parent)}&SortBy=SortName&SortOrder=Ascending&Fields=$FIELDS&Limit=$LIMIT"

    fun resumePath(user: String) = "/Users/$user/Items/Resume?Limit=$RESUME_LIMIT&Fields=$FIELDS&MediaTypes=Video"

    fun searchPath(user: String, query: String) =
        "/Users/$user/Items?searchTerm=${enc(query)}&Recursive=true&IncludeItemTypes=Movie,Series,Episode,MusicAlbum,Audio,MusicArtist" +
            "&Fields=$FIELDS&Limit=$SEARCH_LIMIT"

    fun nextUpPath(user: String, series: String) = "/Shows/NextUp?SeriesId=${enc(series)}&UserId=$user&Limit=1"

    fun firstEpisodePath(user: String, series: String) =
        "/Users/$user/Items?ParentId=${enc(series)}&Recursive=true&IncludeItemTypes=Episode&SortBy=ParentIndexNumber,IndexNumber&Limit=1"

    fun play(session: String, item: String) = JfRequest("POST", "/Sessions/$session/Playing?playCommand=PlayNow&itemIds=${enc(item)}")

    /** The item a content id names: `jellyfin:<id>`, or a bare id. */
    fun itemIdOf(contentId: String?): String? = contentId?.removePrefix(PREFIX)?.takeIf { it.isNotBlank() && it != "resume" }

    private val PLAYSTATE =
        mapOf(
            "media_play" to "Unpause",
            "media_pause" to "Pause",
            "media_play_pause" to "PlayPause",
            "media_stop" to "Stop",
            "turn_off" to "Stop",
            "media_next_track" to "NextTrack",
            "media_previous_track" to "PreviousTrack"
        )

    /** A transport service on [session] as its request; null when not one (`play_media` is the registry's). */
    fun command(service: String, data: Map<String, Any?>, session: JfSession): JfRequest? {
        PLAYSTATE[service]?.let { return JfRequest("POST", "/Sessions/${session.id}/Playing/$it") }
        if (service != "media_seek") return null
        val s = (data["seek_position"] as? Number)?.toDouble() ?: return null
        return JfRequest("POST", "/Sessions/${session.id}/Playing/Seek?SeekPositionTicks=${(s.coerceAtLeast(0.0) * TICKS).toLong()}")
    }

    // ---- as an entity --------------------------------------------------------------------------

    /** off (the app isn't open), playing / paused, else idle. */
    fun stateOf(s: JfSession?): String = when {
        s == null -> "off"
        s.item == null -> "idle"
        s.paused -> "paused"
        else -> "playing"
    }

    fun contentTypeOf(item: JfItem): String = when (item.type) {
        "Episode", "Series", "Season" -> "tvshow"
        "Audio", "MusicAlbum", "MusicArtist" -> "music"
        else -> "movie"
    }

    /** The client's `media_player` attributes; the pictures through [art] (the remote's own proxy, which adds the key). */
    fun attributes(name: String, s: JfSession?, positionAt: String?, art: (String, String) -> String): Map<String, Any?> {
        val a = linkedMapOf<String, Any?>("friendly_name" to name, "supported_features" to FEATURES, "device_class" to "tv")
        val item = s?.item ?: return a
        a["app_name"] = "Jellyfin"
        a["media_title"] = item.name
        a["media_series_title"] = item.series
        a["media_season"] = item.season
        a["media_episode"] = item.episode
        a["media_artist"] = item.artist
        a["media_album_name"] = item.album
        a["media_content_id"] = PREFIX + item.id
        a["media_content_type"] = contentTypeOf(item)
        a["entity_picture"] = item.imageId?.let { id -> item.imageTag?.let { art(id, it) } }
        a["media_duration"] = item.durationS
        s.positionS?.let {
            a["media_position"] = it
            a["media_position_updated_at"] = positionAt
        }
        return a.filterValues { it != null }
    }

    // ---- browsing and searching ----------------------------------------------------------------

    private fun mediaClass(item: JfItem): String = when (item.type) {
        "Movie" -> "movie"
        "Series" -> "tv_show"
        "Season" -> "season"
        "Episode" -> "episode"
        "Audio" -> "track"
        "MusicAlbum" -> "album"
        "MusicArtist" -> "artist"
        "Playlist" -> "playlist"
        "MusicVideo", "Video" -> "video"
        else -> "directory"
    }

    /** An item as Home Assistant's media browser lists it. */
    fun browseItem(item: JfItem, art: (String, String) -> String): JsonObject = buildJsonObject {
        val title =
            when {
                item.type == "Episode" && item.episode != null -> "${item.episode}. ${item.name}"
                item.type == "Movie" && item.year != null -> "${item.name} (${item.year})"
                else -> item.name
            }
        put("title", title)
        put("media_class", mediaClass(item))
        put("media_content_id", PREFIX + item.id)
        put("media_content_type", contentTypeOf(item))
        item.imageId?.let { id -> item.imageTag?.let { put("thumbnail", art(id, it)) } }
        // A series opens (its seasons); a film, an episode, a song plays.
        val expands = item.isFolder || item.type in setOf("Series", "Season", "MusicAlbum", "MusicArtist", "Playlist")
        put("can_expand", expands)
        put("can_play", !expands && item.type in PLAYABLE)
    }

    fun folder(title: String, id: String, children: List<JsonObject>? = null): JsonObject = buildJsonObject {
        put("title", title)
        put("media_class", "directory")
        put("media_content_id", id)
        put("media_content_type", "jellyfin")
        put("can_play", false)
        put("can_expand", true)
        children?.let { put("children", JsonArray(it)) }
    }

    /** The root: "Continue watching" when there's something to resume, then the libraries. */
    fun root(views: List<JfItem>, resume: List<JfItem>, resumeTitle: String, art: (String, String) -> String): JsonObject {
        val shelf = if (resume.isEmpty()) emptyList() else listOf(folder(resumeTitle, RESUME))
        return folder("Jellyfin", ROOT, shelf + views.map { browseItem(it, art) })
    }

    /** `media_player/search_media`'s `result`, as Home Assistant answers it. */
    fun searchResult(found: List<JfItem>, art: (String, String) -> String): JsonObject =
        JsonObject(mapOf("result" to JsonArray(found.map { browseItem(it, art) })))

    private fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun JsonObject.int(key: String) = (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.long(key: String) = (this[key] as? JsonPrimitive)?.longOrNull

    private fun JsonObject.bool(key: String) = (this[key] as? JsonPrimitive)?.booleanOrNull
}
