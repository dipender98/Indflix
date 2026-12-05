package Test

import com.indstream.providers.default.DefaultResolver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DefaultResolverTest {

    @Test
    fun harvestsStreamUrlsFromEscapedJson() {
        val body = """{"sources":[{"file":"https:\/\/cdn.example\/a\/master.m3u8?t=1"},{"file":"https:\/\/cdn.example\/b.mp4"}]}"""
        assertEquals(
            listOf("https://cdn.example/a/master.m3u8?t=1", "https://cdn.example/b.mp4"),
            DefaultResolver.harvestUrls(body),
        )
    }

    @Test
    fun harvestIgnoresNonStreamUrls() {
        val body = """<a href="https://cdn.example/page.html">x</a><img src="https://cdn.example/poster.jpg">"""
        assertTrue(DefaultResolver.harvestUrls(body).isEmpty())
    }

    @Test
    fun harvestDeduplicatesRepeatedUrls() {
        val body = "https://cdn.example/a.m3u8 https://cdn.example/a.m3u8 https://cdn.example/c.webm"
        assertEquals(
            listOf("https://cdn.example/a.m3u8", "https://cdn.example/c.webm"),
            DefaultResolver.harvestUrls(body),
        )
    }

    @Test
    fun harvestHandlesBlankInput() {
        assertTrue(DefaultResolver.harvestUrls(null).isEmpty())
        assertTrue(DefaultResolver.harvestUrls("   ").isEmpty())
    }
}
