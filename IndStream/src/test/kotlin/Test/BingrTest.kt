package Test

import com.indstream.providers.bingr.BingrResolver
import com.indstream.catalog.ServerFarm
import com.indstream.catalog.ServerIdType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BingrTest {

    @Test
    fun bingr_usesWatchRoute() {
        val s = ServerFarm.allServers.first { it.id == "bingr" }
        assertEquals("Bingr", s.name)
        assertEquals(ServerIdType.TMDB, s.idType)
        assertEquals(
            "https://bingr.st/watch/movie/693134",
            ServerFarm.buildMovieUrl(s, "693134"),
        )
        assertEquals(
            "https://bingr.st/watch/tv/1396/1/1",
            ServerFarm.buildTvUrl(s, "1396", 1, 1),
        )
    }

    @Test
    fun bingrMasterUrls_extractsPreloadMaster() {
        val html = """
            <link rel="preload" href="https://img.rousav.tech/media/39bbcd027c0eb70444ce/index.m3u8" as="fetch"/>
            <link rel="preload" href="https://img.rousav.tech/media/39bbcd027c0eb70444ce/index.m3u8" as="fetch"/>
        """.trimIndent()
        val urls = BingrResolver.bingrMasterUrls(html)
        assertEquals(listOf("https://img.rousav.tech/media/39bbcd027c0eb70444ce/index.m3u8"), urls)
    }

    @Test
    fun bingrMasterUrls_handlesEscaped() {
        val html = """{"master":"https:\/\/gzip.rousav.tech\/tvshows\/afe8c1475da4885935a8\/index.m3u8"}"""
        val urls = BingrResolver.bingrMasterUrls(html)
        assertEquals(listOf("https://gzip.rousav.tech/tvshows/afe8c1475da4885935a8/index.m3u8"), urls)
    }

    @Test
    fun bingrMasterUrls_prefersRousav() {
        val html = """
            <a href="https://cdn.example.com/other.m3u8">x</a>
            <link href="https://img.rousav.tech/media/abc/index.m3u8"/>
        """.trimIndent()
        val urls = BingrResolver.bingrMasterUrls(html)
        assertEquals(2, urls.size)
        assertTrue(urls[0].contains("rousav.tech"))
    }

    @Test
    fun bingrMasterUrls_emptyOnBlank() {
        assertTrue(BingrResolver.bingrMasterUrls("").isEmpty())
        assertTrue(BingrResolver.bingrMasterUrls(null).isEmpty())
        assertTrue(BingrResolver.bingrMasterUrls("<html>no streams</html>").isEmpty())
    }
}
