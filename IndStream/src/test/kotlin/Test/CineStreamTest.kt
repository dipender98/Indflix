package Test

import com.indstream.resolvers.CineverseResolver

import com.indstream.ServerFarm
import com.indstream.StreamEngine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CineStreamTest {
    @Test
    fun registry_and_multiMoviesUrls() {
        val spec = ServerFarm.allServers.first { it.id == "cineverse" }
        assertEquals("CineStream", spec.name)
        assertEquals(
            "https://rozgarlelo.modiplay.xyz/embed/tmdb/movie?id=533535",
            ServerFarm.buildMovieUrl(spec, "533535"),
        )
        assertEquals(
            "https://rozgarlelo.modiplay.xyz/embed/tmdb/tv?id=1396&s=1&e=2",
            ServerFarm.buildTvUrl(spec, "1396", 1, 2),
        )
    }

    @Test
    fun parsesDirectAndProxyStreams() {
        val html = """
            <script>
              var directSrc = "/stream/master.m3u8?token=abc";
              var player = { src: "stream_proxy.php?id=1" };
            </script>
        """.trimIndent()
        val direct = CineverseResolver.parseCineverseStreams(
            html,
            "https://rozgarlelo.modiplay.xyz/embed/tmdb/movie?id=1",
        )
        assertTrue(direct.any { it == "https://rozgarlelo.modiplay.xyz/stream/master.m3u8?token=abc" })

        val proxy = CineverseResolver.parseCineverseProxy(
            """<script>const u = "?url=https%3A%2F%2Fcdn.example%2Fmaster.m3u8%3Ft%3D1";</script>""",
        )
        assertEquals(listOf("https://cdn.example/master.m3u8?t=1"), proxy)
    }

    @Test
    fun ignoresNonMediaPayloads() {
        assertTrue(CineverseResolver.parseCineverseStreams("<html>garbage</html>", "https://x.test/").isEmpty())
        assertTrue(CineverseResolver.parseCineverseProxy("<html>garbage</html>").isEmpty())
    }
}
