package dev.plume

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlexTest {
    private val list = JSONArray("""[
        {"type":"episode","ratingKey":"2210","grandparentTitle":"Ted Lasso","title":"Trent Crimm","parentIndex":1,"index":3,"viewOffset":600000,
         "duration":1980000,"thumb":"/library/metadata/2210/thumb/1","art":"/art","lastViewedAt":1764960000},
        {"type":"movie","ratingKey":"9","title":"Joker","viewOffset":0,"duration":7320000,"thumb":"/poster","art":"/library/metadata/9/art/2"}
    ]""")

    @Test fun episodesUseTheShowAndTheirOwnStill() {
        val ep = plexItems(list, "abc") { "img$it" }[0]
        assertEquals("Ted Lasso", ep.title)
        assertEquals(1, ep.season)
        assertEquals(3, ep.episode)
        assertEquals("img/library/metadata/2210/thumb/1", ep.image)
    }

    @Test fun filmsUseTheirBackdrop() {
        val film = plexItems(list, "abc") { it }[1]
        assertEquals("/library/metadata/9/art/2", film.image)
        assertNull(film.season)
    }

    @Test fun unstartedItemsPlayStraightAway() {
        assertEquals("plex://watch/video?uri=server%3A%2F%2Fabc%2Fcom.plexapp.plugins.library%2Flibrary%2Fmetadata%2F9",
            plexItems(list, "abc") { it }[1].link)
    }

    @Test fun startedItemsOpenPlex() = assertNull(plexItems(list, "abc") { it }[0].link)
}
