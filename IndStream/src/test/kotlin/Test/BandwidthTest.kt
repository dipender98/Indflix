package Test

import com.indstream.ScrapeBandwidth
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import okio.Buffer

class BandwidthTest {

    @Test
    fun textResponsesAreCapped() {
        val source = Buffer().write(ByteArray((ScrapeBandwidth.MAX_TEXT_RESPONSE_BYTES + 64).toInt()) { 1 })
        val limited = ScrapeBandwidth.limited(source) { true }
        val sink = Buffer()
        while (limited.read(sink, 64 * 1024) != -1L) Unit
        assertEquals(ScrapeBandwidth.MAX_TEXT_RESPONSE_BYTES, sink.size)
    }

    @Test
    fun exhaustedBudgetStopsAtEofWithoutThrowing() {
        val source = Buffer().write(ByteArray(16 * 1024) { 1 })
        val limited = ScrapeBandwidth.limited(source) { false }
        val sink = Buffer()
        assertEquals(8 * 1024L, limited.read(sink, 8 * 1024))
        assertEquals(-1L, limited.read(sink, 8 * 1024))
    }

    @Test
    fun defaultRateIsTwoMegabytesPerSecond() {
        assertEquals(2L * 1024L * 1024L, ScrapeBandwidth.rateBytesPerSecond())
    }

    @Test
    fun rateLimiterThrottlesAboveTheConfiguredRate() {
        ScrapeBandwidth.resetForTests()
        val started = System.nanoTime()
        ScrapeBandwidth.throttle(128L * 1024L, 2L * 1024L * 1024L)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        assertTrue(elapsedMs >= 40L, "expected throttling, took ${elapsedMs}ms")
    }

    @Test
    fun rollingBudgetRefusesMoreBytes() {
        ScrapeBandwidth.resetForTests()
        assertTrue(ScrapeBandwidth.hasBudget())
        assertTrue(ScrapeBandwidth.charge(ScrapeBandwidth.MAX_WINDOW_BYTES))
        assertFalse(ScrapeBandwidth.hasBudget())
        ScrapeBandwidth.resetForTests()
        assertTrue(ScrapeBandwidth.hasBudget())
    }

    @Test
    fun onlyTextAndScrapeUrlsAreLimited() {
        assertTrue(ScrapeBandwidth.isTextContentType("text/html; charset=utf-8"))
        assertTrue(ScrapeBandwidth.isTextContentType("application/json"))
        assertTrue(ScrapeBandwidth.isTextContentType("application/ld+json"))
        assertFalse(ScrapeBandwidth.isTextContentType("application/vnd.apple.mpegurl"))
        assertFalse(ScrapeBandwidth.isTextContentType("video/mp2t"))
        assertTrue(ScrapeBandwidth.isMediaUrl("https://cdn.test/master.m3u8?t=1"))
        assertTrue(ScrapeBandwidth.isMediaUrl("https://cdn.test/seg-1.ts"))
        assertFalse(ScrapeBandwidth.isMediaUrl("https://tooniboy.xyz/series/naruto"))
        assertFalse(ScrapeBandwidth.shouldLimit("https://api.themoviedb.org/3/search/movie?query=x"))
        assertTrue(ScrapeBandwidth.shouldLimit("https://tooniboy.xyz/search/all?q=x"))
    }
}
