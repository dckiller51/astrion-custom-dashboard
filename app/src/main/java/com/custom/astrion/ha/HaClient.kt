package com.custom.astrion.ha

import android.content.res.Resources
import android.util.Log
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import com.custom.astrion.ui.decodeByteArraySampled
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/**
 * Minimal, dependency-light Home Assistant WebSocket client.
 *
 * This speaks the *standard* HA websocket API — exactly the same handshake and
 * commands the stock HaRemote app uses (confirmed by decompiling it):
 *
 *   1. Server sends        { type: "auth_required" }
 *   2. We send             { type: "auth", access_token: "<long-lived token>" }
 *   3. Server sends        { type: "auth_ok" }  (or "auth_invalid")
 *   4. We call             subscribe_entities  with the dashboard's own entities ([setEntityFilter]):
 *                          their current states first, then only their changes, as compact diffs
 *   5. Without a filter    get_states  to seed the entity cache, then
 *                          subscribe_events (state_changed) for live updates — every entity
 *   6. Heartbeat           OkHttp's own WebSocket ping, every 30 s (one heartbeat, not two)
 *
 * While the screen is off the remote can go "quiet" ([setQuiet]): the state subscription is
 * dropped (only a short list of entities stays live, through a state trigger), so a chatty
 * Home Assistant stops waking the Wi-Fi radio and the CPU all night. Waking up re-reads the
 * states and subscribes again. Reconnects follow the network: no retry loop while Wi-Fi is down,
 * an immediate one when it comes back ([onNetworkAvailable]), or on demand ([reconnectNow]).
 *
 * Because it's the stock protocol, this app needs nothing from Sanytron's
 * cloud or their custom integration to function — only a reachable HA instance
 * and a long-lived access token.
 *
 * Deliberately small: one socket, a StateFlow of the entity map, a StateFlow of
 * connection status, and callService().
 */
@Suppress("SpellCheckingInspection")
class HaClient(
    // e.g. "http://10.0.1.10:8123" or "https://ha.example.com"
    private val baseUrl: String,
    // long-lived access token
    private val token: String
) {
    companion object {
        private const val TAG = "HaClient"
        private const val WS_PING_SECONDS = 30L
        private val PUBLISH_INTERVAL = 120.milliseconds
        private val RECONNECT_DELAY = 3.seconds

        /**
         * 1.6.6: Home Assistant answering 403 before any login: this address is banned
         * (`ip_bans.yaml`, after failed logins). Retried less and less often, not every 3 s.
         */
        private val FORBIDDEN_DELAYS = listOf(5.seconds, 15.seconds, 60.seconds)
        private const val HTTP_FORBIDDEN = 403
        private val RESPONSE_TIMEOUT = 8.seconds

        // media_player/browse_media specifically can legitimately take far
        // longer than any other request this client makes: some
        // integrations (confirmed for Home Assistant's own Squeezebox/Lyrion
        // "Apps"/"Radios" listing, which can run into the hundreds of
        // entries, each carrying its own icon URL) return a response large
        // enough — and slow enough for the LMS/Lyrion server itself to
        // assemble — that it blows straight past the general 8s timeout,
        // even though a small local-library folder (an album's tracks, say)
        // loads comfortably within it. Using RESPONSE_TIMEOUT here made
        // Astrion silently time out and show "Couldn't load media" for
        // exactly these large folders, while Home Assistant's own frontend
        // (with no client-side timeout of its own) just waited it out.
        private val MEDIA_BROWSE_TIMEOUT = 25.seconds

        // 1/32 of the app's heap for [artCache]; ARGB_8888.
        private const val ART_CACHE_SHARE = 32
        private const val BYTES_PER_PIXEL = 4
    }

    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val idCounter = AtomicInteger(1)

    private val http =
        OkHttpClient
            .Builder()
            .pingInterval(WS_PING_SECONDS, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()

    // Separate, sanely-timed client for one-shot HTTP GETs (album art).
    private val imageHttp =
        OkHttpClient
            .Builder()
            .callTimeout(10, TimeUnit.SECONDS)
            .build()

    // Now-playing art (fetchBitmap's `cache`), by path: the media player card, its pop-up and the
    // dock clock show the same picture, and a card scrolled back into view asks for it again.
    private val artCache =
        object : LruCache<String, ImageBitmap>((Runtime.getRuntime().maxMemory() / ART_CACHE_SHARE).toInt()) {
            override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * BYTES_PER_PIXEL
        }

    // Client for long-lived streaming GETs (MJPEG camera_proxy_stream): no call
    // or read timeout so the never-ending multipart response isn't torn down,
    // but a real connect timeout so a dead HA doesn't hang the reader forever.
    private val streamHttp =
        OkHttpClient
            .Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .build()

    private var socket: WebSocket? = null

    // Pending publish of [entityStore] (see [markDirty]) — null while nothing is waiting.
    @Volatile private var publishJob: Job? = null

    // ---- quiet mode (screen off) ---------------------------------------------------
    @Volatile private var quiet = false

    @Volatile private var quietEntities: Set<String> = emptySet()

    // Ids of the live subscriptions, to unsubscribe them again.
    @Volatile private var stateSubscriptionId: Int? = null

    @Volatile private var triggerSubscriptionId: Int? = null

    // ---- entity filter (1.5.2) ----------------------------------------------------
    // The dashboard's entities ([setEntityFilter]); null = every entity (get_states + state_changed).
    @Volatile private var entityFilter: Set<String>? = null

    // Home Assistant refused subscribe_entities (too old): every entity, the old way, from then on.
    @Volatile private var entityFilterRefused = false

    @Volatile private var entitiesSubscriptionId: Int? = null

    // The next event of [entitiesSubscriptionId] is its first: every filtered entity's current state.
    @Volatile private var entitiesSeedPending = false

    // While filtered: every other entity as of the last [refreshStates], for the builder's pickers.
    @Volatile private var otherStates: EntityMap = emptyMap()

    /** Whether the device has a usable network right now — set by the activity (ConnectivityManager). */
    @Volatile var networkAvailable: () -> Boolean = { true }

    /** This remote's `{ "id", "name" }` (RemoteIdentity), added to every webhook push and HA event. */
    @Volatile var remoteIdentity: () -> JsonObject? = { null }

    /** Outstanding request/response commands (e.g. browse_media), keyed by id. */
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<JsonObject>>()

    private val _connection = MutableStateFlow(ConnectionState.DISCONNECTED)
    val connection: StateFlow<ConnectionState> = _connection.asStateFlow()

    /** Templates rendered by Home Assistant (1.5.6, info card). */
    val templates = HaTemplates({ send(it) }, { idCounter.getAndIncrement() }, { _connection.value == ConnectionState.CONNECTED })

    private val _entities = MutableStateFlow<EntityMap>(emptyMap())

    /** Live map of every entity's current state. Cards observe this. */
    val entities: StateFlow<EntityMap> = _entities.asStateFlow()

    // Working store updated on every event; published to _entities at most once
    // per PUBLISH_INTERVAL so a chatty sensor (e.g. mmWave radar at several
    // Hz) can't force the whole UI to repaint faster than the SoC can handle.
    private val entityStore = ConcurrentHashMap<String, EntityState>()

    // Entities that don't come from Home Assistant but from devices this app
    // drives directly (e.g. an Apple TV over its Companion link). They're
    // merged into [entities] alongside the HA ones, so every card, hotkey and
    // picker that understands a media_player entity works with them unchanged
    // — including when no Home Assistant is configured at all.
    private val localEntityStore = ConcurrentHashMap<String, EntityState>()

    /**
     * Optional interceptor for [callService]: return true to consume a call
     * (it is then NOT sent to Home Assistant). Used to route service calls
     * aimed at a locally-driven entity to the device that owns it.
     */
    @Volatile
    var localServiceHandler: ((ServiceCall) -> Boolean)? = null

    /**
     * Optional interceptor for [browseMedia]: for an entity this handler owns, return the same
     * `result` shape Home Assistant's own `media_player/browse_media` reply carries (a `title` and
     * a `children` array of `media_content_id`/`media_content_type`/`can_expand`/`can_play`
     * items) — or null to let the ordinary HA round-trip happen instead for an entity it doesn't
     * recognize. Used so a locally-driven entity (e.g. a directly-paired Apple TV's installed
     * apps) can be browsed through [com.custom.astrion.cards.impl.MediaBrowser] exactly like a
     * real Home Assistant media_player, with no Home Assistant involved at all.
     */
    @Volatile
    var localBrowseMediaHandler: ((entityId: String, contentId: String?, contentType: String?) -> JsonObject?)? = null

    /**
     * A websocket request answered on the remote (1.6.2): Spotify's `media_player/search_media`,
     * with no Home Assistant involved. Returns the whole reply (`{"success": true, "result": …}`),
     * or null when the request isn't its own. Run off the main thread.
     */
    @Volatile
    var localRequestHandler: ((type: String, fields: JsonObject) -> JsonObject?)? = null

    /**
     * Optional interceptor for [getForecast]: the forecast of a locally-published weather entity
     * (the built-in weather, see [com.custom.astrion.weather.LocalWeather]), or null to ask Home
     * Assistant as usual.
     */
    @Volatile
    var localForecastHandler: ((entityId: String) -> JsonArray?)? = null

    /**
     * Optional extra for every entity as it's published (1.6.0: TMDB's synopsis, year, rating and
     * poster on a media player, see [com.custom.astrion.tmdb.TmdbRegistry]): returns the entity
     * as is when it has nothing to add. Called often: it must answer from what it already knows.
     */
    @Volatile
    var entityEnricher: ((EntityState) -> EntityState)? = null

    /** Publishes [entities] again: [entityEnricher] has something new. */
    fun republish() {
        _entities.value = mergedEntities()
    }

    /** Adds or replaces a locally-driven entity and republishes [entities]. */
    fun setLocalEntity(state: EntityState) {
        localEntityStore[state.entityId] = state
        _entities.value = mergedEntities()
    }

    /**
     * Several locally-driven entities at once, and [remove] gone, republished once (1.6.0: the TV
     * guide's channels every minute, rather than one republish per channel).
     */
    fun setLocalEntities(states: Collection<EntityState>, remove: Collection<String> = emptyList()) {
        if (states.isEmpty() && remove.isEmpty()) return
        states.forEach { localEntityStore[it.entityId] = it }
        remove.forEach { localEntityStore.remove(it) }
        _entities.value = mergedEntities()
    }

    /** Removes a locally-driven entity and republishes [entities]. */
    fun removeLocalEntity(entityId: String) {
        if (localEntityStore.remove(entityId) != null) _entities.value = mergedEntities()
    }

    private fun mergedEntities(): EntityMap {
        val merged = if (localEntityStore.isEmpty()) HashMap(entityStore) else HashMap(entityStore).apply { putAll(localEntityStore) }
        val enrich = entityEnricher ?: return merged
        for (entry in merged.entries) entry.setValue(enrich(entry.value))
        return merged
    }

    @Volatile private var entitiesDirty = false

    // ---- public API ---------------------------------------------------------

    fun connect() {
        if (baseUrl.isBlank()) {
            Log.w(TAG, "connect() called with no base URL — not configured yet")
            _connection.value = ConnectionState.DISCONNECTED
            return
        }
        _connection.value = ConnectionState.CONNECTING
        val wsUrl = toWebSocketUrl(baseUrl)
        Log.i(TAG, "Connecting to $wsUrl")
        val req = Request.Builder().url(wsUrl).build()
        socket = http.newWebSocket(req, listener)
    }

    /**
     * Screen off → [quiet] = true: stop receiving every state change; only [keep] stays live (via a
     * state trigger). Screen on → false: re-read the states (catching up on whatever changed) and
     * subscribe again. Safe to call repeatedly and while disconnected — the mode is
     * applied on the next connection too.
     */
    fun setQuiet(quiet: Boolean, keep: Set<String> = emptySet()) {
        if (this.quiet == quiet && quietEntities == keep) return
        this.quiet = quiet
        quietEntities = keep
        if (_connection.value != ConnectionState.CONNECTED) return
        Log.i(TAG, if (quiet) "Quiet: keeping ${keep.size} entities live" else "Awake: resubscribing")
        if (quiet) {
            dropStateSubscription()
            subscribeQuietEntities()
        } else {
            unsubscribe(triggerSubscriptionId)
            triggerSubscriptionId = null
            subscribeStates()
        }
    }

    /**
     * Receive only [entityIds] (1.5.2): the entities the dashboard uses (see
     * [com.custom.astrion.config.DashboardEntities]), instead of every state change in Home
     * Assistant — on a big house most of what arrives is for entities no card shows, and each one
     * repaints the page. Null (or empty) = every entity, as before. A new list re-subscribes at
     * once; otherwise it's applied on the next connection or wake-up.
     */
    fun setEntityFilter(entityIds: Set<String>?) {
        // An empty entity_ids means every entity to Home Assistant.
        val ids = entityIds?.takeIf { it.isNotEmpty() }
        if (entityFilter == ids) return
        entityFilter = ids
        otherStates = emptyMap()
        if (_connection.value != ConnectionState.CONNECTED || quiet) return
        Log.i(TAG, "Entity filter: ${ids?.size?.let { "$it entities" } ?: "every entity"}")
        dropStateSubscription()
        subscribeStates()
    }

    /** Wi-Fi came back: reconnect now instead of waiting for a retry that never comes while offline. */
    fun onNetworkAvailable() {
        if (_connection.value == ConnectionState.ERROR) {
            Log.i(TAG, "Network available — reconnecting now")
            connect()
        }
    }

    /** The "Disconnected" banner was tapped: try again right away. */
    fun reconnectNow() {
        // Only from a dead connection (its socket already failed or was closed): a live or
        // in-progress one is left alone, so a tap can never open a second socket.
        val state = _connection.value
        if (state == ConnectionState.ERROR || state == ConnectionState.DISCONNECTED || state == ConnectionState.AUTH_FAILED) {
            connect()
        }
    }

    fun disconnect() {
        socket?.close(1000, "client closing")
        socket = null
        _connection.value = ConnectionState.DISCONNECTED
    }

    /** Fire an HA service call, e.g. light.toggle on light.kitchen. */
    fun callService(call: ServiceCall) {
        if (localServiceHandler?.invoke(call) == true) return
        val target =
            buildJsonObject {
                call.entityId?.let { put("entity_id", it) }
            }
        val msg =
            buildJsonObject {
                put("id", idCounter.getAndIncrement())
                put("type", "call_service")
                put("domain", call.domain)
                put("service", call.service)
                if (call.data.isNotEmpty()) {
                    put("service_data", JsonObject(call.data))
                }
                put("target", target)
            }
        Log.d(TAG, "callService: ${call.domain}.${call.service} entity=${call.entityId} data=${call.data}")
        send(msg)
    }

    /**
     * [call], waiting for Home Assistant's answer (1.6.4): null when done (or handled on the
     * remote, or no answer in time), else Home Assistant's error message, to show.
     */
    suspend fun callServiceChecked(call: ServiceCall): String? {
        if (localServiceHandler?.invoke(call) == true) return null
        val fields =
            buildJsonObject {
                put("domain", call.domain)
                put("service", call.service)
                if (call.data.isNotEmpty()) put("service_data", JsonObject(call.data))
                put("target", buildJsonObject { call.entityId?.let { put("entity_id", it) } })
            }
        Log.d(TAG, "callService (checked): ${call.domain}.${call.service} entity=${call.entityId} data=${call.data}")
        val reply = request("call_service", fields) ?: return null
        if ((reply["success"] as? JsonPrimitive)?.booleanOrNull != false) return null
        val error = reply["error"] as? JsonObject
        return (error?.get("message") as? JsonPrimitive)?.contentOrNull ?: (error?.get("code") as? JsonPrimitive)?.contentOrNull ?: "error"
    }

    /**
     * Fires [eventType] on Home Assistant's event bus with [data] plus this remote's identity
     * (`remote_id`, `remote_name`). Home Assistant only accepts `fire_event` from an
     * **administrator**'s token; with another user's token it's refused (logged).
     */
    fun fireEvent(eventType: String, data: JsonObject) {
        val identity = runCatching { remoteIdentity() }.getOrNull()
        val eventData =
            buildJsonObject {
                identity?.get("id")?.let { put("remote_id", it) }
                identity?.get("name")?.let { put("remote_name", it) }
                data.forEach { (k, v) -> put(k, v) }
            }
        val id = idCounter.getAndIncrement()
        val msg =
            buildJsonObject {
                put("id", id)
                put("type", "fire_event")
                put("event_type", eventType)
                put("event_data", eventData)
            }
        Log.d(TAG, "fireEvent($eventType) $eventData")
        val waiter = CompletableDeferred<JsonObject>()
        pending[id] = waiter
        send(msg)
        scope.launch {
            val reply = withTimeoutOrNull(RESPONSE_TIMEOUT) { waiter.await() }
            pending.remove(id)
            if (reply?.get("success")?.jsonPrimitive?.content == "false") {
                Log.w(TAG, "fireEvent($eventType) refused: ${reply["error"]} — the token must belong to an HA administrator")
            }
        }
    }

    /** Convenience helper mirroring the common toggle pattern. */
    fun toggle(entityId: String) {
        val domain = entityId.substringBefore('.')
        callService(ServiceCall(domain = domain, service = "toggle", entityId = entityId))
    }

    /**
     * Fetch an image (e.g. a media_player `entity_picture`) as an ImageBitmap.
     * `path` may be absolute or an HA-relative path like /api/media_player_proxy/…;
     * the bearer token is attached so proxied/authenticated art loads too —
     * but only when `path` actually targets this HA instance (relative, or
     * an absolute URL on `baseUrl` itself). A genuinely external URL (e.g.
     * a media_player's raw `entity_picture` pointing straight at a
     * third-party CDN — see MediaPlayerCard's own comment on
     * `entity_picture_local`) never gets the HA token attached: some
     * external hosts reject requests carrying an unexpected Authorization
     * header, and there's no reason to hand an HA credential to a
     * third-party server that never asked for it either way.
     *
     * Decoded no larger than needed (1.5.2): its longer edge brought down towards [targetPx] —
     * by default the screen's longer edge — so a 1080p camera snapshot or a 3000 px cover isn't
     * decoded at full size. [cache] keeps it (now-playing art): only for a path whose picture
     * never changes, never a camera's.
     */
    suspend fun fetchBitmap(path: String, targetPx: Int = screenLongEdgePx(), cache: Boolean = false): ImageBitmap? =
        withContext(Dispatchers.IO) {
            if (cache) artCache.get(path)?.let { return@withContext it }
            try {
                val url = if (path.startsWith("http")) path else baseUrl.trimEnd('/') + path
                val isHaTarget = !path.startsWith("http") || path.startsWith(baseUrl.trimEnd('/'))
                val reqBuilder = Request.Builder().url(url)
                if (isHaTarget) reqBuilder.header("Authorization", "Bearer $token")
                val req = reqBuilder.build()
                imageHttp.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@withContext null
                    val bytes = resp.body?.bytes() ?: return@withContext null
                    decodeByteArraySampled(bytes, targetPx)?.also { if (cache) artCache.put(path, it) }
                }
            } catch (e: Exception) {
                Log.w(TAG, "fetchBitmap failed for $path", e)
                null
            }
        }

    /**
     * A Home Assistant player's picture asked again a little later (see [MediaArt]): [show] gets
     * each answer. Returns at once for any other picture; cancelled with its caller.
     */
    suspend fun settleArt(path: String?, targetPx: Int = screenLongEdgePx(), cache: Boolean = false, show: (ImageBitmap) -> Unit) {
        if (path == null || !MediaArt.settles(path)) return
        for (ms in MediaArt.AGAIN_MS) {
            delay(ms)
            if (cache) artCache.remove(path)
            fetchBitmap(path, targetPx, cache)?.let(show)
        }
    }

    private fun screenLongEdgePx(): Int = Resources.getSystem().displayMetrics.let { maxOf(it.widthPixels, it.heightPixels) }

    /**
     * Fetch a URL/HA-relative path as raw bytes, with the bearer token attached.
     * Same auth/one-shot semantics as [fetchBitmap] but returns the undecoded
     * body — used to proxy a single camera frame through the config server so
     * the editor preview can show a real still without the HA token. Same
     * external-vs-HA-target token guard as [fetchBitmap] — see its doc.
     */
    suspend fun fetchBytes(path: String): ByteArray? = withContext(Dispatchers.IO) {
        try {
            val url = if (path.startsWith("http")) path else baseUrl.trimEnd('/') + path
            val isHaTarget = !path.startsWith("http") || path.startsWith(baseUrl.trimEnd('/'))
            val reqBuilder = Request.Builder().url(url)
            if (isHaTarget) reqBuilder.header("Authorization", "Bearer $token")
            val req = reqBuilder.build()
            imageHttp.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                resp.body?.bytes()
            }
        } catch (e: Exception) {
            Log.w(TAG, "fetchBytes failed for $path", e)
            null
        }
    }

    /**
     * Open an authenticated streaming GET (e.g. HA's MJPEG
     * `/api/camera_proxy_stream/<entity>?token=…`). Returns the raw OkHttp
     * [Response]; the caller OWNS it and MUST close it (use `resp.use { … }`)
     * to release the connection. Uses the no-timeout [streamHttp] client so the
     * never-ending multipart body isn't cut off. Blocking network call — invoke
     * off the main thread. Returns null if the request can't even be dispatched.
     */
    fun openStream(path: String): Response? {
        if (baseUrl.isBlank()) return null
        return try {
            val url = if (path.startsWith("http")) path else baseUrl.trimEnd('/') + path
            val req =
                Request
                    .Builder()
                    .url(url)
                    .header("Authorization", "Bearer $token")
                    .build()
            streamHttp.newCall(req).execute()
        } catch (e: Exception) {
            Log.w(TAG, "openStream failed for $path", e)
            null
        }
    }

    /**
     * Fire-and-forget POST to a Home Assistant webhook (`<baseUrl>/api/webhook/<webhookId>`)
     * — for pushing state (current page, active Activity per room) to a companion HA
     * integration the instant it changes, instead of that integration having to poll
     * ConfigServer on a timer. Webhooks need no `Authorization` header (the id itself
     * is the secret, same as any other HA webhook trigger). Silently no-ops on a blank
     * id/baseUrl or any network failure — this is a nice-to-have push, never something
     * worth surfacing an error for or retrying; the polling endpoints keep working
     * regardless of whether this succeeds.
     */
    fun pushWebhook(webhookId: String, payload: JsonObject) {
        if (webhookId.isBlank() || baseUrl.isBlank()) {
            // Previously silent — made it explicit because a blank webhookId/baseUrl at
            // this exact call site is indistinguishable, from the outside, from the
            // request having actually been sent and simply lost somewhere, which made
            // this near-impossible to diagnose from logcat alone.
            Log.d(TAG, "pushWebhook skipped: webhookId blank=${webhookId.isBlank()}, baseUrl blank=${baseUrl.isBlank()}")
            return
        }
        // Which remote sent it — for homes with several (see RemoteIdentity).
        val identity = runCatching { remoteIdentity() }.getOrNull()
        val withRemote =
            if (identity == null || payload.containsKey("remote")) {
                payload
            } else {
                JsonObject(payload + ("remote" to identity))
            }
        scope.launch {
            try {
                val body = withRemote.toString().toRequestBody("application/json".toMediaType())
                val req = Request.Builder().url("${baseUrl.trimEnd('/')}/api/webhook/$webhookId").post(body).build()
                imageHttp.newCall(req).execute().use { resp ->
                    Log.d(TAG, "pushWebhook($webhookId) -> HTTP ${resp.code}")
                }
            } catch (e: Exception) {
                Log.w(TAG, "pushWebhook($webhookId) failed", e)
            }
        }
    }

    /**
     * Browse a media_player's library via the standard `media_player/browse_media`
     * command. Returns the `result` object (title + children), or null on timeout.
     * Pass a null contentId/type to browse the root.
     */
    suspend fun browseMedia(entityId: String, contentId: String? = null, contentType: String? = null): JsonObject? {
        // Off the main thread: a local handler may ask the network (Spotify, 1.6.2).
        localBrowseMediaHandler?.let { h -> withContext(Dispatchers.IO) { h(entityId, contentId, contentType) } }?.let { return it }
        val id = idCounter.getAndIncrement()
        val deferred = CompletableDeferred<JsonObject>()
        pending[id] = deferred
        val msg =
            buildJsonObject {
                put("id", id)
                put("type", "media_player/browse_media")
                put("entity_id", entityId)
                contentId?.let { put("media_content_id", it) }
                contentType?.let { put("media_content_type", it) }
            }
        send(msg)
        val reply = withTimeoutOrNull(MEDIA_BROWSE_TIMEOUT) { deferred.await() }
        pending.remove(id)
        return reply?.get("result")?.jsonObject
    }

    /**
     * Fetch a weather forecast via `weather.get_forecasts` (modern HA no longer
     * exposes `forecast` as an attribute). Returns the forecast array
     * (each item: datetime, condition, temperature, templow), or null.
     */
    suspend fun getForecast(entityId: String, forecastType: String = "daily"): JsonArray? {
        localForecastHandler?.invoke(entityId)?.let { return it }
        val id = idCounter.getAndIncrement()
        val deferred = CompletableDeferred<JsonObject>()
        pending[id] = deferred
        val msg =
            buildJsonObject {
                put("id", id)
                put("type", "call_service")
                put("domain", "weather")
                put("service", "get_forecasts")
                put("service_data", buildJsonObject { put("type", forecastType) })
                put("target", buildJsonObject { put("entity_id", entityId) })
                put("return_response", true)
            }
        send(msg)
        val reply = withTimeoutOrNull(RESPONSE_TIMEOUT) { deferred.await() }
        pending.remove(id)
        val response =
            reply
                ?.get("result")
                ?.jsonObject
                ?.get("response")
                ?.jsonObject ?: return null
        return response[entityId]?.jsonObject?.get("forecast")?.jsonArray
    }

    /**
     * One websocket command: [type] plus [fields]. HA's whole reply (`success`, then `result` or
     * `error`), or null when it didn't answer within [timeout] (1.3.9: the media search).
     */
    suspend fun request(type: String, fields: JsonObject = JsonObject(emptyMap()), timeout: Duration = RESPONSE_TIMEOUT): JsonObject? {
        localRequestHandler?.let { h -> withContext(Dispatchers.IO) { h(type, fields) } }?.let { return it }
        val id = idCounter.getAndIncrement()
        val deferred = CompletableDeferred<JsonObject>()
        pending[id] = deferred
        send(JsonObject(fields + mapOf("id" to JsonPrimitive(id), "type" to JsonPrimitive(type))))
        val reply = withTimeoutOrNull(timeout) { deferred.await() }
        pending.remove(id)
        return reply
    }

    /** Play a specific media item on a player. */
    /**
     * [enqueue] mirrors `media_player.play_media`'s own optional field
     * ("add", "next", "play", "replace" — see Home Assistant's docs); left
     * null (the default) for the existing immediate-replace behavior every
     * other call site already relies on. Only the Media Browser's long-press
     * "Add to queue" action passes `"add"` today.
     */
    fun playMedia(entityId: String, contentId: String, contentType: String, enqueue: String? = null) {
        val data =
            buildMap<String, JsonElement> {
                put("media_content_id", JsonPrimitive(contentId))
                put("media_content_type", JsonPrimitive(contentType))
                if (enqueue != null) put("enqueue", JsonPrimitive(enqueue))
            }
        callService(ServiceCall("media_player", "play_media", entityId, data))
    }

    // ---- internals ----------------------------------------------------------

    private val listener =
        object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.i(TAG, "Socket open, waiting for auth_required")
                _connection.value = ConnectionState.AUTHENTICATING
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val obj = json.parseToJsonElement(text).jsonObject
                    when (obj["type"]?.jsonPrimitive?.content) {
                        "auth_required" -> sendAuth()
                        "auth_ok" -> onAuthOk()
                        "auth_invalid" -> _connection.value = ConnectionState.AUTH_FAILED
                        "result" -> {
                            // Route replies to an awaiting command if one matches this
                            // id; otherwise treat it as the get_states seed.
                            val id = obj["id"]?.jsonPrimitive?.intOrNull
                            val waiter = id?.let { pending.remove(it) }
                            when {
                                waiter != null -> waiter.complete(obj)
                                templates.onMessage(id, obj) -> Unit
                                id != null && id == entitiesSubscriptionId -> onEntitiesSubscribed(obj)
                                else -> onResult(obj)
                            }
                        }
                        "event" -> {
                            val id = obj["id"]?.jsonPrimitive?.intOrNull
                            when {
                                id != null && id == entitiesSubscriptionId -> onEntitiesEvent(obj)
                                templates.onMessage(id, obj) -> Unit
                                else -> onEvent(obj)
                            }
                        }
                        "pong" -> { /* heartbeat ok */ }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "onMessage parse error", e)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (response?.code == HTTP_FORBIDDEN) {
                    val delay = FORBIDDEN_DELAYS[forbidden.coerceAtMost(FORBIDDEN_DELAYS.size - 1)]
                    forbidden++
                    Log.w(
                        TAG,
                        "Home Assistant refuses the connection (403): this remote's address may be banned " +
                            "(Home Assistant's ip_bans.yaml) — retrying in $delay"
                    )
                    _connection.value = ConnectionState.ERROR
                    scheduleReconnect(delay)
                    return
                }
                Log.e(TAG, "Socket failure", t)
                _connection.value = ConnectionState.ERROR
                scheduleReconnect()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.w(TAG, "Socket closed $code $reason")
                if (_connection.value != ConnectionState.DISCONNECTED) scheduleReconnect()
            }
        }

    private fun sendAuth() {
        val msg =
            buildJsonObject {
                put("type", "auth")
                put("access_token", token)
            }
        // NOTE: auth message must NOT include an id (HA rejects it otherwise).
        socket?.send(msg.toString())
    }

    private fun onAuthOk() {
        Log.i(TAG, "Authenticated")
        forbidden = 0
        _connection.value = ConnectionState.CONNECTED
        stateSubscriptionId = null
        entitiesSubscriptionId = null
        triggerSubscriptionId = null
        // Always seed the states (the screen may come on any moment); then subscribe to them, or
        // — still quiet — only to the few entities kept live. Filtered, the seed is the
        // subscription's first event, and the subscription is dropped again after it while quiet.
        if (quiet && activeFilter() == null) requestStates() else subscribeStates()
        if (quiet) subscribeQuietEntities()
        templates.resubscribe()
    }

    private fun activeFilter(): Set<String>? = if (entityFilterRefused) null else entityFilter

    /** The dashboard's entities when filtered, else every state and every change. */
    private fun subscribeStates() {
        val ids = activeFilter()
        if (ids == null) {
            requestStates()
            subscribeStateChanges()
            return
        }
        val id = idCounter.getAndIncrement()
        entitiesSubscriptionId = id
        entitiesSeedPending = true
        val msg =
            buildJsonObject {
                put("id", id)
                put("type", "subscribe_entities")
                put("entity_ids", JsonArray(ids.map { JsonPrimitive(it) }))
            }
        send(msg)
    }

    private fun dropStateSubscription() {
        unsubscribe(stateSubscriptionId)
        stateSubscriptionId = null
        unsubscribe(entitiesSubscriptionId)
        entitiesSubscriptionId = null
    }

    /**
     * Coalesce entity updates: the first change after a quiet spell schedules one publish
     * [PUBLISH_INTERVAL] later, and every change until then rides along with it — so a chatty
     * sensor can't force the UI to repaint faster than the SoC can handle, and nothing runs at
     * all while Home Assistant is quiet (no polling loop).
     */
    private fun markDirty() {
        entitiesDirty = true
        if (publishJob?.isActive == true) return
        publishJob =
            scope.launch {
                delay(PUBLISH_INTERVAL)
                if (entitiesDirty) {
                    entitiesDirty = false
                    _entities.value = mergedEntities()
                }
            }
    }

    private fun requestStates() {
        val msg =
            buildJsonObject {
                put("id", idCounter.getAndIncrement())
                put("type", "get_states")
            }
        send(msg)
    }

    private fun subscribeStateChanges() {
        val id = idCounter.getAndIncrement()
        stateSubscriptionId = id
        val msg =
            buildJsonObject {
                put("id", id)
                put("type", "subscribe_events")
                put("event_type", "state_changed")
            }
        send(msg)
    }

    /** Quiet mode: a state trigger on just [quietEntities] (nothing at all when the list is empty). */
    private fun subscribeQuietEntities() {
        val keep = quietEntities
        if (keep.isEmpty()) return
        val id = idCounter.getAndIncrement()
        triggerSubscriptionId = id
        val msg =
            buildJsonObject {
                put("id", id)
                put("type", "subscribe_trigger")
                put(
                    "trigger",
                    buildJsonObject {
                        put("platform", "state")
                        put("entity_id", JsonArray(keep.map { JsonPrimitive(it) }))
                    }
                )
            }
        send(msg)
    }

    private fun unsubscribe(subscriptionId: Int?) {
        if (subscriptionId == null) return
        val msg =
            buildJsonObject {
                put("id", idCounter.getAndIncrement())
                put("type", "unsubscribe_events")
                put("subscription", subscriptionId)
            }
        send(msg)
    }

    /** Result of get_states arrives as an array in the `result` field. */
    private fun onResult(obj: JsonObject) {
        // Service-call results have `result: null` or `result: {}` (not an
        // array) — nothing to seed from, just check success and return.
        val resultEl = obj["result"] ?: return
        if (resultEl !is JsonArray) {
            val success = obj["success"]?.jsonPrimitive?.content
            if (success == "false") {
                Log.w(TAG, "Service call failed: ${obj["error"]}")
            }
            return
        }
        seedStates(resultEl)
    }

    /**
     * A full `get_states` answer replaces every entity: one Home Assistant no longer has (renamed or
     * deleted) is dropped (1.4.0 — it used to linger, so a renamed entity showed under both names).
     */
    private fun seedStates(result: JsonArray) {
        val seen = HashSet<String>()
        for (e in result.filterIsInstance<JsonObject>()) {
            val state = fullState(e) ?: continue
            seen += state.entityId
            entityStore[state.entityId] = state
        }
        entityStore.keys.retainAll(seen)
        // Seed is important — publish immediately so the first frame has data.
        _entities.value = mergedEntities()
    }

    /** A state as get_states and state_changed send it. */
    private fun fullState(e: JsonObject): EntityState? {
        val entityId = e["entity_id"]?.jsonPrimitive?.content ?: return null
        return EntityState(
            entityId = entityId,
            state = e["state"]?.jsonPrimitive?.content ?: "unknown",
            attributes = e["attributes"]?.jsonObject ?: JsonObject(emptyMap()),
            lastChanged = e["last_changed"]?.jsonPrimitive?.content,
            lastUpdated = e["last_updated"]?.jsonPrimitive?.content
        )
    }

    /** subscribe_entities refused (a Home Assistant too old for it): every entity, the old way, from then on. */
    private fun onEntitiesSubscribed(obj: JsonObject) {
        if (obj["success"]?.jsonPrimitive?.content != "false") return
        Log.w(TAG, "subscribe_entities refused: ${obj["error"]} — receiving every entity instead")
        entityFilterRefused = true
        entitiesSubscriptionId = null
        if (!quiet) subscribeStates() else requestStates()
    }

    /**
     * A subscribe_entities event: `a` = added entities (full, compressed states: the first event
     * holds every filtered entity), `c` = changes (`+` what changed, `-` the attributes removed),
     * `r` = removed entity ids.
     */
    private fun onEntitiesEvent(obj: JsonObject) {
        val event = obj["event"] as? JsonObject ?: return
        val seed = entitiesSeedPending
        entitiesSeedPending = false
        val added = event["a"] as? JsonObject
        if (seed) entityStore.keys.retainAll(added?.keys.orEmpty())
        added?.forEach { (entityId, s) -> (s as? JsonObject)?.let { entityStore[entityId] = compressedState(entityId, it) } }
        (event["c"] as? JsonObject)?.forEach { (entityId, d) ->
            val old = entityStore[entityId] ?: return@forEach
            (d as? JsonObject)?.let { entityStore[entityId] = applyDiff(old, it) }
        }
        (event["r"] as? JsonArray)?.forEach { id -> (id as? JsonPrimitive)?.contentOrNull?.let { entityStore.remove(it) } }
        if (!seed) {
            markDirty()
            return
        }
        // Seed is important — publish immediately so the first frame has data.
        _entities.value = mergedEntities()
        // Quiet (screen off): the seed was all we wanted; the trigger keeps the few live ones.
        if (quiet) {
            unsubscribe(entitiesSubscriptionId)
            entitiesSubscriptionId = null
        }
    }

    // Compressed states: s = state, a = attributes, lc / lu = last changed / updated (Unix seconds;
    // lu only when it differs from lc).
    private fun compressedState(entityId: String, c: JsonObject): EntityState {
        val lastChanged = c.time("lc")
        return EntityState(
            entityId = entityId,
            state = (c["s"] as? JsonPrimitive)?.contentOrNull ?: "unknown",
            attributes = c["a"] as? JsonObject ?: JsonObject(emptyMap()),
            lastChanged = lastChanged,
            lastUpdated = c.time("lu") ?: lastChanged
        )
    }

    private fun applyDiff(old: EntityState, diff: JsonObject): EntityState {
        val plus = diff["+"] as? JsonObject
        val addedAttributes = plus?.get("a") as? JsonObject
        val removedAttributes = (diff["-"] as? JsonObject)?.get("a") as? JsonArray
        val attributes =
            if (addedAttributes == null && removedAttributes == null) {
                old.attributes
            } else {
                JsonObject(
                    LinkedHashMap(old.attributes).apply {
                        addedAttributes?.let { putAll(it) }
                        removedAttributes?.forEach { key -> (key as? JsonPrimitive)?.contentOrNull?.let { remove(it) } }
                    }
                )
            }
        // A new last_changed is a new last_updated too.
        val lastChanged = plus?.time("lc")
        return old.copy(
            state = (plus?.get("s") as? JsonPrimitive)?.contentOrNull ?: old.state,
            attributes = attributes,
            lastChanged = lastChanged ?: old.lastChanged,
            lastUpdated = lastChanged ?: plus?.time("lu") ?: old.lastUpdated
        )
    }

    private fun JsonObject.time(key: String): String? =
        (get(key) as? JsonPrimitive)?.doubleOrNull?.let { HaTime.isoInstant((it * 1000).toLong()) }

    /**
     * Re-reads every state from Home Assistant now (1.4.0), even while quiet (screen off, when only
     * a few entities stay live): the builder asks for it on opening, so entities renamed or added
     * in Home Assistant since show up. Filtered ([setEntityFilter]), the dashboard's entities stay
     * as they are and the others are only kept for [allEntities]. False when Home Assistant didn't
     * answer.
     */
    suspend fun refreshStates(): Boolean {
        if (_connection.value != ConnectionState.CONNECTED) return false
        val reply = request("get_states") ?: return false
        val result = reply["result"] as? JsonArray ?: return false
        if (activeFilter() == null) {
            seedStates(result)
        } else {
            otherStates = result.filterIsInstance<JsonObject>().mapNotNull { fullState(it) }.associateBy { it.entityId }
        }
        return true
    }

    /** [entities], plus — while filtered — every other entity as of the last [refreshStates]: what the builder's pickers list. */
    fun allEntities(): EntityMap {
        val others = otherStates
        return if (others.isEmpty()) entities.value else HashMap(others).apply { putAll(entities.value) }
    }

    /** state_changed events carry event.data.new_state; quiet-mode trigger events carry
     * event.variables.trigger.to_state — same shape. */
    private fun onEvent(obj: JsonObject) {
        // `as?` rather than `.jsonObject`: a removed entity sends new_state / to_state = null.
        val event = obj["event"] as? JsonObject ?: return
        val data = event["data"] as? JsonObject
        if (data != null && data["new_state"] is JsonNull) {
            // Removed from Home Assistant (deleted, or renamed: the new id comes as its own event).
            (data["entity_id"] as? JsonPrimitive)?.contentOrNull?.let { if (entityStore.remove(it) != null) markDirty() }
            return
        }
        val newState =
            (event["data"] as? JsonObject)?.get("new_state") as? JsonObject
                ?: ((event["variables"] as? JsonObject)?.get("trigger") as? JsonObject)?.get("to_state") as? JsonObject
                ?: return
        val state = fullState(newState) ?: return
        entityStore[state.entityId] = state
        markDirty()
    }

    private fun send(msg: JsonObject) {
        socket?.send(msg.toString())
    }

    /**
     * Retries every [RECONNECT_DELAY] while the network is up. With no network at all there's no
     * point (each attempt wakes the radio for nothing): the client stays in
     * [ConnectionState.ERROR] and [onNetworkAvailable] reconnects the moment Wi-Fi returns.
     */
    private fun scheduleReconnect(after: Duration = RECONNECT_DELAY) {
        scope.launch {
            delay(after)
            if (_connection.value != ConnectionState.ERROR) return@launch
            if (runCatching { networkAvailable() }.getOrDefault(true)) {
                connect()
            } else {
                Log.i(TAG, "No network — waiting for it to come back before reconnecting")
            }
        }
    }

    /** 403 answers in a row (see [FORBIDDEN_DELAYS]); back to 0 once logged in. */
    @Volatile private var forbidden = 0

    private fun toWebSocketUrl(base: String): String {
        val trimmed = base.trimEnd('/')
        val ws =
            when {
                trimmed.startsWith("https://") -> "wss://" + trimmed.removePrefix("https://")
                trimmed.startsWith("http://") -> "ws://" + trimmed.removePrefix("http://")
                else -> "ws://$trimmed"
            }
        return "$ws/api/websocket"
    }
}
