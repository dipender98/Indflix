package Test

import com.indstream.providers.bollyflix.BollyflixResolver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BollyflixBlocksTest {

    @Test
    fun qualityBlocks_groupsEveryButtonUnderItsHeading() {
        val html = """
            <h2>Storyline:</h2>
            <p>plot</p>
            <h5>Title (2024) Hindi 720p [1.4GB]</h5>
            <p>
              <a class="dl" href="https://dl.fastdlserver.site/?id=one&amp;type=file">Drive</a>
              <a class="dl" href="https://gdflix.dev/file/aaa">Mirror</a>
            </p>
            <h5>Title (2024) Hindi 480p [550MB]</h5>
            <p><a class="dl" href="https://dl.fastdlserver.site/?id=two&amp;type=file">Drive</a></p>
        """.trimIndent()
        val blocks = BollyflixResolver.qualityBlocks(html, "https://site.test/post/")
        assertEquals(2, blocks.size)
        assertEquals("Title (2024) Hindi 720p [1.4GB]", blocks[0].first)
        assertEquals(
            listOf(
                "https://dl.fastdlserver.site/?id=one&type=file",
                "https://gdflix.dev/file/aaa",
            ),
            blocks[0].second,
        )
        assertEquals(1, blocks[1].second.size)
    }

    @Test
    fun qualityBlocks_skipsUnknownHosts() {
        val html = """
            <h3>Title (2024) 1080p [2GB]</h3>
            <p><a href="https://unknown-host.test/view/aaa">Other</a></p>
        """.trimIndent()
        assertTrue(BollyflixResolver.qualityBlocks(html, "https://site.test/post/").isEmpty())
    }

    @Test
    fun qualityBlocks_picksFxlinksButtons() {
        val html = """
            <h5>Series (Season 1) Hindi 720p [350MB/E]</h5>
            <p><a href="https://fxlinks.fit/elinks/dex29164/">Download Links</a></p>
        """.trimIndent()
        val blocks = BollyflixResolver.qualityBlocks(html, "https://site.test/post/")
        assertEquals(1, blocks.size)
        assertEquals(listOf("https://fxlinks.fit/elinks/dex29164/"), blocks[0].second)
    }

    @Test
    fun episodeTaggedFiles_keepsOnlyRequestedEpisode() {
        val files = listOf(
            "u1" to "Episode 01",
            "u2" to "Episode 02",
            "u3" to "Season Zip",
            "u4" to "Instant DL [10GBPS]",
        )
        assertEquals(
            listOf("u1" to "Episode 01"),
            BollyflixResolver.episodeTaggedFiles(files, "tv", 1, 1),
        )
        assertEquals(files, BollyflixResolver.episodeTaggedFiles(files, "movie", 0, 0))
        val untagged = listOf("u1" to "Instant DL [10GBPS]")
        assertEquals(untagged, BollyflixResolver.episodeTaggedFiles(untagged, "tv", 1, 1))
    }

    @Test
    fun qualityBlocks_resolvesRelativeLinksAndSkipsArchives() {
        val html = """
            <h3>Series S01E01 1080p [2.1GB]</h3>
            <p>
              <a href="/dl/movie.mkv">MKV</a>
              <a href="/dl/pack.zip">ZIP</a>
              <a href="/watch?x=1">Watch</a>
            </p>
        """.trimIndent()
        val blocks = BollyflixResolver.qualityBlocks(html, "https://site.test/post/")
        assertEquals(1, blocks.size)
        assertEquals(listOf("https://site.test/dl/movie.mkv"), blocks[0].second)
    }

    @Test
    fun harvestBollyLinks_picksR2DirectFromGdflixPage() {
        val r2 = "https://pub-abc123.r2.dev/def456?token=1797517627"
        val html = """
            <a href="https://busycdn.instadl.rest/dead?bytes=1">Instant DL</a>
            <a href="$r2">R2 Direct</a>
        """.trimIndent()
        val hrefs = BollyflixResolver.harvestBollyLinks(html, "https://new6.gdflix.io/file/abc").map { it.first }
        assertTrue(hrefs.contains(r2), "working r2.dev direct link must be harvested from the gdflix page")
    }
}
