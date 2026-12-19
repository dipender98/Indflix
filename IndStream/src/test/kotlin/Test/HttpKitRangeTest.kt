package Test

import com.indstream.util.HttpKit
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.Collections
import java.util.concurrent.Executors
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HttpKitRangeTest {

    private fun put32(b: ByteArray, off: Int, value: Int) {
        b[off] = (value ushr 24).toByte()
        b[off + 1] = (value ushr 16).toByte()
        b[off + 2] = (value ushr 8).toByte()
        b[off + 3] = value.toByte()
    }

    private fun putAscii(b: ByteArray, off: Int, text: String) {
        text.forEachIndexed { i, c -> b[off + i] = c.code.toByte() }
    }

    private fun videoWithTailMoov(width: Int, height: Int): ByteArray {
        val total = 300_000
        val data = ByteArray(total)
        put32(data, 0, 16)
        putAscii(data, 4, "ftyp")
        val tkhdSize = 100
        val moovSize = 8 + tkhdSize
        val moov = ByteArray(moovSize)
        put32(moov, 0, moovSize)
        putAscii(moov, 4, "moov")
        put32(moov, 8, tkhdSize)
        putAscii(moov, 12, "tkhd")
        put32(moov, 8 + 84, width shl 16)
        put32(moov, 8 + 88, height shl 16)
        System.arraycopy(moov, 0, data, total - moov.size, moov.size)
        return data
    }

    @Test
    fun resolveHeightUsesFirstContentRangeTotal() = runBlocking {
        val data = videoWithTailMoov(1280, 720)
        val total = data.size.toLong()
        val requests = Collections.synchronizedList(mutableListOf<String>())
        val executor = Executors.newCachedThreadPool()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = executor
        server.createContext("/movie.mp4") { exchange ->
            val range = exchange.requestHeaders.getFirst("Range").orEmpty()
            requests.add(range)
            val spec = range.removePrefix("bytes=")
            val start = spec.substringBefore('-').toIntOrNull() ?: 0
            val end = spec.substringAfter('-').toIntOrNull() ?: (data.size - 1)
            val last = end.coerceAtMost(data.size - 1)
            val slice = if (start in data.indices && last >= start) {
                data.copyOfRange(start, last + 1)
            } else ByteArray(0)
            exchange.responseHeaders.add("Content-Type", "video/mp4")
            exchange.responseHeaders.add("Content-Range", "bytes $start-${start + slice.size - 1}/$total")
            exchange.sendResponseHeaders(206, slice.size.toLong())
            exchange.responseBody.use { it.write(slice) }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}/movie.mp4"
            assertEquals(720, HttpKit.resolveHeight(url))
            assertEquals(2, requests.size, requests.toString())
            assertTrue(requests.none { it == "bytes=0-0" }, requests.toString())
        } finally {
            server.stop(0)
            executor.shutdownNow()
        }
    }
}
