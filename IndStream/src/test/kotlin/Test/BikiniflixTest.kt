package Test

import com.indstream.providers.bikiniflix.BikiniflixResolver
import com.indstream.catalog.ServerFarm
import com.indstream.catalog.ServerIdType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BikiniflixTest {

    @Test
    fun bikiniflix_usesSource1Route() {
        val s = ServerFarm.allServers.first { it.id == "bikiniflix" }
        assertEquals("BikiniFlix", s.name)
        assertEquals(ServerIdType.TMDB, s.idType)
        assertEquals(
            "https://media.bikiniflix.xyz/source1/movie/693134?format=png&title=693134",
            ServerFarm.buildMovieUrl(s, "693134"),
        )
        assertEquals(
            "https://media.bikiniflix.xyz/source1/tv/1396/1/1?format=png&title=1396",
            ServerFarm.buildTvUrl(s, "1396", 1, 1),
        )
    }

    @Test
    fun bikiniAsset_parsesUrlAndCaptions() {
        val json = """{"captions":[{"label":"en","language":"en","url":"/asset/bikini1/captoken"}],"encoded":"none","url":"/asset/bikini1/mastertoken.m3u8"}"""
        val asset = BikiniflixResolver.bikiniAsset(json, "https://media.bikiniflix.xyz")
        assertEquals("https://media.bikiniflix.xyz/asset/bikini1/mastertoken.m3u8", asset?.url)
        assertEquals(1, asset?.captions?.size)
        assertEquals("en", asset?.captions?.first()?.language)
        assertEquals(
            "https://media.bikiniflix.xyz/asset/bikini1/captoken",
            asset?.captions?.first()?.url,
        )
    }

    @Test
    fun bikiniAsset_nullOnGarbage() {
        assertEquals(null, BikiniflixResolver.bikiniAsset(null, "https://media.bikiniflix.xyz"))
        assertEquals(null, BikiniflixResolver.bikiniAsset("", "https://media.bikiniflix.xyz"))
        assertEquals(null, BikiniflixResolver.bikiniAsset("nope", "https://media.bikiniflix.xyz"))
        assertEquals(null, BikiniflixResolver.bikiniAsset("""{"captions":[]}""", "https://media.bikiniflix.xyz"))
        assertTrue(BikiniflixResolver.bikiniAsset("""{"url":"/asset/x.m3u8"}""", "https://media.bikiniflix.xyz") != null)
    }
}
