package Test

import com.indstream.util.AbyssProxy
import com.indstream.util.HttpKit
import com.indstream.util.PlaybackHeaders
import com.indstream.catalog.ServerFarm
import com.indstream.shared.StreamEngine
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TooniboyLiveCheckTest {

    @Test
    fun tooniboy_liveNarutoEpisode() = runBlocking {
        val spec = ServerFarm.allServers.first { it.id == "tooniboy" }
        val out = StreamEngine.resolveOne(spec, 46260, null, "tv", 1, 1)
        println("tooniboy Naruto S1E1 -> ${out.size} streams")
        for (s in out) {
            val alive = HttpKit.aliveCheck(s.url, s.referer, s.extraHeaders) != false
            val origin = PlaybackHeaders.header(s.extraHeaders, "Origin")
            val referer = PlaybackHeaders.header(s.extraHeaders, "Referer")
            println("  ${s.qualityHint}p alive=$alive referer=${referer?.take(60)} origin=$origin url=${s.url.take(80)}")
        }
        assertTrue(out.isNotEmpty(), "tooniboy must resolve a playable Naruto episode")
        assertTrue(out.all { it.url.startsWith("http") })
        assertTrue(out.any { it.serverName.contains("Abyss") }, "Abyss mirror must be visible")
        // The site rotates its file hosts, so assert a referer-gated host mirror instead of a name.
        assertTrue(
            out.any { PlaybackHeaders.header(it.extraHeaders, "Referer") != null },
            "a file-host mirror must be visible",
        )
        assertTrue(out.any { it.serverName.contains("Ravok") }, "Ravok mirror must be visible")
        assertTrue(out.map { it.serverName }.distinct().size >= 2)
        assertTrue(out.all {
            it.url.startsWith("http://127.0.0.1:") ||
                PlaybackHeaders.header(it.extraHeaders, "Origin") != null
        })
    }

    @Test
    fun tooniboy_liveNarutoMovie() = runBlocking {
        val spec = ServerFarm.allServers.first { it.id == "tooniboy" }
        val out = StreamEngine.resolveOne(spec, 317442, null, "movie", 0, 0)
        println("tooniboy The Last Naruto movie -> ${out.size} streams")
        for (s in out) {
            val alive = HttpKit.aliveCheck(s.url, s.referer, s.extraHeaders) != false
            println("  ${s.qualityHint}p alive=$alive referer=${s.referer?.take(60)} url=${s.url.take(80)}")
        }

        assertTrue(out.all { it.url.startsWith("http") })
    }

    @Test
    fun abyss_localBridgeServesRanges() = runBlocking {
        val stream = AbyssProxy.resolve("https://abyssplayer.com/OrZbOKNWP")
        if (stream == null) {
            println("abyss embed expired; range check skipped")
            return@runBlocking
        }
        val first = app.get(stream.url, headers = mapOf("Range" to "bytes=0-1023"))
        val firstBytes = first.body.bytes()
        println("abyss local first range code=${first.code} size=${firstBytes.size}")
        assertEquals(206, first.code)
        assertEquals(1024, firstBytes.size)
        assertEquals("ftyp", String(firstBytes, 4, 4, Charsets.ISO_8859_1))

        val second = app.get(stream.url, headers = mapOf("Range" to "bytes=2097152-2098175"))
        val secondBytes = second.body.bytes()
        println("abyss local second range code=${second.code} size=${secondBytes.size}")
        assertEquals(206, second.code)
        assertEquals(1024, secondBytes.size)
    }
}
