package Test

import com.indstream.providers.meowtv.MeowTvResolver
import com.indstream.catalog.ServerFarm
import com.indstream.catalog.ServerIdType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MeowTvTest {

    @Test
    fun meowtv_usesStreamsRoute() {
        val s = ServerFarm.allServers.first { it.id == "meowtv" }
        assertEquals("MeowTV", s.name)
        assertEquals(ServerIdType.TMDB, s.idType)
        assertTrue(s.isJsonApi)
        assertEquals(
            "https://api.meowtv.ru/streams/movie/693134?s=acme&list=1",
            ServerFarm.buildMovieUrl(s, "693134"),
        )
        assertEquals(
            "https://api.meowtv.ru/streams/tv/1396/1/1?s=acme&list=1",
            ServerFarm.buildTvUrl(s, "1396", 1, 1),
        )
    }

    @Test
    fun decryptStreams_matchesVector() {
        assertEquals(
            """{"streams":[]}""",
            MeowTvResolver.decryptStreams("0000000000000000", "oenbjh68cpIi85zAUYU="),
        )
    }

    @Test
    fun decryptStreams_nullOnBlank() {
        assertEquals(null, MeowTvResolver.decryptStreams(null, "AAAA"))
        assertEquals(null, MeowTvResolver.decryptStreams("abc", null))
        assertEquals(null, MeowTvResolver.decryptStreams("", ""))
    }

    @Test
    fun meowStreams_parsesPayload() {
        val plain = """{"streams":[
          {"language":"Hindi","url":"https://cdn.example.com/a/index.m3u8","headers":{"Referer":"https://ref.example.com/"}},
          {"language":"English","url":"https://cdn.example.com/b/index.m3u8","headers":{}},
          {"language":"Bad","url":"not-a-url"}
        ]}"""
        val streams = MeowTvResolver.meowStreams(plain)
        assertEquals(2, streams.size)
        assertEquals("Hindi", streams[0].language)
        assertEquals("https://cdn.example.com/a/index.m3u8", streams[0].url)
        assertEquals("https://ref.example.com/", streams[0].headers["Referer"])
        assertEquals("English", streams[1].language)
        assertTrue(MeowTvResolver.meowStreams(null).isEmpty())
        assertTrue(MeowTvResolver.meowStreams("{}").isEmpty())
        assertTrue(MeowTvResolver.meowStreams("nope").isEmpty())
    }
}
