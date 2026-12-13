package Test

import com.indstream.providers.cno.CnoResolver
import com.indstream.catalog.ServerFarm
import com.indstream.catalog.ServerIdType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CnoTest {

    @Test
    fun cno_usesScreenRoute() {
        val s = ServerFarm.allServers.first { it.id == "cno" }
        assertEquals("Cno", s.name)
        assertEquals(ServerIdType.TMDB, s.idType)
        assertEquals(
            "https://beta.cno.to/screen/master/movie/693134",
            ServerFarm.buildMovieUrl(s, "693134"),
        )
        assertEquals(
            "https://beta.cno.to/screen/master/tv/1396/1/1",
            ServerFarm.buildTvUrl(s, "1396", 1, 1),
        )
    }

    @Test
    fun cnoWatchUrl_buildsWatchPages() {
        assertEquals(
            "https://beta.cno.to/watch/movie/693134",
            CnoResolver.cnoWatchUrl("movie", 693134, 0, 0),
        )
        assertEquals(
            "https://beta.cno.to/watch/tv/1396/1/1",
            CnoResolver.cnoWatchUrl("tv", 1396, 1, 1),
        )
    }

    @Test
    fun cnoFetchHeaders_hasPeekSet() {
        val h = CnoResolver.cnoFetchHeaders()
        assertEquals("1", h["x-anitv-peek"])
        assertEquals("https://beta.cno.to", h["Origin"])
        assertEquals("empty", h["Sec-Fetch-Dest"])
        assertEquals("cors", h["Sec-Fetch-Mode"])
        assertEquals("same-origin", h["Sec-Fetch-Site"])
        assertTrue(h.size >= 5)
    }
}
