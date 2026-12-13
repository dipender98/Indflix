package Test

import com.indstream.catalog.ServerFarm
import com.indstream.shared.StreamEngine
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertTrue

class NewProvidersLiveTest {

    private suspend fun resolve(id: String, tmdbId: Int, imdbId: String?) {
        val spec = ServerFarm.allServers.first { it.id == id }
        val out = StreamEngine.resolveOne(spec, tmdbId, imdbId, "movie", 0, 0)
        println("$id -> ${out.size}")
        out.forEach { println("  q=${it.qualityHint} label=${it.mediaLabel.take(80)} ${it.url.take(130)}") }
        assertTrue(out.isNotEmpty(), "$id must resolve live movie streams")
        assertTrue(out.all { it.qualityHint == 0 || it.qualityHint >= 720 }, "never emit below 720p")
    }

    @Test
    fun bingrMovie() = runBlocking { resolve("bingr", 27205, "tt1375666") }

    @Test
    fun vumetoMovie() = runBlocking { resolve("vumeto", 27205, "tt1375666") }

    @Test
    fun bikiniflixMovie() = runBlocking { resolve("bikiniflix", 27205, "tt1375666") }

    @Test
    fun meowtvMovie() = runBlocking { resolve("meowtv", 27205, "tt1375666") }

    @Test
    fun cnoMovie() = runBlocking { resolve("cno", 693134, "tt15239678") }

    @Test
    fun play4uMovie() = runBlocking { resolve("play4u", 693134, "tt15239678") }
}
