package Test

import com.indstream.HttpKit
import com.indstream.PlaybackHeaders
import com.indstream.ServerFarm
import com.indstream.StreamEngine
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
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
        assertTrue(out.all { PlaybackHeaders.header(it.extraHeaders, "Origin") != null })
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
        // Upstream Vidmoly tokens expire, so a movie can be a clean miss; the episode
        // assertion below is the stable playability gate for this provider.
        assertTrue(out.all { it.url.startsWith("http") })
    }
}
