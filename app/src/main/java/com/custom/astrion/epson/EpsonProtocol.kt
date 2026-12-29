package com.custom.astrion.epson

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * Epson projectors' ESC/VP21-over-HTTP web control (`/cgi-bin/directsend`,
 * `/cgi-bin/Remote/directsend` for `IMPWR`, and `/cgi-bin/json_query`), as
 * captured from a real projector. Pure: URL
 * construction, command mapping and `json_query` parsing only, so it is
 * tested without a projector.
 *
 * Status reply codes are *not* request keys: `SOURCE?` answers `30` for HDMI 1
 * but HDMI 1 is requested as `KEY=4D`; `A0` is HDMI 2 but requested as
 * `KEY=40`. The two tables below keep them apart.
 */
object EpsonProtocol {
    const val DIRECTSEND = "/cgi-bin/directsend"

    /** The Remote endpoint `IMPWR=ON` / `IMPWR=OFF` go to (the LS12000 ignores `KEY=A1`). */
    const val REMOTE_DIRECTSEND = "/cgi-bin/Remote/directsend"
    const val JSON_QUERY = "/cgi-bin/json_query"
    const val WEBCONF = "/cgi-bin/webconf"

    /** `PWR?` carries a trailing space in its `jsoncallback` (see [queryUrl]). */
    const val POWER_QUERY = "PWR? "
    const val SOURCE_QUERY = "SOURCE?"

    /** The inputs this projector takes, as a media player shows them. */
    val SOURCES = listOf("HDMI 1", "HDMI 2", "PC", "LAN")

    /** `SOURCE?` reply code -> input name. Computer 1 / 2 both show as PC. */
    private val STATUS_SOURCES =
        mapOf(
            "10" to "PC",
            "20" to "PC",
            "30" to "HDMI 1",
            "A0" to "HDMI 2",
            "53" to "LAN"
        )

    /** Input name (or its status code) -> the directsend command that selects it. */
    fun sourceCommand(source: Any?): String? {
        val v = (source as? String)?.trim()?.uppercase() ?: return null
        return when (v.replace(" ", "").replace("_", "").replace("-", "")) {
            "HDMI1", "30" -> "KEY=4D"
            "HDMI2", "A0" -> "KEY=40"
            "PC", "COMPUTER", "COMPUTER1", "COMPUTER2", "10", "20" -> "KEY=44"
            "LAN", "NETWORK", "53" -> "SOURCE=53"
            else -> null
        }
    }

    /** A `SOURCE?` reply code as an input name; null for a code not shown. */
    fun sourceName(code: String?): String? = code?.trim()?.uppercase()?.let { STATUS_SOURCES[it] }

    /** Power on: one `IMPWR=ON` on the Remote endpoint (see [commandUrl]). */
    fun powerOnCommands(): List<String> = listOf("IMPWR=ON")

    /** Power off: two `KEY=6C` requests, as one atomic list (the registry gaps them). */
    fun powerOffCommands(): List<String> = listOf("KEY=6C", "KEY=6C")

    /** Recall lens memory [n] (1..8); null for 0, 9 or anything else. */
    fun lensCommand(n: Int): String? = if (n in 1..8) "POPLP=" + n.toString().padStart(2, '0') else null

    /** Save lens memory [n] (1..8); null for 0, 9 or anything else. */
    fun lensSaveCommand(n: Int): String? = if (n in 1..8) "PUSHLP=" + n.toString().padStart(2, '0') else null

    /** A lens-memory option as a number: "Lens 1", "Lens 01", "1" or "01"; null otherwise. */
    fun lensNumber(option: Any?): Int? {
        val v = (option as? String)?.trim()?.removePrefix("Lens ")?.removePrefix("lens ")?.trim() ?: return null
        return v.toIntOrNull()?.takeIf { it in 1..8 }
    }

    /** The lens-memory `select` options, in order. */
    val LENS_OPTIONS: List<String> = (1..8).map { "Lens $it" }

    fun url(host: String, port: Int, path: String) = "http://$host:$port$path"

    /** A directsend command as a full URL: `http://<host>:<port>/cgi-bin/directsend?<command>`. */
    fun directUrl(host: String, port: Int, command: String) = url(host, port, DIRECTSEND) + "?" + command.trim()

    /** A Remote command as a full URL: `http://<host>:<port>/cgi-bin/Remote/directsend?<command>`. */
    fun remoteDirectUrl(host: String, port: Int, command: String) = url(host, port, REMOTE_DIRECTSEND) + "?" + command.trim()

    /**
     * A command as a full URL, on the endpoint that takes it: `IMPWR=ON` and
     * `IMPWR=OFF` go to the Remote endpoint, every other command to
     * `/cgi-bin/directsend`.
     */
    fun commandUrl(host: String, port: Int, command: String): String {
        val trimmed = command.trim()
        return if (trimmed.uppercase() in setOf("IMPWR=ON", "IMPWR=OFF")) {
            remoteDirectUrl(host, port, trimmed)
        } else {
            directUrl(host, port, trimmed)
        }
    }

    /**
     * A `json_query` URL. `PWR?` encodes as `PWR%3F%20` (trailing space) and
     * `SOURCE?` as `SOURCE%3F`, exactly as the projector expects.
     */
    fun queryUrl(host: String, port: Int, query: String): String {
        val q = if (query.trim() == "PWR?") POWER_QUERY else query
        val encoded = q.replace("?", "%3F").replace(" ", "%20")
        return url(host, port, JSON_QUERY) + "?jsoncallback=" + encoded
    }

    // ---- native commands (remote.send_command) ----------------------------------------------

    private val CMODES = setOf("06", "0C", "07", "15", "20", "22")

    private val ALLOWED_VALUES =
        mapOf(
            "LUMINANCE" to setOf("00", "01", "02"),
            "IRIS" to setOf("00", "01", "02"),
            "IMPWR" to setOf("ON", "OFF")
        )

    /**
     * A native directsend command as sent as-is (`KEY=A1`, `POPLP=01`,
     * `CMODE=07`…), upper-cased; null when it is not a captured, supported
     * command. `KEY=` / `SOURCE=` take any two hex digits; the picture,
     * preset, luminance, iris and lens-memory commands take only their
     * captured values.
     */
    fun nativeCommand(name: String): String? {
        val v = name.trim().uppercase()
        val (key, value) = v.split('=', limit = 2).let { if (it.size == 2) it[0] to it[1] else return null }
        return when (key) {
            "KEY", "SOURCE" -> if (HEX2.matches(value)) v else null
            "CMODE" -> if (value in CMODES) v else null
            "IMGPRESET" -> if (PRESET.matches(value)) v else null
            "LUMINANCE", "IRIS", "IMPWR" -> if (value in ALLOWED_VALUES.getValue(key)) v else null
            "POPLP", "PUSHLP" -> if (LENS.matches(value)) v else null
            else -> null
        }
    }

    fun isNativeCommand(name: String): Boolean = nativeCommand(name) != null

    /**
     * A remote-card key name (after `KEYCODE_` is stripped) as a `KEY=`
     * command, or a native directsend command as sent as-is; null when
     * unknown. The D-pad / volume codes are Epson's ESC/VP21 ones, the
     * volume codes from the projector's Basic_Control page.
     */
    fun commandOf(name: String): String? {
        val n = name.trim().uppercase().removePrefix("KEYCODE_")
        return ANDROID[n] ?: nativeCommand(n)
    }

    private val ANDROID =
        mapOf(
            "DPAD_UP" to "KEY=35",
            "UP" to "KEY=35",
            "DPAD_DOWN" to "KEY=36",
            "DOWN" to "KEY=36",
            "DPAD_LEFT" to "KEY=37",
            "LEFT" to "KEY=37",
            "DPAD_RIGHT" to "KEY=38",
            "RIGHT" to "KEY=38",
            "DPAD_CENTER" to "KEY=16",
            "OK" to "KEY=16",
            "ENTER" to "KEY=16",
            "SELECT" to "KEY=16",
            "BACK" to "KEY=05",
            "ESCAPE" to "KEY=05",
            "MENU" to "KEY=03",
            "SETTINGS" to "KEY=03",
            "HOME" to "KEY=04",
            "VOLUME_UP" to "KEY=56",
            "VOLUME_DOWN" to "KEY=57"
        )

    /** Every native command, for a `remote` entity's `commands_list`. */
    val NATIVE_COMMANDS: List<String> =
        listOf(
            "KEY=A1", "KEY=6C", "KEY=4D", "KEY=40", "KEY=44", "SOURCE=53", "KEY=3E",
            "KEY=35", "KEY=36", "KEY=37", "KEY=38", "KEY=16", "KEY=05", "KEY=03", "KEY=04",
            "KEY=56", "KEY=57", "IMPWR=ON", "IMPWR=OFF"
        ) +
            (1..8).map { "POPLP=" + it.toString().padStart(2, '0') } +
            (1..8).map { "PUSHLP=" + it.toString().padStart(2, '0') } +
            CMODES.sorted().map { "CMODE=$it" } +
            (0..5).map { "IMGPRESET=" + it.toString().padStart(2, '0') } +
            listOf("LUMINANCE=00", "LUMINANCE=01", "LUMINANCE=02") +
            listOf("IRIS=00", "IRIS=01", "IRIS=02")

    private val HEX2 = Regex("^[0-9A-F]{2}$")
    private val PRESET = Regex("^0[0-5]$")
    private val LENS = Regex("^0[1-8]$")

    // ---- json_query answers -------------------------------------------------------------------

    /**
     * The `reply` of a `json_query` answer, or null when it is not a usable
     * one: an error, a missing `feature` / `reply`, `ERR`, or the
     * `Could not get return location` body a 200 can still carry.
     */
    fun parseQuery(body: String?): String? {
        if (body.isNullOrBlank()) return null
        if ("Could not get return location" in body) return null
        val feature =
            runCatching {
                json.parseToJsonElement(body).jsonObject["projector"]?.jsonObject?.get("feature")?.jsonObject
            }.getOrNull() ?: return null
        val error = feature["error"]
        if (error is JsonPrimitive && (error.content == "true" || error.content == "1")) return null
        val reply = (feature["reply"] as? JsonPrimitive)?.content?.trim().orEmpty()
        return reply.takeIf { it.isNotEmpty() && it != "ERR" }
    }

    /**
     * A `PWR?` answer: `01` normal/on and `02` warmup are on; `00` standby
     * (network off), `03` cooldown, `04` standby (network on), `05` abnormal
     * standby and `09` A/V standby are off; null for any other code.
     */
    fun parsePower(body: String?): Boolean? = when (parseQuery(body)) {
        "01", "02" -> true
        "00", "03", "04", "05", "09" -> false
        else -> null
    }

    /** A `SOURCE?` answer as an input name; null when unusable or unknown. */
    fun parseSource(body: String?): String? = parseQuery(body)?.let(::sourceName)

    private val json = Json { ignoreUnknownKeys = true }
}
