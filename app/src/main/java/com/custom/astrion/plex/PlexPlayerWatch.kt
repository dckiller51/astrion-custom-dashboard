package com.custom.astrion.plex

import android.content.Context
import com.custom.astrion.cards.impl.PlexCompanion
import com.custom.astrion.config.RemoteSettings
import com.custom.astrion.ha.EntityState
import com.custom.astrion.ha.HaClient
import com.custom.astrion.ha.HaTime
import com.custom.astrion.ha.ServiceCall
import com.custom.astrion.tmdb.plexArtUrl
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The Plex players the cards play on without Home Assistant (1.6.5), followed: while a card set
 * to "Play with › A Plex player" shows, the server's sessions are read every few seconds and the
 * player becomes `media_player.astrion_plex_<name>` (what plays, its cover, its progress), which
 * the card shows in its player view, as it does Home Assistant's Plex player. A film started or
 * changed on the TV itself shows too. Pause, play, seek, next, stop go to the player through
 * Plex's remote control. Nothing runs while no such card shows, nor with the screen off.
 */
class PlexPlayerWatch(private val server: () -> Pair<String, String>?, private val log: (String) -> Unit) {
    private val executor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "PlexPlayerWatch").apply { isDaemon = true } }

    /** The players the cards on screen follow, by name, with how many cards follow each. */
    private val watched = ConcurrentHashMap<String, Int>()

    /** What each plays (absent: nothing), and since when its position stands. */
    private val playing = ConcurrentHashMap<String, PlexPlaying>()
    private val positionAt = ConcurrentHashMap<String, Pair<Long?, String>>()
    private val byEntity = ConcurrentHashMap<String, String>()

    @Volatile private var client: HaClient? = null

    @Volatile private var quiet = false

    @Volatile private var stopped = false

    /** The last sessions and answer logged, to log only what changes. */
    private var lastSeen: String? = null

    private var task: ScheduledFuture<*>? = null
    private var previousHandler: ((ServiceCall) -> Boolean)? = null

    fun start(haClient: HaClient) {
        current = this
        client = haClient
        previousHandler = haClient.localServiceHandler
        haClient.localServiceHandler = { call -> handle(call) || previousHandler?.invoke(call) == true }
        log("started")
    }

    fun stop() {
        stopped = true
        if (current === this) current = null
        executor.shutdownNow()
        client?.let { c ->
            byEntity.keys.forEach { c.removeLocalEntity(it) }
            c.localServiceHandler = previousHandler
        }
        client = null
    }

    fun setQuiet(quiet: Boolean) {
        if (this.quiet == quiet) return
        this.quiet = quiet
        if (!quiet) schedule(0L)
    }

    /**
     * A card showing that plays on the Plex player [name]: followed until the returned function is
     * called (the card gone). Its entity stays, as it last was, for when the card comes back.
     */
    fun watch(name: String): () -> Unit {
        val key = name.trim().takeIf { it.isNotEmpty() } ?: return {}
        runCatching {
            executor.execute {
                if (watched[key] == null) log("following \"$key\" (${PlexPlayerState.entityId(key)})")
                watched[key] = (watched[key] ?: 0) + 1
                if (byEntity.values.none { it == key }) publish(key)
            }
        }
        schedule(0L)
        return {
            runCatching {
                executor.execute {
                    val n = (watched[key] ?: 0) - 1
                    if (n > 0) watched[key] = n else watched.remove(key)
                }
            }
        }
    }

    /** A play was just sent: what plays asked again in a moment, not at the next turn. */
    fun refreshSoon() = schedule(REFRESH_MS)

    @Synchronized
    private fun schedule(delayMs: Long) {
        if (stopped) return
        task?.cancel(false)
        task = runCatching { executor.schedule({ tick() }, delayMs, TimeUnit.MILLISECONDS) }.getOrNull()
    }

    private fun tick() {
        if (stopped || quiet || watched.isEmpty()) return
        val (host, token) =
            server() ?: run {
                seen("no Plex server set (Devices › Plex server)")
                return
            }
        val answer = PlexCompanion.sessionsText(host, token)
        when {
            answer == null -> seen("sessions: no answer from $host")
            answer.first !in HTTP_OK -> seen("sessions: HTTP ${answer.first} from $host")
            else -> {
                val sessions = PlexPlayerState.parse(answer.second)
                seen("sessions: " + PlexPlayerState.describe(sessions))
                watched.keys.forEach { update(it, PlexPlayerState.of(sessions, it, PlexCompanion.knownId(it))) }
            }
        }
        schedule(if (watched.keys.any { playing[it] != null }) PLAYING_MS else IDLE_MS)
    }

    /** [what] in the log when it isn't what was last logged (every few seconds otherwise). */
    private fun seen(what: String) {
        if (what == lastSeen) return
        lastSeen = what
        log(what)
    }

    private fun update(name: String, p: PlexPlaying?) {
        val before = playing[name]
        if (before?.ratingKey != p?.ratingKey) {
            log(if (p == null) "[$name] plays nothing now" else "[$name] plays ${p.series?.let { "$it · " }.orEmpty()}${p.title}")
        }
        if (p == null) playing.remove(name) else playing[name] = p
        val changed = before?.offsetMs != p?.offsetMs || before?.state != p?.state || before?.ratingKey != p?.ratingKey
        if (changed || positionAt[name] == null) {
            positionAt[name] = p?.offsetMs to HaTime.isoInstant(System.currentTimeMillis())
        }
        if (changed || before != p) publish(name)
    }

    private fun publish(name: String) {
        val c = client ?: return
        if (stopped) return
        val id = PlexPlayerState.entityId(name)
        byEntity[id] = name
        val p = playing[name]
        val attrs = PlexPlayerState.attributes(name, p, positionAt[name]?.second, ::plexArtUrl)
        c.setLocalEntity(
            EntityState(
                entityId = id,
                state = PlexPlayerState.stateOf(p),
                attributes = JsonObject(attrs.mapValues { toJson(it.value) }),
                lastChanged = null,
                lastUpdated = System.currentTimeMillis().toString()
            )
        )
    }

    // ---- service calls -------------------------------------------------------------------

    private fun handle(call: ServiceCall): Boolean {
        if (call.domain != "media_player") return false
        val name = byEntity[call.entityId ?: return false] ?: return false
        runCatching { executor.execute { perform(name, call) } }
        return true
    }

    private fun perform(name: String, call: ServiceCall) {
        val p = playing[name] ?: return
        val command = PlexPlayerState.command(call.service, call.data, p) ?: return
        val (host, token) = server() ?: return
        if (!PlexCompanion.command(host, token, p.playerId, command.path, command.params)) {
            log("[$name] didn't take ${command.path}")
            return
        }
        // Shown at once (a pause, a jump), then as the server says it.
        update(name, PlexPlayerState.after(p, command))
        schedule(REFRESH_MS)
    }

    companion object {
        /** The one running, for the cards and the Plex player play (null before the app starts it). */
        @Volatile var current: PlexPlayerWatch? = null

        private const val PLAYING_MS = 3000L
        private const val IDLE_MS = 6000L
        private const val REFRESH_MS = 1500L
        private val HTTP_OK = 200..299
    }
}

private fun toJson(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is Boolean -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is String -> JsonPrimitive(value)
    else -> JsonPrimitive(value.toString())
}

/** Builds and starts a [PlexPlayerWatch] on the remote's Plex server (Devices › Plex server). Never throws. */
fun installPlexPlayerWatch(context: Context, haClient: HaClient, log: (String) -> Unit = {}): PlexPlayerWatch {
    val app = context.applicationContext
    val watch =
        PlexPlayerWatch(
            server = {
                val host = RemoteSettings.plexHost(app).trim().trimEnd('/')
                val token = RemoteSettings.plexToken(app).trim()
                if (host.isNotBlank() && token.isNotBlank()) host to token else null
            },
            log = log
        )
    runCatching { watch.start(haClient) }
    return watch
}
