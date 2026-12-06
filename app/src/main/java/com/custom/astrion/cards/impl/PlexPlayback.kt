package com.custom.astrion.cards.impl

import android.content.Context
import android.util.Log
import android.widget.Toast
import com.custom.astrion.R
import com.custom.astrion.cards.CardConfig
import com.custom.astrion.cast.CastPlexItem
import com.custom.astrion.cast.CastRegistry
import com.custom.astrion.ha.HaClient
import com.custom.astrion.ha.ServiceCall
import com.custom.astrion.plex.PlexPlayerWatch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "PlexPlayback"
private const val MRMC_PORT = 8080
private const val MAX_PORT = 65535

/**
 * Where a Plex item plays, as a card sets it (1.6.2, shared by the Plex card and the media remote
 * card): the player that opens Plex ([mediaEntity], by its source [source]), a Plex client that
 * can play the item itself ([playEntity]), MrMC or Rivulet on an Apple TV.
 */
internal data class PlexPlayTarget(
    val mediaEntity: String,
    val source: String,
    val playEntity: String?,
    val playContentType: String,
    val mrmc: MrmcTarget?,
    val rivulet: Boolean,
    /** 1.6.4, `play_with: "player"`: a Plex player played on straight from the remote, by its name (`player`). */
    val player: String? = null
)

internal object PlexPlayback {
    /**
     * A card's settings: `play_entity`, `play_content_type`, `source`, `play_with`, `mrmc_*` —
     * each after [prefix] (the media remote card's are `plex_play_entity`…).
     */
    fun targetOf(config: CardConfig, mediaEntity: String, prefix: String = ""): PlexPlayTarget {
        fun opt(name: String) = config.string(prefix + name)?.trim()?.takeIf { it.isNotEmpty() }
        val playWith = opt("play_with")
        val mrmc =
            if (playWith == "mrmc") {
                opt("mrmc_host")?.let { host ->
                    MrmcTarget(
                        host = host,
                        port = config.int(prefix + "mrmc_port", default = MRMC_PORT).coerceIn(1, MAX_PORT),
                        mediaEntity = mediaEntity,
                        app = opt("mrmc_app") ?: "MrMC"
                    )
                }
            } else {
                null
            }
        return PlexPlayTarget(
            mediaEntity = mediaEntity,
            source = opt("source") ?: "Plex",
            playEntity = opt("play_entity"),
            // "video" for a client of Home Assistant's Plex integration; its Apple TV integration needs "url".
            playContentType = opt("play_content_type") ?: "video",
            mrmc = mrmc,
            rivulet = playWith == "rivulet",
            player = opt("player")?.takeIf { playWith == "player" }
        )
    }

    /** Plays [ratingKey] on [target]: MrMC, Rivulet, a Plex player, the Plex client, else opens the Plex app. */
    fun play(context: Context, client: HaClient, server: PlexServer, target: PlexPlayTarget, machineId: String?, ratingKey: String) {
        val mrmc = target.mrmc
        val player = target.player
        when {
            player != null -> playOnPlayer(context, server, player, machineId, ratingKey)
            mrmc != null -> {
                Log.i(TAG, "play $ratingKey with MrMC on ${mrmc.host}")
                MrmcPlayer.play(context, client, server, mrmc, ratingKey)
            }
            target.rivulet -> playWithRivulet(client, target, ratingKey)
            else -> playOnClient(context, client, target, machineId, ratingKey)
        }
    }

    /** Opens the Plex app on the player, the fallback when the item itself can't be played. */
    fun openApp(client: HaClient, target: PlexPlayTarget) {
        client.callService(ServiceCall.of("media_player", "select_source", target.mediaEntity, "source" to target.source))
    }

    /**
     * What a Plex client is sent for [ratingKey] on the server [machineId] (1.6.4): a client of
     * Home Assistant's Plex integration ("video", …) takes `plex://<server>/<item>`, the link its
     * own media browser makes; "url" (Home Assistant's Apple TV integration) takes the Plex app's
     * link. The Plex app's link was sent to both before: the Plex integration refused it, and
     * nothing played (a Samsung TV, a Xiaomi box).
     */
    fun clientLink(contentType: String, machineId: String, ratingKey: String): String = if (contentType == "url") {
        // The Plex app's own link (an Android TV box through its integration, an Apple TV): the
        // form Plex for Android TV 2026 opens on the title's page (the older plex://preplay/… only
        // opened Plex's home; a tester's Xiaomi box). Playback starts with Watch, on the TV.
        "plex://libraries/$machineId/unmatched/${java.net.URLEncoder.encode("/library/metadata/${itemId(ratingKey)}", "UTF-8")}"
    } else {
        "plex://$machineId/${itemId(ratingKey)}"
    }

    /** An item's number from its key, "/library/metadata/71141" → "71141" (1.6.4: the cards give the key). */
    fun itemId(key: String): String = ITEM.find(key)?.groupValues?.get(1) ?: key.trim('/')

    private val ITEM = Regex("/library/metadata/(\\d+)")

    private val scope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main) }

    private fun playOnClient(context: Context, client: HaClient, target: PlexPlayTarget, machineId: String?, ratingKey: String) {
        // The Plex client plays the item only when it's connected (the TV's Plex app open); an
        // Apple TV added in Astrion only opens the app: Plex on tvOS ignores the item in its links.
        val entity = target.playEntity
        if (entity != null && machineId != null) {
            val link = clientLink(target.playContentType, machineId, ratingKey)
            Log.i(TAG, "play on $entity: $link")
            val call =
                ServiceCall.of(
                    "media_player",
                    "play_media",
                    entity,
                    "media_content_type" to target.playContentType,
                    "media_content_id" to link
                )
            // 1.6.4: Home Assistant's refusal shown, rather than nothing happening.
            scope.launch {
                val error = client.callServiceChecked(call) ?: return@launch
                Log.w(TAG, "Home Assistant refused to play on $entity: $error")
                Toast.makeText(context, context.getString(R.string.plex_play_refused, error), Toast.LENGTH_LONG).show()
            }
        } else {
            Log.i(TAG, "open the Plex app on ${target.mediaEntity} (${if (machineId == null) "no server id" else "no play_entity"})")
            openApp(client, target)
        }
    }

    /** 1.6.4: straight from the remote to the Plex player [name], as a phone casts; what went wrong shown. */
    private fun playOnPlayer(context: Context, server: PlexServer, name: String, machineId: String?, ratingKey: String) {
        Log.i(TAG, "play $ratingKey on the Plex player \"$name\"")
        scope.launch {
            val serverId = machineId ?: PlexApi.fetchIdentity(server.host, server.token)
            val cast = CastRegistry.current?.takeIf { it.deviceName(name) != null }
            val failure =
                when {
                    serverId == null -> PlexCompanion.Failure.Refused("no Plex server")
                    // 1.6.5: a Google Cast device added in Astrion, cast to as a phone does.
                    cast != null -> castPlex(cast, server, name, serverId, itemId(ratingKey))
                    else -> PlexCompanion.play(server.host, server.token, serverId, name, itemId(ratingKey))
                } ?: run {
                    // 1.6.5: the card follows what the player plays now, without Home Assistant.
                    PlexPlayerWatch.current?.refreshSoon()
                    return@launch
                }
            Log.w(TAG, "the Plex player \"$name\" didn't play $ratingKey: $failure")
            val text =
                when (failure) {
                    PlexCompanion.Failure.NoPlayer -> context.getString(R.string.plex_player_missing, name)
                    is PlexCompanion.Failure.Refused -> context.getString(R.string.plex_player_refused, name, failure.reason)
                }
            Toast.makeText(context, text, Toast.LENGTH_LONG).show()
        }
    }

    /** A play queue, then the item cast to the Cast device [name] through Plex's receiver; null when sent. */
    private suspend fun castPlex(
        cast: CastRegistry,
        server: PlexServer,
        name: String,
        serverId: String,
        ratingKey: String
    ): PlexCompanion.Failure? = withContext(Dispatchers.IO) {
        val queueId =
            PlexCompanion.createQueue(server.host, server.token, serverId, ratingKey).getOrElse {
                return@withContext PlexCompanion.Failure.Refused(it.message.orEmpty())
            }
        val u = runCatching { java.net.URI(server.host.trimEnd('/')) }.getOrNull()
        val item =
            CastPlexItem(
                serverId = serverId,
                protocol = u?.scheme ?: "http",
                address = u?.host ?: server.host,
                port = u?.port?.takeIf { it > 0 } ?: PLEX_PORT,
                token = server.token,
                ratingKey = ratingKey,
                queueId = queueId
            )
        if (cast.playPlex(name, item)) null else PlexCompanion.Failure.Refused("not connected")
    }

    private const val PLEX_PORT = 32400

    /** Rivulet on the Apple TV opens its own link: the item starts where it was left. */
    private fun playWithRivulet(client: HaClient, target: PlexPlayTarget, ratingKey: String) {
        val link = PlexRivulet.link(ratingKey) ?: return openApp(client, target)
        Log.i(TAG, "play with Rivulet on ${target.mediaEntity}: $link")
        client.callService(
            ServiceCall.of("media_player", "play_media", target.mediaEntity, "media_content_type" to "url", "media_content_id" to link)
        )
    }
}
