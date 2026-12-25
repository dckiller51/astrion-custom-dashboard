package com.custom.astrion.musiccast

import android.content.Context
import android.util.Log
import com.custom.astrion.config.MusicCastConfig
import com.custom.astrion.config.RemoteSettings
import com.custom.astrion.ha.EntityState
import com.custom.astrion.ha.HaClient
import com.custom.astrion.ha.HaTime
import com.custom.astrion.ha.ServiceCall
import com.custom.astrion.zidoo.plainOf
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

/**
 * Yamaha MusicCast devices added on the web page (1.6.6): each one polled over its web API and
 * each of its zones published as a `media_player` into [HaClient]'s local-entity overlay; the
 * service calls aimed at them answered here with the device's own requests. Like the Denon ones,
 * so cards, hotkeys and Activities drive it the same way with or without Home Assistant.
 *
 * Polled every [ON_POLL_MS] when a zone is on, [OFF_POLL_MS] in standby, not at all with the
 * remote's screen off a while (quiet mode).
 */
class MusicCastRegistry(configs: List<MusicCastConfig>, private val log: (String) -> Unit = { Log.d(TAG, it) }) {
    private val configs = configs.filter { it.host.isNotBlank() }

    private class Device(
        val spec: MusicCastSpec,
        val zones: List<String>,
        val client: MusicCastClient,
        val executor: ScheduledExecutorService
    ) {
        @Volatile var state = MusicCastState()

        @Volatile var poll: ScheduledFuture<*>? = null

        /** Polls since the presets were last read: they change rarely. */
        var sincePresets = Int.MAX_VALUE
    }

    /** The devices by each zone's entity id, with the zone. */
    private val byEntity = HashMap<String, Pair<Device, String>>()
    private val devices = ArrayList<Device>()

    /** Commands waiting: a held volume key mustn't pile up behind a slow answer. */
    private val pending = AtomicInteger()
    private var client: HaClient? = null
    private var previousHandler: ((ServiceCall) -> Boolean)? = null
    private var previousBrowse: ((String, String?, String?) -> JsonObject?)? = null

    @Volatile private var quiet = false

    @Volatile private var stopped = false

    fun start(haClient: HaClient) {
        client = haClient
        previousHandler = haClient.localServiceHandler
        haClient.localServiceHandler = { call -> handle(call) || previousHandler?.invoke(call) == true }
        // 1.6.7: the presets in the media player card's Browse.
        previousBrowse = haClient.localBrowseMediaHandler
        haClient.localBrowseMediaHandler = { entityId, contentId, contentType ->
            byEntity[entityId]?.let { (device, zone) -> MusicCastProtocol.browse(device.spec, device.state, zone) }
                ?: previousBrowse?.invoke(entityId, contentId, contentType)
        }
        for (cfg in configs) {
            val spec = MusicCastSpec(cfg.localId, cfg.entityId, cfg.name, cfg.host)
            val executor =
                Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "MusicCast-${cfg.localId}").apply { isDaemon = true } }
            val device = Device(spec, cfg.zones.ifEmpty { listOf(MusicCastProtocol.MAIN) }, MusicCastClient(cfg.host), executor)
            devices += device
            device.zones.forEach { z -> byEntity[spec.entityOf(z)] = device to z }
            publish(device)
            schedule(device, 0L)
        }
    }

    /** Screen off a while (quiet mode): not polled at all; at once on wake. */
    fun setQuiet(quiet: Boolean) {
        if (this.quiet == quiet) return
        this.quiet = quiet
        devices.forEach { if (quiet) it.poll?.cancel(false) else schedule(it, 0L) }
    }

    fun stop() {
        stopped = true
        devices.forEach { it.executor.shutdownNow() }
        client?.let { c ->
            byEntity.keys.forEach { c.removeLocalEntity(it) }
            c.localServiceHandler = previousHandler
            c.localBrowseMediaHandler = previousBrowse
        }
        devices.clear()
        byEntity.clear()
    }

    private fun schedule(device: Device, delayMs: Long) {
        if (stopped || (quiet && delayMs > 0)) return
        device.poll?.cancel(false)
        device.poll = runCatching { device.executor.schedule({ pollOnce(device) }, delayMs, TimeUnit.MILLISECONDS) }.getOrNull()
    }

    private fun pollOnce(device: Device) {
        val before = device.state
        val zones = device.zones.mapNotNull { z -> MusicCastProtocol.status(device.client.get("$z/getStatus"))?.let { z to it } }.toMap()
        val next = if (zones.isEmpty()) before.copy(reachable = false) else read(device, before, zones)
        val wasOn = before.zones.values.any { it.on }
        val isOn = next.zones.values.any { it.on }
        if (next.reachable != before.reachable || isOn != wasOn) {
            val now =
                when {
                    !next.reachable -> "not answering"
                    isOn -> "on"
                    else -> "in standby"
                }
            log("[${device.spec.name}] $now")
        }
        device.state = next
        publish(device)
        if (!quiet) schedule(device, if (next.reachable && isOn) ON_POLL_MS else OFF_POLL_MS)
    }

    /** The device answering with [zones]: the rest read (what it is once, what plays, its presets now and then). */
    private fun read(device: Device, before: MusicCastState, zones: Map<String, MusicCastStatus>): MusicCastState {
        val c = device.client
        // What it is, its inputs and their names: once, then kept.
        val features = before.features ?: MusicCastProtocol.features(c.get("system/getFeatures"))
        val names = before.names.takeIf { it.inputs.isNotEmpty() } ?: MusicCastProtocol.names(c.get("system/getNameText"))
        val model = before.model ?: MusicCastProtocol.model(c.get("system/getDeviceInfo"))
        val netOn = zones.values.any { it.on && it.input in features?.netInputs.orEmpty() }
        val play = if (netOn) MusicCastProtocol.play(c.get("netusb/getPlayInfo"), device.spec.host) else null
        val presets =
            if (device.sincePresets >= PRESETS_EVERY) {
                device.sincePresets = 0
                MusicCastProtocol.presets(c.get("netusb/getPresetInfo"))
            } else {
                device.sincePresets++
                before.presets
            }
        return MusicCastState(
            reachable = true,
            model = model,
            features = features,
            names = names,
            zones = zones,
            play = play,
            playAt = if (play != null) System.currentTimeMillis() else null,
            presets = presets
        )
    }

    private fun publish(device: Device) {
        val c = client ?: return
        if (stopped) return
        val s = device.state
        device.zones.forEach { z ->
            val attrs = MusicCastProtocol.attributes(device.spec, s, z) { HaTime.isoInstant(it) }
            c.setLocalEntity(
                EntityState(
                    entityId = device.spec.entityOf(z),
                    state = MusicCastProtocol.stateOf(s, z),
                    attributes = JsonObject(attrs.mapValues { toJson(it.value) }),
                    lastChanged = null,
                    lastUpdated = System.currentTimeMillis().toString()
                )
            )
        }
    }

    private fun handle(call: ServiceCall): Boolean {
        if (call.domain != "media_player") return false
        val (device, zone) = byEntity[call.entityId ?: return false] ?: return false
        val data = call.data.mapValues { plainOf(it.value) }
        val requests = MusicCastProtocol.service(call.service, data, device.state, zone)
        if (requests == null) {
            log("[${device.spec.name}] unsupported service ${call.domain}.${call.service}")
        } else if (requests.isNotEmpty() && pending.get() < MAX_PENDING) {
            pending.incrementAndGet()
            runCatching { device.executor.execute { perform(device, requests) } }.onFailure { pending.decrementAndGet() }
        }
        // Consumed even when unsupported: Home Assistant doesn't know this entity.
        return true
    }

    private fun perform(device: Device, requests: List<String>) {
        try {
            requests.forEachIndexed { i, path ->
                if (i > 0) Thread.sleep(COMMAND_GAP_MS)
                if (!device.client.send(path)) log("[${device.spec.name}] $path not taken")
            }
        } finally {
            pending.decrementAndGet()
        }
        // A preset may have been saved from the phone app since: read again with the result.
        if (requests.any { it.startsWith("netusb/recallPreset") }) device.sincePresets = Int.MAX_VALUE
        schedule(device, AFTER_COMMAND_MS)
    }

    private companion object {
        const val TAG = "MusicCastRegistry"
        const val ON_POLL_MS = 3_000L
        const val OFF_POLL_MS = 15_000L
        const val AFTER_COMMAND_MS = 500L
        const val COMMAND_GAP_MS = 150L
        const val MAX_PENDING = 3

        /** The presets read again every this many polls (a few minutes). */
        const val PRESETS_EVERY = 60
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

/** Builds and starts a [MusicCastRegistry], its service handler chained to the ones before. Never throws. */
fun installMusicCast(context: Context, haClient: HaClient, log: (String) -> Unit = {}): MusicCastRegistry {
    val configs = runCatching { RemoteSettings.musicCasts(context) }.getOrElse { emptyList() }
    val registry = MusicCastRegistry(configs, log)
    try {
        registry.start(haClient)
    } catch (e: Exception) {
        log("Yamaha MusicCast support failed to start: ${e.message}")
    }
    return registry
}
