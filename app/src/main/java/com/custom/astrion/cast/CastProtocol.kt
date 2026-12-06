package com.custom.astrion.cast

import java.io.ByteArrayOutputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

/** One Cast message: who from, who to, on which channel, its JSON text. */
data class CastMessage(val source: String, val destination: String, val namespace: String, val payload: String)

/** A Cast device added on the web page (1.6.5). */
data class CastSpec(val entityId: String, val name: String, val id: String, val host: String, val port: Int = CastProtocol.PORT)

/** The app running on the device (Netflix, YouTube, Plex…), as the receiver says it. */
data class CastApp(
    val appId: String,
    val name: String,
    val sessionId: String,
    val transportId: String,
    val statusText: String?,
    /** It speaks the media channel: what it plays can be read and driven. */
    val media: Boolean
) {
    /** The device's own idle screen (its backdrop): nothing running. */
    val idle: Boolean get() = appId == CastProtocol.BACKDROP_APP || appId == CastProtocol.IDLE_SCREEN_APP
}

/** The receiver's state: its volume and what runs. */
data class CastReceiver(val volume: Double? = null, val muted: Boolean? = null, val app: CastApp? = null)

/** What the running app plays (the media channel). */
data class CastMedia(
    val mediaSessionId: Int,
    val playerState: String,
    val position: Double? = null,
    val duration: Double? = null,
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val series: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val image: String? = null,
    val contentType: String? = null
)

/** A Plex item to cast (1.6.5): the server (its id, address, token) and the item with its play queue. */
data class CastPlexItem(
    val serverId: String,
    val protocol: String,
    val address: String,
    val port: Int,
    val token: String,
    val ratingKey: String,
    val queueId: String
)

/** What a `media_player` service asks of the device. */
sealed class CastCommand {
    /** On the media channel of the app running. */
    data class Media(val type: String, val extra: Map<String, Any?> = emptyMap()) : CastCommand()

    data class Volume(val level: Double) : CastCommand()

    data class Mute(val muted: Boolean) : CastCommand()

    /** Volume up or down by a step, from [CastReceiver.volume]. */
    data class VolumeStep(val up: Boolean) : CastCommand()

    /** Quits the app running (the device back to its idle screen). */
    data object Quit : CastCommand()

    /** Starts the device's own media player, as Home Assistant's turn_on: it shows as on (1.6.5). */
    data object Wake : CastCommand()

    /** Plays an address with the device's own media player app. */
    data class PlayUrl(val url: String, val contentType: String) : CastCommand()
}

/**
 * Google Cast (1.6.5), pure: the CASTV2 frames (a length, then a small protobuf message carrying
 * JSON), the receiver's and the media channel's messages and answers, and what a Cast device is as
 * a Home Assistant `media_player`. The connection itself is [CastClient]'s. Unit-tested.
 */
object CastProtocol {
    const val PORT = 8009
    const val SENDER = "sender-0"
    const val RECEIVER = "receiver-0"

    const val NS_CONNECTION = "urn:x-cast:com.google.cast.tp.connection"
    const val NS_HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat"
    const val NS_RECEIVER = "urn:x-cast:com.google.cast.receiver"
    const val NS_MEDIA = "urn:x-cast:com.google.cast.media"

    /** Google's default media receiver: plays an address. */
    const val DEFAULT_MEDIA_APP = "CC1AD845"
    const val BACKDROP_APP = "E8C28D3C"

    /** Plex's own Cast receiver: plays an item of a Plex server (1.6.5). */
    const val PLEX_APP = "9AC194DC"
    const val IDLE_SCREEN_APP = "Backdrop"

    private const val MAX_FRAME = 64 * 1024
    private const val VOLUME_STEP = 0.05

    private val json = Json { ignoreUnknownKeys = true }

    // ---- frames ------------------------------------------------------------------------

    private fun ByteArrayOutputStream.varint(value: Long) {
        var v = value
        while (v and 0x7FL.inv() != 0L) {
            write(((v and 0x7F) or 0x80).toInt())
            v = v ushr 7
        }
        write(v.toInt())
    }

    private fun ByteArrayOutputStream.field(number: Int, wireType: Int) = varint(((number shl 3) or wireType).toLong())

    private fun ByteArrayOutputStream.string(number: Int, value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        field(number, 2)
        varint(bytes.size.toLong())
        write(bytes)
    }

    /** [m] as CastMessage protobuf, after its 4-byte big-endian length: ready to send. */
    fun encode(m: CastMessage): ByteArray {
        val body = ByteArrayOutputStream()
        body.field(1, 0)
        body.varint(0) // protocol_version CASTV2_1_0
        body.string(2, m.source)
        body.string(3, m.destination)
        body.string(4, m.namespace)
        body.field(5, 0)
        body.varint(0) // payload_type STRING
        body.string(6, m.payload)
        val b = body.toByteArray()
        val out = ByteArrayOutputStream(b.size + 4)
        out.write(b.size ushr 24 and 0xFF)
        out.write(b.size ushr 16 and 0xFF)
        out.write(b.size ushr 8 and 0xFF)
        out.write(b.size and 0xFF)
        out.write(b)
        return out.toByteArray()
    }

    /** A frame's length from its 4 first bytes; null when out of bounds (not a Cast stream). */
    fun frameLength(header: ByteArray): Int? {
        if (header.size < 4) return null
        val n = (header[0].toInt() and 0xFF shl 24) or (header[1].toInt() and 0xFF shl 16) or
            (header[2].toInt() and 0xFF shl 8) or (header[3].toInt() and 0xFF)
        return n.takeIf { it in 1..MAX_FRAME }
    }

    /** A frame's body (without its length) as a message; null for a binary one or a broken one. */
    fun decode(body: ByteArray): CastMessage? {
        var i = 0
        fun varint(): Long {
            var shift = 0
            var result = 0L
            while (i < body.size) {
                val b = body[i++].toInt() and 0xFF
                result = result or ((b and 0x7F).toLong() shl shift)
                if (b and 0x80 == 0) return result
                shift += 7
            }
            error("truncated")
        }
        val strings = HashMap<Int, String>()
        return runCatching {
            while (i < body.size) {
                val key = varint().toInt()
                val number = key ushr 3
                when (key and 7) {
                    0 -> varint()
                    2 -> {
                        val len = varint().toInt()
                        require(len >= 0 && i + len <= body.size)
                        strings[number] = String(body, i, len, Charsets.UTF_8)
                        i += len
                    }
                    else -> error("wire type")
                }
            }
            CastMessage(strings[2] ?: return null, strings[3] ?: return null, strings[4] ?: return null, strings[6] ?: return null)
        }.getOrNull()
    }

    // ---- messages ----------------------------------------------------------------------

    fun connect(destination: String) =
        CastMessage(SENDER, destination, NS_CONNECTION, """{"type":"CONNECT","origin":{},"userAgent":"Astrion"}""")

    fun close(destination: String) = CastMessage(SENDER, destination, NS_CONNECTION, """{"type":"CLOSE"}""")

    fun ping() = CastMessage(SENDER, RECEIVER, NS_HEARTBEAT, """{"type":"PING"}""")

    fun pong() = CastMessage(SENDER, RECEIVER, NS_HEARTBEAT, """{"type":"PONG"}""")

    private fun obj(vararg fields: Pair<String, Any?>): String = toJson(mapOf(*fields)).toString()

    fun getStatus(requestId: Int) = CastMessage(SENDER, RECEIVER, NS_RECEIVER, obj("type" to "GET_STATUS", "requestId" to requestId))

    fun launch(appId: String, requestId: Int) =
        CastMessage(SENDER, RECEIVER, NS_RECEIVER, obj("type" to "LAUNCH", "appId" to appId, "requestId" to requestId))

    fun quit(sessionId: String, requestId: Int) =
        CastMessage(SENDER, RECEIVER, NS_RECEIVER, obj("type" to "STOP", "sessionId" to sessionId, "requestId" to requestId))

    fun setVolume(requestId: Int, level: Double? = null, muted: Boolean? = null): CastMessage {
        val volume = buildMap<String, Any?> {
            level?.let { put("level", it.coerceIn(0.0, 1.0)) }
            muted?.let { put("muted", it) }
        }
        return CastMessage(SENDER, RECEIVER, NS_RECEIVER, obj("type" to "SET_VOLUME", "volume" to volume, "requestId" to requestId))
    }

    fun mediaStatus(transportId: String, requestId: Int) =
        CastMessage(SENDER, transportId, NS_MEDIA, obj("type" to "GET_STATUS", "requestId" to requestId))

    /** PLAY, PAUSE, STOP, SEEK (with `currentTime`)… on the media session [mediaSessionId]. */
    fun media(transportId: String, mediaSessionId: Int, type: String, requestId: Int, extra: Map<String, Any?> = emptyMap()) = CastMessage(
        SENDER,
        transportId,
        NS_MEDIA,
        toJson(mapOf("type" to type, "mediaSessionId" to mediaSessionId, "requestId" to requestId) + extra).toString()
    )

    /** LOAD [url] in the default media receiver ([transportId]): it plays at once. */
    fun load(
        transportId: String,
        url: String,
        contentType: String,
        requestId: Int,
        title: String? = null,
        image: String? = null,
        live: Boolean = false
    ): CastMessage {
        // 1.6.5: a radio's name and logo, shown on the device (a Nest Hub's screen) and read back.
        val metadata =
            buildMap<String, Any?> {
                put("metadataType", if (contentType.startsWith("audio")) METADATA_MUSIC else METADATA_GENERIC)
                title?.let { put("title", it) }
                image?.let { put("images", listOf(mapOf("url" to it))) }
            }
        return CastMessage(
            SENDER,
            transportId,
            NS_MEDIA,
            obj(
                "type" to "LOAD",
                "requestId" to requestId,
                "autoplay" to true,
                "currentTime" to 0,
                "media" to
                    mapOf(
                        "contentId" to url,
                        "streamType" to if (live) "LIVE" else "BUFFERED",
                        "contentType" to contentType,
                        "metadata" to metadata
                    )
            )
        )
    }

    private const val METADATA_GENERIC = 0
    private const val METADATA_MUSIC = 3

    /**
     * LOAD a Plex item in Plex's receiver (1.6.5), as the Plex app on a phone casts it: the item's
     * key, its play queue, and the server it reads from ([address]:[port], with the token). Sent
     * on the media channel of the receiver's session [sessionId].
     */
    fun plexLoad(transportId: String, sessionId: String, requestId: Int, item: CastPlexItem) = CastMessage(
        SENDER,
        transportId,
        NS_MEDIA,
        obj(
            "type" to "LOAD",
            "requestId" to requestId,
            "sessionId" to sessionId,
            "autoplay" to true,
            "currentTime" to 0,
            "media" to
                mapOf(
                    "contentId" to "/library/metadata/${item.ratingKey}",
                    "streamType" to "BUFFERED",
                    "contentType" to "video",
                    "customData" to
                        mapOf(
                            "offset" to 0,
                            "directPlay" to true,
                            "directStream" to true,
                            "subtitleSize" to PLEX_SUBTITLE_SIZE,
                            "audioBoost" to PLEX_AUDIO_BOOST,
                            "server" to
                                mapOf(
                                    "machineIdentifier" to item.serverId,
                                    "transcoderVideo" to true,
                                    "transcoderVideoRemuxOnly" to false,
                                    "transcoderAudio" to true,
                                    "version" to PLEX_RECEIVER_SERVER_VERSION,
                                    "myPlexSubscription" to false,
                                    "isVerifiedHostname" to false,
                                    "protocol" to item.protocol,
                                    "address" to item.address,
                                    "port" to item.port,
                                    "accessToken" to item.token
                                ),
                            "containerKey" to "/playQueues/${item.queueId}?own=1&window=200"
                        )
                )
        )
    )

    private const val PLEX_SUBTITLE_SIZE = 100
    private const val PLEX_AUDIO_BOOST = 100

    /** The server version Plex's receiver is told: any recent one. */
    private const val PLEX_RECEIVER_SERVER_VERSION = "1.40.0.0"

    // ---- answers -----------------------------------------------------------------------

    private fun parse(payload: String): JsonObject? = runCatching { json.parseToJsonElement(payload) as? JsonObject }.getOrNull()

    private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun JsonObject.num(k: String) = (this[k] as? JsonPrimitive)?.doubleOrNull

    private fun JsonObject.int(k: String) = (this[k] as? JsonPrimitive)?.intOrNull

    /** The message's `type` (RECEIVER_STATUS, MEDIA_STATUS, PING, CLOSE…). */
    fun typeOf(payload: String): String? = parse(payload)?.str("type")

    /** RECEIVER_STATUS: the volume and the app running; null when it isn't one. */
    fun receiver(payload: String): CastReceiver? {
        val o = parse(payload)?.takeIf { it.str("type") == "RECEIVER_STATUS" } ?: return null
        val status = o["status"] as? JsonObject ?: return CastReceiver()
        val volume = status["volume"] as? JsonObject
        val app =
            (status["applications"] as? JsonArray)?.firstNotNullOfOrNull { el ->
                val a = el as? JsonObject ?: return@firstNotNullOfOrNull null
                val appId = a.str("appId") ?: return@firstNotNullOfOrNull null
                val namespaces = (a["namespaces"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.str("name") }
                CastApp(
                    appId = appId,
                    name = a.str("displayName") ?: appId,
                    sessionId = a.str("sessionId").orEmpty(),
                    transportId = a.str("transportId").orEmpty(),
                    statusText = a.str("statusText"),
                    media = NS_MEDIA in namespaces
                )
            }
        return CastReceiver(volume?.num("level"), (volume?.get("muted") as? JsonPrimitive)?.booleanOrNull, app)
    }

    /** MEDIA_STATUS: what plays; null when it isn't one, or when nothing plays (an empty status). */
    fun media(payload: String): CastMedia? {
        val o = parse(payload)?.takeIf { it.str("type") == "MEDIA_STATUS" } ?: return null
        val s = (o["status"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return null
        val id = s.int("mediaSessionId") ?: return null
        val m = s["media"] as? JsonObject
        val meta = m?.get("metadata") as? JsonObject
        val image =
            (meta?.get("images") as? JsonArray)?.firstNotNullOfOrNull { (it as? JsonObject)?.str("url") }
        return CastMedia(
            mediaSessionId = id,
            playerState = s.str("playerState") ?: "IDLE",
            position = s.num("currentTime"),
            duration = m?.num("duration")?.takeIf { it > 0 },
            title = meta?.str("title"),
            artist = meta?.str("artist") ?: meta?.str("albumArtist") ?: meta?.str("subtitle"),
            album = meta?.str("albumName"),
            series = meta?.str("seriesTitle"),
            season = meta?.int("season"),
            episode = meta?.int("episode"),
            image = image,
            contentType = m?.str("contentType")
        )
    }

    /**
     * A status update over what was known (1.6.5): most MEDIA_STATUS leave out `media` (only the
     * state and time change), so the same session keeps its title, picture and type.
     */
    fun merge(old: CastMedia?, new: CastMedia?): CastMedia? {
        if (new == null || old == null || old.mediaSessionId != new.mediaSessionId) return new
        return new.copy(
            duration = new.duration ?: old.duration,
            title = new.title ?: old.title,
            artist = new.artist ?: old.artist,
            album = new.album ?: old.album,
            series = new.series ?: old.series,
            season = new.season ?: old.season,
            episode = new.episode ?: old.episode,
            image = new.image ?: old.image,
            contentType = new.contentType ?: old.contentType
        )
    }

    /**
     * A radio we sent (1.6.5): its name and logo when the device doesn't say them, and always audio,
     * so a card reads it as music (not a film to look up by its name).
     */
    fun withStation(m: CastMedia?, name: String, logo: String?): CastMedia? = m?.copy(
        title = m.title ?: name,
        image = m.image ?: logo,
        contentType = m.contentType?.takeIf { it.startsWith("audio") } ?: "audio/mpeg"
    )

    /** MEDIA_STATUS with an empty list: the media ended, nothing plays. */
    fun mediaEnded(payload: String): Boolean {
        val o = parse(payload)?.takeIf { it.str("type") == "MEDIA_STATUS" } ?: return false
        return (o["status"] as? JsonArray)?.isEmpty() == true
    }

    // ---- as a media_player ---------------------------------------------------------------

    /** HA's MediaPlayerEntityFeature: pause, seek, volume set/mute/step, previous/next, turn on/off, play media, stop, play, browse. */
    const val FEATURES = 1 or 2 or 4 or 8 or 16 or 32 or 128 or 256 or 512 or 1024 or 4096 or 16384 or 131072

    /** off (unreachable), idle (its idle screen), playing, paused, buffering, on (an app with nothing to say). */
    fun stateOf(reachable: Boolean, r: CastReceiver?, m: CastMedia?): String = when {
        !reachable -> "unavailable"
        r?.app == null || r.app.idle -> "off"
        m == null -> "on"
        else ->
            when (m.playerState) {
                "PLAYING" -> "playing"
                "PAUSED" -> "paused"
                "BUFFERING", "LOADING" -> "buffering"
                else -> "idle"
            }
    }

    /** The device's `media_player` attributes. */
    fun attributes(spec: CastSpec, r: CastReceiver?, m: CastMedia?, nowIso: String): Map<String, Any?> {
        val a = linkedMapOf<String, Any?>("friendly_name" to spec.name, "supported_features" to FEATURES, "device_class" to "tv")
        r?.volume?.let { a["volume_level"] = it }
        r?.muted?.let { a["is_volume_muted"] = it }
        val app = r?.app?.takeIf { !it.idle } ?: return a
        a["app_id"] = app.appId
        a["app_name"] = app.name
        if (m == null) {
            app.statusText?.takeIf { it != app.name }?.let { a["media_title"] = it }
            return a
        }
        a.putAll(mediaAttributes(m, app, nowIso))
        return a
    }

    private fun mediaAttributes(m: CastMedia, app: CastApp, nowIso: String): Map<String, Any?> {
        val a =
            linkedMapOf<String, Any?>(
                "media_title" to (m.title ?: app.statusText),
                "media_artist" to m.artist,
                "media_album_name" to m.album,
                "media_series_title" to m.series,
                "media_season" to m.season,
                "media_episode" to m.episode,
                "entity_picture" to m.image
            )
        a["media_content_type"] =
            when {
                m.series != null -> "tvshow"
                m.contentType?.startsWith("audio") == true || m.album != null -> "music"
                else -> "video"
            }
        m.duration?.let { a["media_duration"] = it.toLong() }
        m.position?.let {
            a["media_position"] = it.toLong()
            a["media_position_updated_at"] = nowIso
        }
        return a.filterValues { it != null }
    }

    /** What a `media_player` service is for the device; null when not supported. */
    fun service(service: String, data: Map<String, JsonElement>): CastCommand? {
        MEDIA_COMMANDS[service]?.let { return CastCommand.Media(it) }
        return when (service) {
            "media_seek" -> data.number("seek_position")?.let { CastCommand.Media("SEEK", mapOf("currentTime" to it)) }
            "volume_set" -> data.number("volume_level")?.let { CastCommand.Volume(it) }
            "volume_mute" -> (data["is_volume_muted"] as? JsonPrimitive)?.booleanOrNull?.let { CastCommand.Mute(it) }
            "volume_up" -> CastCommand.VolumeStep(true)
            "volume_down" -> CastCommand.VolumeStep(false)
            "turn_off" -> CastCommand.Quit
            "turn_on" -> CastCommand.Wake
            "play_media" -> playUrl(data)
            else -> null
        }
    }

    private fun Map<String, JsonElement>.number(k: String) = (this[k] as? JsonPrimitive)?.doubleOrNull

    private fun Map<String, JsonElement>.text(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull

    private fun playUrl(data: Map<String, JsonElement>): CastCommand? {
        val url = data.text("media_content_id")?.takeIf { it.startsWith("http://") || it.startsWith("https://") } ?: return null
        return CastCommand.PlayUrl(url, contentTypeOf(url, data.text("media_content_type")))
    }

    private val MEDIA_COMMANDS =
        mapOf(
            "media_play" to "PLAY",
            "media_pause" to "PAUSE",
            "media_stop" to "STOP",
            "media_next_track" to "QUEUE_NEXT",
            "media_previous_track" to "QUEUE_PREV",
            "media_play_pause" to "PLAY_PAUSE"
        )

    /** The volume a step [up] or down lands on. */
    fun stepped(volume: Double?, up: Boolean): Double = ((volume ?: 0.0) + if (up) VOLUME_STEP else -VOLUME_STEP).coerceIn(0.0, 1.0)

    /** A MIME type for an address: from HA's type when it is one, else from the address' extension. */
    fun contentTypeOf(url: String, haType: String?): String {
        if (haType != null && '/' in haType) return haType
        val ext = url.substringBefore('?').substringAfterLast('.', "").lowercase()
        return MIME[ext] ?: if (haType == "music" || haType == "audio") "audio/mpeg" else "video/mp4"
    }

    private val MIME =
        mapOf(
            "mp3" to "audio/mpeg",
            "aac" to "audio/mp4",
            "m4a" to "audio/mp4",
            "flac" to "audio/flac",
            "ogg" to "audio/ogg",
            "m3u8" to "application/x-mpegURL",
            "jpg" to "image/jpeg",
            "jpeg" to "image/jpeg",
            "png" to "image/png",
            "webm" to "video/webm",
            "mkv" to "video/x-matroska"
        )

    private fun toJson(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is Boolean -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is String -> JsonPrimitive(value)
        is Map<*, *> -> buildJsonObject { value.forEach { (k, v) -> put(k.toString(), toJson(v)) } }
        is Iterable<*> -> JsonArray(value.map { toJson(it) })
        else -> JsonPrimitive(value.toString())
    }
}
