package Test

import com.indstream.providers.vegamovies.VegamoviesResolver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VegamoviesTest {

    @Test
    fun vegamovies_present() {
        val s = com.indstream.catalog.ServerFarm.allServers.first { it.id == "vegamovies" }
        assertEquals("VegaMovies", s.name)
        assertEquals(com.indstream.catalog.ServerIdType.TMDB, s.idType)
        assertEquals("https://vegamovies.latino/", s.movieUrl)
        assertEquals("https://vegamovies.latino/", s.tvUrl)
        assertEquals("https://vegamovies.latino/", s.referer)
        assertEquals(60, s.timeoutSec)
        assertTrue(s.downloadFriendly)
        assertTrue(s.supports4k)
        assertEquals(setOf("Hindi", "Tamil", "Telugu"), s.declaredLanguages)
        assertEquals(s.id, com.indstream.providers.ResolverRegistry[s.id]?.id)
    }

    @Test
    fun vegamovies_searchHits_parsesTypoProxyJson() {
        val json = """{"hits":[{"document":{"permalink":"https://site.example/p/m/","post_title":"Film (2024)"}}]}"""
        val hits = VegamoviesResolver.searchHits(json)
        assertEquals(1, hits.size)
        assertEquals("https://site.example/p/m/", hits[0].first)
        assertEquals("Film (2024)", hits[0].second)
        assertTrue(VegamoviesResolver.searchHits("<html>not json</html>").isEmpty())
    }

    @Test
    fun vegamovies_groups_headingOwnedGateways() {
        val html = "<div class=\"entry-content\">" +
            "<h5>Film (2024) 1080p [1.7GB]</h5>" +
            "<a href=\"https://nexdrive.site/genxfm/film.zip/\">G</a>" +
            "<h5>Other (2023) 480p</h5>" +
            "<a href=\"https://nexdrive.site/genxfm/other.zip/\">G2</a></div>"
        val groups = VegamoviesResolver.groups(html)
        assertEquals(2, groups.size)
        assertEquals("Film (2024) 1080p [1.7GB]", groups[0].heading)
        assertEquals(1, groups[0].gateways.size)
        assertTrue(groups[0].gateways[0].endsWith("/"))
        assertEquals("1.7GB", VegamoviesResolver.headingSizeOf(groups[0].heading))
    }

    @Test
    fun vegamovies_gatewayLinksOf_splitEscaped() {
        val links = VegamoviesResolver.gatewayLinksOf(
            """{\"o\":\"https:\\/\\/fastdl.site\\/embed?download=film_1080p\",\"l\":\"https://vcloud.site/AbCd1234\"}""",
        )
        assertEquals(listOf("https://fastdl.site/embed?download=film_1080p"), links.fastdl)
        assertEquals(1, links.cloud.size)
        assertEquals("https://vcloud.site/AbCd1234", links.cloud[0])
    }

    @Test
    fun vegamovies_fastdlDirect_extractsGoogleVideo() {
        assertEquals(
            "https://video-downloads.googleusercontent.com/abc123XYZ",
            VegamoviesResolver.fastdlDirect(
                """<a href="https://fastdl.site/dl.php?link=https://video-downloads.googleusercontent.com/abc123XYZ">dl</a>""",
            ),
        )
        assertEquals(
            "https://video-downloads.googleusercontent.com/enc123",
            VegamoviesResolver.fastdlDirect(
                """<a href="https://fastdl.site/dl.php?link=https%3A%2F%2Fvideo-downloads.googleusercontent.com%2Fenc123">dl</a>""",
            ),
        )
        assertEquals(
            "https://video-downloads.googleusercontent.com/bare99",
            VegamoviesResolver.fastdlDirect("""x "https://video-downloads.googleusercontent.com/bare99" y"""),
        )
        assertNull(VegamoviesResolver.fastdlDirect("<html>no links</html>"))
    }

    @Test
    fun vegamovies_vcloudDoubleAtob_decode() {
        val inner = java.util.Base64.getEncoder().encodeToString("https://drive.example/f/x1".toByteArray())
        val blob = java.util.Base64.getEncoder().encodeToString(inner.toByteArray())
        assertEquals("https://drive.example/f/x1", VegamoviesResolver.vcloudDoubleAtob(blob))
        assertNull(VegamoviesResolver.vcloudDoubleAtob("!!!not-base64!!!"))
    }

    @Test
    fun vegamovies_vcloudPageMatchesEpisode_taggedPages() {
        assertTrue(VegamoviesResolver.vcloudPageMatchesEpisode("Show.S02E05.1080p.mkv", "tv", 2, 5))
        assertFalse(VegamoviesResolver.vcloudPageMatchesEpisode("Show.S02E01.1080p.mkv", "tv", 2, 5))
        assertTrue(VegamoviesResolver.vcloudPageMatchesEpisode("Show.S02.1080p.mkv", "tv", 2, 5))
        assertTrue(VegamoviesResolver.vcloudPageMatchesEpisode("Film.2024.1080p.mkv", "tv", 2, 5))
        assertTrue(VegamoviesResolver.vcloudPageMatchesEpisode("Show.S02E01.1080p.mkv", "movie", 2, 5))
    }

    @Test
    fun vegamovies_episodeFirstOrder_rotatesToRequested() {
        assertEquals(
            listOf("e5", "e1", "e2"),
            VegamoviesResolver.episodeFirstOrder(listOf("e1", "e2", "e5"), "tv", 2, 5),
        )
        assertEquals(
            listOf("e1", "e2", "e5"),
            VegamoviesResolver.episodeFirstOrder(listOf("e1", "e2", "e5"), "movie", 2, 5),
        )
    }

    @Test
    fun vegamovies_isLanding_parkingMarker() {
        assertTrue(VegamoviesResolver.isLanding("<a href=\"https://qikly.pro/host\">follow</a>"))
        assertTrue(VegamoviesResolver.isLanding("<div id=\"stx\">wait</div>"))
        assertFalse(VegamoviesResolver.isLanding("<div>posts live here</div>"))
    }

    @Test
    fun vegamovies_domainCandidates_mostFrequentFirst() {
        val html = """<a href="https://vegamovies.example/">a</a>
            <a href="https://vegamovies.latino/">b</a>
            <a href="https://vegamovies.latino/page/2/">c</a>
            <a href="https://vegamovies.apk.example/">d</a>"""
        assertEquals(
            listOf("https://vegamovies.latino", "https://vegamovies.example"),
            VegamoviesResolver.domainCandidates(html, "vegamovies"),
        )
    }

    @Test
    fun vegamovies_serverLabel_honorsSourceUniqueness() {
        assertEquals("Hub2", VegamoviesResolver.serverLabel("Hub2 Server", "VegaMovies"))
        assertEquals("VegaMovies", VegamoviesResolver.serverLabel("Download File", "VegaMovies"))
        assertEquals("VegaMovies", VegamoviesResolver.serverLabel("1080p", "VegaMovies"))
        assertEquals("VegaMovies", VegamoviesResolver.serverLabel("Hindi", "VegaMovies"))
        assertEquals("VegaMovies", VegamoviesResolver.serverLabel(null, "VegaMovies"))
    }
}
