package com.custom.astrion.epson

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Epson projectors: exact URLs, command mapping and `json_query` parsing. */
class EpsonProtocolTest {
    @Test
    fun `lens memories and presets are checked exactly`() {
        assertEquals("POPLP=08", EpsonProtocol.nativeCommand("poplp=08"))
        assertNull(EpsonProtocol.nativeCommand("POPLP=01X"))
        assertNull(EpsonProtocol.nativeCommand("POPLP=09"))
        assertEquals("IMGPRESET=05", EpsonProtocol.nativeCommand("IMGPRESET=05"))
        assertNull(EpsonProtocol.nativeCommand("IMGPRESET=045"))
    }

    @Test
    fun `exact directsend and query urls`() {
        assertEquals("http://192.168.0.101:80/cgi-bin/directsend?KEY=A1", EpsonProtocol.directUrl("192.168.0.101", 80, "KEY=A1"))
        assertEquals(
            "http://192.168.0.101:8080/cgi-bin/directsend?SOURCE=53",
            EpsonProtocol.directUrl("192.168.0.101", 8080, "SOURCE=53")
        )
        assertEquals(
            "http://192.168.0.101:80/cgi-bin/json_query?jsoncallback=PWR%3F%20",
            EpsonProtocol.queryUrl("192.168.0.101", 80, "PWR?")
        )
        assertEquals(
            "http://192.168.0.101:80/cgi-bin/json_query?jsoncallback=SOURCE%3F",
            EpsonProtocol.queryUrl("192.168.0.101", 80, "SOURCE?")
        )
        // The power query's trailing space is part of its callback.
        assertEquals(
            "http://192.168.0.101:80/cgi-bin/json_query?jsoncallback=PWR%3F%20",
            EpsonProtocol.queryUrl("192.168.0.101", 80, EpsonProtocol.POWER_QUERY)
        )
        // `IMPWR` goes to the Remote endpoint, everything else to directsend.
        assertEquals("/cgi-bin/Remote/directsend", EpsonProtocol.REMOTE_DIRECTSEND)
        assertEquals(
            "http://192.168.0.101:80/cgi-bin/Remote/directsend?IMPWR=ON",
            EpsonProtocol.remoteDirectUrl("192.168.0.101", 80, "IMPWR=ON")
        )
        assertEquals(
            "http://192.168.0.101:80/cgi-bin/Remote/directsend?IMPWR=ON",
            EpsonProtocol.commandUrl("192.168.0.101", 80, "IMPWR=ON")
        )
        assertEquals(
            "http://192.168.0.101:80/cgi-bin/Remote/directsend?IMPWR=OFF",
            EpsonProtocol.commandUrl("192.168.0.101", 80, "IMPWR=OFF")
        )
        assertEquals(
            "http://192.168.0.101:80/cgi-bin/directsend?KEY=6C",
            EpsonProtocol.commandUrl("192.168.0.101", 80, "KEY=6C")
        )
        assertEquals(
            "http://192.168.0.101:80/cgi-bin/directsend?KEY=A1",
            EpsonProtocol.commandUrl("192.168.0.101", 80, "KEY=A1")
        )
    }

    @Test
    fun `power is one on and a double off`() {
        assertEquals(listOf("IMPWR=ON"), EpsonProtocol.powerOnCommands())
        assertEquals(listOf("KEY=6C", "KEY=6C"), EpsonProtocol.powerOffCommands())
    }

    @Test
    fun `all four inputs keep status codes apart from request keys`() {
        assertEquals("KEY=4D", EpsonProtocol.sourceCommand("HDMI 1"))
        assertEquals("KEY=40", EpsonProtocol.sourceCommand("HDMI 2"))
        assertEquals("KEY=44", EpsonProtocol.sourceCommand("PC"))
        assertEquals("SOURCE=53", EpsonProtocol.sourceCommand("LAN"))
        // Status codes map tolerantly onto the same request keys.
        assertEquals("KEY=4D", EpsonProtocol.sourceCommand("30"))
        assertEquals("KEY=40", EpsonProtocol.sourceCommand("A0"))
        assertEquals("KEY=44", EpsonProtocol.sourceCommand("10"))
        assertEquals("KEY=44", EpsonProtocol.sourceCommand("20"))
        assertEquals("SOURCE=53", EpsonProtocol.sourceCommand("53"))
        assertNull(EpsonProtocol.sourceCommand("VGA"))
        assertNull(EpsonProtocol.sourceCommand(null))
        // And status replies back the other way.
        assertEquals("HDMI 1", EpsonProtocol.sourceName("30"))
        assertEquals("HDMI 2", EpsonProtocol.sourceName("A0"))
        assertEquals("PC", EpsonProtocol.sourceName("10"))
        assertEquals("PC", EpsonProtocol.sourceName("20"))
        assertEquals("LAN", EpsonProtocol.sourceName("53"))
        assertNull(EpsonProtocol.sourceName("41"))
        assertEquals(listOf("HDMI 1", "HDMI 2", "PC", "LAN"), EpsonProtocol.SOURCES)
    }

    @Test
    fun `lens memories are 01 through 08 only`() {
        assertEquals("POPLP=01", EpsonProtocol.lensCommand(1))
        assertEquals("POPLP=08", EpsonProtocol.lensCommand(8))
        assertEquals("PUSHLP=01", EpsonProtocol.lensSaveCommand(1))
        assertEquals("PUSHLP=08", EpsonProtocol.lensSaveCommand(8))
        assertNull(EpsonProtocol.lensCommand(0))
        assertNull(EpsonProtocol.lensCommand(9))
        assertNull(EpsonProtocol.lensSaveCommand(0))
        assertNull(EpsonProtocol.lensSaveCommand(9))
        assertEquals(1, EpsonProtocol.lensNumber("Lens 1"))
        assertEquals(8, EpsonProtocol.lensNumber("Lens 08"))
        assertNull(EpsonProtocol.lensNumber("Lens 9"))
        assertEquals(
            listOf("Lens 1", "Lens 2", "Lens 3", "Lens 4", "Lens 5", "Lens 6", "Lens 7", "Lens 8"),
            EpsonProtocol.LENS_OPTIONS
        )
    }

    @Test
    fun `native picture image and lens commands`() {
        listOf(
            "CMODE=06", "CMODE=0C", "CMODE=07", "CMODE=15", "CMODE=20", "CMODE=22",
            "IMGPRESET=00", "IMGPRESET=03", "IMGPRESET=05",
            "LUMINANCE=00", "LUMINANCE=01", "LUMINANCE=02",
            "IRIS=00", "IRIS=01", "IRIS=02",
            "POPLP=01", "PUSHLP=08", "KEY=A1", "KEY=6C", "KEY=3E", "SOURCE=53", "IMPWR=ON", "IMPWR=OFF"
        ).forEach {
            assertEquals(it, EpsonProtocol.nativeCommand(it))
            assertTrue(EpsonProtocol.isNativeCommand(it))
        }
        assertEquals("KEY=A1", EpsonProtocol.nativeCommand("key=a1"))
        assertEquals("IMPWR=ON", EpsonProtocol.nativeCommand("impwr=on"))
        listOf(
            "CMODE=00", "IMGPRESET=06", "LUMINANCE=03", "IRIS=03",
            "POPLP=00", "POPLP=09", "PUSHLP=00", "PUSHLP=09",
            "KEY=A", "KEY=A11", "KEY=GG", "SOURCE=5", "POPMEM=02%2009", "IMPWR=MAYBE", "IMPWR=1", "KEY"
        ).forEach { assertNull("expected $it to be rejected", EpsonProtocol.nativeCommand(it)) }
        assertTrue(
            EpsonProtocol.NATIVE_COMMANDS.containsAll(listOf("CMODE=22", "IMGPRESET=05", "IRIS=02", "POPLP=08", "IMPWR=ON"))
        )
    }

    @Test
    fun `remote card key names map to ESC VP21 keys`() {
        val expected =
            mapOf(
                "DPAD_UP" to "KEY=35", "UP" to "KEY=35",
                "DPAD_DOWN" to "KEY=36", "DOWN" to "KEY=36",
                "DPAD_LEFT" to "KEY=37", "LEFT" to "KEY=37",
                "DPAD_RIGHT" to "KEY=38", "RIGHT" to "KEY=38",
                "DPAD_CENTER" to "KEY=16", "OK" to "KEY=16", "ENTER" to "KEY=16", "SELECT" to "KEY=16",
                "BACK" to "KEY=05", "ESCAPE" to "KEY=05",
                "MENU" to "KEY=03", "SETTINGS" to "KEY=03",
                "HOME" to "KEY=04",
                "VOLUME_UP" to "KEY=56", "VOLUME_DOWN" to "KEY=57"
            )
        expected.forEach { (name, command) -> assertEquals(command, EpsonProtocol.commandOf(name)) }
        // KEYCODE_ prefix and case do not matter.
        assertEquals("KEY=35", EpsonProtocol.commandOf("KEYCODE_DPAD_UP"))
        assertEquals("KEY=56", EpsonProtocol.commandOf("volume_up"))
        // Native commands still pass through, unknown names do not.
        assertEquals("KEY=A1", EpsonProtocol.commandOf("KEY=A1"))
        assertEquals("POPLP=02", EpsonProtocol.commandOf("POPLP=02"))
        assertNull(EpsonProtocol.commandOf("CHANNEL_UP"))
        assertNull(EpsonProtocol.commandOf("POPLP=09"))
        // The mapped keys are offered on the remote entity.
        assertTrue(
            EpsonProtocol.NATIVE_COMMANDS.containsAll(
                listOf("KEY=35", "KEY=36", "KEY=37", "KEY=38", "KEY=16", "KEY=05", "KEY=03", "KEY=04", "KEY=56", "KEY=57")
            )
        )
    }

    private fun reply(query: String, reply: String, error: Boolean = false) =
        """{"projector": {"feature": {"name": "esc/vp21", "query": "$query", "reply": "$reply", "error": $error}}}"""

    @Test
    fun `PWR and SOURCE replies are read`() {
        // 01 normal/on and 02 warmup are on.
        assertTrue(EpsonProtocol.parsePower(reply("PWR? ", "01"))!!)
        assertTrue(EpsonProtocol.parsePower(reply("PWR? ", "02"))!!)
        // 00 standby, 03 cooldown, 04 standby (network on), 05 abnormal standby, 09 A/V standby are off.
        assertFalse(EpsonProtocol.parsePower(reply("PWR? ", "00"))!!)
        assertFalse(EpsonProtocol.parsePower(reply("PWR? ", "03"))!!)
        assertFalse(EpsonProtocol.parsePower(reply("PWR? ", "04"))!!)
        assertFalse(EpsonProtocol.parsePower(reply("PWR? ", "05"))!!)
        assertFalse(EpsonProtocol.parsePower(reply("PWR? ", "09"))!!)
        assertEquals("01", EpsonProtocol.parseQuery(reply("PWR? ", "01")))
        assertEquals("HDMI 2", EpsonProtocol.parseSource(reply("SOURCE?", "A0")))
        assertEquals("HDMI 1", EpsonProtocol.parseSource(reply("SOURCE?", "30")))
        assertEquals("PC", EpsonProtocol.parseSource(reply("SOURCE?", "10")))
        assertEquals("PC", EpsonProtocol.parseSource(reply("SOURCE?", "20")))
        assertEquals("LAN", EpsonProtocol.parseSource(reply("SOURCE?", "53")))
        // Field order does not matter.
        assertTrue(
            EpsonProtocol.parsePower("""{"projector":{"feature":{"error":false,"reply":"01","query":"PWR? ","name":"esc/vp21"}}}""")!!
        )
    }

    @Test
    fun `bad query answers are rejected`() {
        assertNull(EpsonProtocol.parsePower(reply("PWR? ", "ERR")))
        assertNull(EpsonProtocol.parsePower(reply("PWR? ", "01", error = true)))
        assertNull(EpsonProtocol.parseQuery("""{"projector": {"feature": {"name": "esc/vp21", "query": "PWR? "}}}"""))
        assertNull(EpsonProtocol.parseQuery("""{"projector": {}}"""))
        assertNull(EpsonProtocol.parseQuery("""{"other": {"feature": {"reply": "01"}}}"""))
        assertNull(EpsonProtocol.parseQuery("Could not get return location"))
        assertNull(EpsonProtocol.parsePower("Could not get return location"))
        assertNull(EpsonProtocol.parseQuery(null))
        assertNull(EpsonProtocol.parseQuery(""))
        assertNull(EpsonProtocol.parseQuery("not json"))
        assertNull(EpsonProtocol.parsePower(reply("PWR? ", "06")))
        assertNull(EpsonProtocol.parsePower(reply("PWR? ", "10")))
        assertNull(EpsonProtocol.parseSource(reply("SOURCE?", "ZZ")))
    }
}
