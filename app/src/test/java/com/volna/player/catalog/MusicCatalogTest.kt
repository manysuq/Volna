package com.volna.player.catalog

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MusicCatalogTest {
    @Test
    fun sortsMultiDiscAlbumsWithoutMergingRepeatedTrackNumbers() {
        val tracks = MusicCatalog.parseTracks(
            listOf(
                JSONObject("""{"wrapperType":"track","trackName":"Second disc","discNumber":2,"trackNumber":1,"trackId":3}"""),
                JSONObject("""{"wrapperType":"track","trackName":"Missing number","discNumber":1}"""),
                JSONObject("""{"wrapperType":"track","trackName":"Second song","discNumber":1,"trackNumber":2,"trackId":2}"""),
                JSONObject("""{"wrapperType":"collection","collectionName":"Skip"}"""),
                JSONObject("""{"wrapperType":"track","trackName":"First song","trackNumber":1,"trackId":1}"""),
            ),
            "Artist",
        )
        assertEquals(listOf(1L, 2L, null, 3L), tracks.map { it.trackId })
        assertEquals(listOf(1, 1, 1, 2), tracks.map { it.discNumber })
        assertEquals(listOf(1, 2, 0, 1), tracks.map { it.number })
        assertEquals("Artist", tracks.first().artistName)
        assertNull(tracks[2].trackId)
    }
}
