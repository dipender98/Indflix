package Test

import com.indstream.providers.vidly.VidlyResolver
import com.indstream.catalog.ServerFarm
import com.indstream.catalog.ServerIdType
import com.indstream.shared.StreamEngine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class VidlyTest {

    @Test
    fun vidly_usesEmbedRoutes() {
        val s = ServerFarm.allServers.first { it.id == "vidly" }
        assertEquals("Vidly", s.name)
        assertEquals(ServerIdType.TMDB, s.idType)
        assertTrue(s.hasSubtitles)
        assertEquals(
            "https://vidly.pro/embed/movie/27205",
            ServerFarm.buildMovieUrl(s, "27205"),
        )
        assertEquals(
            "https://vidly.pro/embed/tv/1399/1/1",
            ServerFarm.buildTvUrl(s, "1399", 1, 1),
        )
    }

    @Test
    fun vidlyStreams_unescapesAndDedupes() {
        val html = """
            <link rel="preload" href="https://img.example/media/a/index.m3u8?api_key=x">
            <script>self.__next_f.push([1,"https:\/\/img.example\/media\/a\/index.m3u8?api_key=x"])</script>
            <script>self.__next_f.push([1,"https:\/\/img.example\/media\/b\/master.m3u8"])</script>
        """.trimIndent()
        assertEquals(
            listOf(
                "https://img.example/media/a/index.m3u8?api_key=x",
                "https://img.example/media/b/master.m3u8",
            ),
            VidlyResolver.vidlyStreams(html),
        )
        assertTrue(VidlyResolver.vidlyStreams("<html>no stream</html>").isEmpty())
    }

    @Test
    fun vidlyPageFields_extractedFromEscapedPayload() {
        val html = """{"sealed\":\"v1.abc-123_x\",\"token\":\"tok123.abC\"}"""
        assertEquals("v1.abc-123_x", VidlyResolver.sealedOf(html))
        assertEquals("tok123.abC", VidlyResolver.pageTokenOf(html))
        assertEquals(null, VidlyResolver.sealedOf("<html>none</html>"))
        assertEquals(null, VidlyResolver.pageTokenOf(null))
    }

    @Test
    fun vidlyUnseal_decodesEmbedPayload() {
        val sealed = "v1.AQIDBAUGBwgJCgsMhNwHWNh49PPc_IrBXkXJrOOxooWGjOdUKKjNy97KTLVriYaXyPl7k62Fhb0GYUEoADOPhk" +
            "BtDoLXSK7Dnoqh7dXJfG7UWIitqg6M9yTxP27J0uSiAafQDAxfLxm8Wcr7ZIldlDrhIdUnFVtwDp76GhKFPRowHQlNMa0moJvTExj0ptiD8fnlqzL5ph6ucgm2b55uU3V3cD8OcgVoEwlDpPs9Dc392ol37itbqYJH1bSqWWcU"
        val root = VidlyResolver.unsealPayload(sealed)
        assertEquals("edge1", root?.optJSONObject("provider")?.optString("id"))
        assertEquals(listOf("edge1", "multi1"), VidlyResolver.serverIdsOf(root))
        assertEquals(null, VidlyResolver.unsealPayload("not sealed"))
        assertEquals(null, VidlyResolver.unsealPayload(null))
    }

    @Test
    fun vidlyStreamsOf_mapsStreamsAndDropsBelowFloor() {
        val sealed = "v1.AQIDBAUGBwgJCgsMhNwHWNh49PPc_IrBXkXJrOOxoo2Xh_YMO6bDhdPJS7wlkZ7w4etyxeiFjPBDMB54PhLf" +
            "iE51JrqJHLjFn836293JL1GNQN-6okvT5G6paXLbiq7hQPmcZw1AK1bgF9u1YoQO2BbAe4ZmXQwhVcivU0LBc0J7WFIRduN94JbTQgD6ydya5Pyu82mv_Vu9eBPLSvAWODtrQ3RZYBZ_VFIMkrdgOvmikM4pvihI6d0Jlfv7ZSsOZQhphFvkq74NTTA98CwH58L66kOzA3y8kFW0zhdwC0AFR97pWkjr8raTQg47ZBISjyGKYYMqoEj0xCs577BQJRvWJzADomlqDzoxILpT3F2X5dvgvuNzfWyNxpN6NyT6hVrWfKBA2213bW3FDh1Dp_y5Wvbn_UoOgTBYmWVnwSXnHFGSRQyOo2mduCsZYlQfBchVvCQlL9UV4Lsgjt6pPhZrKEMJhaWZRK5M6THOOoGrS_nHdkSfx_PT_qMhyvgSeyaolCJH3j5ylWzqRr1OR1FXrKd6oXTus79lfg4"
        val spec = ServerFarm.allServers.first { it.id == "vidly" }
        val out = VidlyResolver.streamsOf(VidlyResolver.unsealPayload(sealed), spec, "https://vidly.pro")
        assertEquals(1, out.size)
        assertEquals("https://cdn.example/a/index.m3u8?tok=1", out[0].url)
        assertTrue(out[0].isM3u8)
        assertEquals(1080, out[0].qualityHint)
        assertEquals("English", out[0].audioLabel)
        assertEquals(1, out[0].subtitles.size)
        assertEquals("https://cdn.example/s/en.srt", out[0].subtitles[0].url)
    }

    @Test
    fun vidlyQualityHeight_parsesDeclaredQuality() {
        assertEquals(1080, VidlyResolver.qualityHeightOf("1080p"))
        assertEquals(720, VidlyResolver.qualityHeightOf("720"))
        assertEquals(0, VidlyResolver.qualityHeightOf("Auto"))
        assertEquals(0, VidlyResolver.qualityHeightOf(null))
    }
}
