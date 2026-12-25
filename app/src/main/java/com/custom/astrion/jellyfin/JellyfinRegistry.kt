package com.custom.astrion.jellyfin

import android.content.Context
import android.util.Log
import com.custom.astrion.R
import com.custom.astrion.config.JellyfinClientConfig
import com.custom.astrion.config.RemoteSettings
import com.custom.astrion.ha.EntityState
import com.custom.astrion.ha.HaClient
import com.custom.astrion.ha.HaTime
import com.custom.astrion.ha.ServiceCall
import com.custom.astrion.zidoo.plainOf
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The server as set on the web page: its address, API key and user. */
data class JellyfinServer(val host: String, val key: String, val user: String)

/**
 * The Jellyfin client apps (1.6.7), followed without Home Assistant: the server's sessions read
 * every few seconds (3 while one plays, 10 otherwise, not at all with the screen off), each app
 * that can be remote-controlled published as `media_player.jellyfin_<name>`, its controls sent to
 * the server, its library browsed and searched from the media player card ([HaClient]'s local
 * browse and request handlers), a film or an episode played on it.
 */
class JellyfinRegistry(
    private val server: () -> JellyfinServer?,
    private val loadClients: () -> List<JellyfinClientConfig>,
    private val saveClients: (List<JellyfinClientConfig>) -> Unit,
    private val resumeTitle: String,
    private val log: (String) -> Unit = { Log.d(TAG, it) }
) {
    private val executor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "Jellyfin").apply { isDaemon = true } }

    /** The client apps seen, by device id; their sessions now (absent: the app isn't open). */
    private val clients = ConcurrentHashMap<String, JellyfinClientConfig>()
    private val sessions = ConcurrentHashMap<String, JfSession>()
    private val positionAt = ConcurrentHashMap<String, Pair<Long?, String>>()

    @Volatile private var client: HaClient? = null

    @Volatile private var quiet = false

    @Volatile private var stopped = false

    private var task: ScheduledFuture<*>? = null
    private var previousService: ((ServiceCall) -> Boolean)? = null
    private var previousBrowse: ((String, String?, String?) -> JsonObject?)? = null
    private var previousRequest: ((String, JsonObject) -> JsonObject?)? = null

    fun start(haClient: HaClient) {
        current = this
        client = haClient
        loadClients().forEach { clients[it.deviceId] = it }
        previousService = haClient.localServiceHandler
        haClient.localServiceHandler = { call -> handle(call) || previousService?.invoke(call) == true }
        previousBrowse = haClient.localBrowseMediaHandler
        haClient.localBrowseMediaHandler = { entityId, contentId, contentType ->
            browse(entityId, contentId) ?: previousBrowse?.invoke(entityId, contentId, contentType)
        }
        previousRequest = haClient.localRequestHandler
        haClient.localRequestHandler = { type, fields -> request(type, fields) ?: previousRequest?.invoke(type, fields) }
        clients.keys.forEach { publish(it) }
        schedule(0L)
    }

    fun stop() {
        stopped = true
        if (current === this) current = null
        executor.shutdownNow()
        client?.let { c ->
            clients.values.forEach { c.removeLocalEntity(it.entityId) }
            c.localServiceHandler = previousService
            c.localBrowseMediaHandler = previousBrowse
            c.localRequestHandler = previousRequest
        }
        client = null
    }

    fun setQuiet(quiet: Boolean) {
        if (this.quiet == quiet) return
        this.quiet = quiet
        if (!quiet) schedule(0L)
    }

    @Synchronized
    private fun schedule(delayMs: Long) {
        if (stopped) return
        task?.cancel(false)
        task = runCatching { executor.schedule({ tick() }, delayMs, TimeUnit.MILLISECONDS) }.getOrNull()
    }

    private fun tick() {
        if (stopped || quiet) return
        val s = server() ?: return schedule(IDLE_MS * 3)
        val text = JellyfinClient(s.host, s.key).get("/Sessions?ActiveWithinSeconds=$ACTIVE_S")
        if (text == null) {
            if (sessions.isNotEmpty()) log("the server doesn't answer at ${s.host}")
            sessions.keys.toList().forEach { update(it, null) }
        } else {
            val found =
                JellyfinProtocol.sessions(text)
                    .filter { it.controllable && it.deviceId != JellyfinClient.DEVICE_ID }
                    .associateBy { it.deviceId }
            found.values.forEach { remember(it) }
            (clients.keys + sessions.keys).toSet().forEach { update(it, found[it]) }
        }
        schedule(if (sessions.values.any { it.item != null }) PLAYING_MS else IDLE_MS)
    }

    /** A client app seen for the first time: its entity, kept (and saved) from now on. */
    private fun remember(s: JfSession) {
        if (clients.containsKey(s.deviceId)) return
        val slug = slugOf(s.deviceName)
        var entityId = "media_player.jellyfin_$slug"
        var n = 2
        while (clients.values.any { it.entityId == entityId }) entityId = "media_player.jellyfin_${slug}_${n++}"
        clients[s.deviceId] = JellyfinClientConfig(s.deviceId, s.deviceName, entityId, s.client)
        log("new client: ${s.deviceName} (${s.client}) → $entityId")
        runCatching { saveClients(clients.values.toList()) }
    }

    private fun update(deviceId: String, s: JfSession?) {
        val before = sessions[deviceId]
        val name = clients[deviceId]?.name ?: deviceId
        if (before?.item?.id !=
            s?.item?.id
        ) {
            log(
                "[$name] " + (s?.item?.let { "plays ${it.series?.let { x -> "$x · " }.orEmpty()}${it.name}" } ?: "plays nothing")
            )
        }
        if (s == null) sessions.remove(deviceId) else sessions[deviceId] = s
        val changed = before?.positionS != s?.positionS || before?.paused != s?.paused || before?.item?.id != s?.item?.id
        if (changed || positionAt[deviceId] == null) positionAt[deviceId] = s?.positionS to HaTime.isoInstant(System.currentTimeMillis())
        if (changed || before != s) publish(deviceId)
    }

    private fun publish(deviceId: String) {
        val c = client ?: return
        val cfg = clients[deviceId] ?: return
        val s = sessions[deviceId]
        val attrs = JellyfinProtocol.attributes(cfg.name, s, positionAt[deviceId]?.second, ::artUrl)
        c.setLocalEntity(
            EntityState(
                entityId = cfg.entityId,
                state = JellyfinProtocol.stateOf(s),
                attributes = JsonObject(attrs.mapValues { toJson(it.value) }),
                lastChanged = null,
                lastUpdated = System.currentTimeMillis().toString()
            )
        )
    }

    private fun deviceOf(entityId: String?): String? = entityId?.let { e -> clients.values.firstOrNull { it.entityId == e }?.deviceId }

    // ---- service calls -------------------------------------------------------------------------

    private fun handle(call: ServiceCall): Boolean {
        if (call.domain != "media_player") return false
        val deviceId = deviceOf(call.entityId) ?: return false
        val data = call.data.mapValues { plainOf(it.value) }
        runCatching { executor.execute { perform(deviceId, call.service, data) } }
        return true
    }

    private fun perform(deviceId: String, service: String, data: Map<String, Any?>) {
        val name = clients[deviceId]?.name ?: deviceId
        val session = sessions[deviceId] ?: return log("[$name] isn't open: open Jellyfin on it")
        val s = server() ?: return
        val api = JellyfinClient(s.host, s.key)
        val request =
            if (service == "play_media") {
                val id = JellyfinProtocol.itemIdOf(data["media_content_id"] as? String) ?: return
                JellyfinProtocol.play(session.id, playable(api, s.user, id))
            } else {
                JellyfinProtocol.command(service, data, session) ?: return log("[$name] unsupported service $service")
            }
        if (!api.send(request)) log("[$name] ${request.path.substringBefore('?')} not taken")
        schedule(AFTER_COMMAND_MS)
    }

    /** What to play for [id]: a series' next episode (else its first), anything else itself. */
    private fun playable(api: JellyfinClient, user: String, id: String): String {
        val item = JellyfinProtocol.single(api.get("/Users/$user/Items/$id")) ?: return id
        if (item.type != "Series") return id
        return JellyfinProtocol.items(api.get(JellyfinProtocol.nextUpPath(user, id))).firstOrNull()?.id
            ?: JellyfinProtocol.items(api.get(JellyfinProtocol.firstEpisodePath(user, id))).firstOrNull()?.id
            ?: id
    }

    // ---- browsing and searching ----------------------------------------------------------------

    private fun browse(entityId: String, contentId: String?): JsonObject? {
        deviceOf(entityId) ?: return null
        val s = server() ?: return null
        val api = JellyfinClient(s.host, s.key)
        return when (contentId) {
            null, "", JellyfinProtocol.ROOT ->
                JellyfinProtocol.root(
                    JellyfinProtocol.items(api.get(JellyfinProtocol.viewsPath(s.user))),
                    JellyfinProtocol.items(api.get(JellyfinProtocol.resumePath(s.user))),
                    resumeTitle,
                    ::artUrl
                )
            JellyfinProtocol.RESUME ->
                JellyfinProtocol.folder(
                    resumeTitle,
                    JellyfinProtocol.RESUME,
                    JellyfinProtocol.items(api.get(JellyfinProtocol.resumePath(s.user))).map { JellyfinProtocol.browseItem(it, ::artUrl) }
                )
            else -> {
                val id = JellyfinProtocol.itemIdOf(contentId) ?: return null
                val title = JellyfinProtocol.single(api.get("/Users/${s.user}/Items/$id"))?.name ?: "Jellyfin"
                val children = JellyfinProtocol.items(api.get(JellyfinProtocol.childrenPath(s.user, id)))
                JellyfinProtocol.folder(title, contentId, children.map { JellyfinProtocol.browseItem(it, ::artUrl) })
            }
        }
    }

    private fun request(type: String, fields: JsonObject): JsonObject? {
        if (type != "media_player/search_media") return null
        val entityId = (fields["entity_id"] as? JsonPrimitive)?.content
        deviceOf(entityId) ?: return null
        val s = server() ?: return null
        val query = (fields["search_query"] as? JsonPrimitive)?.content.orEmpty().trim()
        val found = if (query.isEmpty()) {
            emptyList()
        } else {
            JellyfinProtocol.items(
                JellyfinClient(s.host, s.key).get(JellyfinProtocol.searchPath(s.user, query))
            )
        }
        log("search \"$query\": ${found.size}")
        return JsonObject(mapOf("success" to JsonPrimitive(true), "result" to JellyfinProtocol.searchResult(found, ::artUrl)))
    }

    companion object {
        /** The one running, for the web page (null before the app starts it). */
        @Volatile var current: JellyfinRegistry? = null

        private const val TAG = "JellyfinRegistry"
        private const val PLAYING_MS = 3_000L
        private const val IDLE_MS = 10_000L
        private const val AFTER_COMMAND_MS = 800L
        private const val ACTIVE_S = 960

        /** A picture through the remote's own `/jellyfin-art`, which adds the key: none in the entity. */
        fun artUrl(id: String, tag: String): String =
            "http://127.0.0.1:8080/jellyfin-art?id=" + URLEncoder.encode(id, "UTF-8") + "&tag=" + URLEncoder.encode(tag, "UTF-8")

        fun slugOf(name: String): String = java.text.Normalizer
            .normalize(name.trim().lowercase(), java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')
            .ifEmpty { "client" }
    }
}

private fun toJson(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is Boolean -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is String -> JsonPrimitive(value)
    else -> JsonPrimitive(value.toString())
}

/** Builds and starts a [JellyfinRegistry] on the server set on the web page. Never throws. */
fun installJellyfin(context: Context, haClient: HaClient, log: (String) -> Unit = {}): JellyfinRegistry {
    val app = context.applicationContext
    val registry =
        JellyfinRegistry(
            server = {
                val host = RemoteSettings.jellyfinHost(app).trim().trimEnd('/')
                val key = RemoteSettings.jellyfinKey(app).trim()
                val user = RemoteSettings.jellyfinUser(app).trim()
                if (host.isNotBlank() && key.isNotBlank() && user.isNotBlank()) JellyfinServer(host, key, user) else null
            },
            loadClients = { RemoteSettings.jellyfinClients(app) },
            saveClients = { RemoteSettings.saveJellyfinClients(app, it) },
            resumeTitle = app.getString(R.string.jellyfin_resume),
            log = log
        )
    runCatching { registry.start(haClient) }.onFailure { log("Jellyfin support failed to start: ${it.message}") }
    return registry
}
