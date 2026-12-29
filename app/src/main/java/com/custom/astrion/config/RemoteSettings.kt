package com.custom.astrion.config

import android.content.Context
import androidx.core.content.edit
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * A single Astrion IR Extender (see the astrion-ir-extender project) the
 * app can send Pronto codes to over the LAN. [localId] is derived from the
 * extender's MAC address (`ext_<mac>`) rather than random, so the same
 * physical unit always maps back to the same id even if it's removed and
 * re-added later — the earlier Harmony hub `localId` bug (random per-add,
 * silently orphaning every reference on re-add) is deliberately not
 * repeated here. Referenced from [IrTarget.Extender.extenderId].
 */
data class ExtenderConfig(
    val localId: String,
    val name: String,
    /** IP or hostname, no scheme/port — ExtenderClient builds the full
     * `http://<host>/pronto` URL. */
    val host: String,
    /** Normalized to 12 lowercase hex digits, no separators. [localId] is
     * always `ext_<mac>`; this field keeps the value around so the edit
     * form can show it back to the user. */
    val mac: String = "",
    /** How many IR outputs the extender has (1.4.3): 1 for most, 3 for a KinCony KC868-AGv3
     * (built-in LEDs + 2 extension cables). With more than one, each IR device picks its
     * output ([IrTarget.Extender.output]). */
    val outputs: Int = 1
)

/**
 * A single Apple TV controlled directly over its Companion link — no Home
 * Assistant involved. Created by the web configurator's pairing flow (the
 * Apple TV shows a PIN, [credentials] is what comes out of it).
 *
 * [entityId] is the Home-Assistant-style id (`media_player.appletv_<slug>`)
 * this device is published under, so any media_player-aware card, hotkey or
 * button can target it exactly like an HA entity. It is generated once when
 * the device is added and then kept, so renaming the device never breaks
 * cards that reference it. [host]/[port] are only the last known address:
 * the Companion port is dynamic, so the app re-finds the device by its mDNS
 * [serviceName] on every connect and updates these when they change.
 */
data class AppleTvConfig(
    val localId: String,
    val name: String,
    val entityId: String,
    val host: String,
    val port: Int,
    val serviceName: String,
    /** `ltpk:ltsk:atv_id:client_id` in hex — see AppleTvCredentials. */
    val credentials: String,
    /**
     * The separate MRP pairing that gives title/artist/artwork/position — entirely optional
     * (null until the person also pairs it), and independent of the Companion fields above: a
     * device with no MRP pairing still works fully for control, just without now-playing info.
     */
    val mrpHost: String = "",
    val mrpPort: Int = 0,
    val mrpServiceName: String = "",
    val mrpCredentials: String = "",
    /** "airplay" (the default — MRP tunnelled through AirPlay 2, required by tvOS >= 15) or
     * "classic" (plain MRP-over-TCP, only still usable on an older Apple TV). Decided once, from
     * which [com.custom.astrion.appletv.AppleTvServiceKind] the person's scan result paired
     * against, and then kept so reconnects use the same client. */
    val mrpTransport: String = "airplay"
)

/**
 * One Android TV paired directly (1.3.6) — Android TV Remote v2, no Home Assistant. Published as
 * [entityId] (`media_player.androidtv_…`) plus the matching `remote.androidtv_…`.
 */
data class AndroidTvConfig(
    val localId: String,
    val name: String,
    val entityId: String,
    val host: String,
    /** mDNS instance name, to find the TV again if its IP changes. Blank when added by IP. */
    val serviceName: String = "",
    /** From the TV's certificate: its MAC address, and the certificate's SHA-256 (only that TV is accepted). */
    val mac: String = "",
    val certSha256: String = "",
    /** The code of the Astrion TV Helper app installed on that TV (title, cover, opening apps), blank without it. */
    val helperCode: String = "",
    /** The ESP32 that wakes it over Bluetooth (esphome-xiaomi-ble-wake, 1.6.0): its address, blank without one. */
    val bleWake: String = ""
)

/**
 * One Zidoo player added on the web page (1.4.6) — its control API on port 9529, no pairing.
 * Published as [entityId] (`media_player.zidoo_…`) plus the matching `remote.zidoo_…`.
 */
data class ZidooConfig(
    val localId: String,
    val name: String,
    val entityId: String,
    val host: String,
    /** The player's MAC address, for Wake-on-LAN. Blank when the player didn't give one. */
    val mac: String = ""
)

/**
 * One Sky box added on the web page (1.5.3): a Sky Q ([skyQ], keys on port 49160 and its state) or
 * a Sky+ HD (keys on 5900 only). No pairing. Published as [entityId] (`media_player.sky_…`) plus
 * the matching `remote.sky_…`.
 */
data class SkyConfig(
    val localId: String,
    val name: String,
    val entityId: String,
    val host: String,
    val skyQ: Boolean = true
)

/**
 * One PC running Playnite with the Astrion extension, added on the web page (1.6.3): reached at
 * [host]:[port] with the [code] shown in Playnite; [mac] (given by the extension) wakes it.
 * Published as [entityId] (`media_player.playnite_…`).
 */
data class PlayniteConfig(
    val localId: String,
    val name: String,
    val entityId: String,
    val host: String,
    val port: Int = 8095,
    val code: String = "",
    val mac: String = "",
    /** What "turn off" does (1.6.3): `sleep` (the default) or `shutdown`. */
    val off: String = PLAYNITE_OFF_SLEEP,
    /** The PC's unlock ESP (Astrion PC Unlock, 1.6.3): its address and code; blank: none. */
    val unlockHost: String = "",
    val unlockCode: String = "",
    /** Playnite switched to fullscreen when the remote starts it or a game (1.6.3). */
    val fullscreen: Boolean = false
)

const val PLAYNITE_OFF_SLEEP = "sleep"
const val PLAYNITE_OFF_SHUTDOWN = "shutdown"

/**
 * One Sonos speaker added on the web page (1.6.3), driven directly (port 1400): [uuid] is its
 * RINCON_… id, [host] its last known address (followed when it changes); [lineIn] and [tv] say
 * which inputs it has. Published as [entityId] (`media_player.sonos_…`).
 */
data class SonosConfig(
    val uuid: String,
    val name: String,
    val entityId: String,
    val host: String,
    val model: String = "",
    val lineIn: Boolean = false,
    val tv: Boolean = false
)

/**
 * One Google Cast device added on the web page (1.6.5): a Chromecast, a Google TV, an Android TV
 * box or TV with Chromecast built-in, a Nest speaker… [id] is its Cast id (mDNS TXT `id`), [host]
 * its last known address. Published as [entityId] (`media_player.cast_…`).
 */
data class CastConfig(
    val id: String,
    val name: String,
    val entityId: String,
    val host: String,
    val port: Int = 8009,
    val model: String = ""
)

/**
 * A Jellyfin client app seen on the server (1.6.7): a TV's, a box's. Its entity
 * (`media_player.jellyfin_<name>`) stays while the app is closed (off).
 */
data class JellyfinClientConfig(val deviceId: String, val name: String, val entityId: String, val app: String = "")

/**
 * One Yamaha MusicCast device added on the web page (1.6.6), by IP; no pairing: a receiver, a
 * sound bar, a speaker, a streamer. Published as [entityId] (`media_player.musiccast_…`, its
 * main zone) and one `media_player` per other zone in [zones] (`…_zone2`).
 */
data class MusicCastConfig(
    val localId: String,
    val name: String,
    val entityId: String,
    val host: String,
    val model: String = "",
    val zones: List<String> = listOf("main")
)

/**
 * One Denon / Marantz AV receiver added on the web page (1.5.4), by IP; no pairing. [port] is the
 * one its web API answered on (8080 on AVR-X models from 2016, else 80). Published as [entityId]
 * (`media_player.denon_…`) plus the matching `remote.denon_…`.
 */
data class DenonConfig(
    val localId: String,
    val name: String,
    val entityId: String,
    val host: String,
    val port: Int = 8080,
    /** The inputs' names given in Astrion, by input code: for receivers that don't say theirs. */
    val inputNames: Map<String, String> = emptyMap(),
    /** The input codes hidden in Astrion. */
    val hiddenInputs: Set<String> = emptySet(),
    /** 1.5.7: its zones published too: 1 the main zone only, 2 with zone 2, 3 with zones 2 and 3. */
    val zones: Int = 1
)

/** One Epson projector added by IP, using its ESC/VP21 commands over HTTP Digest. */
data class EpsonConfig(
    val localId: String,
    val name: String,
    val entityId: String,
    val host: String,
    val port: Int = 80,
    val username: String = "EPSONWEB",
    val password: String = ""
)

/**
 * One Samsung Tizen TV added on the web page (1.5.3), allowed once (the TV's prompt). Published as
 * [entityId] (`media_player.samsung_…`) plus the matching `remote.samsung_…`. [token] and [pin]
 * (the TV's certificate fingerprint) never leave the remote. [tls] false: a TV without tokens
 * (2016–2017), on `ws://…:8001`.
 */
data class SamsungConfig(
    val localId: String,
    val name: String,
    val entityId: String,
    val host: String,
    val mac: String = "",
    val token: String = "",
    val pin: String = "",
    val tls: Boolean = true
)

/**
 * One LG webOS TV added on the web page (1.5.2), paired once (the TV's prompt). Published as
 * [entityId] (`media_player.lgtv_…`) plus the matching `remote.lgtv_…`. [clientKey] and [pin]
 * (the TV's certificate fingerprint) never leave the remote: the web page only learns it's paired.
 */
data class LgTvConfig(
    val localId: String,
    val name: String,
    val entityId: String,
    val host: String,
    /** The TV's MAC address, for Wake-on-LAN. Blank when the TV didn't give one. */
    val mac: String = "",
    val clientKey: String = "",
    val pin: String = ""
)

/**
 * One Spotify account added on the web page (1.6.2), signed in once with the user's own app on
 * Spotify's developer dashboard ([clientId]). [localId] is the Spotify user id; [refreshToken]
 * never leaves the remote. [account]: the name Spotify gives the user, for the web page.
 */
data class SpotifyConfig(
    val localId: String,
    val name: String,
    val clientId: String,
    val refreshToken: String = "",
    val account: String = ""
)

/**
 * One Philips Hue bridge added on the web page (1.6.1), paired once with the button on top of it.
 * [localId] is the bridge id. [appKey] and [pin] (its certificate's fingerprint) never leave the
 * remote: the web page only learns it's paired. [entities]: the entity id each light, room, zone
 * and scene got, by resource id, so it keeps it when renamed in the Hue app.
 */
data class HueConfig(
    val localId: String,
    val name: String,
    val host: String,
    val appKey: String = "",
    val pin: String = "",
    val entities: Map<String, String> = emptyMap()
)

/**
 * A single Harmony Hub the app can talk to directly, bypassing Home
 * Assistant. [localId] is a stable app-generated key (independent of the
 * hub's own numeric [hubId]) used to reference this hub from dashboard.json
 * (`hub` field on hotkeys / scene actions) — so renaming a hub or fixing a
 * typo'd IP later doesn't break existing references.
 */
data class HarmonyHubConfig(
    val localId: String,
    val name: String,
    val ip: String,
    /** Mutable: HarmonyHubRegistry.connectAll() fills this in via auto-discovery
     * when it's blank, updating this same instance in place. */
    var hubId: String
)

/**
 * Runtime-editable connection settings (Home Assistant + Harmony Hub(s)),
 * stored in SharedPreferences. Deliberately has NO compile-time fallback —
 * release builds published for the community must never bundle anyone's
 * personal Home Assistant URL or access token. Every install starts
 * unconfigured and is set up afterward through the local web configurator
 * on port 8080 (see ConfigServer / SettingsMenu, which shows the address).
 */
object RemoteSettings {
    private const val PREFS = "astrion_settings"
    private const val KEY_HA_URL = "ha_url"
    private const val KEY_HA_TOKEN = "ha_token"
    private const val KEY_HA_WEBHOOK_ID = "ha_webhook_id"
    private const val KEY_HARMONY_HUBS = "harmony_hubs" // JSON array, see HarmonyHubConfig
    private const val KEY_EXTENDERS = "ir_extenders" // JSON array, see ExtenderConfig

    /** The most IR outputs an extender can have (KinCony KC868-AGv3: 3). */
    const val MAX_EXTENDER_OUTPUTS = 3
    private const val KEY_APPLE_TVS = "apple_tvs" // JSON array, see AppleTvConfig
    private const val KEY_ANDROID_TVS = "android_tvs" // JSON array, see AndroidTvConfig
    private const val KEY_ANDROID_TV_IDENTITY = "android_tv_identity" // key:cert, see AndroidTvIdentity
    private const val KEY_ZIDOOS = "zidoos" // JSON array, see ZidooConfig
    private const val KEY_LGTVS = "lgtvs" // JSON array, see LgTvConfig
    private const val KEY_SKYS = "skys" // JSON array, see SkyConfig
    private const val KEY_PLAYNITES = "playnites" // JSON array, see PlayniteConfig
    private const val KEY_SONOS = "sonos" // JSON array, see SonosConfig (1.6.3)
    private const val KEY_CASTS = "casts" // JSON array, see CastConfig (1.6.5)
    private const val KEY_MUSICCASTS = "musiccasts" // JSON array, see MusicCastConfig (1.6.6)
    private const val KEY_SAMSUNGS = "samsungs" // JSON array, see SamsungConfig
    private const val KEY_DENONS = "denons" // JSON array, see DenonConfig
    private const val KEY_EPSONS = "epsons" // JSON array, see EpsonConfig
    private const val KEY_HUES = "hues" // JSON array, see HueConfig (1.6.1)
    private const val KEY_SPOTIFY = "spotify" // JSON array, see SpotifyConfig (1.6.2)
    private const val KEY_TMDB_TOKEN = "tmdb_token" // 1.6.0, see tmdb/TmdbRegistry
    private const val KEY_TMDB_LANGUAGE = "tmdb_language"
    private const val KEY_PLEX_HOST = "plex_host" // 1.6.0: the Plex server, for every Plex card
    private const val KEY_PLEX_TOKEN = "plex_token"
    private const val KEY_JELLYFIN_HOST = "jellyfin_host" // 1.6.7: the Jellyfin server
    private const val KEY_JELLYFIN_KEY = "jellyfin_key"
    private const val KEY_JELLYFIN_USER = "jellyfin_user"
    private const val KEY_JELLYFIN_CLIENTS = "jellyfin_clients" // JSON array, see JellyfinClientConfig
    private const val KEY_MEDIA_INFO = "media_info_source" // 1.6.0: "auto", "plex" or "tmdb", see tmdb/MediaInfoSource
    private const val KEY_EPG_URL = "epg_url" // 1.6.0: the TV guide's XMLTV source, see epg/EpgRegistry
    private const val KEY_EPG_CHANNELS = "epg_channels" // its channels kept, ids separated by "\n"

    // Legacy single-hub keys (pre-multi-hub). Read once for migration, never written again.
    private const val LEGACY_KEY_HARMONY_IP = "harmony_hub_ip"
    private const val LEGACY_KEY_HARMONY_ID = "harmony_hub_id"

    private val json = Json { ignoreUnknownKeys = true }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun haUrl(context: Context): String = prefs(context).getString(KEY_HA_URL, "") ?: ""

    fun haToken(context: Context): String = prefs(context).getString(KEY_HA_TOKEN, "") ?: ""

    /** TMDB (1.6.0): the user's own read access token (or v3 key); empty when not set. Never sent back to the web page. */
    fun tmdbToken(context: Context): String = prefs(context).getString(KEY_TMDB_TOKEN, "") ?: ""

    /** TMDB's language for titles and synopses ("fr-FR"); empty: the remote's own language. */
    fun tmdbLanguage(context: Context): String = prefs(context).getString(KEY_TMDB_LANGUAGE, "") ?: ""

    /** The Plex server set on the web page (1.6.0), "http://…:32400"; empty when not set. */
    fun plexHost(context: Context): String = prefs(context).getString(KEY_PLEX_HOST, "") ?: ""

    /** Its token (X-Plex-Token); never sent back to the web page, nor written in dashboard.json. */
    fun plexToken(context: Context): String = prefs(context).getString(KEY_PLEX_TOKEN, "") ?: ""

    /** Saves the Plex server; a null [token] keeps the one saved, an empty one removes it. */
    fun savePlex(context: Context, host: String, token: String?) {
        prefs(context).edit(commit = true) {
            putString(KEY_PLEX_HOST, host.trim().trimEnd('/'))
            if (token != null) putString(KEY_PLEX_TOKEN, token.trim())
        }
    }

    /** The Jellyfin server set on the web page (1.6.7), "http://…:8096"; empty when not set. */
    fun jellyfinHost(context: Context): String = prefs(context).getString(KEY_JELLYFIN_HOST, "") ?: ""

    /** Its API key; never sent back to the web page, nor written in dashboard.json. */
    fun jellyfinKey(context: Context): String = prefs(context).getString(KEY_JELLYFIN_KEY, "") ?: ""

    /** The user whose library is browsed (its id). */
    fun jellyfinUser(context: Context): String = prefs(context).getString(KEY_JELLYFIN_USER, "") ?: ""

    /** Saves the Jellyfin server; a null [key] keeps the one saved, an empty one removes it. */
    fun saveJellyfin(context: Context, host: String, key: String?, user: String?) {
        prefs(context).edit(commit = true) {
            putString(KEY_JELLYFIN_HOST, host.trim().trimEnd('/'))
            if (key != null) putString(KEY_JELLYFIN_KEY, key.trim())
            if (user != null) putString(KEY_JELLYFIN_USER, user.trim())
        }
    }

    /** The Jellyfin client apps seen (1.6.7), so their entities stay after a restart. */
    fun jellyfinClients(context: Context): List<JellyfinClientConfig> {
        val raw = prefs(context).getString(KEY_JELLYFIN_CLIENTS, null) ?: return emptyList()
        return try {
            json.parseToJsonElement(raw).jsonArray.mapNotNull { el ->
                val obj = el.jsonObject
                fun str(key: String) = obj[key]?.jsonPrimitive?.content.orEmpty()
                JellyfinClientConfig(
                    deviceId = str("deviceId").ifBlank { return@mapNotNull null },
                    name = str("name").ifBlank { "Jellyfin" },
                    entityId = str("entityId").ifBlank { return@mapNotNull null },
                    app = str("app")
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveJellyfinClients(context: Context, clients: List<JellyfinClientConfig>) {
        val array =
            buildJsonArray {
                clients.forEach { c ->
                    addJsonObject {
                        put("deviceId", c.deviceId)
                        put("name", c.name)
                        put("entityId", c.entityId)
                        put("app", c.app)
                    }
                }
            }
        prefs(context).edit(commit = true) { putString(KEY_JELLYFIN_CLIENTS, array.toString()) }
    }

    /** Where what's playing is looked up (1.6.0): "auto" (Plex, then TMDB), "plex" or "tmdb". */
    fun mediaInfoSource(context: Context): String = prefs(context).getString(KEY_MEDIA_INFO, "auto") ?: "auto"

    fun saveMediaInfoSource(context: Context, source: String) {
        prefs(context).edit(commit = true) { putString(KEY_MEDIA_INFO, source) }
    }

    /** The TV guide's XMLTV address (1.6.0); empty: no guide. */
    fun epgUrl(context: Context): String = prefs(context).getString(KEY_EPG_URL, "") ?: ""

    /** The guide's channels kept (their XMLTV ids); empty: chosen by the guide (see EpgRegistry). */
    fun epgChannels(context: Context): List<String> =
        prefs(context).getString(KEY_EPG_CHANNELS, "").orEmpty().split('\n').map { it.trim() }.filter { it.isNotEmpty() }

    fun saveEpg(context: Context, url: String, channels: List<String>) {
        prefs(context).edit(commit = true) {
            putString(KEY_EPG_URL, url.trim())
            putString(KEY_EPG_CHANNELS, channels.joinToString("\n"))
        }
    }

    /** Saves TMDB's settings; a null [token] keeps the one saved, an empty one removes it. */
    fun saveTmdb(context: Context, token: String?, language: String) {
        prefs(context).edit(commit = true) {
            if (token != null) putString(KEY_TMDB_TOKEN, token.trim())
            putString(KEY_TMDB_LANGUAGE, language.trim())
        }
    }

    /**
     * Optional HA webhook id (just the id — `POST <ha_url>/api/webhook/<id>`),
     * for instant push (current page, active Activity per room) instead of
     * making the companion HA integration poll ConfigServer's /activities/active
     * on a timer. Webhooks need no auth token (the id itself is the secret),
     * so this is intentionally separate from [haToken]. Blank = push disabled;
     * everything keeps working via polling either way.
     */
    fun haWebhookId(context: Context): String = prefs(context).getString(KEY_HA_WEBHOOK_ID, "") ?: ""

    /** True once a Home Assistant URL and token have been entered via the web configurator. */
    @Suppress("unused")
    fun isConfigured(context: Context): Boolean = haUrl(context).isNotBlank() && haToken(context).isNotBlank()

    fun saveHaConnection(context: Context, haUrl: String, haToken: String, haWebhookId: String = "") {
        prefs(context).edit {
            putString(KEY_HA_URL, haUrl)
            putString(KEY_HA_TOKEN, haToken)
            putString(KEY_HA_WEBHOOK_ID, haWebhookId)
        }
    }

    /**
     * All configured Harmony hubs, in the order they were added. Transparently
     * migrates the old single-hub `harmony_hub_ip`/`harmony_hub_id` prefs into
     * a one-item list the first time this is called, so existing installations
     * keep working without any user action.
     */
    fun harmonyHubs(context: Context): List<HarmonyHubConfig> {
        val raw = prefs(context).getString(KEY_HARMONY_HUBS, null)
        if (raw != null) return parseHubs(raw)

        // Nothing saved yet under the new key — migrate the legacy single hub, if any.
        val legacyIp = prefs(context).getString(LEGACY_KEY_HARMONY_IP, "") ?: ""
        val legacyId = prefs(context).getString(LEGACY_KEY_HARMONY_ID, "") ?: ""
        if (legacyIp.isBlank() && legacyId.isBlank()) return emptyList()

        val migrated =
            listOf(
                HarmonyHubConfig(localId = UUID.randomUUID().toString(), name = "Harmony Hub", ip = legacyIp, hubId = legacyId)
            )
        saveHarmonyHubs(context, migrated)
        return migrated
    }

    fun saveHarmonyHubs(context: Context, hubs: List<HarmonyHubConfig>) {
        val array =
            buildJsonArray {
                hubs.forEach { hub ->
                    addJsonObject {
                        put("localId", hub.localId)
                        put("name", hub.name)
                        put("ip", hub.ip)
                        put("hubId", hub.hubId)
                    }
                }
            }

        prefs(context).edit {
            putString(KEY_HARMONY_HUBS, array.toString())
        }
    }

    /** Convenience lookup used to resolve a `hub` field from dashboard.json. */
    @Suppress("unused")
    fun harmonyHub(context: Context, localId: String?): HarmonyHubConfig? {
        val hubs = harmonyHubs(context)
        if (hubs.isEmpty()) return null
        return hubs.firstOrNull { it.localId == localId } ?: hubs.first()
    }

    private fun parseHubs(raw: String): List<HarmonyHubConfig> = try {
        json.parseToJsonElement(raw).jsonArray.map { el ->
            val obj = el.jsonObject
            HarmonyHubConfig(
                localId = obj["localId"]?.jsonPrimitive?.content ?: UUID.randomUUID().toString(),
                name = obj["name"]?.jsonPrimitive?.content ?: "Harmony Hub",
                ip = obj["ip"]?.jsonPrimitive?.content ?: "",
                hubId = obj["hubId"]?.jsonPrimitive?.content ?: ""
            )
        }
    } catch (_: Exception) {
        emptyList()
    }

    /** All configured IR Extenders, in the order they were added. */
    fun extenders(context: Context): List<ExtenderConfig> {
        val raw = prefs(context).getString(KEY_EXTENDERS, null) ?: return emptyList()
        return parseExtenders(raw)
    }

    fun saveExtenders(context: Context, extenders: List<ExtenderConfig>) {
        val array =
            buildJsonArray {
                extenders.forEach { ext ->
                    addJsonObject {
                        put("localId", ext.localId)
                        put("name", ext.name)
                        put("host", ext.host)
                        put("mac", ext.mac)
                        put("outputs", ext.outputs)
                    }
                }
            }

        prefs(context).edit {
            putString(KEY_EXTENDERS, array.toString())
        }
    }

    /** Convenience lookup used to resolve [IrTarget.Extender.extenderId]. */
    fun extender(context: Context, localId: String): ExtenderConfig? = extenders(context).firstOrNull { it.localId == localId }

    private fun parseExtenders(raw: String): List<ExtenderConfig> = try {
        json.parseToJsonElement(raw).jsonArray.map { el ->
            val obj = el.jsonObject
            ExtenderConfig(
                localId = obj["localId"]?.jsonPrimitive?.content ?: UUID.randomUUID().toString(),
                name = obj["name"]?.jsonPrimitive?.content ?: "IR Extender",
                host = obj["host"]?.jsonPrimitive?.content ?: "",
                mac = obj["mac"]?.jsonPrimitive?.content ?: "",
                outputs = obj["outputs"]?.jsonPrimitive?.content?.toIntOrNull()?.coerceIn(1, MAX_EXTENDER_OUTPUTS) ?: 1
            )
        }
    } catch (_: Exception) {
        emptyList()
    }

    /** All configured Apple TVs, in the order they were added. */
    fun appleTvs(context: Context): List<AppleTvConfig> {
        val raw = prefs(context).getString(KEY_APPLE_TVS, null) ?: return emptyList()
        return try {
            json.parseToJsonElement(raw).jsonArray.mapNotNull(::jsonToAppleTvConfig)
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** Builds one [AppleTvConfig] from its stored JSON object, or null when a required field is missing. */
    private fun jsonToAppleTvConfig(el: JsonElement): AppleTvConfig? {
        val obj = el.jsonObject
        fun str(key: String, default: String) = obj[key]?.jsonPrimitive?.content ?: default
        val localId = obj["localId"]?.jsonPrimitive?.content ?: return null
        val entityId = obj["entityId"]?.jsonPrimitive?.content ?: return null
        return AppleTvConfig(
            localId = localId,
            name = str("name", "Apple TV"),
            entityId = entityId,
            host = str("host", ""),
            port = obj["port"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0,
            serviceName = str("serviceName", ""),
            credentials = str("credentials", ""),
            mrpHost = str("mrpHost", ""),
            mrpPort = obj["mrpPort"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0,
            mrpServiceName = str("mrpServiceName", ""),
            mrpCredentials = str("mrpCredentials", ""),
            mrpTransport = str("mrpTransport", "airplay")
        )
    }

    fun saveAppleTvs(context: Context, appleTvs: List<AppleTvConfig>) {
        val array =
            buildJsonArray {
                appleTvs.forEach { tv ->
                    addJsonObject {
                        put("localId", tv.localId)
                        put("name", tv.name)
                        put("entityId", tv.entityId)
                        put("host", tv.host)
                        put("port", tv.port)
                        put("serviceName", tv.serviceName)
                        put("credentials", tv.credentials)
                        put("mrpHost", tv.mrpHost)
                        put("mrpPort", tv.mrpPort)
                        put("mrpServiceName", tv.mrpServiceName)
                        put("mrpCredentials", tv.mrpCredentials)
                        put("mrpTransport", tv.mrpTransport)
                    }
                }
            }
        prefs(context).edit { putString(KEY_APPLE_TVS, array.toString()) }
    }

    /** All Android TVs paired directly, in the order they were added. */
    fun androidTvs(context: Context): List<AndroidTvConfig> {
        val raw = prefs(context).getString(KEY_ANDROID_TVS, null) ?: return emptyList()
        return try {
            json.parseToJsonElement(raw).jsonArray.mapNotNull { el ->
                val obj = el.jsonObject
                fun str(key: String) = obj[key]?.jsonPrimitive?.content.orEmpty()
                val localId = str("localId").ifBlank { return@mapNotNull null }
                val entityId = str("entityId").ifBlank { return@mapNotNull null }
                AndroidTvConfig(
                    localId,
                    str("name").ifBlank { "Android TV" },
                    entityId,
                    str("host"),
                    str("serviceName"),
                    str("mac"),
                    str("certSha256"),
                    str("helperCode"),
                    str("bleWake")
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveAndroidTvs(context: Context, androidTvs: List<AndroidTvConfig>) {
        val array =
            buildJsonArray {
                androidTvs.forEach { tv ->
                    addJsonObject {
                        put("localId", tv.localId)
                        put("name", tv.name)
                        put("entityId", tv.entityId)
                        put("host", tv.host)
                        put("serviceName", tv.serviceName)
                        put("mac", tv.mac)
                        put("certSha256", tv.certSha256)
                        put("helperCode", tv.helperCode)
                        put("bleWake", tv.bleWake)
                    }
                }
            }
        prefs(context).edit { putString(KEY_ANDROID_TVS, array.toString()) }
    }

    /** This remote's key and certificate for Android TVs (`key:cert`, see AndroidTvIdentity), blank until first needed. */
    fun androidTvIdentity(context: Context): String = prefs(context).getString(KEY_ANDROID_TV_IDENTITY, "") ?: ""

    fun saveAndroidTvIdentity(context: Context, serialized: String) {
        prefs(context).edit(commit = true) { putString(KEY_ANDROID_TV_IDENTITY, serialized) }
    }

    /** All Zidoo players, in the order they were added (1.4.6). */
    fun zidoos(context: Context): List<ZidooConfig> {
        val raw = prefs(context).getString(KEY_ZIDOOS, null) ?: return emptyList()
        return try {
            json.parseToJsonElement(raw).jsonArray.mapNotNull { el ->
                val obj = el.jsonObject
                fun str(key: String) = obj[key]?.jsonPrimitive?.content.orEmpty()
                val localId = str("localId").ifBlank { return@mapNotNull null }
                val entityId = str("entityId").ifBlank { return@mapNotNull null }
                ZidooConfig(localId, str("name").ifBlank { "Zidoo" }, entityId, str("host"), str("mac"))
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** All LG TVs, in the order they were added (1.5.2). */
    fun lgTvs(context: Context): List<LgTvConfig> {
        val raw = prefs(context).getString(KEY_LGTVS, null) ?: return emptyList()
        return try {
            json.parseToJsonElement(raw).jsonArray.mapNotNull { el ->
                val obj = el.jsonObject
                fun str(key: String) = obj[key]?.jsonPrimitive?.content.orEmpty()
                val localId = str("localId").ifBlank { return@mapNotNull null }
                val entityId = str("entityId").ifBlank { return@mapNotNull null }
                LgTvConfig(localId, str("name").ifBlank { "LG TV" }, entityId, str("host"), str("mac"), str("clientKey"), str("pin"))
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveLgTvs(context: Context, tvs: List<LgTvConfig>) {
        val array =
            buildJsonArray {
                tvs.forEach { t ->
                    addJsonObject {
                        put("localId", t.localId)
                        put("name", t.name)
                        put("entityId", t.entityId)
                        put("host", t.host)
                        put("mac", t.mac)
                        put("clientKey", t.clientKey)
                        put("pin", t.pin)
                    }
                }
            }
        prefs(context).edit(commit = true) { putString(KEY_LGTVS, array.toString()) }
    }

    /** All Spotify accounts, in the order they were added (1.6.2). */
    fun spotifies(context: Context): List<SpotifyConfig> {
        val raw = prefs(context).getString(KEY_SPOTIFY, null) ?: return emptyList()
        return try {
            json.parseToJsonElement(raw).jsonArray.mapNotNull { el ->
                val obj = el.jsonObject
                fun str(key: String) = obj[key]?.jsonPrimitive?.content.orEmpty()
                val localId = str("localId").ifBlank { return@mapNotNull null }
                SpotifyConfig(localId, str("name").ifBlank { "Spotify" }, str("clientId"), str("refreshToken"), str("account"))
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveSpotifies(context: Context, accounts: List<SpotifyConfig>) {
        val array =
            buildJsonArray {
                accounts.forEach { a ->
                    addJsonObject {
                        put("localId", a.localId)
                        put("name", a.name)
                        put("clientId", a.clientId)
                        put("refreshToken", a.refreshToken)
                        put("account", a.account)
                    }
                }
            }
        prefs(context).edit(commit = true) { putString(KEY_SPOTIFY, array.toString()) }
    }

    /** All Hue bridges, in the order they were added (1.6.1). */
    fun hues(context: Context): List<HueConfig> {
        val raw = prefs(context).getString(KEY_HUES, null) ?: return emptyList()
        return try {
            json.parseToJsonElement(raw).jsonArray.mapNotNull { el ->
                val obj = el.jsonObject
                fun str(key: String) = obj[key]?.jsonPrimitive?.content.orEmpty()
                val localId = str("localId").ifBlank { return@mapNotNull null }
                val entities =
                    (obj["entities"] as? JsonObject)?.mapNotNull { (rid, v) ->
                        (v as? JsonPrimitive)?.content?.let { rid to it }
                    }?.toMap().orEmpty()
                HueConfig(localId, str("name").ifBlank { "Hue" }, str("host"), str("appKey"), str("pin"), entities)
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveHues(context: Context, bridges: List<HueConfig>) {
        val array =
            buildJsonArray {
                bridges.forEach { b ->
                    addJsonObject {
                        put("localId", b.localId)
                        put("name", b.name)
                        put("host", b.host)
                        put("appKey", b.appKey)
                        put("pin", b.pin)
                        put("entities", JsonObject(b.entities.mapValues { JsonPrimitive(it.value) }))
                    }
                }
            }
        prefs(context).edit(commit = true) { putString(KEY_HUES, array.toString()) }
    }

    /** All Denon / Marantz receivers, in the order they were added (1.5.4). */
    fun denons(context: Context): List<DenonConfig> {
        val raw = prefs(context).getString(KEY_DENONS, null) ?: return emptyList()
        return try {
            json.parseToJsonElement(raw).jsonArray.mapNotNull { el ->
                val obj = el.jsonObject
                fun str(key: String) = obj[key]?.jsonPrimitive?.content.orEmpty()
                val localId = str("localId").ifBlank { return@mapNotNull null }
                val entityId = str("entityId").ifBlank { return@mapNotNull null }
                DenonConfig(
                    localId,
                    str("name").ifBlank { "Receiver" },
                    entityId,
                    str("host"),
                    str("port").toIntOrNull() ?: DEFAULT_DENON_PORT,
                    inputNames =
                    (obj["inputNames"] as? JsonObject)?.mapNotNull { (k, v) ->
                        (v as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }?.let { k to it }
                    }?.toMap().orEmpty(),
                    hiddenInputs = (obj["hiddenInputs"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }?.toSet().orEmpty(),
                    zones = str("zones").toIntOrNull()?.coerceIn(1, 3) ?: 1
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveDenons(context: Context, receivers: List<DenonConfig>) {
        val array =
            buildJsonArray {
                receivers.forEach { r ->
                    addJsonObject {
                        put("localId", r.localId)
                        put("name", r.name)
                        put("entityId", r.entityId)
                        put("host", r.host)
                        put("port", r.port.toString())
                        put("inputNames", buildJsonObject { r.inputNames.forEach { (k, v) -> put(k, v) } })
                        put("hiddenInputs", buildJsonArray { r.hiddenInputs.forEach { add(it) } })
                        put("zones", r.zones.toString())
                    }
                }
            }
        prefs(context).edit(commit = true) { putString(KEY_DENONS, array.toString()) }
    }

    /** All Epson projectors, in the order they were added. */
    fun epsons(context: Context): List<EpsonConfig> {
        val raw = prefs(context).getString(KEY_EPSONS, null) ?: return emptyList()
        return try {
            json.parseToJsonElement(raw).jsonArray.mapNotNull { el ->
                val obj = el.jsonObject
                fun str(key: String) = obj[key]?.jsonPrimitive?.content.orEmpty()
                val localId = str("localId").ifBlank { return@mapNotNull null }
                val entityId = str("entityId").ifBlank { return@mapNotNull null }
                EpsonConfig(
                    localId,
                    str("name").ifBlank { "Epson Projector" },
                    entityId,
                    str("host"),
                    str("port").toIntOrNull()?.coerceIn(1, 65535) ?: 80,
                    str("username").ifBlank { "EPSONWEB" },
                    str("password")
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveEpsons(context: Context, projectors: List<EpsonConfig>) {
        val array =
            buildJsonArray {
                projectors.forEach { p ->
                    addJsonObject {
                        put("localId", p.localId)
                        put("name", p.name)
                        put("entityId", p.entityId)
                        put("host", p.host)
                        put("port", p.port.toString())
                        put("username", p.username)
                        put("password", p.password)
                    }
                }
            }
        prefs(context).edit(commit = true) { putString(KEY_EPSONS, array.toString()) }
    }

    private const val DEFAULT_DENON_PORT = 8080

    /** All Samsung TVs, in the order they were added (1.5.3). */
    fun samsungs(context: Context): List<SamsungConfig> {
        val raw = prefs(context).getString(KEY_SAMSUNGS, null) ?: return emptyList()
        return try {
            json.parseToJsonElement(raw).jsonArray.mapNotNull { el ->
                val obj = el.jsonObject
                fun str(key: String) = obj[key]?.jsonPrimitive?.content.orEmpty()
                val localId = str("localId").ifBlank { return@mapNotNull null }
                val entityId = str("entityId").ifBlank { return@mapNotNull null }
                SamsungConfig(
                    localId,
                    str("name").ifBlank { "Samsung TV" },
                    entityId,
                    str("host"),
                    str("mac"),
                    str("token"),
                    str("pin"),
                    str("tls") != "false"
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveSamsungs(context: Context, tvs: List<SamsungConfig>) {
        val array =
            buildJsonArray {
                tvs.forEach { t ->
                    addJsonObject {
                        put("localId", t.localId)
                        put("name", t.name)
                        put("entityId", t.entityId)
                        put("host", t.host)
                        put("mac", t.mac)
                        put("token", t.token)
                        put("pin", t.pin)
                        put("tls", t.tls.toString())
                    }
                }
            }
        prefs(context).edit(commit = true) { putString(KEY_SAMSUNGS, array.toString()) }
    }

    /** All Sky boxes, in the order they were added (1.5.3). */
    fun skys(context: Context): List<SkyConfig> {
        val raw = prefs(context).getString(KEY_SKYS, null) ?: return emptyList()
        return try {
            json.parseToJsonElement(raw).jsonArray.mapNotNull { el ->
                val obj = el.jsonObject
                fun str(key: String) = obj[key]?.jsonPrimitive?.content.orEmpty()
                val localId = str("localId").ifBlank { return@mapNotNull null }
                val entityId = str("entityId").ifBlank { return@mapNotNull null }
                SkyConfig(localId, str("name").ifBlank { "Sky" }, entityId, str("host"), str("kind") != "skyhd")
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveSkys(context: Context, skys: List<SkyConfig>) {
        val array =
            buildJsonArray {
                skys.forEach { b ->
                    addJsonObject {
                        put("localId", b.localId)
                        put("name", b.name)
                        put("entityId", b.entityId)
                        put("host", b.host)
                        put("kind", if (b.skyQ) "skyq" else "skyhd")
                    }
                }
            }
        prefs(context).edit(commit = true) { putString(KEY_SKYS, array.toString()) }
    }

    /** All PCs running Playnite, in the order they were added (1.6.3). */
    fun playnites(context: Context): List<PlayniteConfig> {
        val raw = prefs(context).getString(KEY_PLAYNITES, null) ?: return emptyList()
        return try {
            json.parseToJsonElement(raw).jsonArray.mapNotNull { el ->
                val obj = el.jsonObject
                fun str(key: String) = obj[key]?.jsonPrimitive?.content.orEmpty()
                val localId = str("localId").ifBlank { return@mapNotNull null }
                val entityId = str("entityId").ifBlank { return@mapNotNull null }
                PlayniteConfig(
                    localId,
                    str("name").ifBlank { "PC" },
                    entityId,
                    str("host"),
                    str("port").toIntOrNull() ?: 8095,
                    str("code"),
                    str("mac"),
                    if (str("off") == PLAYNITE_OFF_SHUTDOWN) PLAYNITE_OFF_SHUTDOWN else PLAYNITE_OFF_SLEEP,
                    str("unlockHost"),
                    str("unlockCode"),
                    str("fullscreen") == "true"
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun savePlaynites(context: Context, pcs: List<PlayniteConfig>) {
        val array =
            buildJsonArray {
                pcs.forEach { p ->
                    addJsonObject {
                        put("localId", p.localId)
                        put("name", p.name)
                        put("entityId", p.entityId)
                        put("host", p.host)
                        put("port", p.port.toString())
                        put("code", p.code)
                        put("mac", p.mac)
                        put("off", p.off)
                        put("unlockHost", p.unlockHost)
                        put("unlockCode", p.unlockCode)
                        put("fullscreen", p.fullscreen.toString())
                    }
                }
            }
        prefs(context).edit(commit = true) { putString(KEY_PLAYNITES, array.toString()) }
    }

    /** All Sonos speakers added, in order (1.6.3). */
    fun sonos(context: Context): List<SonosConfig> {
        val raw = prefs(context).getString(KEY_SONOS, null) ?: return emptyList()
        return try {
            json.parseToJsonElement(raw).jsonArray.mapNotNull { el ->
                val obj = el.jsonObject
                fun str(key: String) = obj[key]?.jsonPrimitive?.content.orEmpty()
                val uuid = str("uuid").ifBlank { return@mapNotNull null }
                val entityId = str("entityId").ifBlank { return@mapNotNull null }
                SonosConfig(
                    uuid,
                    str("name").ifBlank { "Sonos" },
                    entityId,
                    str("host"),
                    str("model"),
                    str("lineIn") == "true",
                    str("tv") == "true"
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveSonos(context: Context, speakers: List<SonosConfig>) {
        val array =
            buildJsonArray {
                speakers.forEach { s ->
                    addJsonObject {
                        put("uuid", s.uuid)
                        put("name", s.name)
                        put("entityId", s.entityId)
                        put("host", s.host)
                        put("model", s.model)
                        put("lineIn", s.lineIn.toString())
                        put("tv", s.tv.toString())
                    }
                }
            }
        prefs(context).edit(commit = true) { putString(KEY_SONOS, array.toString()) }
    }

    /** All Google Cast devices added, in order (1.6.5). */
    fun casts(context: Context): List<CastConfig> {
        val raw = prefs(context).getString(KEY_CASTS, null) ?: return emptyList()
        return try {
            json.parseToJsonElement(raw).jsonArray.mapNotNull { el ->
                val obj = el.jsonObject
                fun str(key: String) = obj[key]?.jsonPrimitive?.content.orEmpty()
                CastConfig(
                    id = str("id").ifBlank { return@mapNotNull null },
                    name = str("name").ifBlank { "Chromecast" },
                    entityId = str("entityId").ifBlank { return@mapNotNull null },
                    host = str("host"),
                    port = str("port").toIntOrNull() ?: CAST_PORT,
                    model = str("model")
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveCasts(context: Context, casts: List<CastConfig>) {
        val array =
            buildJsonArray {
                casts.forEach { c ->
                    addJsonObject {
                        put("id", c.id)
                        put("name", c.name)
                        put("entityId", c.entityId)
                        put("host", c.host)
                        put("port", c.port.toString())
                        put("model", c.model)
                    }
                }
            }
        prefs(context).edit(commit = true) { putString(KEY_CASTS, array.toString()) }
    }

    private const val CAST_PORT = 8009

    /** All Yamaha MusicCast devices added, in order (1.6.6). */
    fun musicCasts(context: Context): List<MusicCastConfig> {
        val raw = prefs(context).getString(KEY_MUSICCASTS, null) ?: return emptyList()
        return try {
            json.parseToJsonElement(raw).jsonArray.mapNotNull { el ->
                val obj = el.jsonObject
                fun str(key: String) = obj[key]?.jsonPrimitive?.content.orEmpty()
                MusicCastConfig(
                    localId = str("localId").ifBlank { return@mapNotNull null },
                    name = str("name").ifBlank { "MusicCast" },
                    entityId = str("entityId").ifBlank { return@mapNotNull null },
                    host = str("host"),
                    model = str("model"),
                    zones =
                    (obj["zones"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }?.ifEmpty { null }
                        ?: listOf("main")
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveMusicCasts(context: Context, devices: List<MusicCastConfig>) {
        val array =
            buildJsonArray {
                devices.forEach { d ->
                    addJsonObject {
                        put("localId", d.localId)
                        put("name", d.name)
                        put("entityId", d.entityId)
                        put("host", d.host)
                        put("model", d.model)
                        put("zones", buildJsonArray { d.zones.forEach { add(it) } })
                    }
                }
            }
        prefs(context).edit(commit = true) { putString(KEY_MUSICCASTS, array.toString()) }
    }

    fun saveZidoos(context: Context, zidoos: List<ZidooConfig>) {
        val array =
            buildJsonArray {
                zidoos.forEach { z ->
                    addJsonObject {
                        put("localId", z.localId)
                        put("name", z.name)
                        put("entityId", z.entityId)
                        put("host", z.host)
                        put("mac", z.mac)
                    }
                }
            }
        prefs(context).edit { putString(KEY_ZIDOOS, array.toString()) }
    }
}
