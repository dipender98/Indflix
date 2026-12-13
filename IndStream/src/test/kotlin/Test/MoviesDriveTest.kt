package Test

import com.indstream.util.GatewayKit
import com.indstream.providers.moviesdrive.MoviesDriveResolver
import com.indstream.catalog.ServerFarm
import com.indstream.catalog.ServerIdType
import com.indstream.catalog.ServerSpeed
import com.indstream.shared.StreamEngine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MoviesDriveTest {

    private val spec get() = ServerFarm.allServers.first { it.id == "moviesdrive" }

    @Test
    fun registry_presentExactlyOnce() {
        assertEquals(1, ServerFarm.allServers.count { it.id == "moviesdrive" }, "one toggle, one health record")
    }

    @Test
    fun registry_presentAndTmdbKeyed() {
        assertEquals("MoviesDrive", spec.name)
        assertEquals(ServerIdType.TMDB, spec.idType)
        assertEquals("https://new3.moviesdrive.beer/", spec.referer)
        assertEquals(60, spec.timeoutSec, "download-farm kill must fit the search + recover chain")
        assertEquals(ServerSpeed.SLOW, spec.speed)
        assertTrue(spec.downloadFriendly)
        assertFalse(spec.hasSubtitles)
        assertFalse(spec.animeOnly)
        assertFalse(spec.supports4k)
        assertTrue(spec.declaredLanguages.isEmpty(), "audio is read per-file, not declared")
    }

    @Test
    fun registry_urls_searchAtRoot() {
        assertEquals("https://new3.moviesdrive.beer/", ServerFarm.buildMovieUrl(spec, "872906"))
        assertEquals("https://new3.moviesdrive.beer/", ServerFarm.buildTvUrl(spec, "1399", 1, 1))
    }

    @Test
    fun search_posterHits_onSearchPage() {
        val html = "<a href=\"https://new3.moviesdrive.beer/jawan-2023/\" data-wpel-link=\"internal\">" +
            "<div class=\"poster-card\"><p class=\"poster-title\">Download Jawan (2023) Hindi 720p 1080p</p></div></a>" +
            "<a href=\"https://new3.moviesdrive.beer/search/\" data-wpel-link=\"internal\">" +
            "<p class=\"poster-title\">Search</p></a>"
        val hits = GatewayKit.posterHits(html, "https://new3.moviesdrive.beer")
        assertEquals(1, hits.size)
        assertEquals("https://new3.moviesdrive.beer/jawan-2023/", hits[0].first)
        assertTrue(hits[0].second.contains("Jawan"))
    }

    @Test
    fun archiveAnchors_mdrivePicked() {
        val html = "<h5>Show S01E02 720p [1GB]</h5>" +
            "<h5><a href=\"https://mdrive.lol/archive/xyz\">Archive</a></h5>" +
            "<h5><a href=\"https://hubcloud.ist/drive/search-recover.php?from_ac=abc\">720p 10bit [1GB]</a></h5>"
        val hits = GatewayKit.headingAnchorHits(
            html,
            "https://new3.moviesdrive.beer",
            Regex("mdrive\\.lol/archive|search-recover", RegexOption.IGNORE_CASE),
        )
        assertEquals(2, hits.size)
        assertTrue(hits.any { it.first.contains("mdrive.lol/archive") })
        assertTrue(hits.any { it.first.contains("search-recover.php") })
        assertTrue(hits.all { it.second.contains("720p") })
    }

    @Test
    fun fileMatches_realNames() {
        assertTrue(MoviesDriveResolver.fileNameMatches("Jawan", "2023", "Jawan.2023.1080p.Hindi.mkv"))
        assertTrue(MoviesDriveResolver.fileNameMatches("Dune Part Two", "2024", "Dune.Part.Two.2024.1080p.mkv"))
        assertFalse(MoviesDriveResolver.fileNameMatches("Jawan", "2023", "Kuriyan.Jawan.Bapu.2025.720p.mkv"))
    }

    @Test
    fun qualityAndSize_fromLabels() {
        assertEquals("1080p", GatewayKit.qualityText("Jawan.2023.1080p.Hindi.mkv"))
        assertEquals(1080, GatewayKit.releaseHeightOf("Jawan 2023 1080p Hindi"))
        assertEquals("1.7GB", GatewayKit.normalizeSizeToken("Film (2024) 1080p [1.7GB]"))
        assertEquals("Hindi", GatewayKit.releaseLanguageOf("Jawan 2023 Hindi WEB-DL"))
    }

    @Test
    fun headingAnchorHits_mergesEpisodeHeadingWithFileLabel() {
        val html = "<h5>Show S01E02 720p [1GB]</h5>" +
            "<h5><a href=\"https://hubcloud.ist/drive/search-recover.php?from_ac=x\">720p 10bit [1GB]</a></h5>"
        val hits = GatewayKit.headingAnchorHits(html, "https://site.example", Regex("search-recover"))
        assertEquals(1, hits.size)
        assertTrue(hits[0].second.contains("S01E02"))
        assertTrue(hits[0].second.contains("720p"))
    }

    @Test
    fun fileHostLinks_keepsFilesAndSkipsGatewayNoise() {
        val html = "<a href=\"https://hubcloud.ist/drive/x\">Cloud</a>" +
            "<a href=\"https://share.example/0:/film.mkv\">Direct</a>" +
            "<a href=\"https://hubcloud.ist/tg/go?id=x\">Telegram</a>" +
            "<a href=\"https://pixel.hubcloud.ist/x\">Pixel</a>" +
            "<a href=\"https://pixeldrain.dev/u/AbC123\">PixelDrain</a>" +
            "<a href=\"https://host.example/hubcloud.php?token=x\">Token</a>"
        val hits = GatewayKit.fileHostLinks(html, "https://site.example")
        assertEquals(3, hits.size)
        assertTrue(hits.any { it.first.endsWith(".mkv") })
        assertTrue(hits.any { it.first.contains("pixeldrain") })
    }

    @Test
    fun pixeldrainDirect_preservesHostAndConvertsPageUrls() {
        assertEquals(
            "https://pixeldrain.dev/api/file/AbC123",
            GatewayKit.pixeldrainDirect("https://pixeldrain.dev/u/AbC123"),
        )
        assertEquals(
            "https://pixeldrain.com/api/file/AbC123",
            GatewayKit.pixeldrainDirect("https://pixeldrain.com/api/file/AbC123"),
        )
        assertNull(GatewayKit.pixeldrainDirect("https://share.example/u/AbC123"))
    }

    @Test
    fun rankedHits_exactYearRanksFirst() {
        val hits = listOf(
            "https://site.test/raat-jawan-hai-season-1-2024/" to
                "Download Raat Jawan Hai – Season 1 (2024) Complete Hindi WEB Series 480p | 720p | 1080p WEB-DL",
            "https://site.test/jawan-2023/" to
                "Download Jawan – Netflix (2023) Hindi ORG. DD5.1 [Extended Version] 480p [450MB] | 720p [1.5GB] | 1080p [3GB] |2160p 4k [20GB]WEB-DL",
        )
        val ranked = GatewayKit.rankedHits(hits, "Jawan", "2023")
        assertEquals("https://site.test/jawan-2023/", ranked.first())
    }

    @Test
    fun seasonRangeOf_parsesRanges() {
        assertEquals(1..8, MoviesDriveResolver.seasonRangeOf("Show (Season 01 – 08) Hindi"))
        assertEquals(3..3, MoviesDriveResolver.seasonRangeOf("Show Season 3 Hindi 720p"))
        assertEquals(1..5, MoviesDriveResolver.seasonRangeOf("Show Season 1-5 Dual Audio"))
        assertNull(MoviesDriveResolver.seasonRangeOf("Show (2024) Hindi 720p"))
        assertNull(MoviesDriveResolver.seasonRangeOf("Show S01 Hindi 720p"))
    }

    @Test
    fun qualityText_and_fileNameMatches() {
        assertEquals("720p", GatewayKit.qualityText("720p 10Bit HEVC [1GB]"))
        assertEquals("4K", GatewayKit.qualityText("4K [2160p SDR]"))
        assertTrue(MoviesDriveResolver.fileNameMatches("Jawan", "2023", "Jawan.Extended.Cut.2023.720p.mkv"))
        assertTrue(!MoviesDriveResolver.fileNameMatches("Jawan", "2023", "Kuriyan.Jawan.Bapu.2025.720p.mkv"))
        assertTrue(MoviesDriveResolver.fileNameMatches("Dune Part Two", "2024", "Dune.Part.Two.2024.1080p.mkv"))
    }
}
