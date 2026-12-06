package com.custom.astrion.web

import android.content.Context
import com.custom.astrion.cast.CastDiscovery
import com.custom.astrion.cast.CastProbe
import com.custom.astrion.config.CastConfig
import com.custom.astrion.config.DashboardLoader
import com.custom.astrion.config.RemoteSettings
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Method
import fi.iki.elonen.NanoHTTPD.Response
import org.json.JSONArray
import org.json.JSONObject

/**
 * The web page's Google Cast part (1.6.5), kept out of [ConfigServer]:
 *
 *  POST /cast-discover   [host] → {devices: [{id, name, model, host, port}]}: the Cast devices on the network
 *                        (mDNS), or the one at host
 *
 * Devices are saved with the rest of the connection settings (POST /save-connection, `cast_*[]`
 * rows, see [saveRows]) and listed in GET /devices-config (`casts`, see [configJson]).
 */
class CastRoutes(private val context: Context) {
    private val discovery by lazy { CastDiscovery(context) }

    fun serve(uri: String, session: IHTTPSession): Response? = when (uri) {
        "/cast-discover" ->
            if (session.method == Method.POST) discover(session) else error(Response.Status.METHOD_NOT_ALLOWED, "method not allowed")
        else -> null
    }

    private fun json(status: Response.Status, body: JSONObject): Response =
        NanoHTTPD.newFixedLengthResponse(status, "application/json", body.toString())

    private fun error(status: Response.Status, message: String) = json(status, JSONObject().put("error", message))

    private fun discover(session: IHTTPSession): Response {
        session.parseBody(HashMap())
        val typed = session.parameters["host"]?.firstOrNull()?.trim().orEmpty()
        if (typed.isNotEmpty() && !HOST.matches(typed)) return error(Response.Status.BAD_REQUEST, "invalid address")
        // 1.6.5: a typed address, for a network where the search finds nothing (a tester's Nest).
        val found =
            if (typed.isNotEmpty()) {
                listOfNotNull(runCatching { CastProbe.at(typed) }.getOrNull())
            } else {
                runCatching { discovery.scan() }.getOrDefault(emptyList())
            }
        if (found.isEmpty()) {
            return error(
                Response.Status.SERVICE_UNAVAILABLE,
                if (typed.isNotEmpty()) {
                    "no Google Cast device answers at $typed (port 8009)"
                } else {
                    "no Google Cast device answered the search: type its IP address " +
                        "(Google Home app › the device › Settings › Device information)"
                }
            )
        }
        val list = JSONArray()
        found.forEach { f ->
            list.put(JSONObject().put("id", f.id).put("name", f.name).put("model", f.model).put("host", f.host).put("port", f.port))
        }
        return json(Response.Status.OK, JSONObject().put("devices", list))
    }

    /** The devices for GET /devices-config. */
    fun configJson(): JSONArray = JSONArray().apply {
        RemoteSettings.casts(context).forEach { c ->
            put(
                JSONObject()
                    .put("id", c.id)
                    .put("name", c.name)
                    .put("entityId", c.entityId)
                    .put("host", c.host)
                    .put("port", c.port)
                    .put("model", c.model)
            )
        }
    }

    /** Saves the `cast_*[]` rows of POST /save-connection, only with `cast_present=1`. */
    fun saveRows(params: Map<String, List<String>>) {
        if (params["cast_present"]?.firstOrNull() != "1") return
        fun col(name: String) = params["cast_$name[]"].orEmpty()
        val ids = col("id")
        val names = col("name")
        val entityIds = col("entityid")
        val hosts = col("host")
        val ports = col("port")
        val models = col("model")
        val usedEntities = HashSet<String>()
        val usedIds = HashSet<String>()
        val devices =
            ids.indices.mapNotNull { i ->
                val id = ids[i].trim().takeIf { ID.matches(it) && usedIds.add(it) } ?: return@mapNotNull null
                val host = hosts.getOrNull(i).orEmpty().trim().takeIf { HOST.matches(it) } ?: return@mapNotNull null
                val name = names.getOrNull(i).orEmpty().trim().ifBlank { "Chromecast" }.take(MAX_NAME)
                val slug = name.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').ifBlank { "device" }
                var entityId = entityIds.getOrNull(i).orEmpty().trim().takeIf { ENTITY.matches(it) } ?: "media_player.cast_$slug"
                var suffix = 2
                while (!usedEntities.add(entityId)) entityId = "media_player.cast_${slug}_${suffix++}"
                CastConfig(
                    id = id,
                    name = name,
                    entityId = entityId,
                    host = host,
                    port = ports.getOrNull(i)?.trim()?.toIntOrNull()?.takeIf { it in 1..MAX_PORT } ?: DEFAULT_PORT,
                    model = models.getOrNull(i).orEmpty().trim().take(MAX_MODEL)
                )
            }
        RemoteSettings.saveCasts(context, devices)
    }

    /** A `haDevices` catalog entry per device, so the builder's pickers list it. */
    fun reconcileHaDevices(rawJson: String): String {
        val casts = RemoteSettings.casts(context)
        if (casts.isEmpty()) return rawJson
        val root = JSONObject(rawJson)
        val haDevices = root.optJSONArray("haDevices") ?: JSONArray()
        val byId = HashMap<String, JSONObject>()
        for (i in 0 until haDevices.length()) {
            val obj = haDevices.optJSONObject(i) ?: continue
            obj.optString("id").takeIf { it.isNotEmpty() }?.let { byId[it] = obj }
        }
        var changed = false
        for (c in casts) {
            val id = "cast_${c.id}"
            val existing = byId[id]
            if (existing == null) {
                haDevices.put(JSONObject().put("id", id).put("domain", "media_player").put("entityId", c.entityId).put("name", c.name))
                changed = true
            } else if (existing.optString("entityId") != c.entityId || existing.optString("name") != c.name) {
                existing.put("entityId", c.entityId).put("name", c.name)
                changed = true
            }
        }
        if (!changed) return rawJson
        root.put("haDevices", haDevices)
        val result = root.toString()
        runCatching { DashboardLoader.configFile.writeText(result) }
        return result
    }

    companion object {
        private val HOST = Regex("^[A-Za-z0-9.:-]{1,253}$")
        private val ENTITY = Regex("^media_player\\.[a-z0-9_]+$")
        private val ID = Regex("^[A-Za-z0-9_-]{6,64}$")
        private const val MAX_MODEL = 40
        private const val MAX_NAME = 60
        private const val MAX_PORT = 65535
        private const val DEFAULT_PORT = 8009
    }
}
