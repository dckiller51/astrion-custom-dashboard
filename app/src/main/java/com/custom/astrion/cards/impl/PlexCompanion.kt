package com.custom.astrion.cards.impl

import android.util.Log
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** A Plex player (the Plex app on a TV, a box…), as the server and plex.tv list it, with its addresses. */
internal data class PlexPlayer(val name: String, val id: String, val product: String, val uris: List<String>)

/**
 * Plex playing an item on a Plex player straight from the remote (1.6.4), as the Plex app on a
 * phone casts: a play queue made on the server, then "play it" sent to the player (Plex's
 * remote control, "Plex Companion"), at its own address, else through the server. No Home
 * Assistant. The player is found by its name among the server's players and the account's.
 * The parsing is pure, so it is unit-tested.
 */
internal object PlexCompanion {
    private const val TAG = "PlexCompanion"
    private const val PLEX_TV_RESOURCES = "https://plex.tv/api/v2/resources?includeHttps=1&includeRelay=0"
    private const val CLIENT_ID = "astrion-custom-dashboard"
    private const val HTTP_OK_MIN = 200
    private const val HTTP_OK_MAX = 299
    private const val DEFAULT_PORT = 32400
    private const val GDM_GROUP = "239.0.0.250"
    private const val GDM_CLIENTS_PORT = 32412
    private const val GDM_PLAYER_PORT = 32500
    private const val GDM_WAIT_MS = 2000
    private const val GDM_BUFFER = 2048

    private val json = Json { ignoreUnknownKeys = true }
    private val commandId = AtomicInteger(1)

    /** The players last found, by id: their own addresses, for the commands after a play (1.6.5). */
    private val known = java.util.concurrent.ConcurrentHashMap<String, PlexPlayer>()

    private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    /** The server's `GET /clients`: the players it sees on the network. */
    fun parseClients(o: JsonObject): List<PlexPlayer> {
        val servers = ((o["MediaContainer"] as? JsonObject)?.get("Server") as? JsonArray).orEmpty()
        return servers.mapNotNull { e ->
            val s = e as? JsonObject ?: return@mapNotNull null
            val id = s.str("machineIdentifier") ?: return@mapNotNull null
            val address = s.str("address")
            // Its "protocol" says "plex" (the Plex Companion one): the player answers over HTTP (1.6.4, a crash).
            val uri = address?.let { "http://$it:${s.str("port") ?: "32500"}" }
            PlexPlayer(s.str("name") ?: id, id, s.str("product").orEmpty(), listOfNotNull(uri))
        }
    }

    /** plex.tv's resources: the account's devices that are players, their local addresses first. */
    fun parseResources(a: JsonArray): List<PlexPlayer> = a.mapNotNull { e ->
        val r = e as? JsonObject ?: return@mapNotNull null
        if ("player" !in r.str("provides").orEmpty().split(',')) return@mapNotNull null
        val id = r.str("clientIdentifier") ?: return@mapNotNull null
        val connections = (r["connections"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val uris =
            connections
                .sortedByDescending { (it["local"] as? JsonPrimitive)?.booleanOrNull == true }
                .mapNotNull { it.str("uri") }
                .filter { it.startsWith("http://") || it.startsWith("https://") }
        PlexPlayer(r.str("name") ?: id, id, r.str("product").orEmpty(), uris)
    }

    /** [a] and [b] as one list: a player in both keeps the addresses of both. */
    fun merge(a: List<PlexPlayer>, b: List<PlexPlayer>): List<PlexPlayer> {
        val byId = LinkedHashMap<String, PlexPlayer>()
        (a + b).forEach { p ->
            val known = byId[p.id]
            byId[p.id] = known?.copy(uris = (known.uris + p.uris).distinct()) ?: p
        }
        return byId.values.toList()
    }

    /** The player [wanted] names: its id, its name, else the one whose name holds it. */
    fun find(players: List<PlexPlayer>, wanted: String): PlexPlayer? {
        val w = wanted.trim()
        return players.firstOrNull { it.id == w }
            ?: players.firstOrNull { it.name.equals(w, ignoreCase = true) }
            ?: players.firstOrNull { it.name.contains(w, ignoreCase = true) }
            // 1.6.4: Home Assistant's entity of that player typed in ("media_player.plex_plex_for_android_tv_…").
            ?: slug(w.substringAfter("media_player.")).let { e ->
                players.firstOrNull { p -> slugs(p.name).any { it.isNotEmpty() && it in e } }
            }
    }

    private fun slug(s: String) = s.lowercase().filter { it in 'a'..'z' || it in '0'..'9' }

    /** A name as Home Assistant may have made it an entity: accents dropped ("Boîtier" → "boitier"), or the letter ("botier"). */
    private fun slugs(name: String): List<String> {
        val plain = java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
        return listOf(slug(plain), slug(name)).distinct()
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    /** `POST /playQueues`'s query for [ratingKey] on the server [serverId]. */
    fun queueQuery(serverId: String, ratingKey: String): String {
        val uri = "server://$serverId/com.plexapp.plugins.library/library/metadata/$ratingKey"
        return "type=video&uri=${enc(uri)}&continuous=0&own=1&repeat=0&shuffle=0"
    }

    /** `/player/playback/playMedia`'s query: the item, the server it's on (as the player reaches it), the queue. */
    fun playQuery(ratingKey: String, serverId: String, server: String, token: String, queueId: String, command: Int): String {
        val u = runCatching { URI(server) }.getOrNull()
        val protocol = u?.scheme ?: "http"
        val port = u?.port?.takeIf { it > 0 } ?: DEFAULT_PORT
        return listOf(
            "key" to "/library/metadata/$ratingKey",
            "offset" to "0",
            "machineIdentifier" to serverId,
            "address" to (u?.host ?: server),
            "port" to port.toString(),
            "protocol" to protocol,
            "containerKey" to "/playQueues/$queueId?own=1&window=200",
            "token" to token,
            "type" to "video",
            "commandID" to command.toString()
        ).joinToString("&") { (k, v) -> "$k=${enc(v)}" }
    }

    /** The play queue's id in `POST /playQueues`'s answer. */
    fun queueId(text: String): String? {
        val o = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return null
        return (o["MediaContainer"] as? JsonObject)?.str("playQueueID")
    }

    private val http by lazy {
        OkHttpClient.Builder().connectTimeout(3, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).build()
    }

    private fun request(url: String, token: String, target: String? = null): Request.Builder {
        val b =
            Request
                .Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("X-Plex-Token", token)
                .header("X-Plex-Client-Identifier", CLIENT_ID)
                .header("X-Plex-Product", "Astrion Custom Dashboard")
                .header("X-Plex-Device-Name", "Astrion")
        target?.let { b.header("X-Plex-Target-Client-Identifier", it) }
        return b
    }

    /** HTTP status and body; null when nothing answered, or the address isn't one (never throws). */
    private fun call(build: () -> Request): Pair<Int, String>? = runCatching {
        val r = build()
        http.newCall(r).execute().use { it.code to it.body?.string().orEmpty() }
    }.onFailure { Log.i(TAG, "Plex: ${it.message}") }.getOrNull()

    private fun element(text: String): JsonElement? = runCatching { json.parseToJsonElement(text) }.getOrNull()

    /**
     * A player's answer to Plex's local search (GDM): "HTTP/1.0 200 OK", then "Name: …",
     * "Resource-Identifier: …", "Port: …", "Product: …" lines; [address] the player's. Null when it
     * isn't a player's.
     */
    fun parseGdm(text: String, address: String): PlexPlayer? {
        if (!text.startsWith("HTTP/1.0 200")) return null
        val fields =
            text.lines().mapNotNull { line ->
                line.indexOf(':').takeIf { it > 0 }?.let { line.substring(0, it).trim().lowercase() to line.substring(it + 1).trim() }
            }.toMap()
        val id = fields["resource-identifier"]?.takeIf { it.isNotBlank() } ?: return null
        val port = fields["port"]?.toIntOrNull() ?: GDM_PLAYER_PORT
        return PlexPlayer(fields["name"] ?: id, id, fields["product"].orEmpty(), listOf("http://$address:$port"))
    }

    /**
     * The players on the network that answer Plex's local search (1.6.4), as a phone finds them to
     * cast: the Plex app on an Android TV box isn't always on plex.tv or in the server's list.
     */
    private fun gdmPlayers(): List<PlexPlayer> = runCatching {
        java.net.DatagramSocket().use { socket ->
            socket.broadcast = true
            socket.soTimeout = GDM_WAIT_MS
            val ask = "M-SEARCH * HTTP/1.1\r\n\r\n".toByteArray()
            socket.send(java.net.DatagramPacket(ask, ask.size, java.net.InetAddress.getByName(GDM_GROUP), GDM_CLIENTS_PORT))
            val found = mutableListOf<PlexPlayer>()
            val until = System.currentTimeMillis() + GDM_WAIT_MS
            val buffer = ByteArray(GDM_BUFFER)
            while (System.currentTimeMillis() < until) {
                val packet = java.net.DatagramPacket(buffer, buffer.size)
                runCatching { socket.receive(packet) }.getOrNull() ?: break
                val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                parseGdm(text, packet.address.hostAddress.orEmpty())?.let { found.add(it) }
            }
            found
        }
    }.onFailure { Log.i(TAG, "local search: ${it.message}") }.getOrDefault(emptyList())

    /** The players on the network, the server [host] and the account of [token] know. Blocking: call it off the main thread. */
    fun playersBlocking(host: String, token: String): List<PlexPlayer> {
        val local = gdmPlayers()
        val fromServer = call({ request("${host.trimEnd('/')}/clients", token).build() })
        val server = fromServer?.second?.let { element(it) as? JsonObject }?.let { parseClients(it) }.orEmpty()
        val fromAccount = call({ request(PLEX_TV_RESOURCES, token).build() })
        val account = fromAccount?.second?.let { element(it) as? JsonArray }?.let { parseResources(it) }.orEmpty()
        val all = merge(merge(local, server), account)
        all.forEach { known[it.id] = it }
        // 1.6.4: in the log, where each list came from (Find showed nothing for a tester).
        Log.i(
            TAG,
            "players: network ${local.size}, server ${server.size} (HTTP ${fromServer?.first ?: "-"}), " +
                "plex.tv ${account.size} (HTTP ${fromAccount?.first ?: "-"})" +
                all.joinToString(prefix = ": ") { "${it.name} [${it.product}]" }
        )
        return all
    }

    suspend fun players(host: String, token: String): List<PlexPlayer> = withContext(Dispatchers.IO) { playersBlocking(host, token) }

    /** Why a play failed. */
    sealed class Failure {
        data object NoPlayer : Failure()

        data class Refused(val reason: String) : Failure()
    }

    /** A play queue on the server for [ratingKey]: its id, or why not. Blocking. */
    fun createQueue(host: String, token: String, serverId: String, ratingKey: String): Result<String> {
        val base = host.trimEnd('/')
        val queue =
            call({ request("$base/playQueues?${queueQuery(serverId, ratingKey)}", token).post(ByteArray(0).toRequestBody(null)).build() })
        return queue?.second?.let { queueId(it) }?.let { Result.success(it) }
            ?: Result.failure(IllegalStateException("play queue: HTTP ${queue?.first ?: "-"}"))
    }

    /** The server's `/status/sessions` (1.6.5: what its players play): HTTP code and text; null without an answer. Blocking. */
    fun sessionsText(host: String, token: String): Pair<Int, String>? {
        val url = "${host.trimEnd('/')}/status/sessions"
        return call({ request(url, token).build() })
    }

    /** The id of the player named [name] as the last search found it (1.6.5); null before a search. */
    fun knownId(name: String): String? = find(known.values.toList(), name)?.id

    /**
     * A remote-control command to the player [playerId] (1.6.5: pause, play, seek… from the card's
     * player view): at its own addresses when a play found them, else through the server. True when
     * it took it. Blocking.
     */
    fun command(host: String, token: String, playerId: String, path: String, params: Map<String, String>): Boolean {
        val base = host.trimEnd('/')
        val all = params + ("commandID" to commandId.getAndIncrement().toString())
        val query = all.entries.joinToString("&") { "${it.key}=${enc(it.value)}" }
        val tries = known[playerId]?.uris.orEmpty().map { it.trimEnd('/') } + base
        for (uri in tries) {
            val answer = call({ request("$uri/player/playback/$path?$query", token, playerId).build() }) ?: continue
            if (answer.first in HTTP_OK_MIN..HTTP_OK_MAX) return true
        }
        Log.i(TAG, "the player $playerId didn't take $path")
        return false
    }

    /** Plays [ratingKey] of the server [serverId] at [host] on the player named [playerName]; null when it took it. */
    suspend fun play(host: String, token: String, serverId: String, playerName: String, ratingKey: String): Failure? =
        withContext(Dispatchers.IO) {
            val base = host.trimEnd('/')
            val player = find(playersBlocking(base, token), playerName) ?: return@withContext Failure.NoPlayer
            val queueId =
                createQueue(base, token, serverId, ratingKey).getOrElse { return@withContext Failure.Refused(it.message.orEmpty()) }
            val query = playQuery(ratingKey, serverId, base, token, queueId, commandId.getAndIncrement())
            // The player's own addresses first, then through the server (it passes it on to the player).
            val tries = player.uris.map { it.trimEnd('/') } + base
            var last = "no answer"
            for (uri in tries) {
                val answer = call({ request("$uri/player/playback/playMedia?$query", token, player.id).build() }) ?: continue
                if (answer.first in HTTP_OK_MIN..HTTP_OK_MAX) {
                    Log.i(TAG, "${player.name} (${player.product}) plays $ratingKey, through $uri")
                    return@withContext null
                }
                last = "HTTP ${answer.first}"
            }
            Failure.Refused(last)
        }
}
