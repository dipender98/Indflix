package Test

import com.indstream.shared.RawStream
import kotlin.test.Test
import kotlin.test.assertEquals

import com.indstream.util.FastStartCache

class GdMirrorCacheTest {
    private fun gd(url: String, refresh: Boolean = false) = RawStream(
        serverId = "gdmirror",
        serverName = "GD Mirror (streamhg)",
        url = url,
        isM3u8 = true,
        refreshesCache = refresh,
    )

    @Test
    fun freshGdLinksReplaceInvalidatedTokens() {
        val key = "gdmirror-cache-test"
        FastStartCache.put(key, listOf(gd("https://cdn.test/old/master.m3u8?t=old", refresh = true)))
        FastStartCache.put(key, listOf(gd("https://cdn.test/new/master.m3u8?t=new", refresh = true)))

        assertEquals(
            listOf("https://cdn.test/new/master.m3u8?t=new"),
            FastStartCache.get(key)?.map { it.url },
        )
    }

    @Test
    fun incrementalBatchesMergeWhenRefreshNotRequested() {
        val key = "gdmirror-cache-merge-test"
        FastStartCache.put(key, listOf(gd("https://cdn.test/one/master.m3u8")))
        FastStartCache.put(key, listOf(gd("https://cdn.test/two/master.m3u8")))

        assertEquals(
            listOf("https://cdn.test/one/master.m3u8", "https://cdn.test/two/master.m3u8"),
            FastStartCache.get(key)?.map { it.url },
        )
    }
}
