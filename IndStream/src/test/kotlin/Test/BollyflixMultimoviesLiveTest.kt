package Test

import com.indstream.catalog.ServerFarm
import com.indstream.shared.StreamEngine
import kotlinx.coroutines.runBlocking
import kotlin.test.Test

class BollyflixMultimoviesLiveTest {
    @Test
    fun bollyflixMovie() = runBlocking {
        val spec = ServerFarm.allServers.first { it.id == "bollyflix" }
        val out = StreamEngine.resolveOne(spec, 1184918, "tt29623480", "movie", 0, 0)
        println("bollyflix -> ${out.size}")
        out.forEach { println("  q=${it.qualityHint} label=${it.mediaLabel.take(90)} ${it.url.take(140)}") }
        kotlin.test.assertTrue(out.isNotEmpty(), "bollyflix must resolve live movie streams")
        kotlin.test.assertTrue(out.all { it.qualityHint == 0 || it.qualityHint >= 720 }, "never emit below 720p")
    }

    @Test
    fun bollyflixTv() = runBlocking {
        val spec = ServerFarm.allServers.first { it.id == "bollyflix" }
        val out = StreamEngine.resolveOne(spec, 1399, "tt0944947", "tv", 1, 1)
        println("bollyflix tv -> ${out.size}")
        out.forEach { println("  q=${it.qualityHint} label=${it.mediaLabel.take(90)} ${it.url.take(140)}") }
        kotlin.test.assertTrue(out.isNotEmpty(), "bollyflix must resolve live tv streams")
        kotlin.test.assertTrue(out.all { it.qualityHint == 0 || it.qualityHint >= 720 }, "never emit below 720p")
    }

    @Test
    fun multimoviesMovie() = runBlocking {
        val spec = ServerFarm.allServers.first { it.id == "multimovies" }
        val out = StreamEngine.resolveOne(spec, 1184918, "tt29623480", "movie", 0, 0)
        println("multimovies -> ${out.size}")
        out.forEach { println("  q=${it.qualityHint} label=${it.mediaLabel.take(90)} ${it.url.take(140)}") }
        kotlin.test.assertTrue(out.isNotEmpty(), "multimovies must resolve live movie streams")
        kotlin.test.assertTrue(out.all { it.qualityHint == 0 || it.qualityHint >= 720 }, "never emit below 720p")
    }
}
