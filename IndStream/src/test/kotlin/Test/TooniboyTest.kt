package Test

import com.indstream.ServerFarm
import com.indstream.resolvers.Tooniboy
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TooniboyTest {

    @Test
    fun registry_isFourthAndAnimeOnly() {
        val first = ServerFarm.allServers.first()
        assertEquals("moviebox", first.id)
        val tooniboy = ServerFarm.allServers.first { it.id == "tooniboy" }
        assertEquals(3, ServerFarm.allServers.indexOf(tooniboy))
        assertEquals("Tooniboy", tooniboy.name)
        assertTrue(tooniboy.animeOnly)
        assertEquals("https://tooniboy.xyz/", tooniboy.referer)
        assertTrue(tooniboy.movieUrl.startsWith("https://tooniboy.xyz/home"))
        assertTrue(tooniboy.tvUrl.startsWith("https://tooniboy.xyz/home"))
    }

    @Test
    fun parsesSearchJson() {
        val cards = Tooniboy.parseSearch(
            """{"count":2,"data":[{"title":"Naruto","type":"series","url":"/series/naruto"},{"title":"Naruto the Movie","type":"movie","url":"/movies/naruto-the-movie"}]}""",
        )
        assertEquals(2, cards.size)
        assertEquals("/series/naruto", cards[0].url)
        assertFalse(cards[0].movie)
        assertTrue(cards[1].movie)
        assertTrue(Tooniboy.parseSearch("not json").isEmpty())
        assertTrue(Tooniboy.parseSearch(null).isEmpty())
    }

    @Test
    fun picksSeriesBeforeSequelWhenTitleIsExact() {
        val cards = Tooniboy.parseSearch(
            """{"data":[{"title":"Naruto Shippuden","type":"series","url":"/series/naruto-shippuden"},{"title":"Naruto","type":"series","url":"/series/naruto"}]}""",
        )
        assertEquals("/series/naruto", Tooniboy.pick(cards, "Naruto", null, false)?.url)
        assertNull(Tooniboy.pick(cards, "Bleach", null, false))
    }

    @Test
    fun extractsAndPrioritizesEmbeds() {
        val html = """
            <div data-src="https://filesforever.link/embed/a"></div>
            <div data-src="https://vidmoly.net/embed-b.html"></div>
            <iframe src="https://cloudy.upns.one/#token"></iframe>
            <div data-src="https://filesforever.link/embed/a"></div>
        """.trimIndent()
        val embeds = Tooniboy.parseEmbeds(html)
        assertEquals(3, embeds.size)
        assertEquals(
            listOf("https://vidmoly.net/embed-c.html"),
            Tooniboy.parseEmbeds("""<div data-src="//vidmoly.net/embed-c.html"></div>"""),
        )
        assertEquals(
            listOf("https://abyssplayer.com/lazy"),
            Tooniboy.parseEmbeds("""<div data-lazy-src="https://abyssplayer.com/lazy"></div>"""),
        )
        assertEquals(0, Tooniboy.embedPriority("https://vidmoly.net/embed-b.html"))
        assertEquals(1, Tooniboy.embedPriority("https://cloudy.upns.one/#token"))
        assertTrue(Tooniboy.embedPriority("https://filesforever.link/embed/a") > 1)
    }

    @Test
    fun extractsFilesforeverSlug() {
        assertEquals("sakyca4", Tooniboy.filesforeverSlug("https://filesforever.link/embed/sakyca4"))
        assertEquals("tmssd6w", Tooniboy.filesforeverSlug("https://filesforever.link/file/tmssd6w"))
        assertNull(Tooniboy.filesforeverSlug("https://vidmoly.net/embed-b.html"))
    }

    @Test
    fun extractsVidaraCode() {
        assertEquals("6eMTSMUskCPM", Tooniboy.vidaraCode("https://vidara.to/e/6eMTSMUskCPM"))
        assertEquals("abc123", Tooniboy.vidaraCode("https://vidara.to/e/abc123?24"))
        assertNull(Tooniboy.vidaraCode("https://vidmoly.net/embed-b.html"))
    }

    @Test
    fun vidaraRanksAheadOfAbyss() {
        val vidara = Tooniboy.embedPriority("https://vidara.to/e/6eMTSMUskCPM")
        val abyss = Tooniboy.embedPriority("https://abyssplayer.com/OrZbOKNWP")
        assertTrue(vidara < abyss)
    }

    @Test
    fun ignoresTrailerAndBlankEmbeds() {
        val html = """
            <iframe src="https://www.youtube.com/embed/xBnMBU1DhFU"></iframe>
            <div data-src="https://vidmoly.net/embed-b.html"></div>
            <iframe src="about:blank"></iframe>
        """.trimIndent()
        assertEquals(listOf("https://vidmoly.net/embed-b.html"), Tooniboy.parseEmbeds(html))
    }

    @Test
    fun rejectsNonMediaSegmentBodies() {
        assertFalse(Tooniboy.segmentHeadLooksPlayable(ByteArray(0)))
        assertFalse(Tooniboy.segmentHeadLooksPlayable("\u0000\u0000".toByteArray()))
        assertFalse(Tooniboy.segmentHeadLooksPlayable("#EXTM3U\n#EXT-X-VERSION:6".toByteArray()))
        assertFalse(Tooniboy.segmentHeadLooksPlayable("<html><body>blocked</body></html>".toByteArray()))
        assertFalse(Tooniboy.segmentHeadLooksPlayable("""{"error":"denied"}""".toByteArray()))
        assertFalse(Tooniboy.segmentHeadLooksPlayable("[]".toByteArray()))
    }

    @Test
    fun acceptsTransportAndFragmentedMp4Segments() {
        assertTrue(Tooniboy.segmentHeadLooksPlayable(byteArrayOf(0x47, 0x40, 0x00, 0x10)))
        assertTrue(Tooniboy.segmentHeadLooksPlayable("\u0000\u0000\u0000\u0018ftypisom".toByteArray()))
        assertTrue(Tooniboy.segmentHeadLooksPlayable(byteArrayOf(0x1A, 0x45.toByte(), 0xDF.toByte(), 0xA3.toByte())))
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
            assertFalse(Tooniboy.probeSegment("$base/empty", emptyMap()))
            assertFalse(Tooniboy.probeSegment("$base/playlist", emptyMap()))
            assertTrue(Tooniboy.probeSegment("$base/media", emptyMap()))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun filesforeverRanksAheadOfUnknownEmbeds() {
        val filesforever = Tooniboy.embedPriority("https://filesforever.link/embed/sakyca4")
        assertEquals(2, filesforever)
        assertTrue(Tooniboy.embedPriority("https://abyssplayer.com/yAotaWZQd") > filesforever)
        assertTrue(Tooniboy.embedPriority("https://unknown.example/embed/x") > filesforever)
    }
}
