package com.custom.astrion.cast

import android.content.Context
import android.util.Log
import com.custom.astrion.config.CastConfig
import com.custom.astrion.config.RemoteSettings
import com.custom.astrion.ha.EntityState
import com.custom.astrion.ha.HaClient
import com.custom.astrion.ha.HaTime
import com.custom.astrion.ha.ServiceCall
import com.custom.astrion.radio.RadioBrowser
import com.custom.astrion.radio.RadioStation
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The words Browse shows, and the country whose radios it lists (the remote's). */
data class CastRadioTexts(val popular: String = "Popular radios", val country: String = "US")

/**
 * Google Cast devices added on the web page (1.6.5), driven directly on the network, no Home
 * Assistant: each one published as a `media_player` into [HaClient]'s local-entity overlay (the
 * app running, what it plays with its picture and progress, the volume), and the service calls
 * aimed at it answered here (play/pause, seek, volume, quit the app, play an address).
 *
 * Each device keeps one connection open while the screen is on; the device tells every change
 * itself (no polling). A device that doesn't answer shows "unavailable" and is tried again, more
 * slowly each time (up to a minute). Screen off a while: disconnected, back at once on wake.
 */
class CastRegistry(
    configs: List<CastConfig>,
    private val radioTexts: CastRadioTexts = CastRadioTexts(),
    /** Looks a device up on the network by its Cast id, when its address stopped answering (DHCP). */
    private val find: (id: String) -> FoundCast? = { null },
    /** A device's new address, to save. */
    private val onHost: (id: String, host: String, port: Int) -> Unit = { _, _, _ -> },
    private val log: (String) -> Unit = { Log.d(TAG, it) }
) {
    private val configs = configs.filter { it.id.isNotBlank() && it.host.isNotBlank() }

    private inner class Device(@Volatile var spec: CastSpec) {
        val executor: ScheduledExecutorService =
            Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "Cast-${spec.name}").apply { isDaemon = true } }

        @Volatile var client: CastClient? = null

        @Volatile var reachable = true

        @Volatile var receiver: CastReceiver? = null

        @Volatile var media: CastMedia? = null

        /** The app channel this connection opened (its transportId). */
        @Volatile var transport: String? = null

        /** The radio last sent here (1.6.5): its name and logo when the device leaves them out. */
        @Volatile var station: RadioStation? = null

        @Volatile var backoff = MIN_BACKOFF_MS

        @Volatile var failures = 0

        @Volatile var task: ScheduledFuture<*>? = null

        val requestId = AtomicInteger(1)

        fun nextId() = requestId.getAndIncrement()
    }

    private val devices = LinkedHashMap<String, Device>() // by entity id
    private var client: HaClient? = null
    private var previousHandler: ((ServiceCall) -> Boolean)? = null
    private var previousBrowse: ((String, String?, String?) -> JsonObject?)? = null
    private var previousRequest: ((String, JsonObject) -> JsonObject?)? = null

    /** The radios last listed (Browse, Search), by stream: their name and logo go with them when played. */
    private val radios = java.util.concurrent.ConcurrentHashMap<String, RadioStation>()

    @Volatile private var quiet = false

    @Volatile private var stopped = false

    fun start(haClient: HaClient) {
        current = this
        if (configs.isEmpty()) return
        client = haClient
        previousHandler = haClient.localServiceHandler
        haClient.localServiceHandler = { call -> handle(call) || previousHandler?.invoke(call) == true }
        previousBrowse = haClient.localBrowseMediaHandler
        haClient.localBrowseMediaHandler = { entityId, contentId, contentType ->
            browse(entityId, contentId) ?: previousBrowse?.invoke(entityId, contentId, contentType)
        }
        previousRequest = haClient.localRequestHandler
        haClient.localRequestHandler = { type, fields -> request(type, fields) ?: previousRequest?.invoke(type, fields) }
        for (cfg in configs) {
            val device = Device(CastSpec(cfg.entityId, cfg.name, cfg.id, cfg.host, cfg.port))
            devices[cfg.entityId] = device
            publish(device)
            schedule(device, 0L)
        }
    }

    fun setQuiet(quiet: Boolean) {
        if (this.quiet == quiet) return
        this.quiet = quiet
        devices.values.forEach { d ->
            if (quiet) {
                d.task?.cancel(false)
                d.executor.execute { disconnect(d) }
            } else {
                d.backoff = MIN_BACKOFF_MS
                schedule(d, 0L)
            }
        }
    }

    fun stop() {
        stopped = true
        if (current === this) current = null
        devices.values.forEach { d ->
            d.task?.cancel(false)
            runCatching { d.client?.close() }
            d.executor.shutdownNow()
        }
        client?.let { c ->
            if (devices.isNotEmpty()) {
                devices.values.forEach { c.removeLocalEntity(it.spec.entityId) }
                c.localServiceHandler = previousHandler
                c.localBrowseMediaHandler = previousBrowse
                c.localRequestHandler = previousRequest
            }
        }
        devices.clear()
    }

    // ---- the connection ------------------------------------------------------------------

    private fun schedule(d: Device, delayMs: Long) {
        if (stopped || quiet) return
        d.task?.cancel(false)
        d.task = runCatching { d.executor.schedule({ tick(d) }, delayMs, TimeUnit.MILLISECONDS) }.getOrNull()
    }

    /** Connected: a heartbeat, and the link checked; else a connection attempt. */
    private fun tick(d: Device) {
        if (stopped || quiet) return
        val c = d.client
        if (c == null) {
            connect(d)
            return
        }
        if (System.currentTimeMillis() - c.lastHeard > SILENT_MS) {
            log("[${d.spec.name}] silent: reconnecting")
            disconnect(d)
            connect(d)
            return
        }
        runCatching { c.send(CastProtocol.ping()) }
        schedule(d, HEARTBEAT_MS)
    }

    private fun connect(d: Device) {
        val c = CastClient(d.spec.host, d.spec.port, { m -> d.executor.execute { onMessage(d, m) } }) { e ->
            d.executor.execute { lost(d, e) }
        }
        try {
            c.connect(CONNECT_TIMEOUT_MS)
            d.client = c
            d.transport = null
            c.send(CastProtocol.getStatus(d.nextId()))
            if (!d.reachable) log("[${d.spec.name}] back")
            d.reachable = true
            d.backoff = MIN_BACKOFF_MS
            d.failures = 0
            log("[${d.spec.name}] connected to ${d.spec.host}")
            schedule(d, HEARTBEAT_MS)
        } catch (e: Exception) {
            runCatching { c.close() }
            if (d.reachable) log("[${d.spec.name}] can't connect to ${d.spec.host}: ${e.message}")
            if (++d.failures % FIND_AFTER_FAILURES == 0 && moved(d)) {
                schedule(d, 0L)
                return
            }
            d.reachable = false
            d.receiver = null
            d.media = null
            publish(d)
            schedule(d, d.backoff)
            d.backoff = minOf(d.backoff * 2, MAX_BACKOFF_MS)
        }
    }

    /** Its address changed (DHCP)? Found again on the network by its id: followed and saved. */
    private fun moved(d: Device): Boolean {
        val found = runCatching { find(d.spec.id) }.getOrNull() ?: return false
        if (found.host == d.spec.host && found.port == d.spec.port) return false
        log("[${d.spec.name}] moved to ${found.host}:${found.port}")
        d.spec = d.spec.copy(host = found.host, port = found.port)
        runCatching { onHost(d.spec.id, found.host, found.port) }
        return true
    }

    private fun lost(d: Device, e: Throwable?) {
        if (d.client == null || stopped) return
        log("[${d.spec.name}] connection lost${e?.message?.let { ": $it" }.orEmpty()}")
        d.client = null
        d.transport = null
        if (!quiet) schedule(d, MIN_BACKOFF_MS)
    }

    private fun disconnect(d: Device) {
        runCatching { d.client?.close() }
        d.client = null
        d.transport = null
    }

    // ---- what the device says ----------------------------------------------------------------

    private fun onMessage(d: Device, m: CastMessage) {
        when (m.namespace) {
            CastProtocol.NS_RECEIVER -> CastProtocol.receiver(m.payload)?.let { receiverStatus(d, it) }
            CastProtocol.NS_MEDIA -> {
                val media = CastProtocol.media(m.payload)
                if (media != null || CastProtocol.mediaEnded(m.payload)) {
                    d.media = CastProtocol.merge(d.media, media)
                    publish(d)
                }
            }
            CastProtocol.NS_CONNECTION ->
                // The app channel closed (the app quit): nothing plays there any more.
                if (CastProtocol.typeOf(m.payload) == "CLOSE" && m.source == d.transport) {
                    d.transport = null
                    d.media = null
                    publish(d)
                }
        }
    }

    private fun receiverStatus(d: Device, r: CastReceiver) {
        val previous = d.receiver?.app
        d.receiver = r
        val app = r.app?.takeIf { !it.idle && it.media && it.transportId.isNotBlank() }
        if (app == null) {
            d.media = null
        } else if (app.transportId != d.transport) {
            // A new app: its media channel opened, what it plays asked.
            if (previous?.appId != app.appId) log("[${d.spec.name}] ${app.name}")
            if (app.appId != CastProtocol.DEFAULT_MEDIA_APP) d.station = null
            d.media = null
            runCatching {
                d.client?.send(CastProtocol.connect(app.transportId))
                d.client?.send(CastProtocol.mediaStatus(app.transportId, d.nextId()))
                d.transport = app.transportId
            }
        }
        publish(d)
    }

    private fun publish(d: Device) {
        val c = client ?: return
        if (stopped) return
        val station = d.station?.takeIf { d.receiver?.app?.appId == CastProtocol.DEFAULT_MEDIA_APP }
        val media = station?.let { CastProtocol.withStation(d.media, it.name, it.logo) } ?: d.media
        val attrs = CastProtocol.attributes(d.spec, d.receiver, media, HaTime.isoInstant(System.currentTimeMillis()))
        c.setLocalEntity(
            EntityState(
                entityId = d.spec.entityId,
                state = CastProtocol.stateOf(d.reachable, d.receiver, media),
                attributes = JsonObject(attrs.mapValues { toJson(it.value) }),
                lastChanged = null,
                lastUpdated = System.currentTimeMillis().toString()
            )
        )
    }

    // ---- service calls -------------------------------------------------------------------

    private fun handle(call: ServiceCall): Boolean {
        if (call.domain != "media_player") return false
        val d = devices[call.entityId ?: return false] ?: return false
        val command = CastProtocol.service(call.service, call.data)
        if (command == null) {
            log("[${d.spec.name}] nothing to do for media_player.${call.service}")
        } else {
            runCatching { d.executor.execute { perform(d, call.service, command) } }
        }
        // Consumed either way: Home Assistant doesn't know this entity.
        return true
    }

    private fun perform(d: Device, service: String, command: CastCommand) {
        val c =
            d.client ?: run {
                log("[${d.spec.name}] $service: not connected")
                return
            }
        try {
            when (command) {
                is CastCommand.Media -> mediaCommand(d, c, service, command)
                is CastCommand.Volume -> c.send(CastProtocol.setVolume(d.nextId(), level = command.level))
                is CastCommand.Mute -> c.send(CastProtocol.setVolume(d.nextId(), muted = command.muted))
                is CastCommand.VolumeStep ->
                    c.send(CastProtocol.setVolume(d.nextId(), level = CastProtocol.stepped(d.receiver?.volume, command.up)))
                CastCommand.Quit -> d.receiver?.app?.takeIf { !it.idle }?.let { c.send(CastProtocol.quit(it.sessionId, d.nextId())) }
                is CastCommand.PlayUrl -> playUrl(d, c, command)
                CastCommand.Wake ->
                    if (d.receiver?.app == null || d.receiver?.app?.idle == true) {
                        c.send(CastProtocol.launch(CastProtocol.DEFAULT_MEDIA_APP, d.nextId()))
                    }
            }
        } catch (e: Exception) {
            log("[${d.spec.name}] $service failed: ${e.message}")
        }
    }

    private fun mediaCommand(d: Device, c: CastClient, service: String, command: CastCommand.Media) {
        val transport = d.transport
        val session = d.media?.mediaSessionId
        if (transport == null || session == null) {
            log("[${d.spec.name}] $service: nothing playing to control")
            return
        }
        val type = if (command.type == "PLAY_PAUSE") (if (d.media?.playerState == "PLAYING") "PAUSE" else "PLAY") else command.type
        c.send(CastProtocol.media(transport, session, type, d.nextId(), command.extra))
    }

    // ---- radios (Browse, Search) ---------------------------------------------------------------

    private fun remember(stations: List<RadioStation>): List<RadioStation> {
        if (radios.size > MAX_RADIOS) radios.clear()
        stations.forEach { radios[it.url] = it }
        return stations
    }

    /** Browse on a Cast device: the radios of the remote's country (1.6.5). */
    private fun browse(entityId: String, contentId: String?): JsonObject? {
        if (devices[entityId] == null) return null
        val title = "${radioTexts.popular} (${radioTexts.country})"
        return if (contentId == RadioBrowser.TOP) {
            RadioBrowser.topFolder(title, remember(RadioBrowser.stations(RadioBrowser.topPath(radioTexts.country), USER_AGENT)))
        } else {
            RadioBrowser.root(title)
        }
    }

    /** `media_player/search_media` on a Cast device: radios by name or genre (1.6.5). */
    private fun request(type: String, fields: JsonObject): JsonObject? {
        if (type != "media_player/search_media") return null
        val entityId = (fields["entity_id"] as? JsonPrimitive)?.content ?: return null
        if (devices[entityId] == null) return null
        val query = (fields["search_query"] as? JsonPrimitive)?.content.orEmpty().trim()
        val found = if (query.isEmpty()) emptyList() else remember(RadioBrowser.search(query, USER_AGENT))
        log("radios for \"$query\": ${found.size}")
        return JsonObject(mapOf("success" to JsonPrimitive(true), "result" to RadioBrowser.searchResult(found)))
    }

    /** The device [nameOrEntity] names (its entity, its name, or part of it), or null (1.6.5, Plex). */
    fun deviceName(nameOrEntity: String): String? = deviceNamed(nameOrEntity)?.spec?.name

    private fun deviceNamed(nameOrEntity: String): Device? {
        val w = nameOrEntity.trim()
        return devices[w]
            ?: devices.values.firstOrNull { it.spec.name.equals(w, ignoreCase = true) }
            ?: devices.values.firstOrNull { it.spec.name.contains(w, ignoreCase = true) }
    }

    /**
     * Casts a Plex [item] to the device [nameOrEntity] (1.6.5): Plex's receiver started (if it isn't),
     * then the item loaded in it, as a phone casts. False when there is no such device or it isn't
     * connected.
     */
    fun playPlex(nameOrEntity: String, item: CastPlexItem): Boolean {
        val d = deviceNamed(nameOrEntity) ?: return false
        val c = d.client ?: return false
        runCatching {
            d.executor.execute {
                runCatching {
                    if (d.receiver?.app?.appId != CastProtocol.PLEX_APP) c.send(CastProtocol.launch(CastProtocol.PLEX_APP, d.nextId()))
                    waitForApp(d, CastProtocol.PLEX_APP, LAUNCH_TRIES) { transport ->
                        val session = d.receiver?.app?.sessionId.orEmpty()
                        c.send(CastProtocol.plexLoad(transport, session, d.nextId(), item))
                        log("[${d.spec.name}] Plex: playing ${item.ratingKey}")
                    }
                }.onFailure { log("[${d.spec.name}] Plex: ${it.message}") }
            }
        }
        return true
    }

    /** The default media receiver started (if it isn't), then the address loaded in it. */
    private fun playUrl(d: Device, c: CastClient, command: CastCommand.PlayUrl) {
        if (d.receiver?.app?.appId != CastProtocol.DEFAULT_MEDIA_APP) {
            c.send(CastProtocol.launch(CastProtocol.DEFAULT_MEDIA_APP, d.nextId()))
        }
        // Its channel opens when the device says it runs (RECEIVER_STATUS, handled on this thread):
        // checked again a few times rather than waited for here.
        // A radio from Browse or Search: its name and logo go with it.
        val station = radios[command.url]
        d.station = station
        waitForApp(d, CastProtocol.DEFAULT_MEDIA_APP, LAUNCH_TRIES) { transport ->
            c.send(
                CastProtocol.load(
                    transport,
                    command.url,
                    station?.mime ?: command.contentType,
                    d.nextId(),
                    title = station?.name,
                    image = station?.logo,
                    live = station != null
                )
            )
            log("[${d.spec.name}] playing ${station?.name ?: command.url.substringBefore('?')}")
        }
    }

    private fun waitForApp(d: Device, appId: String, tries: Int, then: (String) -> Unit) {
        val app = d.receiver?.app
        val transport = d.transport
        if (app?.appId == appId && transport != null && transport == app.transportId) {
            runCatching { then(transport) }.onFailure { log("[${d.spec.name}] ${it.message}") }
            return
        }
        if (tries <= 0) {
            log("[${d.spec.name}] the app $appId didn't start")
            return
        }
        runCatching { d.executor.schedule({ waitForApp(d, appId, tries - 1, then) }, LAUNCH_POLL_MS, TimeUnit.MILLISECONDS) }
    }

    companion object {
        /** The registry running (1.6.5): Plex reaches the Cast devices through it. */
        @Volatile
        var current: CastRegistry? = null
            private set

        private const val TAG = "CastRegistry"
        private const val MAX_RADIOS = 2000
        private const val USER_AGENT = "AstrionCustomDashboard/1.6.5"
        private const val CONNECT_TIMEOUT_MS = 4_000
        private const val HEARTBEAT_MS = 5_000L
        private const val SILENT_MS = 20_000L
        private const val MIN_BACKOFF_MS = 5_000L
        private const val MAX_BACKOFF_MS = 60_000L
        private const val LAUNCH_TRIES = 30
        private const val LAUNCH_POLL_MS = 300L
        private const val FIND_AFTER_FAILURES = 3
    }
}

private fun toJson(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is Boolean -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is String -> JsonPrimitive(value)
    is Iterable<*> -> JsonArray(value.map { toJson(it) })
    else -> JsonPrimitive(value.toString())
}

/** Builds, starts and wires a [CastRegistry]. Never throws: Cast support is optional. */
fun installCast(context: Context, haClient: HaClient, log: (String) -> Unit = {}): CastRegistry {
    val configs = runCatching { RemoteSettings.casts(context) }.getOrElse { emptyList() }
    val discovery = CastDiscovery(context)
    val registry =
        CastRegistry(
            configs,
            radioTexts =
            CastRadioTexts(
                popular = context.getString(com.custom.astrion.R.string.cast_radios_popular),
                country = radioCountry(java.util.Locale.getDefault())
            ),
            find = { id -> discovery.scan().firstOrNull { it.id == id } },
            onHost = { id, host, port ->
                runCatching {
                    RemoteSettings.saveCasts(
                        context,
                        RemoteSettings.casts(context).map {
                            if (it.id ==
                                id
                            ) {
                                it.copy(host = host, port = port)
                            } else {
                                it
                            }
                        }
                    )
                }
            },
            log = log
        )
    try {
        registry.start(haClient)
    } catch (e: Exception) {
        log("Google Cast support failed to start: ${e.message}")
    }
    return registry
}

/** The remote's country for its radios: its locale's, else its language's usual one. */
internal fun radioCountry(locale: java.util.Locale): String = locale.country.takeIf { it.length == 2 }
    ?: mapOf("fr" to "FR", "nl" to "NL", "de" to "DE", "it" to "IT", "es" to "ES")[locale.language]
    ?: "US"
