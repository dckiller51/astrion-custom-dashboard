package com.custom.astrion.epson

import android.content.Context
import android.util.Log
import com.custom.astrion.config.EpsonConfig
import com.custom.astrion.config.RemoteSettings
import com.custom.astrion.ha.EntityState
import com.custom.astrion.ha.HaClient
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
 * Epson projectors added on the web page: each one polled over its web
 * control (`PWR?` and, while on, `SOURCE?`) and published as a
 * `media_player`, a `remote` and a lens-memory `select` entity into
 * [HaClient]'s local-entity overlay; the service calls aimed at them are
 * answered here with the projector's own commands.
 *
 * Commands and polls share one daemon thread per projector, so they never
 * interleave; the two power-off `KEY=6C` requests are gapped by
 * [POWER_OFF_GAP_MS]. Mute and lens memory (and, optimistically, power and
 * input) are shown from the command sent until the next poll confirms them.
 * Quiet mode stops polling, not commands.
 */
class EpsonRegistry(configs: List<EpsonConfig>, private val log: (String) -> Unit = { Log.d(TAG, it) }) {
    private val configs = configs.filter { it.host.isNotBlank() }

    private class Device(val spec: EpsonSpec, val client: EpsonClient, val executor: ScheduledExecutorService) {
        @Volatile var state = EpsonState()

        @Volatile var poll: ScheduledFuture<*>? = null
    }

    private val devices = LinkedHashMap<String, Device>() // by media entity id
    private val byRemoteEntity = HashMap<String, Device>()
    private val bySelectEntity = HashMap<String, Device>()

    /** Commands waiting: a held key mustn't pile up behind a slow answer. */
    private val pending = AtomicInteger()
    private var client: HaClient? = null
    private var previousHandler: ((ServiceCall) -> Boolean)? = null

    @Volatile private var quiet = false

    @Volatile private var stopped = false

    fun start(haClient: HaClient) {
        client = haClient
        previousHandler = haClient.localServiceHandler
        haClient.localServiceHandler = { call -> handle(call) || previousHandler?.invoke(call) == true }
        for (cfg in configs) {
            val spec = EpsonSpec(cfg.localId, cfg.entityId, cfg.name)
            val executor =
                Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "Epson-${cfg.localId}").apply { isDaemon = true } }
            val device = Device(spec, EpsonClient(cfg.host, cfg.port, cfg.username, cfg.password), executor)
            devices[spec.entityId] = device
            byRemoteEntity[spec.remoteEntityId] = device
            bySelectEntity[spec.lensMemoryEntityId] = device
            publish(device)
            schedule(device, 0L)
        }
    }

    /** Screen off a while (quiet mode): not polled at all; at once on wake. Commands still run. */
    fun setQuiet(quiet: Boolean) {
        if (this.quiet == quiet) return
        this.quiet = quiet
        if (quiet) {
            devices.values.forEach {
                it.poll?.cancel(false)
                it.poll = null
            }
        } else {
            devices.values.forEach { schedule(it, 0L) }
        }
    }

    fun stop() {
        stopped = true
        devices.values.forEach { it.executor.shutdownNow() }
        client?.let { c ->
            devices.values.forEach {
                c.removeLocalEntity(it.spec.entityId)
                c.removeLocalEntity(it.spec.remoteEntityId)
                c.removeLocalEntity(it.spec.lensMemoryEntityId)
            }
            c.localServiceHandler = previousHandler
        }
        devices.clear()
        byRemoteEntity.clear()
        bySelectEntity.clear()
    }

    private fun schedule(device: Device, delayMs: Long) {
        if (stopped || (quiet && delayMs > 0)) return
        device.poll?.cancel(false)
        device.poll =
            runCatching { device.executor.schedule({ pollOnce(device) }, delayMs, TimeUnit.MILLISECONDS) }.getOrNull()
    }

    private fun pollOnce(device: Device) {
        val before = device.state
        val result = device.client.queryPowerResult()
        val next =
            when {
                // The request itself failed: unreachable, and shown off.
                !result.reachable -> before.copy(reachable = false, on = false)
                result.power == true -> {
                    val source = device.client.querySource() ?: before.source
                    before.copy(reachable = true, on = true, source = source)
                }
                result.power == false -> before.copy(reachable = true, on = false)
                // Answered 200 but unparseable / an error: reachable, keep the prior power and source.
                else -> before.copy(reachable = true)
            }
        if (next.reachable != before.reachable || next.on != before.on) {
            log(
                "[${device.spec.name}] ${if (!next.reachable) {
                    "not answering"
                } else if (next.on) {
                    "on"
                } else {
                    "in standby"
                }}"
            )
        }
        device.state = next
        publish(device)
        if (!quiet) schedule(device, if (next.on) ON_POLL_MS else OFF_POLL_MS)
    }

    private fun publish(device: Device) {
        val c = client ?: return
        if (stopped) return
        c.setLocalEntities(
            listOf(
                toEntityState(EpsonEntityMapper.media(device.spec, device.state)),
                toEntityState(EpsonEntityMapper.remote(device.spec, device.state)),
                toEntityState(EpsonEntityMapper.select(device.spec, device.state))
            )
        )
    }

    private fun handle(call: ServiceCall): Boolean {
        val entityId = call.entityId ?: return false
        val data = call.data.mapValues { plainOf(it.value) }
        val (device, commands) =
            when (call.domain) {
                "media_player" -> devices[entityId]?.let { it to EpsonServices.media(call.service, data, it.state) }
                "remote" -> byRemoteEntity[entityId]?.let { it to EpsonServices.remote(call.service, data, it.state) }
                "select" -> bySelectEntity[entityId]?.let { it to EpsonServices.select(call.service, data, it.state) }
                else -> null
            } ?: return false
        if (commands == null) {
            log("[${device.spec.name}] unsupported service ${call.domain}.${call.service}")
        } else if (commands.isNotEmpty() && pending.get() < MAX_PENDING) {
            pending.incrementAndGet()
            runCatching { device.executor.execute { perform(device, commands) } }.onFailure { pending.decrementAndGet() }
        }
        // Consumed even when unsupported: Home Assistant doesn't know this entity.
        return true
    }

    private fun perform(device: Device, commands: List<String>) {
        try {
            commands.forEachIndexed { i, command ->
                if (i > 0) {
                    Thread.sleep(commandGapMs(commands[i - 1], command))
                }
                if (device.client.send(command)) {
                    device.state = optimistic(device.state, command)
                } else {
                    log("[${device.spec.name}] $command not taken")
                }
            }
        } finally {
            pending.decrementAndGet()
        }
        publish(device)
        // See the result soon (power, input) instead of at the next poll.
        schedule(device, AFTER_COMMAND_MS)
    }

    /** What a sent command shows until the next poll: mute and lens memory only have this. */
    private fun optimistic(s: EpsonState, command: String): EpsonState = when (command) {
        "IMPWR=ON", "KEY=A1" -> s.copy(reachable = true, on = true)
        "IMPWR=OFF", "KEY=6C" -> s.copy(on = false)
        "KEY=4D" -> s.copy(source = "HDMI 1")
        "KEY=40" -> s.copy(source = "HDMI 2")
        "KEY=44" -> s.copy(source = "PC")
        "KEY=3E" -> s.copy(muted = !s.muted)
        else ->
            // `SOURCE=<status code>` (e.g. `SOURCE=30`): the status code, as `SOURCE?` answers it.
            command
                .takeIf { it.startsWith("SOURCE=") }
                ?.substringAfter('=')
                ?.let { EpsonProtocol.sourceName(it) }
                ?.let { s.copy(source = it) }
                ?: command
                    .takeIf { it.startsWith("POPLP=") }
                    ?.substringAfter('=')
                    ?.toIntOrNull()
                    ?.let { s.copy(lensMemory = it) }
                ?: s
    }

    private fun toEntityState(data: EpsonEntityData) = EntityState(
        entityId = data.entityId,
        state = data.state,
        attributes = JsonObject(data.attributes.mapValues { toJson(it.value) }),
        lastChanged = null,
        lastUpdated = System.currentTimeMillis().toString()
    )

    internal companion object {
        const val TAG = "EpsonRegistry"
        const val ON_POLL_MS = 3_000L
        const val OFF_POLL_MS = 15_000L
        const val AFTER_COMMAND_MS = 600L
        const val COMMAND_GAP_MS = 120L
        const val POWER_OFF_GAP_MS = 500L
        const val MAX_PENDING = 3

        /** The pause before [command] after [previous]: a real gap between the two power-off `KEY=6C`s, else a short one. */
        fun commandGapMs(previous: String?, command: String): Long =
            if (command == "KEY=6C" && previous == "KEY=6C") POWER_OFF_GAP_MS else COMMAND_GAP_MS
    }
}

private fun toJson(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is Boolean -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is String -> JsonPrimitive(value)
    is Iterable<*> -> JsonArray(value.map { toJson(it) })
    is Map<*, *> -> JsonObject(value.entries.associate { (k, v) -> k.toString() to toJson(v) })
    else -> JsonPrimitive(value.toString())
}

/**
 * Builds, starts and wires an [EpsonRegistry]. Never throws: projector
 * support is optional and must not stop the app starting.
 */
fun installEpson(context: Context, haClient: HaClient, log: (String) -> Unit = {}): EpsonRegistry {
    val configs = runCatching { RemoteSettings.epsons(context) }.getOrElse { emptyList() }
    val registry = EpsonRegistry(configs, log)
    try {
        registry.start(haClient)
    } catch (e: Exception) {
        log("Epson support failed to start: ${e.message}")
    }
    return registry
}
