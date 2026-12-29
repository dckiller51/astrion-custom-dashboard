package com.custom.astrion.epson

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Epson projectors: entity attributes and service commands. */
class EpsonEntityTest {
    private val spec = EpsonSpec("cinema", "media_player.epson_cinema", "Cinema")
    private val on = EpsonState(reachable = true, on = true, source = "HDMI 2", muted = true, lensMemory = 3)

    @Test
    fun `spec derives remote and lens-memory select`() {
        assertEquals("remote.epson_cinema", spec.remoteEntityId)
        assertEquals("select.epson_cinema_lens_memory", spec.lensMemoryEntityId)
    }

    @Test
    fun `media player attributes`() {
        val m = EpsonEntityMapper.media(spec, on)
        assertEquals("media_player.epson_cinema", m.entityId)
        assertEquals("on", m.state)
        assertEquals("Cinema", m.attributes["friendly_name"])
        assertEquals("projector", m.attributes["device_class"])
        assertEquals("Epson", m.attributes["manufacturer"])
        // turn_on 128, turn_off 256, select_source 2048, mute 8.
        assertEquals(128 or 256 or 2048 or 8, m.attributes["supported_features"])
        assertEquals(listOf("HDMI 1", "HDMI 2", "PC", "LAN"), m.attributes["source_list"])
        assertEquals("HDMI 2", m.attributes["source"])
        assertEquals(true, m.attributes["is_volume_muted"])
        val off = EpsonEntityMapper.media(spec, EpsonState())
        assertEquals("off", off.state)
        assertFalse(off.attributes.containsKey("source"))
        assertFalse(off.attributes.containsKey("is_volume_muted"))
        assertEquals(listOf("HDMI 1", "HDMI 2", "PC", "LAN"), off.attributes["source_list"])
    }

    @Test
    fun `remote and select attributes`() {
        val r = EpsonEntityMapper.remote(spec, on)
        assertEquals("remote.epson_cinema", r.entityId)
        assertEquals("on", r.state)
        assertEquals("HDMI 2", r.attributes["current_activity"])
        @Suppress("UNCHECKED_CAST")
        val commands = r.attributes["commands_list"] as List<String>
        assertTrue(
            "POPLP=01" in commands &&
                "PUSHLP=08" in commands &&
                "KEY=A1" in commands &&
                "CMODE=07" in commands &&
                "IMPWR=ON" in commands
        )
        assertEquals("off", EpsonEntityMapper.remote(spec, EpsonState()).state)

        val s = EpsonEntityMapper.select(spec, on)
        assertEquals("select.epson_cinema_lens_memory", s.entityId)
        assertEquals("Lens 3", s.state)
        assertEquals("Cinema Lens Memory", s.attributes["friendly_name"])
        assertEquals(EpsonProtocol.LENS_OPTIONS, s.attributes["options"])
        assertEquals("unknown", EpsonEntityMapper.select(spec, EpsonState()).state)
    }

    @Test
    fun `media services`() {
        assertEquals(listOf("IMPWR=ON"), EpsonServices.media("turn_on", emptyMap(), on))
        // Power off is both KEY=6C, as one atomic list.
        assertEquals(listOf("KEY=6C", "KEY=6C"), EpsonServices.media("turn_off", emptyMap(), on))
        assertEquals(listOf("KEY=6C", "KEY=6C"), EpsonServices.media("toggle", emptyMap(), on))
        assertEquals(listOf("IMPWR=ON"), EpsonServices.media("toggle", emptyMap(), EpsonState()))
        assertEquals(listOf("KEY=4D"), EpsonServices.media("select_source", mapOf("source" to "HDMI 1"), on))
        assertEquals(listOf("KEY=44"), EpsonServices.media("select_source", mapOf("source" to "pc"), on))
        assertEquals(listOf("SOURCE=53"), EpsonServices.media("play_media", mapOf("media_content_id" to "LAN"), on))
        assertNull(EpsonServices.media("select_source", mapOf("source" to "VGA"), on))
        // Mute is a toggle: only sent when it would reach the asked state.
        assertEquals(listOf("KEY=3E"), EpsonServices.media("volume_mute", mapOf("is_volume_muted" to false), on))
        assertEquals(emptyList<String>(), EpsonServices.media("volume_mute", mapOf("is_volume_muted" to true), on))
        assertEquals(listOf("KEY=3E"), EpsonServices.media("volume_mute", emptyMap(), on.copy(muted = false)))
        // No volume beyond mute.
        assertNull(EpsonServices.media("volume_up", emptyMap(), on))
        assertNull(EpsonServices.media("volume_set", mapOf("volume_level" to 0.5), on))
        assertNull(EpsonServices.media("media_play", emptyMap(), on))
    }

    @Test
    fun `remote send_command validates and repeats`() {
        // Backwards compatibility: the old power-on key now powers on as IMPWR=ON.
        assertEquals(listOf("IMPWR=ON"), EpsonServices.remote("send_command", mapOf("command" to "KEY=A1"), on))
        assertEquals(listOf("IMPWR=ON"), EpsonServices.remote("send_command", mapOf("command" to "IMPWR=ON"), on))
        assertEquals(listOf("IMPWR=OFF"), EpsonServices.remote("send_command", mapOf("command" to "IMPWR=OFF"), on))
        assertEquals(
            listOf("POPLP=01", "CMODE=07"),
            EpsonServices.remote("send_command", mapOf("command" to listOf("POPLP=01", "CMODE=07", "POPLP=09", "NOPE")), on)
        )
        assertEquals(
            listOf("KEY=3E", "KEY=3E"),
            EpsonServices.remote("send_command", mapOf("command" to "KEY=3E", "num_repeats" to 2), on)
        )
        // Repeats are coerced to 1..20.
        assertEquals(20, EpsonServices.remote("send_command", mapOf("command" to "KEY=3E", "num_repeats" to 99), on)!!.size)
        assertEquals(1, EpsonServices.remote("send_command", mapOf("command" to "KEY=3E", "num_repeats" to 0), on)!!.size)
        assertEquals(listOf("KEY=6C", "KEY=6C"), EpsonServices.remote("turn_off", emptyMap(), on))
        assertEquals(listOf("KEY=6C", "KEY=6C"), EpsonServices.remote("send_command", mapOf("command" to "POWER_OFF"), on))
        // The native KEY=6C command is the power-off too: it expands to both
        // requests, not one, and the registry gaps the pair.
        val powerOff = EpsonServices.remote("send_command", mapOf("command" to "KEY=6C"), on)!!
        assertEquals(listOf("KEY=6C", "KEY=6C"), powerOff)
        assertEquals(EpsonRegistry.POWER_OFF_GAP_MS, EpsonRegistry.commandGapMs(powerOff[0], powerOff[1]))
        assertEquals(EpsonRegistry.COMMAND_GAP_MS, EpsonRegistry.commandGapMs("KEY=A1", "KEY=6C"))
        assertEquals(EpsonRegistry.COMMAND_GAP_MS, EpsonRegistry.commandGapMs(null, "KEY=6C"))
        // Other native KEY commands stay single (KEY=A1 aside: it maps to IMPWR=ON above).
        assertEquals(listOf("KEY=3E"), EpsonServices.remote("send_command", mapOf("command" to "KEY=3E"), on))
        assertEquals(listOf("KEY=4D"), EpsonServices.remote("send_command", mapOf("command" to "KEY=4D"), on))
    }

    @Test
    fun `remote send_command maps TV and media remote key names`() {
        // TV remote card: D-pad and system keys.
        assertEquals(listOf("KEY=35"), EpsonServices.remote("send_command", mapOf("command" to "DPAD_UP"), on))
        assertEquals(listOf("KEY=36"), EpsonServices.remote("send_command", mapOf("command" to "DPAD_DOWN"), on))
        assertEquals(listOf("KEY=37"), EpsonServices.remote("send_command", mapOf("command" to "DPAD_LEFT"), on))
        assertEquals(listOf("KEY=38"), EpsonServices.remote("send_command", mapOf("command" to "DPAD_RIGHT"), on))
        assertEquals(listOf("KEY=16"), EpsonServices.remote("send_command", mapOf("command" to "DPAD_CENTER"), on))
        assertEquals(listOf("KEY=16"), EpsonServices.remote("send_command", mapOf("command" to "KEYCODE_OK"), on))
        assertEquals(listOf("KEY=05"), EpsonServices.remote("send_command", mapOf("command" to "BACK"), on))
        assertEquals(listOf("KEY=03"), EpsonServices.remote("send_command", mapOf("command" to "MENU"), on))
        assertEquals(listOf("KEY=04"), EpsonServices.remote("send_command", mapOf("command" to "HOME"), on))
        // Media remote card: volume keys are projector keys, not media_player volume.
        assertEquals(listOf("KEY=56"), EpsonServices.remote("send_command", mapOf("command" to "VOLUME_UP"), on))
        assertEquals(listOf("KEY=57"), EpsonServices.remote("send_command", mapOf("command" to "VOLUME_DOWN"), on))
        assertEquals(
            listOf("KEY=35", "KEY=56", "KEY=57", "KEY=36"),
            EpsonServices.remote(
                "send_command",
                mapOf("command" to listOf("UP", "VOLUME_UP", "VOLUME_DOWN", "DOWN", "CHANNEL_UP")),
                on
            )
        )
        // Repeats apply to mapped keys too.
        assertEquals(
            listOf("KEY=56", "KEY=56"),
            EpsonServices.remote("send_command", mapOf("command" to "VOLUME_UP", "num_repeats" to 2), on)
        )
    }

    @Test
    fun `select service recalls a lens memory`() {
        assertEquals(listOf("POPLP=01"), EpsonServices.select("select_option", mapOf("option" to "Lens 1"), on))
        assertEquals(listOf("POPLP=08"), EpsonServices.select("select_option", mapOf("option" to "Lens 8"), on))
        assertNull(EpsonServices.select("select_option", mapOf("option" to "Lens 9"), on))
        assertNull(EpsonServices.select("select_option", mapOf("option" to "Lens 0"), on))
        assertNull(EpsonServices.select("other", mapOf("option" to "Lens 1"), on))
    }
}
