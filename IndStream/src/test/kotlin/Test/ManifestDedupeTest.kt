package Test

import com.indstream.util.LinkNaming
import com.indstream.util.ManifestKit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ManifestDedupeTest {

    @Test
    fun keepsBestVariantPerResolutionAndDropsIframeTags() {
        val cleaned = ManifestKit.dedupeHlsMaster(MASTER)

        assertFalse(cleaned.contains("#EXT-X-I-FRAME-STREAM-INF"))
        assertEquals(1, Regex("""RESOLUTION=1920x1080""").findAll(cleaned).count())
        assertEquals(1, Regex("""RESOLUTION=1280x720""").findAll(cleaned).count())
        assertTrue(cleaned.contains("v1080-hi.m3u8"))
        assertFalse(cleaned.contains("v1080-lo.m3u8"))
        assertTrue(cleaned.contains("""NAME="English""""))
    }

    @Test
    fun labelsAvailableQualities() {
        assertEquals(listOf(1080, 720), ManifestKit.availableHeights(MASTER))
        assertEquals("(1080p, 720p, 360p)", LinkNaming.qualityLabel(listOf(360, 1080, 720, 720)))
        assertEquals("Multi Quality", LinkNaming.qualityLabel(listOf(2160, 1080, 720, 480, 360)))
        assertEquals("1080p", LinkNaming.qualityLabel(listOf(1080)))
        assertTrue(
            LinkNaming.displayName("Server", "Hindi", qualityLabel = "(1080p, 720p)")
                .contains("(1080p, 720p)"),
        )
    }

    @Test
    fun repairsSplitAndMisplacedAudioUris() {
        val cleaned = ManifestKit.normalizeHls(MALFORMED)

        assertTrue(cleaned.contains("""NAME="Nehiyāw (cr)""""))
        assertTrue(cleaned.contains("""URI="index-f1-a2.m3u8?t=token&e=1""""))
        assertFalse(cleaned.contains("""m3u8"?t="""))
    }

    private val MALFORMED = """
#EXTM3U
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio0",NAME="Nehiyāw
(cr)",LANGUAGE="cr",AUTOSELECT=NO,DEFAULT=NO,URI="index-f1-a2.m3u8"?t=token&e=1
#EXT-X-STREAM-INF:BANDWIDTH=1000,RESOLUTION=1280x720,AUDIO="audio0"
v720.m3u8
""".trimIndent()

    private val MASTER = """
#EXTM3U
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio0",NAME="English",LANGUAGE="en",DEFAULT=YES,URI="a1.m3u8"
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio0",NAME="Hindi",LANGUAGE="hi",DEFAULT=NO,URI="a2.m3u8"
#EXT-X-STREAM-INF:BANDWIDTH=1000,RESOLUTION=1920x1080,AUDIO="audio0"
v1080-lo.m3u8
#EXT-X-I-FRAME-STREAM-INF:BANDWIDTH=100,RESOLUTION=1920x1080,URI="iframes1080.m3u8"
#EXT-X-STREAM-INF:BANDWIDTH=3000,RESOLUTION=1920x1080,AUDIO="audio0"
v1080-hi.m3u8
#EXT-X-STREAM-INF:BANDWIDTH=800,RESOLUTION=1280x720,AUDIO="audio0"
v720.m3u8
#EXT-X-I-FRAME-STREAM-INF:BANDWIDTH=80,RESOLUTION=1280x720,URI="iframes720.m3u8"
""".trimIndent()
}
