package com.custom.astrion.radio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioBrowserTest {
    @Test
    fun `the directory's answer`() {
        val text =
            """[{"stationuuid":"u1","name":" FIP ","url":"http://x/fip",""" +
                """"url_resolved":"https://icecast.radiofrance.fr/fip-hifi.aac",""" +
                """"favicon":"https://fip/logo.png","countrycode":"FR","codec":"AAC",""" +
                """"bitrate":192,"tags":"jazz,eclectic","lastcheckok":1},""" +
                """{"stationuuid":"u2","name":"Broken","url_resolved":"http://dead","lastcheckok":0},""" +
                """{"stationuuid":"u3","name":"No stream","url_resolved":"","url":""}]"""
        val stations = RadioBrowser.parse(text)
        assertEquals(1, stations.size)
        val fip = stations[0]
        assertEquals("FIP", fip.name)
        assertEquals("https://icecast.radiofrance.fr/fip-hifi.aac", fip.url)
        assertEquals("audio/aac", fip.mime)
        assertEquals(emptyList<RadioStation>(), RadioBrowser.parse("not json"))
    }

    @Test
    fun `paths and items`() {
        assertTrue(RadioBrowser.topPath("FR").contains("countrycode=FR"))
        assertTrue(RadioBrowser.searchPath("france inter").contains("name=france+inter"))
        assertTrue(RadioBrowser.searchPath("jazz", byTag = true).contains("tag=jazz"))
        val item = RadioBrowser.item(RadioStation("u1", "FIP", "https://s/fip", "https://l.png", codec = "MP3"))
        assertEquals("\"https://s/fip\"", item["media_content_id"].toString())
        assertEquals("\"audio/mpeg\"", item["media_content_type"].toString())
        val root = RadioBrowser.root("Popular radios (FR)")
        assertTrue(root.toString().contains(RadioBrowser.TOP))
    }
}
