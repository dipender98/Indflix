package Test

import com.indstream.catalog.ServerFarm
import com.indstream.shared.StreamEngine
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertTrue

class MoviesDriveLiveTest {

    private suspend fun emittedQualities(tmdbId: Int, imdbId: String?, type: String, season: Int, episode: Int): List<Int> {
        val spec = ServerFarm.allServers.first { it.id == "moviesdrive" }
        val out = StreamEngine.resolveOne(spec, tmdbId, imdbId, type, season, episode)
        println("moviesdrive -> ${out.size}")
        out.forEach { println("  q=${it.qualityHint} label=${it.mediaLabel.take(90)} ${it.url.take(120)}") }
        assertTrue(out.all { it.qualityHint == 0 || it.qualityHint >= 720 }, "never emit below 720p")
        val qualities = mutableListOf<Int>()
        StreamEngine.emit(out, onLink = { qualities += it.quality })
        println("moviesdrive emitted -> $qualities")
        return qualities
    }

    @Test
    fun wildRobotMovie() = runBlocking {
        val qualities = emittedQualities(1184918, "tt29623480", "movie", 0, 0)
        assertTrue(qualities.isNotEmpty(), "moviesdrive must emit at least one playable link")
        assertTrue(qualities.all { it >= 720 }, "emitted links must be at least 720p")
    }

    @Test
    fun inceptionMovie() = runBlocking {
        val qualities = emittedQualities(27205, "tt1375666", "movie", 0, 0)
        assertTrue(qualities.isNotEmpty(), "moviesdrive must emit at least one playable link")
        assertTrue(qualities.all { it >= 720 }, "emitted links must be at least 720p")
        assertTrue(qualities.distinct().size >= 2, "moviesdrive must emit more than one quality")
    }

    @Test
    fun gameOfThronesTv() = runBlocking {
        val qualities = emittedQualities(1399, "tt0944947", "tv", 1, 1)
        assertTrue(qualities.isNotEmpty(), "moviesdrive must emit at least one playable link")
        assertTrue(qualities.all { it >= 720 }, "emitted links must be at least 720p")
    }

    @Test
    fun jawanMovie() = runBlocking {
        val qualities = emittedQualities(872906, "tt12867578", "movie", 0, 0)
        assertTrue(qualities.isNotEmpty(), "moviesdrive must emit at least one playable link")
        assertTrue(qualities.all { it >= 720 }, "emitted links must be at least 720p")
    }
}
