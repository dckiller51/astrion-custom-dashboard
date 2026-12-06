package com.custom.astrion.plex

import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlexPlayerStateTest {
    private val body =
        """
        {"MediaContainer":{"size":2,"Metadata":[
          {"ratingKey":"41580","type":"movie","title":"007 Spectre","thumb":"/library/metadata/41580/thumb/1",
           "duration":8880000,"viewOffset":221000,
           "Player":{"title":"TV 2025","machineIdentifier":"samsung-1","product":"Plex for Samsung","state":"paused"}},
          {"ratingKey":"900","type":"episode","title":"Le Duel","grandparentTitle":"Kaamelott","parentIndex":2,"index":5,
           "thumb":"/e.jpg","grandparentThumb":"/show.jpg",
           "Player":{"title":"Boîtier TV Xiaomi","machineIdentifier":"mi-1","product":"Plex for Android (TV)","state":"playing"}}
        ]}}
        """.trimIndent()

    @Test
    fun `sessions read with their player`() {
        val all = PlexPlayerState.parse(body)
        assertEquals(2, all.size)
        val tv = PlexPlayerState.of(all, "TV 2025")!!
        assertEquals("007 Spectre", tv.title)
        assertEquals("paused", PlexPlayerState.stateOf(tv))
        val mi = PlexPlayerState.of(all, "media_player.plex_plex_for_android_tv_boitier_tv_xiaomi")!!
        assertEquals("Kaamelott", mi.series)
        assertEquals("/show.jpg", mi.thumb)
        assertNull(PlexPlayerState.of(all, "Salon Shield"))
        assertEquals("007 Spectre", PlexPlayerState.of(all, "Samsung salon", knownId = "samsung-1")?.title)
        assertEquals("idle", PlexPlayerState.stateOf(null))
        assertEquals("media_player.astrion_plex_boitier_tv_xiaomi", PlexPlayerState.entityId("Boîtier TV Xiaomi"))
    }

    @Test
    fun `attributes as a media player says them`() {
        val tv = PlexPlayerState.parse(body).first()
        val a = PlexPlayerState.attributes("TV 2025", tv, "now") { "art:$it" }
        assertEquals("Plex", a["app_name"])
        assertEquals("movie", a["media_content_type"])
        assertEquals(8880L, a["media_duration"])
        assertEquals(221L, a["media_position"])
        assertEquals("art:/library/metadata/41580/thumb/1", a["entity_picture"])
        assertNull(PlexPlayerState.attributes("TV 2025", null, null) { it }["media_title"])
    }

    @Test
    fun `services as Plex remote control commands`() {
        val tv = PlexPlayerState.parse(body).first()
        assertEquals(PlexCommand("play", mapOf("type" to "video")), PlexPlayerState.command("media_play_pause", emptyMap(), tv))
        val seek = PlexPlayerState.command("media_seek", mapOf("seek_position" to JsonPrimitive(90.5)), tv)!!
        assertEquals("90500", seek.params["offset"])
        assertEquals(90500L, PlexPlayerState.after(tv, seek)?.offsetMs)
        assertEquals("playing", PlexPlayerState.after(tv, PlexCommand("play"))?.state)
        assertNull(PlexPlayerState.after(tv, PlexCommand("stop")))
        assertNull(PlexPlayerState.command("volume_set", emptyMap(), tv))
    }
}
