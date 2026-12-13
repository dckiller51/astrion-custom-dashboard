package com.custom.astrion.denon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HeosOnlyTest {
    private val spec = DenonSpec("pma", "media_player.denon_salon", "Salon", heosOnly = true)

    private fun msg(line: String) = HeosProtocol.parse(line)!!

    private val inputs =
        HeosProtocol.inputs(
            msg(
                """{"heos":{"command":"browse/browse","result":"success","message":"sid=546978&returned=2&count=2"},""" +
                    """"payload":[{"container":"no","mid":"inputs/optical_in_1","type":"station",""" +
                    """"playable":"yes","name":"Optical In 1"},""" +
                    """{"container":"no","mid":"inputs/phono_in","type":"station","playable":"yes","name":"Phono In"}]}"""
            )
        )

    private val heos =
        HeosState(
            connected = true,
            pid = 7,
            playState = "play",
            nowPlaying = HeosProtocol.NowPlaying(null, null, null, null, "Optical In 1", "station", "inputs/optical_in_1"),
            model = "Denon PMA-900HNE",
            volume = 35,
            muted = false,
            inputs = inputs,
            favorites = listOf(HeosProtocol.Favorite("FIP", "http://fip.png"))
        )

    @Test
    fun `answers read`() {
        assertEquals(listOf("Optical In 1", "Phono In"), inputs.map { it.name })
        val devices =
            msg(
                """{"heos":{"command":"browse/browse","result":"success","message":"sid=1027&returned=1&count=1"},""" +
                    """"payload":[{"name":"Salon","image_url":"","type":"heos_server","sid":546978}]}"""
            )
        assertEquals(1027L, HeosProtocol.browsedSid(devices))
        assertEquals(listOf(546978L to "Salon"), HeosProtocol.inputContainers(devices))
    }

    @Test
    fun `a HEOS-only amplifier as a media player`() {
        val a = HeosOnly.media(spec, heos).attributes
        assertEquals("playing", HeosOnly.stateOf(heos))
        assertEquals(listOf("Optical In 1", "Phono In", "FIP"), a["source_list"])
        assertEquals("Optical In 1", a["source"])
        assertEquals(0.35, a["volume_level"])
        assertEquals("Optical In 1", a["media_title"])
        assertEquals("Denon PMA-900HNE", a["model"])
        assertEquals("off", HeosOnly.stateOf(HeosState()))
    }

    @Test
    fun `services as HEOS commands`() {
        val s = DenonState(reachable = true, on = true, heos = heos)
        assertEquals(listOf("heos:volume:50"), HeosOnly.services("volume_set", mapOf("volume_level" to 0.5), s))
        assertEquals(listOf("heos:mute:on"), HeosOnly.services("volume_mute", emptyMap(), s))
        assertEquals(listOf("heos:input:inputs/phono_in"), HeosOnly.services("select_source", mapOf("source" to "Phono In"), s))
        assertEquals(listOf("heos:preset:1"), HeosOnly.services("select_source", mapOf("source" to "FIP"), s))
        assertEquals(listOf("heos:pause"), HeosOnly.services("media_play_pause", emptyMap(), s))
        assertEquals(listOf("heos:input:inputs/optical_in_1"), HeosOnly.services("turn_on", emptyMap(), s))
        assertEquals(listOf("heos:volume_up"), HeosOnly.services("volume_up", emptyMap(), s))
        assertNull(HeosOnly.services("select_sound_mode", mapOf("sound_mode" to "MOVIE"), s))
        assertEquals(
            "heos://player/set_volume?pid=7&level=100\r\n",
            HeosProtocol.setVolume(7, 120)
        )
    }

    @Test
    fun `receiver keys over HEOS`() {
        val s = DenonState(reachable = true, on = true, heos = heos)
        assertEquals(listOf("heos:volume_up"), HeosOnly.remote("send_command", mapOf("command" to "MVUP"), s))
        assertEquals(
            listOf("heos:volume_down", "heos:volume_down"),
            HeosOnly.remote(
                "send_command",
                mapOf(
                    "command" to "VOLUME_DOWN",
                    "num_repeats" to 2
                ),
                s
            )
        )
        assertEquals(listOf("heos:mute:on"), HeosOnly.remote("send_command", mapOf("command" to "MUON"), s))
        assertEquals(listOf("heos:mute:on"), HeosOnly.remote("send_command", mapOf("command" to "MUTE"), s))
        assertEquals(listOf("heos:pause"), HeosOnly.remote("send_command", mapOf("command" to listOf("PLAY_PAUSE", "SIGAME")), s))
        assertNull(HeosOnly.remote("send_command", mapOf("command" to "MSMOVIE"), s))
    }
}
