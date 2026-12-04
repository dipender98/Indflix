package Test

import com.indstream.util.PlaybackHeaders
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PlaybackHeadersTest {

    @Test
    fun buildsRefererAndOriginFromStreamPage() {
        val headers = PlaybackHeaders.forStream("https://embed.example/watch/1?x=1")
        assertEquals("https://embed.example/watch/1?x=1", headers["Referer"])
        assertEquals("https://embed.example", headers["Origin"])
    }

    @Test
    fun explicitRefererWinsOverRawReferer() {
        val headers = PlaybackHeaders.forStream(
            "https://fallback.example/",
            mapOf("referer" to "https://cdn.example/player/1"),
        )
        assertEquals("https://cdn.example/player/1", PlaybackHeaders.header(headers, "Referer"))
        assertEquals("https://cdn.example", PlaybackHeaders.header(headers, "Origin"))
    }

    @Test
    fun explicitOriginIsPreserved() {
        val headers = PlaybackHeaders.forStream(
            "https://embed.example/watch",
            mapOf("Origin" to "https://api.example"),
        )
        assertEquals("https://api.example", PlaybackHeaders.header(headers, "Origin"))
    }

    @Test
    fun blankRefererDoesNotCreateOrigin() {
        val headers = PlaybackHeaders.forStream(null)
        assertNull(PlaybackHeaders.header(headers, "Referer"))
        assertNull(PlaybackHeaders.header(headers, "Origin"))
    }

    @Test
    fun originKeepsNonDefaultPort() {
        assertEquals("http://127.0.0.1:8080", PlaybackHeaders.originOf("http://127.0.0.1:8080/path"))
        assertNull(PlaybackHeaders.originOf("not a url"))
    }
}
