package com.custom.astrion.musiccast

import kotlin.math.roundToInt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/** One Yamaha MusicCast device added on the web page (1.6.6). */
data class MusicCastSpec(
    val localId: String,
    /** The main zone's `media_player.musiccast_…`; another zone's is it + `_zone2`. */
    val entityId: String,
    val name: String,
    val host: String
) {
    fun entityOf(zone: String) = if (zone == MusicCastProtocol.MAIN) entityId else entityId + "_" + zone

    fun nameOf(zone: String, zoneName: String?) =
        if (zone == MusicCastProtocol.MAIN) name else "$name ${zoneName ?: zone.replaceFirstChar { it.uppercase() }}"
}

/** A zone as the device describes it: its inputs, sound programs, volume range. */
data class MusicCastZone(
    val id: String,
    val inputs: List<String>,
    val soundPrograms: List<String>,
    val volumeMax: Int,
    val functions: Set<String>
)

/** What the device can do (`system/getFeatures`): its zones, and which inputs are network ones. */
data class MusicCastFeatures(val zones: List<MusicCastZone>, val netInputs: Set<String>)

/** The names the device gives its zones, inputs and sound programs (`system/getNameText`). */
data class MusicCastNames(
    val zones: Map<String, String> = emptyMap(),
    val inputs: Map<String, String> = emptyMap(),
    val programs: Map<String, String> = emptyMap()
)

/** A zone's status (`<zone>/getStatus`). */
data class MusicCastStatus(
    val on: Boolean,
    val volume: Int?,
    val maxVolume: Int?,
    val muted: Boolean,
    val input: String?,
    val soundProgram: String?
)

/** What a network input plays (`netusb/getPlayInfo`), times in seconds. */
data class MusicCastPlay(
    val input: String?,
    val playback: String,
    val artist: String?,
    val album: String?,
    val track: String?,
    val art: String?,
    val position: Int?,
    val duration: Int?,
    val shuffle: Boolean?,
    val repeat: String?
)

/** A preset (`netusb/getPresetInfo`): its place (from 1), name and input (`net_radio`…). */
data class MusicCastPreset(val number: Int, val name: String, val input: String? = null)

/** All the device last said. [reachable] false: it doesn't answer. */
data class MusicCastState(
    val reachable: Boolean = false,
    val model: String? = null,
    val features: MusicCastFeatures? = null,
    val names: MusicCastNames = MusicCastNames(),
    val zones: Map<String, MusicCastStatus> = emptyMap(),
    val play: MusicCastPlay? = null,
    val playAt: Long? = null,
    val presets: List<MusicCastPreset> = emptyList()
)

/**
 * Yamaha MusicCast (1.6.6): receivers, sound bars, speakers and streamers, over their local web
 * API, "Yamaha Extended Control" (`http://<host>/YamahaExtendedControl/v1/…`), as their phone
 * app does. No pairing. Each zone becomes a `media_player` like Home Assistant's MusicCast one:
 * power, volume, mute, input, sound program; on a network input (net radio, Spotify, AirPlay,
 * a server, USB…) what plays, with play/pause, next, shuffle, repeat; the device's presets as
 * sources. Pure, so it is unit-tested.
 */
object MusicCastProtocol {
    const val BASE = "/YamahaExtendedControl/v1/"
    const val MAIN = "main"

    private const val VOLUME_SET = 4
    private const val VOLUME_MUTE = 8
    private const val TURN_ON = 128
    private const val TURN_OFF = 256
    private const val VOLUME_STEP = 1024
    private const val SELECT_SOURCE = 2048
    private const val SELECT_SOUND_MODE = 65536
    private const val PAUSE = 1
    private const val PREVIOUS_TRACK = 16
    private const val NEXT_TRACK = 32
    private const val STOP = 4096
    private const val PLAY = 16384
    private const val SHUFFLE_SET = 32768
    private const val REPEAT_SET = 262144

    const val FEATURES = VOLUME_SET or VOLUME_MUTE or TURN_ON or TURN_OFF or VOLUME_STEP or SELECT_SOURCE
    private const val NET_FEATURES = PAUSE or PREVIOUS_TRACK or NEXT_TRACK or STOP or PLAY or SHUFFLE_SET or REPEAT_SET

    /** The repeat modes in the order `netusb/toggleRepeat` goes through them. */
    private val REPEATS = listOf("off", "one", "all")

    private const val DEFAULT_MAX = 100
    private const val PRESET_PREFIX = "preset:"

    /** A preset's id in Browse and `play_media`, as Home Assistant's MusicCast gives it: `presets:2`. */
    private const val PRESETS_PREFIX = "presets:"
    private const val PLAY_MEDIA = 512
    private const val BROWSE_MEDIA = 131072

    private val json = Json { ignoreUnknownKeys = true }

    // ---- reading the device's answers -------------------------------------------------------

    /** The answer as an object, when its `response_code` is 0 (done). */
    private fun ok(text: String?): JsonObject? {
        val o = text?.let { runCatching { json.parseToJsonElement(it) as? JsonObject }.getOrNull() } ?: return null
        return o.takeIf { it.int("response_code") == 0 }
    }

    /** Whether a request was done (`response_code` 0). */
    fun done(text: String?): Boolean = ok(text) != null

    /** `system/getDeviceInfo`: its model, when a MusicCast device answered. */
    fun model(text: String?): String? = ok(text)?.str("model_name")

    fun features(text: String?): MusicCastFeatures? {
        val o = ok(text) ?: return null
        val net =
            ((o["system"] as? JsonObject)?.get("input_list") as? JsonArray).orEmpty()
                .mapNotNull { it as? JsonObject }
                .filter { it.str("play_info_type") == "netusb" }
                .mapNotNull { it.str("id") }
                .toSet()
        val zones =
            (o["zone"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.mapNotNull { z ->
                val id = z.str("id") ?: return@mapNotNull null
                val max =
                    (z["range_step"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
                        .firstOrNull { it.str("id") == "volume" }?.int("max") ?: DEFAULT_MAX
                MusicCastZone(id, z.strings("input_list"), z.strings("sound_program_list"), max, z.strings("func_list").toSet())
            }
        return MusicCastFeatures(zones.ifEmpty { listOf(MusicCastZone(MAIN, emptyList(), emptyList(), DEFAULT_MAX, emptySet())) }, net)
    }

    fun names(text: String?): MusicCastNames {
        val o = ok(text) ?: return MusicCastNames()
        fun list(key: String) = (o[key] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.mapNotNull { e ->
            val id = e.str("id") ?: return@mapNotNull null
            e.str("text")?.let { id to it }
        }.toMap()
        return MusicCastNames(list("zone_list"), list("input_list"), list("sound_program_list"))
    }

    fun status(text: String?): MusicCastStatus? {
        val o = ok(text) ?: return null
        return MusicCastStatus(
            on = o.str("power") == "on",
            volume = o.int("volume"),
            maxVolume = o.int("max_volume"),
            muted = o.bool("mute") == true,
            input = o.str("input"),
            soundProgram = o.str("sound_program")
        )
    }

    /** `netusb/getPlayInfo`; the cover's address made whole with [host]. */
    fun play(text: String?, host: String): MusicCastPlay? {
        val o = ok(text) ?: return null
        val art = o.str("albumart_url")?.let {
            if (it.startsWith("http")) {
                it
            } else {
                "http://$host" + (if (it.startsWith("/")) "" else "/") +
                    it
            }
        }
        return MusicCastPlay(
            input = o.str("input"),
            playback = o.str("playback") ?: "stop",
            artist = o.str("artist"),
            album = o.str("album"),
            track = o.str("track"),
            art = art,
            position = o.int("play_time")?.takeIf { it >= 0 },
            duration = o.int("total_time")?.takeIf { it > 0 },
            shuffle = o.str("shuffle")?.let { it != "off" },
            repeat = o.str("repeat")
        )
    }

    /** `netusb/getPresetInfo`: the presets that hold something. */
    fun presets(text: String?): List<MusicCastPreset> {
        val o = ok(text) ?: return emptyList()
        return (o["preset_info"] as? JsonArray).orEmpty().mapIndexedNotNull { i, e ->
            val p = e as? JsonObject ?: return@mapIndexedNotNull null
            val name = p.str("text") ?: return@mapIndexedNotNull null
            val input = p.str("input")
            if (input == "unknown") null else MusicCastPreset(i + 1, name, input)
        }
    }

    // ---- as entities --------------------------------------------------------------------------

    private fun zoneOf(s: MusicCastState, zone: String) = s.features?.zones?.firstOrNull { it.id == zone }

    /** The zone's inputs by the names the device gives them. */
    fun inputName(s: MusicCastState, id: String) = s.names.inputs[id] ?: id

    private fun programName(s: MusicCastState, id: String) = s.names.programs[id] ?: id.replace('_', ' ')

    /** Whether what the network inputs play shows on [zone]: it's on, on a network input. */
    fun netShown(s: MusicCastState, zone: String): Boolean {
        val st = s.zones[zone] ?: return false
        val input = st.input ?: return false
        return s.reachable && st.on && s.play != null && input in s.features?.netInputs.orEmpty()
    }

    /** off (standby, not answering), playing / paused (a network input), else on. */
    fun stateOf(s: MusicCastState, zone: String): String {
        val st = s.zones[zone]
        if (!s.reachable || st?.on != true) return "off"
        if (!netShown(s, zone)) return "on"
        return when (s.play?.playback) {
            "play", "fast_forward", "fast_reverse" -> "playing"
            "pause" -> "paused"
            else -> "idle"
        }
    }

    /** The zone's `media_player` attributes, as Home Assistant's MusicCast integration gives them. */
    fun attributes(spec: MusicCastSpec, s: MusicCastState, zone: String, nowIso: (Long) -> String): Map<String, Any?> {
        val z = zoneOf(s, zone)
        val net = hasNet(s, z)
        val a =
            linkedMapOf<String, Any?>(
                "friendly_name" to spec.nameOf(zone, s.names.zones[zone]),
                "device_class" to "receiver",
                "supported_features" to featuresOf(z, net, (zone == MAIN || net) && s.presets.isNotEmpty()),
                "manufacturer" to "Yamaha"
            )
        s.model?.let { a["model"] = it }
        // 1.6.7: the presets are in Browse (see [browse]), not among the inputs: a source is an
        // input (HDMI, TV, AUX…), as a tester put it. Choosing one by name still plays it.
        val sources = z?.inputs.orEmpty().map { inputName(s, it) }
        if (sources.isNotEmpty()) a["source_list"] = sources.distinct()
        z?.soundPrograms?.takeIf { it.isNotEmpty() }?.let { list -> a["sound_mode_list"] = list.map { programName(s, it) } }
        val st = s.zones[zone]
        if (s.reachable && st?.on == true) {
            st.input?.let { a["source"] = inputName(s, it) }
            st.volume?.let { v -> a["volume_level"] = level(v, st.maxVolume ?: z?.volumeMax ?: DEFAULT_MAX) }
            a["is_volume_muted"] = st.muted
            st.soundProgram?.let { a["sound_mode"] = programName(s, it) }
            if (netShown(s, zone)) addPlay(a, s, nowIso)
        }
        return a
    }

    /** Whether [z] has a network input (its transport, shuffle, repeat, presets). */
    private fun hasNet(s: MusicCastState, z: MusicCastZone?) = z?.inputs.orEmpty().any { it in s.features?.netInputs.orEmpty() }

    private fun featuresOf(z: MusicCastZone?, net: Boolean, presets: Boolean): Int {
        var features = FEATURES
        if (z?.soundPrograms?.isNotEmpty() == true) features = features or SELECT_SOUND_MODE
        if (net) features = features or NET_FEATURES
        if (presets) features = features or PLAY_MEDIA or BROWSE_MEDIA
        return features
    }

    // ---- browsing (1.6.7) -----------------------------------------------------------------

    /**
     * The media player card's Browse on [zone]: the device's presets, as its own remote's preset
     * keys, each `presets:<n>` (Home Assistant's MusicCast ids, so a button made for it works too).
     * Null when the zone has none.
     */
    fun browse(spec: MusicCastSpec, s: MusicCastState, zone: String): JsonObject? {
        if (s.presets.isEmpty() || !(zone == MAIN || hasNet(s, zoneOf(s, zone)))) return null
        val children =
            s.presets.map { p ->
                buildJsonObject {
                    put("title", p.name)
                    put("media_class", if (p.input == NET_RADIO) "channel" else "music")
                    put("media_content_id", PRESETS_PREFIX + p.number)
                    put("media_content_type", "music")
                    put("can_play", true)
                    put("can_expand", false)
                }
            }
        return buildJsonObject {
            put("title", spec.nameOf(zone, s.names.zones[zone]))
            put("media_class", "directory")
            put("media_content_id", PRESETS_PREFIX.removeSuffix(":"))
            put("media_content_type", "presets")
            put("can_play", false)
            put("can_expand", true)
            put("children", JsonArray(children))
        }
    }

    private fun addPlay(a: MutableMap<String, Any?>, s: MusicCastState, nowIso: (Long) -> String) {
        val p = s.play ?: return
        a["media_content_type"] = "music"
        a["app_name"] = p.input?.let { inputName(s, it) }
        a["media_title"] = p.track ?: p.album
        p.artist?.let { a["media_artist"] = it }
        p.album?.let { a["media_album_name"] = it }
        p.art?.let { a["entity_picture"] = it }
        p.duration?.let { a["media_duration"] = it }
        p.position?.let { pos ->
            a["media_position"] = pos
            s.playAt?.let { a["media_position_updated_at"] = nowIso(it) }
        }
        p.shuffle?.let { a["shuffle"] = it }
        p.repeat?.takeIf { it in REPEATS }?.let { a["repeat"] = it }
    }

    /** 0..1 from the device's volume steps. */
    fun level(volume: Int, max: Int): Double = if (max <= 0) 0.0 else (volume.toDouble() / max).coerceIn(0.0, 1.0)

    // ---- service calls -----------------------------------------------------------------------

    /**
     * A `media_player` service on [zone] as the requests to send (paths after [BASE]); null when not
     * one it does. Power and mute have their on / off values, so "turn on" is never a toggle.
     */
    fun service(service: String, data: Map<String, Any?>, s: MusicCastState, zone: String): List<String>? {
        val st = s.zones[zone]
        ZONE_REQUESTS[service]?.let { return listOf("$zone/$it") }
        return when (service) {
            "toggle" -> listOf("$zone/setPower?power=" + if (st?.on == true) "standby" else "on")
            "volume_set" -> (data["volume_level"] as? Number)?.let { listOf(volumeSet(it.toDouble(), s, zone)) }
            "volume_mute" -> listOf("$zone/setMute?enable=" + (data["is_volume_muted"] as? Boolean ?: (st?.muted != true)))
            "select_source", "play_media" -> source(data["source"] ?: data["media_content_id"], s, zone)
            "select_sound_mode" -> soundProgram(data["sound_mode"], s, zone)
            else -> radio(service, s, zone) ?: net(service, data, s)
        }
    }

    /** Services that are always the same request to the zone. */
    private val ZONE_REQUESTS =
        mapOf(
            "turn_on" to "setPower?power=on",
            "turn_off" to "setPower?power=standby",
            "volume_up" to "setVolume?volume=up&step=1",
            "volume_down" to "setVolume?volume=down&step=1"
        )

    private fun volumeSet(level: Double, s: MusicCastState, zone: String): String {
        val max = s.zones[zone]?.maxVolume ?: zoneOf(s, zone)?.volumeMax ?: DEFAULT_MAX
        return "$zone/setVolume?volume=" + (level.coerceIn(0.0, 1.0) * max).roundToInt()
    }

    /** An input by its name or id (`setInput`), else a preset by its name (`recallPreset`). */
    private fun source(value: Any?, s: MusicCastState, zone: String): List<String>? {
        val v = (value as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val inputs = zoneOf(s, zone)?.inputs.orEmpty()
        inputs.firstOrNull { it.equals(v, true) || inputName(s, it).equals(v, true) }?.let { return listOf("$zone/setInput?input=$it") }
        val number = listOf(PRESETS_PREFIX, PRESET_PREFIX).firstOrNull { v.startsWith(it) }?.let { v.removePrefix(it).toIntOrNull() }
        val preset = s.presets.firstOrNull { it.name.equals(v, true) } ?: number?.let { n -> MusicCastPreset(n, v) }
        return preset?.let { listOf("netusb/recallPreset?zone=$zone&num=${it.number}") }
    }

    private fun soundProgram(value: Any?, s: MusicCastState, zone: String): List<String>? {
        val v = (value as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val id =
            zoneOf(s, zone)?.soundPrograms.orEmpty().firstOrNull { it.equals(v, true) || programName(s, it).equals(v, true) } ?: return null
        return listOf("$zone/setSoundProgram?program=$id")
    }

    private val PLAYBACK =
        mapOf(
            "media_play" to "play",
            "media_pause" to "pause",
            "media_stop" to "stop",
            "media_next_track" to "next",
            "media_previous_track" to "previous"
        )

    /** The network inputs' transport, shuffle and repeat (`toggleRepeat` as many times as it takes). */
    /**
     * 1.6.7, net radio (a YSP-2700's): a station can't pause nor skip. Pause stops it (play
     * starts it again), next / previous go through the presets, as the device's own remote does.
     * Null when it isn't net radio, or for another service.
     */
    private fun radio(service: String, s: MusicCastState, zone: String): List<String>? {
        if (s.zones[zone]?.input != NET_RADIO && s.play?.input != NET_RADIO) return null
        val playing = s.play?.playback == "play"
        return when (service) {
            "media_pause" -> listOf("netusb/setPlayback?playback=stop")
            "media_play_pause" -> listOf("netusb/setPlayback?playback=" + if (playing) "stop" else "play")
            "media_next_track", "media_previous_track" -> {
                val presets = s.presets.filter { it.input == null || it.input == NET_RADIO }.ifEmpty { return emptyList() }
                val p = s.play
                val now = presets.indexOfFirst { it.name in setOfNotNull(p?.artist, p?.album, p?.track) }
                val step = if (service == "media_next_track") 1 else -1
                val next = if (now < 0) 0 else (now + step + presets.size) % presets.size
                listOf("netusb/recallPreset?zone=$zone&num=${presets[next].number}")
            }
            else -> null
        }
    }

    private const val NET_RADIO = "net_radio"

    private fun net(service: String, data: Map<String, Any?>, s: MusicCastState): List<String>? {
        PLAYBACK[service]?.let { return listOf("netusb/setPlayback?playback=$it") }
        val p = s.play
        return when (service) {
            "media_play_pause" -> listOf("netusb/setPlayback?playback=" + if (p?.playback == "play") "pause" else "play")
            "media_seek" -> (data["seek_position"] as? Number)?.let {
                listOf("netusb/setPlayPosition?position=${it.toInt().coerceAtLeast(0)}")
            }
            "shuffle_set" -> (data["shuffle"] as? Boolean)?.let {
                if (it ==
                    (p?.shuffle == true)
                ) {
                    emptyList()
                } else {
                    listOf("netusb/toggleShuffle")
                }
            }
            "repeat_set" -> {
                val to = REPEATS.indexOf(data["repeat"] as? String)
                if (to < 0) return null
                val from = REPEATS.indexOf(p?.repeat).coerceAtLeast(0)
                List((to - from + REPEATS.size) % REPEATS.size) { "netusb/toggleRepeat" }
            }
            else -> null
        }
    }

    private fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun JsonObject.int(key: String) = (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.bool(key: String) = (this[key] as? JsonPrimitive)?.booleanOrNull

    private fun JsonObject.strings(key: String) = (this[key] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
}
