package Test

import com.indstream.catalog.ServerFarm
import com.indstream.shared.StreamEngine
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AnimeWorldLiveCheckTest {

    @Test
    fun animeWorld_liveBlueBoxEpisode() = runBlocking {
        val spec = ServerFarm.allServers.first { it.id == "animeworld" }
        val out = StreamEngine.resolveOne(spec, 207347, null, "tv", 1, 1)
        val abyss = out.filter { it.serverName.contains("Abyss") }
        println("animeworld streams: ${out.map { "${it.serverName}/${it.audioLabel}:${it.qualityHint}:${it.url.take(50)}" }}")
        assertTrue(abyss.size >= 5, "expected every language link")
        assertTrue(abyss.any { it.audioLabel.equals("Hindi", true) })
        assertTrue(abyss.any { it.audioLabel.equals("English", true) })
        assertTrue(out.any { it.serverName.contains("playX") }, "playX mirror must be visible")
        val playX = out.first { it.serverName.contains("playX") }
        val playXMaster = app.get(
            playX.url,
            headers = mapOf("Referer" to "https://ravok.buzz/"),
            timeout = 15,
        )
        assertEquals(200, playXMaster.code)
        assertTrue(playXMaster.text.contains("#EXTM3U"))
        assertTrue(playX.requiresBridge)

        val stream = abyss.first()
        assertTrue(stream.qualityHint == 0 || stream.qualityHint >= 720)
        val range = app.get(stream.url, headers = mapOf("Range" to "bytes=0-1023"))
        val bytes = range.body.bytes()
        println("animeworld abyss range: code=${range.code} size=${bytes.size} height=${stream.qualityHint}")
        assertEquals(206, range.code)
        assertEquals(1024, bytes.size)
        assertEquals("ftyp", String(bytes, 4, 4, Charsets.ISO_8859_1))
    }
}
