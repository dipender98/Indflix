package Test

import com.indstream.shared.RawStream
import com.indstream.shared.StreamEngine
import kotlin.test.Test
import kotlin.test.assertEquals

import com.indstream.util.FastStartCache

class GdMirrorCacheTest {
    private fun gd(url: String) = RawStream(
        serverId = "gdmirror",
        serverName = "GD Mirror (streamhg)",
        url = url,
        isM3u8 = true,
    )

    @Test
    fun freshGdLinksReplaceInvalidatedTokens() {
        val key = "gdmirror-cache-test"
        FastStartCache.put(key, listOf(gd("https://cdn.test/old/master.m3u8?t=old")))
        FastStartCache.put(key, listOf(gd("https://cdn.test/new/master.m3u8?t=new")))

        assertEquals(
            listOf("https://cdn.test/new/master.m3u8?t=new"),
            FastStartCache.get(key)?.map { it.url },
        )
    }
}
