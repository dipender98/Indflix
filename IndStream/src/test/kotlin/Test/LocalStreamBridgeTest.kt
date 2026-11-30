package Test

import com.indstream.LocalStreamBridge
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URL
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LocalStreamBridgeTest {
    @Test
    fun registersWorkerHostsOnly() {
        assertTrue(LocalStreamBridge.shouldBridge("https://v6.hlsfasthub.workers.dev/hx?d=x", manifest = true))
        assertFalse(LocalStreamBridge.shouldBridge("https://v6.hlsfasthub.workers.dev/hx?d=x"))
        assertTrue(LocalStreamBridge.shouldBridge("https://busycdn.instadl.rest/x", manifest = true))
        assertFalse(LocalStreamBridge.shouldBridge("http://127.0.0.1:1234/m/abc"))
        assertFalse(LocalStreamBridge.shouldBridge("https://example.com/movie.mp4"))
        assertFalse(
            LocalStreamBridge.shouldBridge(
                "https://g6m5vwc8rl.premilkyway.com/hls2/x/master.m3u8",
                mapOf("Referer" to "https://pro.iqsmartgames.com/"),
                true,
            ),
        )
        assertTrue(
            LocalStreamBridge.shouldBridge(
                "https://toonix.bond/api/stream/s/x?t=1",
                mapOf("Referer" to "https://toonix.bond/"),
                true,
                required = true,
            ),
        )
    }

    @Test
    fun rewritesDashManifestAndServesSegment() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/manifest.mpd") { exchange ->
            val body = """<?xml version="1.0"?><MPD><Period><AdaptationSet><Representation><BaseURL>seg.m4s</BaseURL></Representation></AdaptationSet></Period></MPD>"""
                .toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/dash+xml")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/seg.m4s") { exchange ->
            val body = byteArrayOf(9, 8, 7)
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val local = LocalStreamBridge.register("$base/manifest.mpd", emptyMap(), true)
            val manifest = URL(local ?: error("bridge did not start")).readText()
            assertFalse(manifest.contains("<BaseURL>seg.m4s</BaseURL>"))
            val segment = Regex("""<BaseURL>([^<]+)</BaseURL>""").find(manifest)?.groupValues?.get(1)
                ?: error("no rewritten BaseURL")
            assertEquals(3, URL(segment).readBytes().size)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun rewritesExtensionlessApiStreamVariants() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/stream/master") { exchange ->
            val body = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=140800,RESOLUTION=640x360\n/api/stream/variant?v=1\n"
                .toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/vnd.apple.mpegurl")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/api/stream/variant") { exchange ->
            val body = "#EXTM3U\n#EXTINF:1,\nseg.ts\n#EXT-X-ENDLIST\n".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/vnd.apple.mpegurl")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/api/stream/seg.ts") { exchange ->
            val body = byteArrayOf(1, 2, 3, 4, 5)
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val local = LocalStreamBridge.register("$base/api/stream/master?t=1", emptyMap(), true)
            val master = URL(local ?: error("bridge did not start")).readText()
            val variant = master.lineSequence().first { it.startsWith("http://127.0.0.1:") }
            assertTrue(variant.contains("/m/"))
            val playlist = URL(variant).readText()
            val segment = playlist.lineSequence().firstOrNull { it.startsWith("http://127.0.0.1:") }.orEmpty()
            assertTrue(segment.contains("/r/"))
            assertEquals(5, URL(segment).readBytes().size)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun rewritesHlsManifestAndServesSegment() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/master.m3u8") { exchange ->
            val body = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:1\n#EXTINF:1,\nseg.ts\n#EXT-X-ENDLIST\n"
                .toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/vnd.apple.mpegurl")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/seg.ts") { exchange ->
            val body = byteArrayOf(1, 2, 3, 4, 5)
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val local = LocalStreamBridge.register("$base/master.m3u8", emptyMap(), true)
            assertTrue(local != null && local.startsWith("http://127.0.0.1:"))
            val manifest = URL(local ?: error("bridge did not start")).readText()
            assertTrue(manifest.contains("http://127.0.0.1:"))
            assertFalse(manifest.contains("seg.ts\n"))
            val segment = manifest.lineSequence().first { it.startsWith("http://127.0.0.1:") }
            assertEquals(5, URL(segment).readBytes().size)
        } finally {
            server.stop(0)
        }
    }
}
