package dev.plume

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlexTest {
    private val list = JSONArray("""[
        {"type":"episode","grandparentTitle":"Ted Lasso","title":"Trent Crimm","parentIndex":1,"index":3,"viewOffset":600000,
         "duration":1980000,"thumb":"/library/metadata/2198/thumb/1","art":"/art","lastViewedAt":1764960000,"grandparentGuid":"plex://show/5d9c08"},
        {"type":"movie","title":"Joker","viewOffset":0,"duration":7320000,"thumb":"/poster","art":"/library/metadata/9/art/2","guid":"plex://movie/5d77"},
        {"type":"movie","title":"Home video","thumb":"/t","guid":"local://12"}
    ]""")

    @Test fun episodesUseTheShowAndTheirOwnStill() {
        val (ep, guid) = plexItems(list) { "img$it" }[0]
        assertEquals("Ted Lasso", ep.title)
        assertEquals(1, ep.season)
        assertEquals(3, ep.episode)
        assertEquals("img/library/metadata/2198/thumb/1", ep.image)
        assertEquals("plex://show/5d9c08", guid)
    }

    @Test fun filmsUseTheirBackdrop() {
        val (film, guid) = plexItems(list) { it }[1]
        assertEquals("/library/metadata/9/art/2", film.image)
        assertNull(film.season)
        assertEquals("plex://movie/5d77", guid)
    }

    @Test fun localMediaHasNoCatalogueEntry() {
        assertNull(plexItems(list) { it }[2].second)
    }

    @Test fun linksOpenPlexOnTheEpisode() {
        assertEquals("intent://watch.plex.tv/show/ted-lasso/season/1/episode/3#Intent;scheme=https;package=com.plexapp.android;end",
            plexLink("ted-lasso", 1, 3))
        assertEquals("intent://watch.plex.tv/movie/joker-2019#Intent;scheme=https;package=com.plexapp.android;end", plexLink("joker-2019", null, null))
    }
}
