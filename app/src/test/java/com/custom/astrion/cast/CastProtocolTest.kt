package com.custom.astrion.cast

import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CastProtocolTest {
    private val spec = CastSpec("media_player.cast_salon", "Salon", "abc", "192.168.1.60")

    @Test
    fun `a frame goes out and comes back`() {
        val m = CastProtocol.getStatus(7)
        val frame = CastProtocol.encode(m)
        val length = CastProtocol.frameLength(frame.copyOfRange(0, 4))
        assertEquals(frame.size - 4, length)
        assertEquals(m, CastProtocol.decode(frame.copyOfRange(4, frame.size)))
        // A long payload: its length takes several bytes.
        val long = CastMessage("a", "b", "c", "x".repeat(300))
        val f2 = CastProtocol.encode(long)
        assertEquals(long, CastProtocol.decode(f2.copyOfRange(4, f2.size)))
    }

    @Test
    fun `broken frames are refused`() {
        assertNull(CastProtocol.frameLength(byteArrayOf(0x7F, 0, 0, 0)))
        assertNull(CastProtocol.frameLength(byteArrayOf(0, 0, 0, 0)))
        assertNull(CastProtocol.decode(byteArrayOf(0x12, 0x50, 0x41)))
    }

    @Test
    fun `the receiver's status`() {
        val r =
            CastProtocol.receiver(
                """{"type":"RECEIVER_STATUS","requestId":1,"status":{"applications":[{"appId":"233637DE","displayName":"YouTube",""" +
                    """"sessionId":"s1","transportId":"t1","statusText":"YouTube",""" +
                    """"namespaces":[{"name":"urn:x-cast:com.google.cast.media"}]}],""" +
                    """"volume":{"level":0.35,"muted":false}}}"""
            )!!
        assertEquals(0.35, r.volume!!, 0.001)
        assertEquals(false, r.muted)
        assertEquals("YouTube", r.app!!.name)
        assertTrue(r.app!!.media)
        assertEquals("t1", r.app!!.transportId)
        // Nothing running.
        val idle = CastProtocol.receiver("""{"type":"RECEIVER_STATUS","status":{"volume":{"level":0.2,"muted":true}}}""")!!
        assertNull(idle.app)
        assertNull(CastProtocol.receiver("""{"type":"PONG"}"""))
    }

    @Test
    fun `what plays`() {
        val m =
            CastProtocol.media(
                """{"type":"MEDIA_STATUS","status":[{"mediaSessionId":3,"playerState":"PLAYING","currentTime":61.5,""" +
                    """"media":{"duration":3600,"contentType":"video/mp4","metadata":{"title":"Corpore Sano","seriesTitle":"Kaamelott",""" +
                    """"season":4,"episode":86,"images":[{"url":"http://img/1.jpg"}]}}}]}"""
            )!!
        assertEquals(3, m.mediaSessionId)
        assertEquals("Kaamelott", m.series)
        val a = CastProtocol.attributes(spec, CastReceiver(0.5, false, app()), m, "now")
        assertEquals("Corpore Sano", a["media_title"])
        assertEquals("tvshow", a["media_content_type"])
        assertEquals(3600L, a["media_duration"])
        assertEquals(61L, a["media_position"])
        assertEquals("http://img/1.jpg", a["entity_picture"])
        assertEquals("playing", CastProtocol.stateOf(true, CastReceiver(app = app()), m))
        assertTrue(CastProtocol.mediaEnded("""{"type":"MEDIA_STATUS","status":[]}"""))
        assertNull(CastProtocol.media("""{"type":"MEDIA_STATUS","status":[]}"""))
    }

    private fun app(id: String = "233637DE") = CastApp(id, "YouTube", "s1", "t1", "YouTube", true)

    @Test
    fun `states`() {
        assertEquals("unavailable", CastProtocol.stateOf(false, null, null))
        assertEquals("off", CastProtocol.stateOf(true, CastReceiver(), null))
        assertEquals("off", CastProtocol.stateOf(true, CastReceiver(app = app(CastProtocol.BACKDROP_APP)), null))
        assertEquals("on", CastProtocol.stateOf(true, CastReceiver(app = app()), null))
        assertEquals("paused", CastProtocol.stateOf(true, CastReceiver(app = app()), CastMedia(1, "PAUSED")))
    }

    @Test
    fun `services`() {
        assertEquals(CastCommand.Media("PAUSE"), CastProtocol.service("media_pause", emptyMap()))
        assertEquals(
            CastCommand.Media("SEEK", mapOf("currentTime" to 90.0)),
            CastProtocol.service("media_seek", mapOf("seek_position" to JsonPrimitive(90)))
        )
        assertEquals(CastCommand.Volume(0.4), CastProtocol.service("volume_set", mapOf("volume_level" to JsonPrimitive(0.4))))
        assertEquals(CastCommand.Quit, CastProtocol.service("turn_off", emptyMap()))
        assertEquals(
            CastCommand.PlayUrl("http://h/a.mp3", "audio/mpeg"),
            CastProtocol.service(
                "play_media",
                mapOf(
                    "media_content_id" to JsonPrimitive("http://h/a.mp3"),
                    "media_content_type" to JsonPrimitive("music")
                )
            )
        )
        assertNull(CastProtocol.service("play_media", mapOf("media_content_id" to JsonPrimitive("plex://x/1"))))
        assertEquals(0.55, CastProtocol.stepped(0.5, true), 0.001)
        assertEquals(0.0, CastProtocol.stepped(0.02, false), 0.001)
        assertFalse(app().idle)
    }

    @Test
    fun `a Plex item cast to Plex's receiver`() {
        val item = CastPlexItem("srv", "http", "192.168.1.10", 32400, "tok", "41632", "77")
        val m = CastProtocol.plexLoad("t-plex", "sess", 5, item)
        assertEquals(CastProtocol.NS_MEDIA, m.namespace)
        assertEquals("t-plex", m.destination)
        val p = m.payload
        assertTrue(p, "\"contentId\":\"/library/metadata/41632\"" in p)
        assertTrue(p, "\"containerKey\":\"/playQueues/77?own=1&window=200\"" in p)
        assertTrue(p, "\"address\":\"192.168.1.10\"" in p && "\"accessToken\":\"tok\"" in p && "\"sessionId\":\"sess\"" in p)
    }

    @Test
    fun `a radio loaded with its name and logo`() {
        val m = CastProtocol.load("t", "https://s/fip.aac", "audio/aac", 3, title = "FIP", image = "https://l.png", live = true)
        assertTrue(m.payload, "\"streamType\":\"LIVE\"" in m.payload)
        assertTrue(m.payload, "\"title\":\"FIP\"" in m.payload && "\"url\":\"https://l.png\"" in m.payload)
        assertEquals(CastCommand.Wake, CastProtocol.service("turn_on", emptyMap()))
    }

    @Test
    fun `a radio keeps its name and logo through status updates`() {
        val first = CastMedia(4, "BUFFERING", title = "FUN Radio", image = "https://l.png", contentType = "audio/mpeg")
        val update = CastMedia(4, "PLAYING", position = 12.0)
        val merged = CastProtocol.merge(first, update)!!
        assertEquals("PLAYING", merged.playerState)
        assertEquals("FUN Radio", merged.title)
        assertEquals("https://l.png", merged.image)
        assertEquals(update, CastProtocol.merge(first.copy(mediaSessionId = 5), update))
        val bare = CastProtocol.withStation(update, "RTL", "https://rtl.png")!!
        assertEquals("RTL", bare.title)
        assertEquals("https://rtl.png", bare.image)
        val a = CastProtocol.attributes(CastSpec("media_player.nest", "Nest", "id", "h"), CastReceiver(0.5, false, app()), bare, "now")
        assertEquals("music", a["media_content_type"])
        assertEquals("https://rtl.png", a["entity_picture"])
        assertNull(CastProtocol.withStation(null, "RTL", null))
    }
}
