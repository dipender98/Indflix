package Test

import com.indstream.catalog.ServerFarm
import com.indstream.providers.mkvbase.MkvbaseResolver
import com.indstream.providers.mkvbase.VaultLink
import com.indstream.providers.mkvbase.VaultSigning
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MkvbaseVaultTest {

    @Test
    fun mkvbase_present() {
        val s = ServerFarm.allServers.first { it.id == "mkvbase" }
        assertEquals("Mkvbase", s.name)
        assertEquals(60, s.timeoutSec, "download-farm kill must fit the prime + search + file chain")
        assertTrue(s.supports4k)
        assertTrue(s.downloadFriendly)
    }

    @Test
    fun mkvbase_xorHex_matchesWebScheme() {
        assertEquals(
            "3a0d1e151c1e09085b3e151f1c1a161e",
            VaultSigning.xorHex("Avengers Endgame", 1700000000123L),
        )
    }

    @Test
    fun mkvbase_powNonce_findsZeroPrefix() {
        val enc = VaultSigning.xorHex("Avengers Endgame", 1700000000123L)
        val nonce = VaultSigning.powNonce("a1b2c3", 2, enc)
        assertEquals(277, nonce)
        val chained = VaultSigning.sha256Hex(VaultSigning.sha256Hex("a1b2c3:$nonce") + ":" + enc)
        assertTrue(chained.startsWith("00"))
    }

    @Test
    fun mkvbase_hmac_matchesVector() {
        val enc = VaultSigning.xorHex("Avengers Endgame", 1700000000123L)
        val sig = VaultSigning.hmacHex(
            "clientkey123",
            "$enc:1700000000123:1:277:10",
        )
        assertEquals("6bdb419b92d0199b072bc0c447c104c8d835f600d407c323e8aec3894e09394f", sig)
    }

    @Test
    fun mkvbase_parseResults_readsVaultShape() {
        val json = """{"results":[
            {"id":581127,"title":"Cult 2026 720p HEVC WEB DL DS4K HIN TEL x265 AAC 2 0 ESub mkv","url":"https://gdflix.vip/file/H3sb4Ul7E7kNl6b","created_at":"2026-11-19T03:56:04.060Z","status":"1"},
            {"id":581116,"title":"Guarding Stars (2026) 1080p NF WEBRip","url":"https://hubcloud.mov/drive/rvcm1jv1dkagttp","created_at":"2026-11-19T03:37:57.514Z","status":"active"},
            {"id":9,"title":"","url":"https://hubcloud.mov/drive/x","created_at":"2026-11-19T00:00:00.000Z","status":"1"}
        ]}"""
        val links = MkvbaseResolver.parseResults(json)
        assertEquals(2, links.size)
        assertEquals(581127L, links[0].id)
        assertEquals("https://gdflix.vip/file/H3sb4Ul7E7kNl6b", links[0].url)
        assertEquals("Guarding Stars (2026) 1080p NF WEBRip", links[1].title)
    }

    @Test
    fun mkvbase_parseResults_rejectsGarbage() {
        assertTrue(MkvbaseResolver.parseResults("not json").isEmpty())
        assertTrue(MkvbaseResolver.parseResults("""{"error":"bad sig"}""").isEmpty())
    }

    @Test
    fun mkvbase_pickLinks_filtersQualityAndYear() {
        val links = listOf(
            VaultLink(1, "Jawan 2023 480p Hindi ORG DD5.1 WEB DL x264", "https://gdflix.vip/file/low"),
            VaultLink(2, "Jawaan 2017 720p Hindi Dubbed HDRip", "https://gdflix.vip/file/wrongyear"),
            VaultLink(3, "Jawan 2023 720p Hindi ORG DD5.1 WEB DL x264", "https://gdflix.vip/file/ok720"),
            VaultLink(4, "Jawan 2023 1080p Hindi ORG DD5.1 WEB DL x265", "https://hubcloud.mov/drive/ok1080"),
        )
        val picked = MkvbaseResolver.pickLinks(links, "Jawan", 2023, "movie", 0, 0)
        assertEquals(
            listOf("https://hubcloud.mov/drive/ok1080", "https://gdflix.vip/file/ok720"),
            picked.map { it.url },
        )
    }

    @Test
    fun mkvbase_pickLinks_filtersEpisode() {
        val links = listOf(
            VaultLink(1, "Some Show 2024 S01E01 720p Hindi WEB DL", "https://gdflix.vip/file/ep1"),
            VaultLink(2, "Some Show 2024 S01E02 720p Hindi WEB DL", "https://gdflix.vip/file/ep2"),
            VaultLink(3, "Some Show 2024 S01E02 1080p Hindi WEB DL", "https://hubcloud.mov/drive/ep2hd"),
        )
        val picked = MkvbaseResolver.pickLinks(links, "Some Show", 2024, "tv", 1, 2)
        assertEquals(
            listOf("https://hubcloud.mov/drive/ep2hd", "https://gdflix.vip/file/ep2"),
            picked.map { it.url },
        )
    }
}
