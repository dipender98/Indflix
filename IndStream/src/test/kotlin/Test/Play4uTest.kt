package Test

import com.indstream.providers.play4u.Play4uResolver
import com.indstream.catalog.ServerFarm
import com.indstream.catalog.ServerIdType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class Play4uTest {

    @Test
    fun play4u_usesImdbRoute() {
        val s = ServerFarm.allServers.first { it.id == "play4u" }
        assertEquals("Play4u", s.name)
        assertEquals(ServerIdType.IMDB, s.idType)
        assertEquals(
            "https://play4u.org/watch/tt15239678",
            ServerFarm.buildMovieUrl(s, "tt15239678"),
        )
    }

    @Test
    fun paDecode_decodesSealedUrl() {
        val sealed = "pa!~GBVABV5JW10DFB9EHBYAAUgSWBFPQhxdXAYTCwYIAiQnCFgfQ3o1G0Q-ZEAkEyIGPkUbNFE4HgN8O1JmEmJEGSUcODoZQiwiCWIDUgI1fiBkQwNDAlQKYhsnPh4ZIVA5Dn8QQRo7Q1IpAX4WBiULa0Z5GgZEIRkmJTw2Jyx7ChQzAxwlckIlUBZMNgAnJAwlfwFcBj0DHEI"
        assertEquals(
            "https://furiosamedia.vip/range/WBi425KEzpKI3PaGgShhQ0T3uMK3RgO7mWyYW41ICeOucrTJUI0w1g5gOhB_r4WaIoKeliO17HlSecDgF0HjgpT4UQNSFAVyqRo1SC2DdcaEtUAmHRr9gQ.js",
            Play4uResolver.paDecode(sealed),
        )
    }

    @Test
    fun paDecode_passthroughAndRejects() {
        assertEquals("https://cdn.example.com/x.m3u8", Play4uResolver.paDecode("https://cdn.example.com/x.m3u8"))
        assertEquals(null, Play4uResolver.paDecode(""))
        assertEquals(null, Play4uResolver.paDecode(null))
        assertEquals(null, Play4uResolver.paDecode("pa!~%%%not-base64%%%"))
        assertEquals(null, Play4uResolver.paDecode("/relative/path.m3u8"))
    }

    @Test
    fun play4uStreamUrls_extractsDecoded() {
        val sealed = "pa!~GBVABV5JW10DFB9EHBYAAUgSWBFPQhxdXAYTCwYIAiQnCFgfQ3o1G0Q-ZEAkEyIGPkUbNFE4HgN8O1JmEmJEGSUcODoZQiwiCWIDUgI1fiBkQwNDAlQKYhsnPh4ZIVA5Dn8QQRo7Q1IpAX4WBiULa0Z5GgZEIRkmJTw2Jyx7ChQzAxwlckIlUBZMNgAnJAwlfwFcBj0DHEI"
        val html = """{"streams":[{"m3u8_url":"$sealed","m3u8_path":null},{"m3u8_url":"https://cdn.example.com/y.m3u8"}]}"""
        val urls = Play4uResolver.play4uStreamUrls(html)
        assertEquals(2, urls.size)
        assertTrue(urls[0].startsWith("https://furiosamedia.vip/range/"))
        assertEquals("https://cdn.example.com/y.m3u8", urls[1])
        assertTrue(Play4uResolver.play4uStreamUrls("<html></html>").isEmpty())
        assertTrue(Play4uResolver.play4uStreamUrls(null).isEmpty())
    }
}
