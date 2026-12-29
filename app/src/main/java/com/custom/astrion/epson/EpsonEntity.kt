package com.custom.astrion.epson

/** One Epson projector added on the web page. */
data class EpsonSpec(
    val localId: String,
    /** `media_player.epson_…`; the remote and lens-memory select share its suffix. */
    val entityId: String,
    val name: String
) {
    val remoteEntityId: String get() = "remote." + entityId.substringAfter('.')

    /** The lens-memory `select`: `select.epson_<slug>_lens_memory`. */
    val lensMemoryEntityId: String get() = "select." + entityId.substringAfter('.') + "_lens_memory"
}

/** What the projector last said. [reachable] false: it doesn't answer. */
data class EpsonState(
    val reachable: Boolean = false,
    val on: Boolean = false,
    /** The current input name ("HDMI 1"…), from `SOURCE?` while on. */
    val source: String? = null,
    /** Optimistic only: `KEY=3E` is a mute toggle, nothing reports it back. */
    val muted: Boolean = false,
    /** Optimistic only: lens memory 1..8, from `POPLP`; nothing reports it back. */
    val lensMemory: Int? = null
) {
    val isOn: Boolean get() = reachable && on
}

/** One entity as published to the dashboard: id, state and attributes. */
data class EpsonEntityData(val entityId: String, val state: String, val attributes: Map<String, Any?>)

/**
 * A projector as a `media_player` (power, input, mute), a `remote` entity
 * for its own commands and a `select` for lens-memory recall, so the media
 * player, source select, TV remote and select cards, buttons, hotkeys and
 * Activities drive it with or without Home Assistant.
 */
object EpsonEntityMapper {
    private const val TURN_ON = 128
    private const val TURN_OFF = 256
    private const val SELECT_SOURCE = 2048
    private const val MUTE = 8

    const val FEATURES = TURN_ON or TURN_OFF or SELECT_SOURCE or MUTE

    fun media(spec: EpsonSpec, s: EpsonState): EpsonEntityData {
        val a = linkedMapOf<String, Any?>(
            "friendly_name" to spec.name,
            "device_class" to "projector",
            "manufacturer" to "Epson",
            "supported_features" to FEATURES,
            "source_list" to EpsonProtocol.SOURCES
        )
        if (s.isOn) {
            s.source?.let { a["source"] = it }
            a["is_volume_muted"] = s.muted
        }
        return EpsonEntityData(spec.entityId, if (s.isOn) "on" else "off", a)
    }

    fun remote(spec: EpsonSpec, s: EpsonState): EpsonEntityData {
        val a = linkedMapOf<String, Any?>("friendly_name" to spec.name, "commands_list" to EpsonProtocol.NATIVE_COMMANDS)
        if (s.isOn) s.source?.let { a["current_activity"] = it }
        return EpsonEntityData(spec.remoteEntityId, if (s.isOn) "on" else "off", a)
    }

    fun select(spec: EpsonSpec, s: EpsonState): EpsonEntityData {
        val a = linkedMapOf<String, Any?>(
            "friendly_name" to "${spec.name} Lens Memory",
            "options" to EpsonProtocol.LENS_OPTIONS
        )
        val state = s.lensMemory?.takeIf { it in 1..8 }?.let { "Lens $it" } ?: "unknown"
        return EpsonEntityData(spec.lensMemoryEntityId, state, a)
    }
}

/**
 * What a service call on a projector's entities becomes: the projector's own
 * directsend commands. Pure, so tested. Power off is both `KEY=6C`s, as one
 * list; mute and lens memory have no explicit on/off form, so they are
 * toggled / recalled only when that changes what is shown.
 */
object EpsonServices {
    private const val MAX_REPEATS = 20

    fun media(service: String, data: Map<String, Any?>, s: EpsonState): List<String>? = when (service) {
        "turn_on" -> EpsonProtocol.powerOnCommands()
        "turn_off" -> EpsonProtocol.powerOffCommands()
        "toggle" -> if (s.on) EpsonProtocol.powerOffCommands() else EpsonProtocol.powerOnCommands()
        "select_source", "play_media" -> EpsonProtocol.sourceCommand(data["source"] ?: data["media_content_id"])?.let(::listOf)
        "volume_mute" -> mute(data, s)
        else -> null
    }

    /** `KEY=3E` is a mute toggle: sent only when it would reach the asked state. */
    private fun mute(data: Map<String, Any?>, s: EpsonState): List<String> {
        val wanted = data["is_volume_muted"] as? Boolean ?: !s.muted
        return if (wanted == s.muted) emptyList() else listOf("KEY=3E")
    }

    fun remote(service: String, data: Map<String, Any?>, s: EpsonState): List<String>? = when (service) {
        "send_command" -> {
            val names =
                when (val c = data["command"]) {
                    is String -> listOf(c)
                    is List<*> -> c.filterIsInstance<String>()
                    else -> emptyList()
                }
            val repeats = ((data["num_repeats"] as? Number)?.toInt() ?: 1).coerceIn(1, MAX_REPEATS)
            val once = names.flatMap { command(it, s) }
            List(repeats) { once }.flatten()
        }
        "turn_on", "turn_off", "toggle" -> media(service, data, s)
        else -> null
    }

    private fun command(name: String, s: EpsonState): List<String> = when (val n = name.trim().uppercase().removePrefix("KEYCODE_")) {
        "POWER" -> media("toggle", emptyMap(), s).orEmpty()
        // `KEY=A1` is the old power-on key: kept for saved hotkeys, now as `IMPWR=ON`.
        "POWER_ON", "WAKEUP", "KEY=A1" -> EpsonProtocol.powerOnCommands()
        "POWER_OFF", "SLEEP", "KEY=6C" -> EpsonProtocol.powerOffCommands()
        "MUTE", "VOLUME_MUTE" -> mute(emptyMap(), s)
        else -> EpsonProtocol.commandOf(n)?.let(::listOf).orEmpty()
    }

    @Suppress("UNUSED_PARAMETER")
    fun select(service: String, data: Map<String, Any?>, s: EpsonState): List<String>? = when (service) {
        "select_option" -> EpsonProtocol.lensNumber(data["option"])?.let { EpsonProtocol.lensCommand(it) }?.let(::listOf)
        else -> null
    }
}
