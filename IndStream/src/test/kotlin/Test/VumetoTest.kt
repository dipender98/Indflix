package Test

import com.indstream.providers.vumeto.VumetoResolver
import com.indstream.catalog.ServerFarm
import com.indstream.catalog.ServerIdType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class VumetoTest {

    @Test
    fun vumeto_usesEmbedRoute() {
        val s = ServerFarm.allServers.first { it.id == "vumeto" }
        assertEquals("Vumeto", s.name)
        assertEquals(ServerIdType.TMDB, s.idType)
        assertEquals(
            "https://player.vumeto.live/embed/movie/157336",
            ServerFarm.buildMovieUrl(s, "157336"),
        )
        assertEquals(
            "https://player.vumeto.live/embed/tv/1396/1/1",
            ServerFarm.buildTvUrl(s, "1396", 1, 1),
        )
    }

    @Test
    fun vumetoSessionToken_extractsMeta() {
        val html = """<meta name="vumeto-session" content="tokABC123" data-providers="uwu,play4u"/>"""
        assertEquals("tokABC123", VumetoResolver.vumetoSessionToken(html))
        assertEquals(null, VumetoResolver.vumetoSessionToken("<html></html>"))
        assertEquals(null, VumetoResolver.vumetoSessionToken(null))
    }

    @Test
    fun vumetoSources_parsesSources() {
        val json = """
            {"sources":[
              {"url":"/media/xsBnAtBfE_dyUXzg3hz5sOFH/index.m3u8","type":"application/x-mpegurl","quality":"720p","language":"English","provider":"uwu","audioOptionKey":"abc","subtitles":[{"url":"/media/4tBq6OkdELfgU9I_60clsOTY/stream.mp4","lang":"en","label":"English"}]},
              {"url":"https://proxy.example.com/hls?t=xyz","quality":"1080p","language":"Original","provider":"cinelite-vault","subtitles":[]},
              {"url":"","quality":"720p"}
            ]}
        """.trimIndent()
        val src = VumetoResolver.vumetoSources(json)
        assertEquals(2, src.size)
        assertEquals("https://player.vumeto.live/media/xsBnAtBfE_dyUXzg3hz5sOFH/index.m3u8", src[0].url)
        assertEquals("720p", src[0].quality)
        assertEquals("English", src[0].language)
        assertEquals("uwu", src[0].provider)
        assertEquals(1, src[0].subtitles.size)
        assertEquals(
            "https://player.vumeto.live/media/4tBq6OkdELfgU9I_60clsOTY/stream.mp4",
            src[0].subtitles[0].url,
        )
        assertEquals("https://proxy.example.com/hls?t=xyz", src[1].url)
        assertTrue(VumetoResolver.vumetoSources("""{"sources":[]}""").isEmpty())
        assertTrue(VumetoResolver.vumetoSources(null).isEmpty())
        assertTrue(VumetoResolver.vumetoSources("nope").isEmpty())
    }
}
