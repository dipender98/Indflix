package Test

import com.indstream.util.GatewayKit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GdflixChainTest {

    @Test
    fun gdflixMirrorLinks_collectsMirrorHostsAndRewritesPixeldrain() {
        val html = "<html><body>" +
            "<a href=\"https://busycdn.instadl.rest/abc123?bytes=100\">Instant DL</a>" +
            "<a href=\"https://pixeldrain.dev/u/qHsbvnJw\">Pixeldrain</a>" +
            "<a href=\"https://speed-dl.mxgserver.workers.dev/hashxx/Film.2026.720p.Hindi.mkv\">Workers</a>" +
            "<a href=\"https://example.com/not-a-mirror.mp4\">Plain Mp4</a>" +
            "</body></html>"
        val out = GatewayKit.gdflixMirrorLinks(html, "https://new11.gdflix.io/file/abc")
        assertEquals(
            listOf(
                "https://busycdn.instadl.rest/abc123?bytes=100",
                "https://pixeldrain.dev/api/file/qHsbvnJw",
                "https://speed-dl.mxgserver.workers.dev/hashxx/Film.2026.720p.Hindi.mkv",
                "https://example.com/not-a-mirror.mp4",
            ),
            out,
        )
    }

    @Test
    fun gdflixMirrorLinks_skipsNoiseAndDuplicates() {
        val html = "<html><body>" +
            "<a href=\"https://gdflix.io/login\">Login</a>" +
            "<a href=\"https://t.me/somechannel\">Telegram</a>" +
            "<a href=\"https://gdflix.io/tg/go?id=1\">TG</a>" +
            "<a href=\"https://busycdn.instadl.rest/show.zip\">Zip</a>" +
            "<a href=\"https://example.com/about\">About</a>" +
            "<a href=\"https://busycdn.instadl.rest/abc123?bytes=100\">Instant DL</a>" +
            "<a href=\"https://busycdn.instadl.rest/abc123?bytes=100\">Instant DL Again</a>" +
            "</body></html>"
        val out = GatewayKit.gdflixMirrorLinks(html, "https://new11.gdflix.io/file/abc")
        assertEquals(listOf("https://busycdn.instadl.rest/abc123?bytes=100"), out)
    }

    @Test
    fun gdflixMirrorLinks_googleVideoWinsOverMirrors() {
        val direct = "https://video-downloads.googleusercontent.com/dl-token-123"
        val html = "<html><body>" +
            "<a href=\"https://busycdn.instadl.rest/abc123?bytes=100\">Instant DL</a>" +
            "<a href=\"$direct\">Direct</a>" +
            "</body></html>"
        val out = GatewayKit.gdflixMirrorLinks(html, "https://new11.gdflix.io/file/abc")
        assertEquals(listOf(direct), out)
    }

    @Test
    fun googleVideoLink_readsRedirectTargetParam() {
        val direct = "https://video-downloads.googleusercontent.com/ADGP_token-123"
        assertEquals(
            direct,
            GatewayKit.googleVideoLink("", "https://fastdl-one.pages.dev/?url=$direct"),
        )
        assertEquals(
            direct,
            GatewayKit.googleVideoLink(
                "",
                "https://fastdl-one.pages.dev/?url=https%3A%2F%2Fvideo-downloads.googleusercontent.com%2FADGP_token-123",
            ),
        )
        assertEquals(null, GatewayKit.redirectTargetOf("https://busycdn.instadl.rest/abc?bytes=100"))
    }

    @Test
    fun gdflixMirrorLinks_readsGatewayFinalUrl() {
        val out = GatewayKit.gdflixMirrorLinks(
            "<html>no links</html>",
            "https://gw.example/dl.php?link=https://cdn.example/files/Film.mkv?sig=y",
        )
        assertEquals(listOf("https://cdn.example/files/Film.mkv?sig=y"), out)
        assertTrue(GatewayKit.gdflixMirrorLinks("", "https://new11.gdflix.io/file/abc").isEmpty())
    }

    @Test
    fun gdflixMirrorLinks_collectsR2DirectLink() {
        val r2 = "https://pub-b1ab450995ae4a8bb24685e595fbe56c.r2.dev/a9f83196f76378a38c7414bfb6892ec2?token=1797517627"
        val html = "<html><body>" +
            "<a href=\"https://busycdn.instadl.rest/dead123?bytes=1\">Instant DL</a>" +
            "<a href=\"$r2\">R2 Direct</a>" +
            "</body></html>"
        val out = GatewayKit.gdflixMirrorLinks(html, "https://new6.gdflix.io/file/abc")
        assertTrue(out.contains(r2), "working r2.dev direct link must be collected")
    }
}
