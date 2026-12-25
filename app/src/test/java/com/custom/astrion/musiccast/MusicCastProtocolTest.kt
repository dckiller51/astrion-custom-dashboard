package com.custom.astrion.musiccast

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MusicCastProtocolTest {
    private val features =
        """
        {"response_code":0,
         "system":{"input_list":[{"id":"net_radio","play_info_type":"netusb"},{"id":"spotify","play_info_type":"netusb"},
                                 {"id":"hdmi1","play_info_type":"none"},{"id":"tuner","play_info_type":"tuner"}]},
         "zone":[{"id":"main","func_list":["power","volume","mute","sound_program"],
                  "input_list":["hdmi1","net_radio","spotify","tuner"],"sound_program_list":["straight","7ch_stereo"],
                  "range_step":[{"id":"volume","min":0,"max":161,"step":1}]},
                 {"id":"zone2","func_list":["power","volume"],"input_list":["net_radio","tuner"],
                  "range_step":[{"id":"volume","min":0,"max":60,"step":1}]}]}
        """.trimIndent()
    private val names =
        """
        {"response_code":0,"zone_list":[{"id":"main","text":"Salon"},{"id":"zone2","text":"Cuisine"}],
         "input_list":[{"id":"hdmi1","text":"Freebox"},{"id":"net_radio","text":"Net Radio"}],
         "sound_program_list":[{"id":"7ch_stereo","text":"7ch Stereo"}]}
        """.trimIndent()
    private val spec = MusicCastSpec("rx", "media_player.musiccast_salon", "Ampli", "192.168.1.40")

    private fun state(input: String = "net_radio", playback: String = "play") = MusicCastState(
        reachable = true,
        model = "RX-V6A",
        features = MusicCastProtocol.features(features),
        names = MusicCastProtocol.names(names),
        zones =
        mapOf(
            "main" to
                MusicCastProtocol.status(
                    """{"response_code":0,"power":"on","volume":80,"max_volume":161,"mute":false,""" +
                        """"input":"$input","sound_program":"7ch_stereo"}"""
                )!!,
            "zone2" to MusicCastProtocol.status("""{"response_code":0,"power":"standby","volume":20,"mute":false,"input":"tuner"}""")!!
        ),
        play =
        MusicCastProtocol.play(
            """{"response_code":0,"input":"net_radio","playback":"$playback","repeat":"off","shuffle":"off","play_time":12,"total_time":0,
               "artist":"","album":"FIP","track":"Jazz à FIP","albumart_url":"/YamahaRemoteControl/AlbumART/AlbumART1.jpg"}""",
            "192.168.1.40"
        ),
        playAt = 0L,
        presets = MusicCastProtocol.presets(
            """{"response_code":0,"preset_info":[{"input":"net_radio","text":"FIP"},{"input":"unknown","text":""}]}"""
        )
    )

    @Test
    fun `a device's answers read`() {
        assertEquals("RX-V6A", MusicCastProtocol.model("""{"response_code":0,"model_name":"RX-V6A"}"""))
        assertNull(MusicCastProtocol.model("""{"response_code":3}"""))
        val f = MusicCastProtocol.features(features)!!
        assertEquals(listOf("main", "zone2"), f.zones.map { it.id })
        assertEquals(setOf("net_radio", "spotify"), f.netInputs)
        assertEquals(listOf(MusicCastPreset(1, "FIP", "net_radio")), state().presets)
        assertEquals("http://192.168.1.40/YamahaRemoteControl/AlbumART/AlbumART1.jpg", state().play?.art)
    }

    @Test
    fun `zones as media players`() {
        val s = state()
        assertEquals("playing", MusicCastProtocol.stateOf(s, "main"))
        assertEquals("off", MusicCastProtocol.stateOf(s, "zone2"))
        assertEquals("on", MusicCastProtocol.stateOf(state(input = "hdmi1"), "main"))
        val a = MusicCastProtocol.attributes(spec, s, "main") { "t$it" }
        assertEquals("Ampli", a["friendly_name"])
        assertEquals("Net Radio", a["source"])
        // 1.6.7: the presets are in Browse, not among the inputs.
        assertEquals(listOf("Freebox", "Net Radio", "spotify", "tuner"), a["source_list"])
        val first = (MusicCastProtocol.browse(spec, s, "main")!!["children"] as JsonArray)[0] as JsonObject
        assertEquals("presets:1", (first["media_content_id"] as JsonPrimitive).content)
        assertEquals("FIP", (first["title"] as JsonPrimitive).content)
        assertEquals(80.0 / 161, a["volume_level"])
        assertEquals("7ch Stereo", a["sound_mode"])
        assertEquals("Jazz à FIP", a["media_title"])
        assertEquals("t0", a["media_position_updated_at"])
        assertEquals("Ampli Cuisine", MusicCastProtocol.attributes(spec, s, "zone2") { "" }["friendly_name"])
        assertEquals("media_player.musiccast_salon_zone2", spec.entityOf("zone2"))
    }

    @Test
    fun `services as requests`() {
        val s = state()
        assertEquals(listOf("main/setPower?power=standby"), MusicCastProtocol.service("turn_off", emptyMap(), s, "main"))
        assertEquals(listOf("zone2/setPower?power=on"), MusicCastProtocol.service("toggle", emptyMap(), s, "zone2"))
        assertEquals(listOf("main/setVolume?volume=81"), MusicCastProtocol.service("volume_set", mapOf("volume_level" to 0.5), s, "main"))
        assertEquals(listOf("main/setMute?enable=true"), MusicCastProtocol.service("volume_mute", emptyMap(), s, "main"))
        assertEquals(
            listOf("main/setInput?input=hdmi1"),
            MusicCastProtocol.service("select_source", mapOf("source" to "Freebox"), s, "main")
        )
        assertEquals(
            listOf("netusb/recallPreset?zone=main&num=1"),
            MusicCastProtocol.service("select_source", mapOf("source" to "FIP"), s, "main")
        )
        assertEquals(
            listOf("netusb/recallPreset?zone=main&num=2"),
            MusicCastProtocol.service("play_media", mapOf("media_content_id" to "presets:2"), s, "main")
        )
        assertEquals(
            listOf("main/setSoundProgram?program=straight"),
            MusicCastProtocol.service(
                "select_sound_mode",
                mapOf(
                    "sound_mode" to "straight"
                ),
                s,
                "main"
            )
        )
        // Net radio: a station stops rather than pauses, and next goes to the next preset.
        assertEquals(listOf("netusb/setPlayback?playback=stop"), MusicCastProtocol.service("media_play_pause", emptyMap(), s, "main"))
        assertEquals(listOf("netusb/recallPreset?zone=main&num=1"), MusicCastProtocol.service("media_next_track", emptyMap(), s, "main"))
        val spotify = s.copy(
            zones = s.zones + ("main" to s.zones.getValue("main").copy(input = "spotify")),
            play = s.play?.copy(input = "spotify")
        )
        assertEquals(
            listOf("netusb/setPlayback?playback=pause"),
            MusicCastProtocol.service("media_play_pause", emptyMap(), spotify, "main")
        )
        assertEquals(listOf("netusb/setPlayback?playback=next"), MusicCastProtocol.service("media_next_track", emptyMap(), spotify, "main"))
        assertEquals(List(2) { "netusb/toggleRepeat" }, MusicCastProtocol.service("repeat_set", mapOf("repeat" to "all"), s, "main"))
        assertEquals(emptyList<String>(), MusicCastProtocol.service("shuffle_set", mapOf("shuffle" to false), s, "main"))
        assertNull(MusicCastProtocol.service("select_source", mapOf("source" to "Nowhere"), s, "main"))
    }
}
