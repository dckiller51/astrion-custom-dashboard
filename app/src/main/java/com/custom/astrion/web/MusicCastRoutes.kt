package com.custom.astrion.web

import android.content.Context
import com.custom.astrion.config.DashboardLoader
import com.custom.astrion.config.MusicCastConfig
import com.custom.astrion.config.RemoteSettings
import com.custom.astrion.musiccast.MusicCastClient
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Method
import fi.iki.elonen.NanoHTTPD.Response
import org.json.JSONArray
import org.json.JSONObject

/**
 * The web page's Yamaha MusicCast part (1.6.6), kept out of [ConfigServer]:
 *
 *  POST /musiccast-check   host → {model, zones}: when a MusicCast device's web API answers there
 *
 * Devices are saved with the rest of the connection settings (POST /save-connection,
 * `musiccast_*[]` rows, see [saveRows]) and listed in GET /devices-config (`musicCasts`, see
 * [configJson]).
 */
class MusicCastRoutes(private val context: Context) {
    fun serve(uri: String, session: IHTTPSession): Response? = when (uri) {
        "/musiccast-check" ->
            if (session.method == Method.POST) check(session) else error(Response.Status.METHOD_NOT_ALLOWED, "method not allowed")
        else -> null
    }

    private fun json(status: Response.Status, body: JSONObject): Response =
        NanoHTTPD.newFixedLengthResponse(status, "application/json", body.toString())

    private fun error(status: Response.Status, message: String) = json(status, JSONObject().put("error", message))

    private fun check(session: IHTTPSession): Response {
        session.parseBody(HashMap())
        val host = session.parameters["host"]?.firstOrNull()?.trim().orEmpty()
        if (!HOST.matches(host)) return error(Response.Status.BAD_REQUEST, "invalid address")
        val (model, zones) =
            MusicCastClient.check(host)
                ?: return error(
                    Response.Status.SERVICE_UNAVAILABLE,
                    HostNames.unresolved(host) ?: "no Yamaha MusicCast device answers at $host"
                )
        return json(Response.Status.OK, JSONObject().put("model", model).put("zones", JSONArray(zones)))
    }

    /** The devices for GET /devices-config. */
    fun configJson(): JSONArray = JSONArray().apply {
        RemoteSettings.musicCasts(context).forEach { d ->
            put(
                JSONObject()
                    .put("localId", d.localId)
                    .put("name", d.name)
                    .put("entityId", d.entityId)
                    .put("host", d.host)
                    .put("model", d.model)
                    .put("zones", JSONArray(d.zones))
            )
        }
    }

    /** Saves the `musiccast_*[]` rows of POST /save-connection, only with `musiccast_present=1`. */
    fun saveRows(params: Map<String, List<String>>) {
        if (params["musiccast_present"]?.firstOrNull() != "1") return
        fun col(name: String) = params["musiccast_$name[]"].orEmpty()
        val localIds = col("localid")
        val names = col("name")
        val entityIds = col("entityid")
        val hosts = col("host")
        val models = col("model")
        val zones = col("zones")
        val used = HashSet<String>()
        val devices =
            localIds.indices.mapNotNull { i ->
                val host = hosts.getOrNull(i).orEmpty().trim().takeIf { HOST.matches(it) } ?: return@mapNotNull null
                val name = names.getOrNull(i).orEmpty().trim().ifBlank { "MusicCast" }.take(MAX_NAME)
                val slug = name.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').ifBlank { "device" }
                var entityId = entityIds.getOrNull(i).orEmpty().trim().takeIf { ENTITY.matches(it) } ?: "media_player.musiccast_$slug"
                var suffix = 2
                while (!used.add(entityId)) entityId = "media_player.musiccast_${slug}_${suffix++}"
                MusicCastConfig(
                    localId = localIds[i].trim().takeIf { LOCAL_ID.matches(it) } ?: slug,
                    name = name,
                    entityId = entityId,
                    host = host,
                    model = models.getOrNull(i).orEmpty().trim().take(MAX_NAME),
                    zones =
                    zones.getOrNull(i).orEmpty().split(',').map { it.trim() }.filter { ZONE.matches(it) }.distinct()
                        .ifEmpty { listOf("main") }
                )
            }
        RemoteSettings.saveMusicCasts(context, devices)
    }

    /** A `haDevices` catalog entry per zone, so the builder's pickers list them. */
    fun reconcileHaDevices(rawJson: String): String {
        val devices = RemoteSettings.musicCasts(context)
        if (devices.isEmpty()) return rawJson
        val root = JSONObject(rawJson)
        val haDevices = root.optJSONArray("haDevices") ?: JSONArray()
        val byId = HashMap<String, JSONObject>()
        for (i in 0 until haDevices.length()) {
            val obj = haDevices.optJSONObject(i) ?: continue
            obj.optString("id").takeIf { it.isNotEmpty() }?.let { byId[it] = obj }
        }
        var changed = false
        for (d in devices) {
            for (z in d.zones) changed = upsert(haDevices, byId, d, z) || changed
        }
        if (!changed) return rawJson
        root.put("haDevices", haDevices)
        val result = root.toString()
        runCatching { DashboardLoader.configFile.writeText(result) }
        return result
    }

    /** One zone's picker entry added or updated; whether it changed. */
    private fun upsert(haDevices: JSONArray, byId: Map<String, JSONObject>, d: MusicCastConfig, zone: String): Boolean {
        val main = zone == "main"
        val id = "musiccast_${d.localId}" + if (main) "" else "_$zone"
        val entityId = if (main) d.entityId else "${d.entityId}_$zone"
        val name = if (main) d.name else "${d.name} ${zone.replaceFirstChar { it.uppercase() }}"
        val existing = byId[id]
        if (existing == null) {
            haDevices.put(JSONObject().put("id", id).put("domain", "media_player").put("entityId", entityId).put("name", name))
            return true
        }
        if (existing.optString("entityId") == entityId && existing.optString("name") == name) return false
        existing.put("entityId", entityId).put("name", name)
        return true
    }

    companion object {
        private const val MAX_NAME = 60
        private val HOST = Regex("^[A-Za-z0-9.:-]{1,253}$")
        private val ENTITY = Regex("^media_player\\.[a-z0-9_]+$")
        private val LOCAL_ID = Regex("^[A-Za-z0-9_-]{1,40}$")
        private val ZONE = Regex("^(main|zone[2-4])$")
    }
}
