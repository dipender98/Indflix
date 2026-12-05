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
}
