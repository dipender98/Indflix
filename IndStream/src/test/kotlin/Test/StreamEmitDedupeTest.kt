package Test

import com.indstream.shared.RawStream
import com.indstream.shared.StreamEngine
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class StreamEmitDedupeTest {

    @Test
    fun duplicateQualityIsDroppedAcrossBatches() = runBlocking {
        val guard = StreamEngine.EmitGuard()
        val links = mutableListOf<ExtractorLink>()
        val first = RawStream(
            serverId = "tooniboy",
            serverName = "ToonStream Ravok",
            url = "https://example.com/a.m3u8",
            isM3u8 = false,
            qualityHint = 720,
            audioLabel = "Hindi",
            inlineManifest = "#EXTM3U",
        )

        StreamEngine.emit(
            listOf(first, first.copy(url = "https://example.com/b.m3u8")),
            { links += it },
            "en",
            probeManifests = false,
            guard = guard,
        )
        StreamEngine.emit(
            listOf(first.copy(url = "https://example.com/c.m3u8")),
            { links += it },
            "en",
            probeManifests = false,
            guard = guard,
        )

        assertEquals(1, links.size)
        assertEquals("https://example.com/a.m3u8", links.single().url)
    }

    @Test
    fun multiQualitySourceShowsSingleParsedQuality() = runBlocking {
        val links = mutableListOf<ExtractorLink>()
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080
            v1080.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2500000,RESOLUTION=1280x720
            v720.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360
            v360.m3u8
        """.trimIndent()
        val raw = RawStream(
            serverId = "tooniboy",
            serverName = "ToonStream Ravok",
            url = "https://example.com/master.m3u8",
            isM3u8 = true,
            qualityHint = 1080,
            inlineManifest = master,
        )

        StreamEngine.emit(
            listOf(raw),
            { links += it },
            "en",
            probeManifests = false,
        )

        assertEquals(1, links.size)
        assertEquals(1080, links.single().quality)
        kotlin.test.assertFalse(links.single().name.contains("720p"))
        kotlin.test.assertFalse(links.single().name.contains("360p"))
    }

    @Test
    fun multiAudioMasterWithDeclaredLanguagesPlaysDirect() = runBlocking {
        val links = mutableListOf<ExtractorLink>()
        val master = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aac",LANGUAGE="hi",NAME="Hindi",DEFAULT=YES,URI="hi.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aac",LANGUAGE="ta",NAME="Tamil",DEFAULT=NO,URI="ta.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,AUDIO="aac"
            v1080.m3u8
        """.trimIndent()
        val raw = RawStream(
            serverId = "multimovies",
            serverName = "Multimovies StreamHG",
            url = "https://example.com/master.m3u8",
            isM3u8 = true,
            qualityHint = 1080,
            inlineManifest = master,
        )

        StreamEngine.emit(listOf(raw), { links += it }, "en", probeManifests = false)

        val link = links.single()
        assertEquals("https://example.com/master.m3u8", link.url)
        kotlin.test.assertTrue(link.name.contains("Hindi"))
        kotlin.test.assertTrue(link.name.contains("Tamil"))
    }

    @Test
    fun multiAudioMasterWithoutLanguageFallsBackToLoopback() = runBlocking {
        val links = mutableListOf<ExtractorLink>()
        val master = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aac",NAME="Hindi",URI="hi.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aac",NAME="Tamil",URI="ta.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,AUDIO="aac"
            v1080.m3u8
        """.trimIndent()
        val raw = RawStream(
            serverId = "multimovies",
            serverName = "Multimovies StreamHG",
            url = "https://example.com/master.m3u8",
            isM3u8 = true,
            qualityHint = 1080,
            inlineManifest = master,
        )

        StreamEngine.emit(listOf(raw), { links += it }, "en", probeManifests = false)

        kotlin.test.assertTrue(links.single().url.startsWith("http://127.0.0.1:"), links.single().url)
    }

    @Test
    fun sameCdnFileFromTwoEmbedRoutesIsEmittedOnce() = runBlocking {
        val links = mutableListOf<ExtractorLink>()
        val a = RawStream(
            serverId = "multimovies",
            serverName = "MultiMovies (streamhg)",
            url = "https://cdn.test/hls2/01/12796/msuvfele4b3i_,l,n,h,.urlset/master.m3u8?t=one",
            isM3u8 = true,
            qualityHint = 1080,
            inlineManifest = "#EXTM3U\n#EXT-X-STREAM-INF:RESOLUTION=1920x1080\nv.m3u8",
        )
        val b = a.copy(
            serverName = "Multimovies StreamHG",
            url = "https://cdn.test/hls2/01/12796/msuvfele4b3i_,l,n,h,.urlset/master.m3u8?t=two",
        )

        StreamEngine.emit(listOf(a, b), { links += it }, "en", probeManifests = false)

        assertEquals(1, links.size)
    }
}
