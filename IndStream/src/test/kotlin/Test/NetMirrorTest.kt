package Test

import com.indstream.providers.netmirror.NetMirrorResolver
import com.indstream.util.withJsonSubtitles
import com.indstream.shared.RawStream
import com.indstream.catalog.ServerFarm
import com.indstream.catalog.ServerIdType
import com.indstream.shared.StreamEngine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NetMirrorTest {

    @Test
    fun netmirror_presentAndTmdbKeyed() {
        val s = ServerFarm.allServers.first { it.id == "netmirror" }
        assertEquals("NetMirror", s.name)
        assertEquals(ServerIdType.TMDB, s.idType)
        assertTrue(s.declaredLanguages.isEmpty(), "default-ladder audio undeclared — never guessed")
        assertTrue(s.isJsonApi, "embed-tmdb JSON API")
        assertTrue(s.hasSubtitles, "API captions carry language (incl. Bengali/Punjabi)")
        assertEquals("https://net78.cc/", s.referer)
        assertEquals(50, s.timeoutSec, "netmirror farm kill must sit above the 24s dub fan-out chain")
        assertFalse(s.supportsImdb("movie"))
        assertFalse(s.supportsImdb("tv"))
        val m = ServerFarm.buildMovieUrl(s, "27205")
        assertEquals("https://net78.cc/api/embed-tmdb/27205?type=movie", m)
        val tv = ServerFarm.buildTvUrl(s, "1399", 1, 1)
        assertEquals("https://net78.cc/api/embed-tmdb/1399?type=tv&se=1&ep=1", tv)
    }

    @Test
    fun netmirrorEmbedToken_extractedFromWatchPage() {
        val html = """<div data-tmdbid="27205" data-et="tpy7k0.abC_dEf-123" data-type="movie"></div>"""
        assertEquals("tpy7k0.abC_dEf-123", NetMirrorResolver.embedTokenOf(html))
        assertEquals("", NetMirrorResolver.embedTokenOf("<div>no token</div>"))
        assertEquals("", NetMirrorResolver.embedTokenOf(null))
    }

    @Test
    fun netmirrorDubLabel_policyOriginalPlusEnglishPlusIndian() {
        assertEquals("Original", NetMirrorResolver.netmirrorDubLabel("Japanese dub", isOriginal = true))
        assertEquals("Original", NetMirrorResolver.netmirrorDubLabel("Korean", isOriginal = true))
        assertEquals("English", NetMirrorResolver.netmirrorDubLabel("English dub", isOriginal = false))
        assertEquals("Hindi", NetMirrorResolver.netmirrorDubLabel("Hindi dub", isOriginal = false))
        assertEquals("Tamil", NetMirrorResolver.netmirrorDubLabel("Tamil dub", isOriginal = false))
        assertEquals("Telugu", NetMirrorResolver.netmirrorDubLabel("Telugu dub", isOriginal = false))
        assertEquals("Bengali", NetMirrorResolver.netmirrorDubLabel("Bengali dub", isOriginal = false))
        assertEquals("Gujarati", NetMirrorResolver.netmirrorDubLabel("Gujarati dub", isOriginal = false))

        assertEquals("Russian", NetMirrorResolver.netmirrorDubLabel("Russian dub", isOriginal = false))
        assertEquals("French", NetMirrorResolver.netmirrorDubLabel("French dub", isOriginal = false))
        assertEquals("Japanese", NetMirrorResolver.netmirrorDubLabel("Japanese", isOriginal = false))
        assertEquals("Arabic", NetMirrorResolver.netmirrorDubLabel("Arabic sub", isOriginal = false))

        assertNull(NetMirrorResolver.netmirrorDubLabel("ptbr dub", isOriginal = false))
        assertNull(NetMirrorResolver.netmirrorDubLabel("esla dub", isOriginal = false))
        assertNull(NetMirrorResolver.netmirrorDubLabel("Default", isOriginal = false))
        assertNull(NetMirrorResolver.netmirrorDubLabel(null, isOriginal = false))
    }

    @Test
    fun netmirror_captions_attachViaProxyUrls() {
        val json = """
            {"ok":true,"streams":[
                {"url":"https://cdn.example/video.mp4","resolution":1080}
            ],
             "captions":[
                {"lang":"ar","name":"العربية","url":"/api/proxy/video?url=https%3A%2F%2Fx%2Fa.srt"}
             ]}
        """.trimIndent()
        val streams = listOf(
            RawStream(
                "netmirror", "NetMirror", "https://cdn.example/video.mp4", false,
                referer = "https://videodownloader.site/",
            ),
        )
        val attached = withJsonSubtitles(streams, org.json.JSONObject(json), "https://net78.cc")
        assertEquals(1, attached.size)
        assertTrue(
            attached[0].subtitles.any { it.url.contains("/api/proxy/video") },
            "proxy-style caption urls must be accepted",
        )
    }
}
