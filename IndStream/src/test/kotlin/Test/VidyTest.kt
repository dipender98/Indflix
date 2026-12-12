package Test

import com.indstream.catalog.ServerFarm
import com.indstream.catalog.ServerIdType
import com.indstream.util.wecollegeHeaders
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VidyTest {

    @Test
    fun vidy_usesDocumentedTmdbEmbedRoutes() {
        val s = ServerFarm.allServers.first { it.id == "vidy" }
        assertEquals("Vidy", s.name)
        assertEquals(ServerIdType.TMDB, s.idType)
        assertEquals(40, s.timeoutSec)
        assertEquals(
            "https://www.vidy.st/movie/315162?color=DC2626",
            ServerFarm.buildMovieUrl(s, "315162"),
        )
        assertEquals(
            "https://www.vidy.st/tv/1396/1/1?color=DC2626",
            ServerFarm.buildTvUrl(s, "1396", 1, 1),
        )
        assertEquals("https://www.vidy.st/", s.referer)
        assertTrue(s.supports4k)
        assertFalse(s.animeOnly)
    }

    @Test
    fun wecollegeHeaders_sendLanguageAndOrigin() {
        val h = wecollegeHeaders("https://www.vidy.st/")
        assertEquals("https://www.vidy.st/", h["Referer"])
        assertEquals("https://www.vidy.st", h["Origin"])
        assertTrue(h["Accept-Language"].isNullOrBlank() == false)
        assertTrue(h["User-Agent"].isNullOrBlank() == false)
    }
}
