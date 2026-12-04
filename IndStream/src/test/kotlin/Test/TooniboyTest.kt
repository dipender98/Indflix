package Test

import com.indstream.util.Base64Kit
import com.indstream.catalog.ServerFarm
import com.indstream.providers.tooniboy.TooniboyResolver
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.json.JSONObject

class TooniboyTest {

    @Test
    fun registry_isFourthAndAnimeOnly() {
        val first = ServerFarm.allServers.first()
        assertEquals("moviebox", first.id)
        val tooniboy = ServerFarm.allServers.first { it.id == "tooniboy" }
        assertEquals(3, ServerFarm.allServers.indexOf(tooniboy))
        assertEquals("ToonStream", tooniboy.name)
        assertEquals("tooniboy", TooniboyResolver.id)
        assertTrue(tooniboy.animeOnly)
        assertEquals("https://tooniboy.xyz/", tooniboy.referer)
        assertTrue(tooniboy.movieUrl.startsWith("https://tooniboy.xyz/home"))
        assertTrue(tooniboy.tvUrl.startsWith("https://tooniboy.xyz/home"))
    }

    @Test
    fun parsesSearchJson() {
        val cards = TooniboyResolver.parseSearch(
            """{"count":2,"data":[{"title":"Naruto","type":"series","url":"/series/naruto"},{"title":"Naruto the Movie","type":"movie","url":"/movies/naruto-the-movie"}]}""",
        )
        assertEquals(2, cards.size)
        assertEquals("/series/naruto", cards[0].url)
        assertFalse(cards[0].movie)
        assertTrue(cards[1].movie)
        assertTrue(TooniboyResolver.parseSearch("not json").isEmpty())
        assertTrue(TooniboyResolver.parseSearch(null).isEmpty())
    }

    @Test
    fun picksSeriesBeforeSequelWhenTitleIsExact() {
        val cards = TooniboyResolver.parseSearch(
            """{"data":[{"title":"Naruto Shippuden","type":"series","url":"/series/naruto-shippuden"},{"title":"Naruto","type":"series","url":"/series/naruto"}]}""",
        )
        assertEquals("/series/naruto", TooniboyResolver.pick(cards, "Naruto", null, false)?.url)
        assertNull(TooniboyResolver.pick(cards, "Bleach", null, false))
    }

    @Test
    fun extractsAndPrioritizesEmbeds() {
        val html = """
            <div data-src="https://filesforever.link/embed/a"></div>
            <div data-src="https://vidmoly.net/embed-b.html"></div>
            <iframe src="https://cloudy.upns.one/#token"></iframe>
            <div data-src="https://filesforever.link/embed/a"></div>
        """.trimIndent()
        val embeds = TooniboyResolver.parseEmbeds(html)
        assertEquals(3, embeds.size)
        assertEquals(
            listOf("https://vidmoly.net/embed-c.html"),
            TooniboyResolver.parseEmbeds("""<div data-src="//vidmoly.net/embed-c.html"></div>"""),
        )
        assertEquals(
            listOf("https://abyssplayer.com/lazy"),
            TooniboyResolver.parseEmbeds("""<div data-lazy-src="https://abyssplayer.com/lazy"></div>"""),
        )
        assertEquals(0, TooniboyResolver.embedPriority("https://vidmoly.net/embed-b.html"))
        assertEquals(1, TooniboyResolver.embedPriority("https://cloudy.upns.one/#token"))
        assertTrue(TooniboyResolver.embedPriority("https://filesforever.link/embed/a") > 1)
    }

    @Test
    fun extractsFilesforeverSlug() {
        assertEquals("sakyca4", TooniboyResolver.filesforeverSlug("https://filesforever.link/embed/sakyca4"))
        assertEquals("tmssd6w", TooniboyResolver.filesforeverSlug("https://filesforever.link/file/tmssd6w"))
        assertNull(TooniboyResolver.filesforeverSlug("https://vidmoly.net/embed-b.html"))
    }

    @Test
    fun extractsVidaraCode() {
        assertEquals("6eMTSMUskCPM", TooniboyResolver.vidaraCode("https://vidara.to/e/6eMTSMUskCPM"))
        assertEquals("abc123", TooniboyResolver.vidaraCode("https://vidara.to/e/abc123?24"))
        assertNull(TooniboyResolver.vidaraCode("https://vidmoly.net/embed-b.html"))
    }

    @Test
    fun vidaraRanksAheadOfAbyss() {
        val vidara = TooniboyResolver.embedPriority("https://vidara.to/e/6eMTSMUskCPM")
        val abyss = TooniboyResolver.embedPriority("https://abyssplayer.com/OrZbOKNWP")
        assertTrue(vidara < abyss)
    }

    @Test
    fun ignoresTrailerAndBlankEmbeds() {
        val html = """
            <iframe src="https://www.youtube.com/embed/xBnMBU1DhFU"></iframe>
            <div data-src="https://vidmoly.net/embed-b.html"></div>
            <iframe src="about:blank"></iframe>
        """.trimIndent()
        assertEquals(listOf("https://vidmoly.net/embed-b.html"), TooniboyResolver.parseEmbeds(html))
    }

    @Test
    fun rejectsNonMediaSegmentBodies() {
        assertFalse(TooniboyResolver.segmentHeadLooksPlayable(ByteArray(0)))
        assertFalse(TooniboyResolver.segmentHeadLooksPlayable("\u0000\u0000".toByteArray()))
        assertFalse(TooniboyResolver.segmentHeadLooksPlayable("#EXTM3U\n#EXT-X-VERSION:6".toByteArray()))
        assertFalse(TooniboyResolver.segmentHeadLooksPlayable("<html><body>blocked</body></html>".toByteArray()))
        assertFalse(TooniboyResolver.segmentHeadLooksPlayable("""{"error":"denied"}""".toByteArray()))
        assertFalse(TooniboyResolver.segmentHeadLooksPlayable("[]".toByteArray()))
    }

    @Test
    fun acceptsTransportAndFragmentedMp4Segments() {
        assertTrue(TooniboyResolver.segmentHeadLooksPlayable(byteArrayOf(0x47, 0x40, 0x00, 0x10)))
        assertTrue(TooniboyResolver.segmentHeadLooksPlayable("\u0000\u0000\u0000\u0018ftypisom".toByteArray()))
        assertTrue(TooniboyResolver.segmentHeadLooksPlayable(byteArrayOf(0x1A, 0x45.toByte(), 0xDF.toByte(), 0xA3.toByte())))
    }

    @Test
    fun segmentProbeRequiresActualMediaBytes() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        fun route(path: String, body: ByteArray) {
            server.createContext(path) { exchange ->
                exchange.responseHeaders.add("Content-Type", "text/css")
                exchange.sendResponseHeaders(200, if (body.isEmpty()) -1L else body.size.toLong())
                if (body.isNotEmpty()) exchange.responseBody.use { it.write(body) }
                exchange.close()
            }
        }
        route("/empty", ByteArray(0))
        route("/playlist", "#EXTM3U\n#EXTINF:10,\nsegment.ts".toByteArray())
        route("/media", byteArrayOf(0x47, 0x40, 0x00, 0x10, 0x00, 0x00))
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            assertFalse(TooniboyResolver.probeSegment("$base/empty", emptyMap()))
            assertFalse(TooniboyResolver.probeSegment("$base/playlist", emptyMap()))
            assertTrue(TooniboyResolver.probeSegment("$base/media", emptyMap()))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun filesforeverRanksAheadOfUnknownEmbeds() {
        val filesforever = TooniboyResolver.embedPriority("https://filesforever.link/embed/sakyca4")
        assertEquals(2, filesforever)
        assertTrue(TooniboyResolver.embedPriority("https://abyssplayer.com/yAotaWZQd") > filesforever)
        assertTrue(TooniboyResolver.embedPriority("https://unknown.example/embed/x") > filesforever)
    }

    @Test
    fun parseMirrorsBuildsStreamingUrls() {
        val mresult = JSONObject()
            .put("streamhg", "abc123")
            .put("earnvids", "def456")
            .put("byse", "ghi789")
        val sources = JSONObject()
            .put(
                "streamhg",
                JSONObject().put("friendlyName", "streamhg").put("siteUrl", "https://hanerix.com/e/"),
            )
            .put(
                "earnvids",
                JSONObject().put("friendlyName", "earnvids").put("siteUrl", "https://morencius.com/v/"),
            )
            .put(
                "byse",
                JSONObject().put("friendlyName", "byse").put("siteUrl", "https://bysetayico.com/e/"),
            )
        val body = JSONObject()
            .put("sources", sources)
            .put("mresult", Base64Kit.encode(mresult.toString().toByteArray()))
            .toString()

        assertEquals(
            setOf(
                "StreamHG" to "https://hanerix.com/e/abc123",
                "EarnVids" to "https://morencius.com/v/def456",
                "Byse" to "https://bysetayico.com/e/ghi789",
            ),
            TooniboyResolver.parseMirrors(body).map { it.name to it.url }.toSet(),
        )
    }
}
