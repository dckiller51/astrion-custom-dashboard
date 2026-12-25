package com.custom.astrion.web

import android.content.Context
import com.custom.astrion.config.DashboardLoader
import com.custom.astrion.config.RemoteSettings
import com.custom.astrion.jellyfin.JellyfinClient
import com.custom.astrion.jellyfin.JellyfinProtocol
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Method
import fi.iki.elonen.NanoHTTPD.Response
import java.io.ByteArrayInputStream
import org.json.JSONArray
import org.json.JSONObject

/**
 * The web page's Jellyfin part (1.6.7), kept out of [ConfigServer]:
 *
 *  GET  /jellyfin        the server set (no key), its user, the client apps seen and their entities
 *  POST /jellyfin        host, key (empty: removed; absent: kept), user → saved
 *  POST /jellyfin-test   host, key → the server's name and users, when it answers with that key
 *  GET  /jellyfin-art    id, tag → that picture from the server, the key added here (entity
 *                        attributes and the browser's thumbnails never carry the key)
 */
class JellyfinRoutes(private val context: Context, private val onChanged: () -> Unit = {}) {
    fun serve(uri: String, session: IHTTPSession): Response? = when (uri) {
        "/jellyfin" -> when (session.method) {
            Method.GET -> status()
            Method.POST -> save(session)
            else -> error(Response.Status.METHOD_NOT_ALLOWED, "method not allowed")
        }
        "/jellyfin-test" -> if (session.method ==
            Method.POST
        ) {
            test(session)
        } else {
            error(Response.Status.METHOD_NOT_ALLOWED, "method not allowed")
        }
        "/jellyfin-art" -> art(session)
        else -> null
    }

    private fun json(status: Response.Status, body: JSONObject): Response =
        NanoHTTPD.newFixedLengthResponse(status, "application/json", body.toString())

    private fun error(status: Response.Status, message: String) = json(status, JSONObject().put("error", message))

    private fun params(session: IHTTPSession): Map<String, String> {
        session.parseBody(HashMap())
        return session.parameters.mapValues { it.value.firstOrNull().orEmpty() }
    }

    private fun status(): Response {
        val clients = JSONArray()
        RemoteSettings.jellyfinClients(context).forEach {
            clients.put(JSONObject().put("name", it.name).put("entityId", it.entityId).put("app", it.app))
        }
        return json(
            Response.Status.OK,
            JSONObject()
                .put("configured", RemoteSettings.jellyfinHost(context).isNotBlank() && RemoteSettings.jellyfinKey(context).isNotBlank())
                .put("host", RemoteSettings.jellyfinHost(context))
                .put("user", RemoteSettings.jellyfinUser(context))
                .put("clients", clients)
        )
    }

    private fun save(session: IHTTPSession): Response {
        val p = params(session)
        val host = p["host"].orEmpty().trim()
        if (host.isNotEmpty() && !HOST.matches(host)) return error(Response.Status.BAD_REQUEST, "invalid address")
        RemoteSettings.saveJellyfin(context, host, p["key"], p["user"])
        onChanged()
        return status()
    }

    private fun test(session: IHTTPSession): Response {
        val p = params(session)
        val host = p["host"].orEmpty().trim().ifBlank { RemoteSettings.jellyfinHost(context) }.trimEnd('/')
        val key = p["key"].orEmpty().trim().ifBlank { RemoteSettings.jellyfinKey(context) }
        if (!HOST.matches(host) || key.isBlank()) return error(Response.Status.BAD_REQUEST, "address and API key needed")
        val api = JellyfinClient(host, key)
        val name =
            JellyfinProtocol.serverName(api.get("/System/Info"))
                ?: return error(Response.Status.SERVICE_UNAVAILABLE, "no Jellyfin server answers at $host with this key")
        val users = JSONArray()
        JellyfinProtocol.users(api.get("/Users")).forEach {
            users.put(JSONObject().put("id", it.id).put("name", it.name).put("admin", it.admin))
        }
        return json(Response.Status.OK, JSONObject().put("ok", true).put("name", name).put("users", users))
    }

    private fun art(session: IHTTPSession): Response {
        val id = session.parameters["id"]?.firstOrNull().orEmpty()
        val tag = session.parameters["tag"]?.firstOrNull().orEmpty()
        val host = RemoteSettings.jellyfinHost(context)
        val key = RemoteSettings.jellyfinKey(context)
        val ours = ID.matches(id) && ID.matches(tag)
        if (!ours || host.isBlank() || key.isBlank()) return error(Response.Status.NOT_FOUND, "no such picture")
        val (bytes, type) = JellyfinClient(host, key).image(id, tag, ART_HEIGHT)
            ?: return error(Response.Status.NOT_FOUND, "Jellyfin didn't answer")
        return NanoHTTPD.newFixedLengthResponse(Response.Status.OK, type, ByteArrayInputStream(bytes), bytes.size.toLong())
    }

    /** A `haDevices` catalog entry per client app seen, so the builder's pickers list them. */
    fun reconcileHaDevices(rawJson: String): String {
        val clients = RemoteSettings.jellyfinClients(context)
        if (clients.isEmpty()) return rawJson
        val root = JSONObject(rawJson)
        val haDevices = root.optJSONArray("haDevices") ?: JSONArray()
        val ids = HashSet<String>()
        for (i in 0 until haDevices.length()) haDevices.optJSONObject(i)?.optString("entityId")?.let { ids += it }
        var changed = false
        clients.filter { it.entityId !in ids }.forEach { c ->
            haDevices.put(
                JSONObject()
                    .put("id", c.entityId.substringAfter('.'))
                    .put("domain", "media_player")
                    .put("entityId", c.entityId)
                    .put("name", c.name)
            )
            changed = true
        }
        if (!changed) return rawJson
        root.put("haDevices", haDevices)
        val result = root.toString()
        runCatching { DashboardLoader.configFile.writeText(result) }
        return result
    }

    private companion object {
        const val ART_HEIGHT = 480
        val ID = Regex("^[A-Za-z0-9-]{1,64}$")
        val HOST = Regex("^https?://[^\\s/]+(:\\d+)?(/[^\\s]*)?$")
    }
}
