package com.custom.astrion.cards.impl

import org.junit.Assert.assertEquals
import org.junit.Test

class PlexPlaybackTest {
    @Test
    fun aPlexIntegrationClientGetsTheMediaBrowsersLink() {
        // Home Assistant's Plex integration: plex://<server>/<item> (its media browser's own form).
        assertEquals("plex://abc123/4567", PlexPlayback.clientLink("video", "abc123", "4567"))
        assertEquals("plex://abc123/4567", PlexPlayback.clientLink("movie", "abc123", "4567"))
        // The cards give the item's key: its number is sent (Home Assistant refused the whole key).
        assertEquals("plex://abc123/71141", PlexPlayback.clientLink("video", "abc123", "/library/metadata/71141"))
        assertEquals("71141", PlexPlayback.itemId("/library/metadata/71141/children"))
    }

    @Test
    fun anAppleTvGetsThePlexAppsLink() {
        assertEquals(
            "plex://libraries/abc123/unmatched/%2Flibrary%2Fmetadata%2F4567",
            PlexPlayback.clientLink("url", "abc123", "/library/metadata/4567")
        )
    }
}
