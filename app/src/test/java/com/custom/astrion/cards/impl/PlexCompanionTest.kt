package com.custom.astrion.cards.impl

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlexCompanionTest {
    private fun obj(s: String) = Json.parseToJsonElement(s) as JsonObject

    private fun arr(s: String) = Json.parseToJsonElement(s) as JsonArray

    @Test
    fun theServersPlayers() {
        val players =
            PlexCompanion.parseClients(
                obj(
                    """{"MediaContainer":{"Server":[{"name":"Salon","machineIdentifier":"tv1","product":"Plex for Android (TV)",""" +
                        """"address":"192.168.1.50","port":"32500","protocol":"plex"}]}}"""
                )
            )
        assertEquals(listOf(PlexPlayer("Salon", "tv1", "Plex for Android (TV)", listOf("http://192.168.1.50:32500"))), players)
    }

    @Test
    fun theAccountsPlayersOnlyWithTheirLocalAddressFirst() {
        val players =
            PlexCompanion.parseResources(
                arr(
                    """[{"name":"Serveur","clientIdentifier":"srv","provides":"server"},""" +
                        """{"name":"Samsung TV","clientIdentifier":"tv2","product":"Plex for Samsung","provides":"client,player",""" +
                        """"connections":[{"uri":"https://1-2-3-4.plex.direct:32500","local":false},""" +
                        """{"uri":"http://192.168.1.60:32500","local":true}]}]"""
                )
            )
        assertEquals(1, players.size)
        assertEquals("tv2", players[0].id)
        assertEquals("http://192.168.1.60:32500", players[0].uris.first())
    }

    @Test
    fun aPlayerInBothListsKeepsAllItsAddresses() {
        val a = listOf(PlexPlayer("TV", "x", "", listOf("http://a")))
        val b = listOf(PlexPlayer("TV", "x", "", listOf("http://b", "http://a")))
        assertEquals(listOf("http://a", "http://b"), PlexCompanion.merge(a, b).single().uris)
    }

    @Test
    fun foundByIdThenNameThenPartOfIt() {
        val players = listOf(PlexPlayer("Plex for Samsung TV 2025", "s1", "", emptyList()), PlexPlayer("Salon", "s2", "", emptyList()))
        assertEquals("s2", PlexCompanion.find(players, "s2")?.id)
        assertEquals("s2", PlexCompanion.find(players, "salon")?.id)
        assertEquals("s1", PlexCompanion.find(players, "samsung")?.id)
        assertNull(PlexCompanion.find(players, "Shield"))
        val box = listOf(PlexPlayer("Boîtier TV Xiaomi", "x1", "Plex for Android (TV)", emptyList()))
        assertEquals("x1", PlexCompanion.find(box, "media_player.plex_plex_for_android_tv_boitier_tv_xiaomi")?.id)
        // The tester's own entity: Home Assistant dropped the "î".
        assertEquals("x1", PlexCompanion.find(box, "media_player.plex_plex_for_android_tv_bo_tier_tv_xiaomi")?.id)
    }

    @Test
    fun theQueries() {
        assertEquals("42", PlexCompanion.queueId("""{"MediaContainer":{"playQueueID":42}}"""))
        val q = PlexCompanion.queueQuery("abc", "123")
        assertTrue(q, q.contains("uri=server%3A%2F%2Fabc%2Fcom.plexapp.plugins.library%2Flibrary%2Fmetadata%2F123"))
        val play = PlexCompanion.playQuery("123", "abc", "http://192.168.1.10:32400", "tok", "42", 7)
        assertTrue(play, play.contains("key=%2Flibrary%2Fmetadata%2F123"))
        assertTrue(play, play.contains("address=192.168.1.10") && play.contains("port=32400") && play.contains("protocol=http"))
        assertTrue(play, play.contains("containerKey=%2FplayQueues%2F42%3Fown%3D1%26window%3D200"))
        assertTrue(play, play.contains("machineIdentifier=abc") && play.contains("commandID=7"))
    }

    @Test
    fun aPlayerFoundOnTheNetwork() {
        val answer =
            "HTTP/1.0 200 OK\r\nContent-Type: plex/media-player\r\nResource-Identifier: abc-xiaomi\r\n" +
                "Name: Boîtier TV Xiaomi\r\nPort: 32500\r\nProduct: Plex for Android (TV)\r\n\r\n"
        assertEquals(
            PlexPlayer("Boîtier TV Xiaomi", "abc-xiaomi", "Plex for Android (TV)", listOf("http://192.168.1.70:32500")),
            PlexCompanion.parseGdm(answer, "192.168.1.70")
        )
        assertNull(PlexCompanion.parseGdm("HTTP/1.0 404 Not Found\r\n", "192.168.1.70"))
    }
}
