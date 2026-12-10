package Test

import com.mkvbase.FileHostResolver
import com.mkvbase.LinkNaming
import com.mkvbase.LinkPayload
import com.mkvbase.MkvbaseProvider
import com.mkvbase.PayloadLink
import com.mkvbase.SearchSigning
import com.mkvbase.VaultClient
import com.mkvbase.VaultLink
import com.mkvbase.b64DecodeText
import com.mkvbase.parseCookieHeader
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MkvbaseTest {

    private val p = MkvbaseProvider()
    private val client = VaultClient("https://mkvbase.site")

    // Vectors below were produced by an independent implementation of the
    // web client's signing scheme.

    @Test
    fun xorHex_matchesWebScheme() {
        assertEquals(
            "3a0d1e151c1e09085b3e151f1c1a161e",
            SearchSigning.xorHex("Avengers Endgame", 1700000000123L),
        )
    }

    @Test
    fun powNonce_findsZeroPrefix() {
        val enc = SearchSigning.xorHex("Avengers Endgame", 1700000000123L)
        val nonce = SearchSigning.powNonce("a1b2c3", 2, enc)
        assertEquals(277, nonce)
        val chained = SearchSigning.sha256Hex(SearchSigning.sha256Hex("a1b2c3:$nonce") + ":" + enc)
        assertTrue(chained.startsWith("00"))
    }

    @Test
    fun hmac_matchesVector() {
        val enc = SearchSigning.xorHex("Avengers Endgame", 1700000000123L)
        val sig = SearchSigning.hmacHex(
            "clientkey123",
            "$enc:1700000000123:1:277:10",
        )
        assertEquals("6bdb419b92d0199b072bc0c447c104c8d835f600d407c323e8aec3894e09394f", sig)
    }

    @Test
    fun parseResults_readsVaultShape() {
        val json = """{"results":[
            {"id":581127,"title":"Cult 2026 720p HEVC WEB DL DS4K HIN TEL x265 AAC 2 0 ESub SkymoviesHD mkv","url":"https://gdflix.vip/file/H3sb4Ul7E7kNl6b","created_at":"2026-11-19T03:56:04.060Z","status":"1"},
            {"id":581116,"title":"Guarding Stars (2026) 1080p NF WEBRip","url":"https://hubcloud.mov/drive/rvcm1jv1dkagttp","created_at":"2026-11-19T03:37:57.514Z","status":"active"},
            {"id":9,"title":"","url":"https://hubcloud.mov/drive/x","created_at":"2026-11-19T00:00:00.000Z","status":"1"}
        ]}"""
        val links = client.parseResults(json)
        assertEquals(2, links.size)
        assertEquals(581127L, links[0].id)
        assertEquals("https://gdflix.vip/file/H3sb4Ul7E7kNl6b", links[0].url)
        assertEquals("Guarding Stars (2026) 1080p NF WEBRip", links[1].title)
    }

    @Test
    fun parseResults_rejectsGarbage() {
        assertTrue(client.parseResults("not json").isEmpty())
        assertTrue(client.parseResults("""{"error":"bad sig"}""").isEmpty())
    }

    @Test
    fun parseTrending_readsTitles() {
        val json = """{"trending":["The Hunger Games  Sunrise on the Reaping","MobLand"]}"""
        assertEquals(
            listOf("The Hunger Games Sunrise on the Reaping", "MobLand"),
            client.parseTrending(json),
        )
    }

    @Test
    fun parseRelease_bareYearTitle() {
        val parts = p.parseRelease("Cult 2026 720p HEVC WEB DL DS4K HIN TEL x265 AAC 2 0 ESub SkymoviesHD mkv")
        assertEquals("Cult", parts.core)
        assertEquals(2026, parts.year)
        assertEquals("Cult (2026)", parts.display)
        assertFalse(parts.isSeriesHint)
    }

    @Test
    fun parseRelease_parenYearTitle() {
        val parts = p.parseRelease(
            "Guarding Stars (2026) 1080p 10bit NF WEBRip HEVC x265 [ NF Hindi DDPA5 1 + English AAC5 1 ] ESub ~ LUCi ~ PSA mkv",
        )
        assertEquals("Guarding Stars", parts.core)
        assertEquals(2026, parts.year)
    }

    @Test
    fun parseRelease_dottedTitle() {
        val parts = p.parseRelease("Movie.Name.2024.1080p.WEB-DL.Hindi.x264.mkv")
        assertEquals("Movie Name", parts.core)
        assertEquals(2024, parts.year)
    }

    @Test
    fun parseRelease_seriesEpisode() {
        val parts = p.parseRelease("Some Show S01E05 720p WEB-DL HIN ENG x264 AAC")
        assertEquals("Some Show", parts.core)
        assertEquals(1, parts.season)
        assertEquals(5, parts.episode)
        assertTrue(parts.isSeriesHint)
    }

    @Test
    fun groupLinks_mergesQualitiesOfSameTitle() {
        val links = listOf(
            VaultLink(1, "Cult 2026 720p WEB DL HIN TEL x265 mkv", "https://gdflix.vip/file/a", ""),
            VaultLink(2, "Cult 2026 1080p WEB DL HIN TEL x265 mkv", "https://hubcloud.mov/drive/b", ""),
            VaultLink(3, "Cult 2026 480p WEB DL HIN TEL x264 mkv", "https://gdflix.vip/file/c", ""),
            VaultLink(4, "Other Film 2025 720p WEB DL ENG x264 mkv", "https://hubcloud.mov/drive/d", ""),
        )
        val groups = p.groupLinks(links)
        assertEquals(2, groups.size)
        val cult = groups.first { it.core == "Cult" }
        assertEquals(3, cult.links.size)
        assertEquals(2026, cult.year)
    }

    @Test
    fun qualityInt_readsReleaseTokens() {
        assertEquals(720, LinkNaming.qualityInt("Film 2026 720p WEB DL"))
        assertEquals(480, LinkNaming.qualityInt("Film 2026 480p"))
        assertEquals(2160, LinkNaming.qualityInt("Film 2026 4K HDR"))
        assertEquals(0, LinkNaming.qualityInt("Film 2026 WEB DL"))
    }

    @Test
    fun audioBracket_declaredLanguages() {
        assertEquals(
            "Hindi + Telugu",
            LinkNaming.audioBracket("Cult 2026 720p HEVC WEB DL DS4K HIN TEL x265"),
        )
        assertEquals(
            "Hindi + English",
            LinkNaming.audioBracket("Film 2026 1080p [Hindi DDP 2 0 + English AAC 5 1]"),
        )
        assertEquals(
            "Unknown",
            LinkNaming.audioBracket("Film 2026 720p WEB DL x264"),
        )
    }

    @Test
    fun audioBracket_originalLanguageFirst() {
        assertEquals(
            "English + Hindi",
            LinkNaming.audioBracket("Film 2026 1080p Hindi English", originalLanguage = "en"),
        )
    }

    @Test
    fun audioBracket_moreThanThreeIsMulti() {
        assertEquals(
            "Multi",
            LinkNaming.audioBracket("Film 2026 1080p Hindi Tamil Telugu Malayalam"),
        )
        assertEquals("Multi", LinkNaming.audioBracket("Film 2026 1080p MULTi DDP5.1"))
        assertEquals("Dual Audio", LinkNaming.audioBracket("Film 2026 720p DUAL AAC"))
    }

    @Test
    fun payload_roundTrips() {
        val payload = LinkPayload(
            coreTitle = "Cult",
            displayTitle = "Cult (2026)",
            year = 2026,
            isSeries = false,
            originalLanguage = "te",
            links = listOf(PayloadLink("Cult 2026 720p HIN TEL", "https://gdflix.vip/file/a")),
        )
        val back = LinkPayload.fromJson(payload.toJson())
        assertEquals("Cult", back?.coreTitle)
        assertEquals(2026, back?.year)
        assertEquals("te", back?.originalLanguage)
        assertEquals(1, back?.links?.size)
        assertEquals("https://gdflix.vip/file/a", back?.links?.firstOrNull()?.url)
        assertNull(LinkPayload.fromJson("garbage"))
        assertNull(LinkPayload.fromJson("""{"links":[]}"""))
    }

    @Test
    fun b64Decode_readsPlainText() {
        assertEquals("hello", b64DecodeText("aGVsbG8="))
        assertEquals("link=https://example.com/x", b64DecodeText("bGluaz1odHRwczovL2V4YW1wbGUuY29tL3g="))
    }

    @Test
    fun hubFileButtons_collectsBtnLinksOnly() {
        val html = """
            <html><body>
            <a class="btn btn-primary" href="https://busycdn.example/file.mkv">Instant DL</a>
            <a class="btn btn-success" href="https://pixeldrain.dev/u/abc123XYZ">Pixeldrain</a>
            <a href="https://example.com/not-a-btn.mkv">plain</a>
            <a class="btn" href="https://example.com/show.zip">zip</a>
            <a class="btn" href="https://t.me/somechannel">telegram</a>
            </body></html>
        """.trimIndent()
        val urls = FileHostResolver.hubFileButtons(html)
        assertEquals(
            listOf(
                "https://busycdn.example/file.mkv",
                "https://pixeldrain.dev/api/file/abc123XYZ",
            ),
            urls,
        )
    }

    @Test
    fun parseCookieHeader_readsPairs() {
        val m = parseCookieHeader("mkv_seq=3; cf_clearance=abc-def_123; mkv_challenge=xyz:2")
        assertEquals("3", m["mkv_seq"])
        assertEquals("abc-def_123", m["cf_clearance"])
        assertEquals("xyz:2", m["mkv_challenge"])
    }

    @Test
    fun pixeldrainDirect_rewritesPageUrl() {
        assertEquals(
            "https://pixeldrain.dev/api/file/qHsbvnJw",
            FileHostResolver.pixeldrainDirect("https://pixeldrain.dev/u/qHsbvnJw"),
        )
        assertNull(FileHostResolver.pixeldrainDirect("https://hubcloud.mov/drive/abc"))
    }
}
