package com.custom.astrion.web

import android.content.Context
import com.custom.astrion.config.DashboardLoader
import com.custom.astrion.config.EpsonConfig
import com.custom.astrion.config.RemoteSettings
import com.custom.astrion.epson.EpsonClient
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Method
import fi.iki.elonen.NanoHTTPD.Response
import org.json.JSONArray
import org.json.JSONObject

/**
 * The web page's Epson part, kept out of [ConfigServer]:
 *
 *  POST /epson-check   host/port/username/password (transient) → {on, source}
 *                      when a projector answers its `PWR?` / `SOURCE?`
 *                      queries; a blank password reuses the saved one for a
 *                      valid `localId`. No power command is ever sent.
 *
 * Projectors are saved with the rest of the connection settings (POST
 * /save-connection, `epson_*[]` rows, see [saveRows]) and listed in GET
 * /devices-config (`epsons`, see [configJson]). The password never goes to
 * the page: only `passwordSet`, and a save posting it blank keeps it.
 */
class EpsonRoutes(private val context: Context) {
    /** The response for an Epson route, or null when [uri] isn't one. */
    fun serve(uri: String, session: IHTTPSession): Response? = when (uri) {
        "/epson-check" -> if (session.method == Method.POST) {
            check(session)
        } else {
            error(Response.Status.METHOD_NOT_ALLOWED, "method not allowed")
        }
        else -> null
    }

    private fun json(status: Response.Status, body: JSONObject): Response =
        NanoHTTPD.newFixedLengthResponse(status, "application/json", body.toString())

    private fun error(status: Response.Status, message: String) = json(status, JSONObject().put("error", message))

    private fun check(session: IHTTPSession): Response {
        session.parseBody(HashMap())
        val host = session.parameters["host"]?.firstOrNull()?.trim().orEmpty()
        if (!HOST.matches(host)) return error(Response.Status.BAD_REQUEST, "invalid address")
        val port = session.parameters["port"]?.firstOrNull()?.toIntOrNull()?.takeIf { it in 1..65535 } ?: DEFAULT_PORT
        val username = session.parameters["username"]?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: "EPSONWEB"
        val localId = session.parameters["localId"]?.firstOrNull()?.trim().orEmpty()
        val submitted = session.parameters["password"]?.firstOrNull().orEmpty()
        val password =
            if (submitted.isNotBlank()) {
                submitted
            } else if (LOCAL_ID.matches(localId)) {
                RemoteSettings.epsons(context).firstOrNull { it.localId == localId }?.password.orEmpty()
            } else {
                ""
            }
        val client = EpsonClient(host, port, username, password)
        val on =
            client.queryPower()
                ?: return error(
                    Response.Status.SERVICE_UNAVAILABLE,
                    HostNames.unresolved(host) ?: "no Epson projector answers at $host"
                )
        val body = JSONObject().put("host", host).put("port", port).put("on", on).put("power", on)
        if (on) client.querySource()?.let { body.put("source", it) }
        return json(Response.Status.OK, body)
    }

    /** The projectors for GET /devices-config: `passwordSet`, never the password. */
    fun configJson(): JSONArray = JSONArray().apply {
        RemoteSettings.epsons(context).forEach { p ->
            put(
                JSONObject()
                    .put("localId", p.localId)
                    .put("name", p.name)
                    .put("entityId", p.entityId)
                    .put("host", p.host)
                    .put("port", p.port)
                    .put("username", p.username)
                    .put("passwordSet", p.password.isNotBlank())
            )
        }
    }

    /**
     * Saves the `epson_*[]` rows of POST /save-connection — only when the form
     * says it carries them (`epson_present=1`), so an older page can't wipe the
     * projectors. Entity ids are made unique; a blank password keeps the saved
     * one for its stable `localId`, a blank username defaults to EPSONWEB.
     */
    fun saveRows(params: Map<String, List<String>>) {
        if (params["epson_present"]?.firstOrNull() != "1") return
        fun col(name: String) = params["epson_$name[]"].orEmpty()
        val localIds = col("localid")
        val names = col("name")
        val entityIds = col("entityid")
        val hosts = col("host")
        val ports = col("port")
        val usernames = col("username")
        val passwords = col("password")
        val savedByLocalId = RemoteSettings.epsons(context).associateBy { it.localId }
        val used = HashSet<String>()
        val projectors =
            localIds.indices.mapNotNull { i ->
                val host = hosts.getOrNull(i).orEmpty().trim()
                if (!HOST.matches(host)) return@mapNotNull null
                val name = names.getOrNull(i).orEmpty().trim().ifBlank { "Epson Projector" }
                val slug = name.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').ifBlank { "projector" }
                var entityId =
                    entityIds.getOrNull(i).orEmpty().trim().takeIf { ENTITY.matches(it) } ?: "media_player.epson_$slug"
                var suffix = 2
                while (!used.add(entityId)) entityId = "media_player.epson_${slug}_${suffix++}"
                // Retention uses the raw posted localId only: a slug-derived
                // localId must never pull in another projector's password.
                val rawLocalId = localIds[i].trim().takeIf { LOCAL_ID.matches(it) }
                val localId = rawLocalId ?: slug
                val submitted = passwords.getOrNull(i).orEmpty()
                val password =
                    when {
                        submitted.isNotBlank() -> submitted
                        rawLocalId != null -> savedByLocalId[rawLocalId]?.password.orEmpty()
                        else -> ""
                    }
                EpsonConfig(
                    localId = localId,
                    name = name,
                    entityId = entityId,
                    host = host,
                    port = ports.getOrNull(i)?.toIntOrNull()?.takeIf { it in 1..65535 } ?: DEFAULT_PORT,
                    username = usernames.getOrNull(i).orEmpty().trim().ifBlank { "EPSONWEB" },
                    password = password
                )
            }
        RemoteSettings.saveEpsons(context, projectors)
    }

    /**
     * Adds (or updates) a `haDevices` catalog entry per projector in [rawJson]
     * — its `media_player` and its lens-memory `select` — and removes every
     * stale `epson_` entry, even when no projector is configured. Other
     * devices are preserved; saves and returns the new text only when changed.
     */
    fun reconcileHaDevices(rawJson: String): String {
        val projectors = RemoteSettings.epsons(context)
        val root = JSONObject(rawJson)
        val haDevices = root.optJSONArray("haDevices") ?: JSONArray()
        val byId = HashMap<String, JSONObject>()
        for (i in 0 until haDevices.length()) {
            val obj = haDevices.optJSONObject(i) ?: continue
            obj.optString("id").takeIf { it.isNotEmpty() }?.let { byId[it] = obj }
        }
        var changed = false
        val wanted = HashSet<String>()
        for (p in projectors) {
            val lensEntityId = "select." + p.entityId.substringAfter('.') + "_lens_memory"
            wanted += "epson_${p.localId}"
            changed =
                upsert(haDevices, byId["epson_${p.localId}"], "epson_${p.localId}", "media_player", p.entityId, p.name) ||
                changed
            wanted += "epson_${p.localId}_lens_memory"
            changed =
                upsert(
                    haDevices,
                    byId["epson_${p.localId}_lens_memory"],
                    "epson_${p.localId}_lens_memory",
                    "select",
                    lensEntityId,
                    "${p.name} Lens Memory"
                ) ||
                changed
        }
        // Projectors no longer configured: their entries leave the pickers.
        for (i in haDevices.length() - 1 downTo 0) {
            val id = haDevices.optJSONObject(i)?.optString("id").orEmpty()
            if (id.startsWith("epson_") && id !in wanted) {
                haDevices.remove(i)
                changed = true
            }
        }
        if (!changed) return rawJson
        root.put("haDevices", haDevices)
        val result = root.toString()
        runCatching { DashboardLoader.configFile.writeText(result) }
        return result
    }

    /** Adds or updates one picker entry; whether it changed. */
    private fun upsert(
        haDevices: JSONArray,
        existing: JSONObject?,
        id: String,
        domain: String,
        entityId: String,
        name: String,
        kind: String = "tv"
    ): Boolean {
        if (existing == null) {
            haDevices.put(
                JSONObject().put("id", id).put("domain", domain).put("entityId", entityId).put("name", name).put("kind", kind)
            )
            return true
        }
        val expected = listOf("domain" to domain, "entityId" to entityId, "name" to name, "kind" to kind)
        if (expected.all { (key, value) -> existing.optString(key) == value }) return false
        expected.forEach { (key, value) -> existing.put(key, value) }
        return true
    }

    companion object {
        private const val DEFAULT_PORT = 80
        private val HOST = Regex("^[A-Za-z0-9.:-]{1,253}$")
        private val ENTITY = Regex("^media_player\\.[a-z0-9_]+$")
        private val LOCAL_ID = Regex("^[A-Za-z0-9_-]{1,40}$")
    }
}
