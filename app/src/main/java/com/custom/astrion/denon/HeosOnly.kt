package com.custom.astrion.denon

/**
 * A Denon / Marantz device with HEOS only (1.6.6): a hi-fi amplifier or streamer (a Denon
 * PMA-900HNE) without the AV receivers' web control, driven over HEOS alone, as Music Assistant
 * and Home Assistant's HEOS integration do. Its `media_player`: volume and mute, its own inputs
 * (optical, coax, analog, phono…) and the HEOS favorites as sources, what plays with its
 * transport, shuffle and repeat. HEOS has no power command: it's "off" only when it doesn't
 * answer, and wakes when an input or a stream starts. Pure, so it is unit-tested.
 */
object HeosOnly {
    private const val VOLUME_SET = 4
    private const val VOLUME_MUTE = 8
    private const val VOLUME_STEP = 1024
    private const val SELECT_SOURCE = 2048
    private const val PAUSE = 1
    private const val PREVIOUS_TRACK = 16
    private const val NEXT_TRACK = 32
    private const val STOP = 4096
    private const val PLAY = 16384
    private const val SHUFFLE_SET = 32768
    private const val REPEAT_SET = 262144

    const val FEATURES =
        VOLUME_SET or VOLUME_MUTE or VOLUME_STEP or SELECT_SOURCE or PAUSE or PREVIOUS_TRACK or NEXT_TRACK or STOP or PLAY or
            SHUFFLE_SET or REPEAT_SET

    private const val PERCENT = 100.0

    /** The input it plays now: the one whose media id is what plays. */
    fun inputOf(h: HeosState): HeosProtocol.Input? = h.nowPlaying?.mid?.let { mid -> h.inputs.firstOrNull { it.mid == mid } }

    fun media(spec: DenonSpec, h: HeosState): DenonEntityData {
        val a = linkedMapOf<String, Any?>("friendly_name" to spec.name, "device_class" to "receiver", "supported_features" to FEATURES)
        a["manufacturer"] = "Denon / Marantz"
        h.model?.let { a["model"] = it }
        val favorites = h.favorites.filter { f -> h.inputs.none { it.name.equals(f.name, true) } }
        val sources = h.inputs.map { it.name } + favorites.map { it.name }
        if (sources.isNotEmpty()) a["source_list"] = sources
        favorites
            .filter { it.image != null }
            .associate { it.name to it.image }
            .takeIf { it.isNotEmpty() }
            ?.let { a["astrion_source_icons"] = it }
        if (h.connected) {
            inputOf(h)?.let { a["source"] = it.name }
            h.volume?.let { a["volume_level"] = it / PERCENT }
            h.muted?.let { a["is_volume_muted"] = it }
            if (h.active) DenonEntityMapper.addHeos(a, h)
        }
        return DenonEntityData(spec.entityId, stateOf(h), a)
    }

    /** off (HEOS doesn't answer), playing / paused, else on. */
    fun stateOf(h: HeosState): String = when {
        !h.connected -> "off"
        h.active && h.playState == "play" -> "playing"
        h.active && h.playState == "pause" -> "paused"
        else -> "on"
    }

    /**
     * Its `media_player` services as `heos:…` commands (see [DenonRegistry]): volume and mute, an
     * input or a favorite by name, the transport, shuffle and repeat. Turning it on plays its
     * input (or resumes); turning it off stops: HEOS can't switch it to standby.
     */
    fun services(service: String, data: Map<String, Any?>, s: DenonState): List<String>? {
        val h = s.heos
        SIMPLE[service]?.let { return listOf(it) }
        return when (service) {
            "volume_set" -> (data["volume_level"] as? Number)?.let { listOf("heos:volume:" + Math.round(it.toDouble() * PERCENT)) }
            "volume_mute" -> listOf(mute(data, h))
            "turn_on" -> listOf(inputOf(h)?.let { "heos:input:${it.mid}" } ?: "heos:play")
            "toggle" -> listOf(if (h.playState == "play") "heos:stop" else "heos:play")
            "select_source", "play_media" -> source(data["source"] ?: data["media_content_id"], s)
            else -> DenonServices.media(service, data, s)?.filter { it.startsWith("heos:") }?.ifEmpty { null }
        }
    }

    /** Its `heos:volume:35`, `heos:mute:on`, `heos:input:inputs/…` as the HEOS line for player [pid]; null when not one. */
    fun line(command: String, pid: Long): String? {
        val parts = command.removePrefix("heos:").split(':')
        return when (parts[0]) {
            "volume_up" -> HeosProtocol.volumeUp(pid)
            "volume_down" -> HeosProtocol.volumeDown(pid)
            "volume" -> parts.getOrNull(1)?.toIntOrNull()?.let { HeosProtocol.setVolume(pid, it) }
            "mute" -> HeosProtocol.setMute(pid, parts.getOrNull(1) == "on")
            "input" -> command.substringAfter("heos:input:").takeIf { it.startsWith("inputs/") }?.let { HeosProtocol.playInput(pid, it) }
            else -> null
        }
    }

    /** `heos:mute:on` / `off`: as asked, else the other way from now. */
    private fun mute(data: Map<String, Any?>, h: HeosState): String {
        val on = data["is_volume_muted"] as? Boolean ?: (h.muted != true)
        return "heos:mute:" + if (on) "on" else "off"
    }

    private val SIMPLE = mapOf("volume_up" to "heos:volume_up", "volume_down" to "heos:volume_down", "turn_off" to "heos:stop")

    /** A receiver key (`remote.denon_…` `send_command`) as the `media_player` service it means over HEOS. */
    private val KEYS =
        mapOf(
            "MVUP" to "volume_up",
            "VOLUME_UP" to "volume_up",
            "MVDOWN" to "volume_down",
            "VOLUME_DOWN" to "volume_down",
            "MUTE" to "volume_mute",
            "PLAY" to "media_play",
            "PAUSE" to "media_pause",
            "PLAY_PAUSE" to "media_play_pause",
            "MEDIA_PLAY_PAUSE" to "media_play_pause",
            "STOP" to "media_stop",
            "NEXT" to "media_next_track",
            "PREVIOUS" to "media_previous_track"
        )

    /**
     * Its `remote.denon_…` (1.6.6): a HEOS-only device has no receiver commands, so the usual ones
     * a hotkey sends (`MVUP`, `MVDOWN`, `MUON`, `MUOFF`, `VOLUME_UP`, `PLAY_PAUSE`…) become their
     * HEOS ones; the others are left out. Null when none is one of those.
     */
    fun remote(service: String, data: Map<String, Any?>, s: DenonState): List<String>? {
        if (service != "send_command") return services(service, data, s)
        val names =
            when (val c = data["command"]) {
                is String -> listOf(c)
                is List<*> -> c.filterIsInstance<String>()
                else -> emptyList()
            }
        val repeats = ((data["num_repeats"] as? Number)?.toInt() ?: 1).coerceIn(1, MAX_REPEATS)
        val once =
            names.flatMap { name ->
                when (val key = name.trim().uppercase()) {
                    "MUON" -> listOf("heos:mute:on")
                    "MUOFF" -> listOf("heos:mute:off")
                    else -> KEYS[key]?.let { services(it, emptyMap(), s) }.orEmpty()
                }
            }
        return List(repeats) { once }.flatten().ifEmpty { null }
    }

    private const val MAX_REPEATS = 20

    /** One of its inputs by name or media id, else a HEOS favorite. */
    private fun source(value: Any?, s: DenonState): List<String>? {
        val v = (value as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        s.heos.inputs.firstOrNull { it.name.equals(v, true) || it.mid.equals(v, true) }?.let { return listOf("heos:input:${it.mid}") }
        val i = s.heos.favorites.indexOfFirst { it.name.equals(v, true) }
        return if (i < 0) null else listOf("heos:preset:${i + 1}")
    }
}
