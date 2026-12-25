package com.custom.astrion.jellyfin

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class JellyfinProtocolTest {
    private val sessions =
        """
        [{"Id":"s1","DeviceId":"d-tv","DeviceName":"Sony TV","Client":"Android TV","SupportsRemoteControl":true,
          "PlayState":{"PositionTicks":1200000000,"IsPaused":true},
          "NowPlayingItem":{"Id":"e9","Name":"Le Duel","Type":"Episode","SeriesName":"Kaamelott","SeriesId":"s7",
            "SeriesPrimaryImageTag":"tag7","ParentIndexNumber":2,"IndexNumber":5,"RunTimeTicks":12000000000,"ImageTags":{"Primary":"own"}}},
         {"Id":"s2","DeviceId":"d-web","DeviceName":"Firefox","Client":"Jellyfin Web","SupportsRemoteControl":true}]
        """.trimIndent()

    private val art: (String, String) -> String = { id, tag -> "art/$id/$tag" }

    @Test
    fun `sessions as media players`() {
        val all = JellyfinProtocol.sessions(sessions)
        assertEquals(2, all.size)
        val tv = all.first()
        assertEquals("paused", JellyfinProtocol.stateOf(tv))
        assertEquals("idle", JellyfinProtocol.stateOf(all[1]))
        assertEquals("off", JellyfinProtocol.stateOf(null))
        val a = JellyfinProtocol.attributes("Sony TV", tv, "now", art)
        assertEquals("Le Duel", a["media_title"])
        assertEquals("Kaamelott", a["media_series_title"])
        assertEquals(2, a["media_season"])
        assertEquals("tvshow", a["media_content_type"])
        assertEquals("art/s7/tag7", a["entity_picture"])
        assertEquals(1200L, a["media_duration"])
        assertEquals(120L, a["media_position"])
    }

    @Test
    fun `services as requests`() {
        val tv = JellyfinProtocol.sessions(sessions).first()
        assertEquals(JfRequest("POST", "/Sessions/s1/Playing/PlayPause"), JellyfinProtocol.command("media_play_pause", emptyMap(), tv))
        assertEquals(
            JfRequest("POST", "/Sessions/s1/Playing/Seek?SeekPositionTicks=905000000"),
            JellyfinProtocol.command("media_seek", mapOf("seek_position" to 90.5), tv)
        )
        assertNull(JellyfinProtocol.command("volume_set", emptyMap(), tv))
        assertEquals(JfRequest("POST", "/Sessions/s1/Playing?playCommand=PlayNow&itemIds=m1"), JellyfinProtocol.play("s1", "m1"))
        assertEquals("m1", JellyfinProtocol.itemIdOf("jellyfin:m1"))
        assertNull(JellyfinProtocol.itemIdOf(JellyfinProtocol.ROOT))
    }

    @Test
    fun `library as Home Assistant's media browser lists it`() {
        val items =
            JellyfinProtocol.items(
                """{"Items":[{"Id":"m1","Name":"Spectre","Type":"Movie","ProductionYear":2015,"ImageTags":{"Primary":"t1"}},
                   {"Id":"sh","Name":"Kaamelott","Type":"Series","IsFolder":true},
                   {"Id":"lib","Name":"Films","Type":"CollectionFolder","IsFolder":true,"CollectionType":"movies"}],"TotalRecordCount":3}"""
            )
        val movie = JellyfinProtocol.browseItem(items[0], art)
        assertEquals("Spectre (2015)", (movie["title"] as JsonPrimitive).content)
        assertEquals("true", (movie["can_play"] as JsonPrimitive).content)
        assertEquals("art/m1/t1", (movie["thumbnail"] as JsonPrimitive).content)
        val show = JellyfinProtocol.browseItem(items[1], art)
        assertEquals("true", (show["can_expand"] as JsonPrimitive).content)
        assertEquals("false", (show["can_play"] as JsonPrimitive).content)
        val root = JellyfinProtocol.root(listOf(items[2]), listOf(items[0]), "Continue watching", art)
        val children = root["children"] as JsonArray
        assertEquals(JellyfinProtocol.RESUME, ((children[0] as JsonObject)["media_content_id"] as JsonPrimitive).content)
        assertEquals("jellyfin:lib", ((children[1] as JsonObject)["media_content_id"] as JsonPrimitive).content)
        assertEquals(
            listOf(JfUser("u1", "Aurélien", true)),
            JellyfinProtocol.users("""[{"Id":"u1","Name":"Aurélien","Policy":{"IsAdministrator":true}}]""")
        )
    }
}
