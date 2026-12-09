package Test

import com.kartoon.LinkNaming
import com.kartoon.LinkPayload
import com.kartoon.PayloadLink
import com.kartoon.NexdriveResolver
import com.kartoon.RawLink
import com.kartoon.Servers
import com.kartoon.VcloudResolver
import com.kartoon.KartoonProvider
import org.jsoup.Jsoup
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class KartoonPluginTest {

    private val p = KartoonProvider()

    @Test
    fun parkedPage_isDetectedAndYieldsNoListing() {
        val doc = Jsoup.parse(
            """<html><head><title>kartoon.to - Coming Soon</title></head>
               <body><h1>kartoon.to</h1><p>This domain is coming soon.</p></body></html>"""
        )
        assertTrue(p.isParked(doc))
        assertTrue(!p.isUsable(doc))
        assertTrue(p.parseListing(doc).isEmpty())
        val live = Jsoup.parse("""<html><body><div class="poster-card"></div></body></html>""")
        assertTrue(!p.isParked(live))
    }

    @Test
    fun domainResolver_picksFamilyHost() {
        val html = """
        <html><body>
          <a href="https://dead.kartoon.lat/">x</a>
          <a href="https://kartoon.to/">a</a>
          <a href="https://kartoon.to/page/2/">b</a>
        </body></html>"""
        val doc = Jsoup.parse(html)
        assertEquals("https://kartoon.to", KartoonProvider.DomainResolver.pick(doc, "kartoon"))
        assertEquals("https://kartoon.to", KartoonProvider.DomainResolver.originOf("https://kartoon.to/x/y"))
    }

    private val searchJson = """
    {"hits":[
      {"document":{
        "category":["2019","720p","Action","Animated Movies"],
        "id":"101","imdb_id":"tt4154796",
        "permalink":"/download-avengers-endgame-2019-hindi-dubbed-480p-720p-1080p-2160p-4k/",
        "post_thumbnail":"https://kartoon.example/wp/p/endgame.jpg",
        "post_title":"Download Avengers: Endgame (2019) Dual Audio {Hindi-English} 480p [500MB] | 720p [1.7GB] | 1080p [4.3GB] | 2160p 4K",
        "post_type":"post"}},
      {"document":{
        "category":["2026","Cartoon Series"],
        "id":"202",
        "permalink":"/download-reacher-2026-season-4-prime-video/",
        "post_title":"Download Reacher : Season 4 (2026) WEB-DL Dual Audio {Hindi-English} 480p | 720p | 1080p",
        "post_type":"post"}}
    ]}"""

    @Test
    fun searchHits_mapToTypedResponsesWithSitePoster() {
        val res = p.parseSearchHits(searchJson, "https://kartoon.example")
        assertEquals(2, res.size)
        val movie = res.first { it.url.contains("endgame") }
        assertEquals("https://kartoon.example/download-avengers-endgame-2019-hindi-dubbed-480p-720p-1080p-2160p-4k/", movie.url)
        assertEquals("https://kartoon.example/wp/p/endgame.jpg", movie.posterUrl)
        assertEquals(2019, (movie as com.lagradost.cloudstream3.MovieSearchResponse).year)
        assertEquals(com.lagradost.cloudstream3.TvType.TvSeries, res.first { it.url.contains("reacher") }.type)
    }

    @Test
    fun searchHits_malformedJsonIsSafe() {
        assertTrue(p.parseSearchHits("not json", "https://x").isEmpty())
        assertTrue(p.parseSearchHits("""{"nope":1}""", "https://x").isEmpty())
    }

    private val cloneListingHtml = """
    <html><body><main>
      <div class="poster-card">
        <meta itemprop="url" content="https://kartoon.example/download-shinchan-movie-2019-hindi-dubbed-720p/">
        <img src="https://kartoon.example/wp/p/shinchan.jpg" alt="Download Shinchan Movie (2019) Hindi Dubbed 720p">
        <span class="poster-title">Shinchan Movie (2019)</span>
      </div>
      <div class="poster-card">
        <a href="https://kartoon.example/download-doraemon-season-2-hindi-480p-720p/">
          <img data-src="https://kartoon.example/wp/p/doraemon.jpg" alt="Download Doraemon Season 2 (2021) Hindi 480p 720p">
        </a>
      </div>
    </main></body></html>"""

    @Test
    fun parseListing_cloneCardsKeepSitePoster() {
        val res = p.parseListing(Jsoup.parse(cloneListingHtml))
        assertEquals(2, res.size)
        val movie = res.first { it.url.contains("shinchan") }
        assertEquals("Shinchan Movie (2019)", movie.name)
        assertEquals("https://kartoon.example/wp/p/shinchan.jpg", movie.posterUrl)
        val series = res.first { it.url.contains("doraemon") }
        assertEquals(com.lagradost.cloudstream3.TvType.TvSeries, series.type)
        assertEquals("https://kartoon.example/wp/p/doraemon.jpg", series.posterUrl)
    }

    private val genericListingHtml = """
    <html><body>
      <header><a href="https://blog.example/logo-home/"><img src="https://blog.example/logo.png" alt="Home"></a></header>
      <main>
        <article>
          <a href="https://blog.example/ninja-hattori-season-1-hindi/"><img src="https://blog.example/wp/p/hattori.jpg" alt="Ninja Hattori Season 1 Hindi Dubbed (2018)"></a>
          <h2><a href="https://blog.example/ninja-hattori-season-1-hindi/">Ninja Hattori Season 1 Hindi Dubbed (2018)</a></h2>
        </article>
        <article>
          <a href="https://blog.example/ben-10-secret-2007-movie/"><img data-lazy-src="https://blog.example/wp/p/ben10.jpg" alt="Ben 10 Secret of the Omnitrix (2007) Hindi"></a>
        </article>
      </main>
      <aside class="widget">
        <a href="https://blog.example/sidebar-old-show/"><img src="https://blog.example/wp/p/old.jpg" alt="Sidebar Old Show (1990)"></a>
      </aside>
      <nav><a href="https://blog.example/category/cartoons/">Cartoons</a></nav>
    </body></html>"""

    @Test
    fun parseListing_genericWordPressCards() {
        val res = p.parseListing(Jsoup.parse(genericListingHtml))
        assertEquals(2, res.size, res.map { it.url }.toString())
        val series = res.first { it.url.contains("ninja-hattori") }
        assertEquals(com.lagradost.cloudstream3.TvType.TvSeries, series.type)
        assertEquals("https://blog.example/wp/p/hattori.jpg", series.posterUrl)
        assertEquals(2018, (series as com.lagradost.cloudstream3.TvSeriesSearchResponse).year)
        assertTrue(res.none { it.url.contains("sidebar") || it.url.contains("category") || it.url.contains("logo-home") })
    }

    @Test
    fun cleanTitle_andSeriesHeuristics() {
        assertEquals(
            "Avengers: Endgame (2019)",
            p.cleanSearchTitle("Download Avengers: Endgame (2019) Dual Audio {Hindi-English} 480p [500MB] | 720p [1.7GB]"),
        )
        assertTrue(p.isSeries("/ninja-hattori-season-1-hindi/", emptyList(), "Ninja Hattori Season 1 (2018)"))
        assertTrue(p.isSeries("/doraemon-cartoon/", listOf("Cartoon Series"), "Doraemon"))
        assertTrue(!p.isSeries("/download-avengers-endgame-2019-hindi-dubbed/", listOf("Action"), "Avengers: Endgame (2019)"))
    }

    private val movieHtml = """
    <html><head>
      <meta property="og:image" content="https://kartoon.example/wp/p/endgame-poster.jpg">
      <meta property="og:title" content="Download Avengers: Endgame (2019) Dual Audio {Hindi-English} 720p"/>
    </head>
    <body><div class="entry-content">
      <p><a href="https://www.imdb.com/title/tt4154796/">IMDb Rating:- 8.4/10</a></p>
      <h3>Movie-SYNOPSIS/PLOT:</h3><p>After the devastating events the universe is in ruins and heroes assemble once more.</p>
      <h2>Screenshots: (Must See Before Downloading)</h2>
      <h5>Avengers: Endgame (2019) {Hindi-English} 480p BluRay [500MB]</h5>
      <p><a href="https://nexdrive.fit/genxfm7847765350/" rel="nofollow">Download Now</a></p>
      <h5>Avengers: Endgame (2019) {Hindi-English} 720p BluRay x264 [1.7GB]</h5>
      <p><a href="https://nexdrive.fit/genxfm7847765355/" rel="nofollow">Download Now</a></p>
      <h3>39 Comments</h3>
      <a href="https://nexdrive.fit/genxfm999000111/">Download Now</a>
    </div></body></html>"""

    @Test
    fun parseDetail_groupsAnchorsUnderQualityHeadings() {
        val doc = Jsoup.parse(movieHtml)
        val s = p.parseDetail(doc)
        assertEquals("tt4154796", s.imdbId)
        assertEquals(2, s.groups.size, "noise anchors after sidebar headings must not join groups")
        assertTrue(s.groups.first().heading.contains("480p"))
        assertEquals("https://nexdrive.fit/genxfm7847765350/", s.groups.first().links.single().gatewayUrl)
        assertTrue(s.groups.none { it.links.any { l -> l.gatewayUrl.contains("999000") } })
    }

    @Test
    fun siteMetadata_prefersSitePosterPlotAndRating() {
        val doc = Jsoup.parse(movieHtml)
        assertEquals("https://kartoon.example/wp/p/endgame-poster.jpg", p.sitePosterOf(doc))
        val plot = p.sitePlotOf(doc.body().text())
        assertTrue(plot!!.contains("devastating events"), plot)
        assertEquals("https://kartoon.example/site.jpg", p.pickPoster("https://kartoon.example/site.jpg", "https://img.example/tmdb.jpg"))
        assertEquals("https://img.example/tmdb.jpg", p.pickPoster(null, "https://img.example/tmdb.jpg"))
        assertEquals("https://img.example/tmdb.jpg", p.pickPoster("  ", "https://img.example/tmdb.jpg"))
        assertNull(p.pickPoster(null, null))
    }

    private val genericDetailHtml = """
    <html><body><article class="entry-content">
      <h1>Download Ben 10 Season 1 Hindi Dubbed 720p</h1>
      <p>[imdb size="large"]tt1234567[/imdb]</p>
      <h3>Season 1 Episode 01 {Hindi} 720p WEB-DL [800MB]</h3>
      <p><a href="https://vcloud.fit/abc123XYZ9">Download Now</a>
         <a href="https://fastdl.zip/embed?download=T1test">G-Direct Download</a></p>
      <h3>Season 1 Episode 02 {Hindi} 720p WEB-DL [800MB]</h3>
      <p><a href="https://files.example/ben10s01e02.mkv">Download [720p]</a></p>
      <h3>Leave a Reply</h3>
      <p><a href="https://files.example/ben10s01e02.mkv">Mirror</a></p>
    </article></body></html>"""

    @Test
    fun parseDetail_genericHostAndDirectLinks() {
        val s = p.parseDetail(Jsoup.parse(genericDetailHtml))
        assertEquals("tt1234567", s.imdbId)
        val eps = s.groups.filter { it.episode != null }
        assertEquals(listOf(1, 2), eps.map { it.episode })
        assertEquals(2, eps.first().links.size)
        assertTrue(eps.first().links.any { it.gatewayUrl.contains("vcloud") }, eps.first().links.toString())
        assertTrue(eps.first().links.any { it.gatewayUrl.contains("fastdl") }, eps.first().links.toString())
        val ep2 = eps[1].links.single()
        assertEquals("https://files.example/ben10s01e02.mkv", ep2.gatewayUrl, "direct file links keep their exact url")
    }

    @Test
    fun isDownloadAnchor_rules() {
        assertTrue(p.isDownloadAnchor("https://nexdrive.fit/genxfm1/", "", true))
        assertTrue(p.isDownloadAnchor("https://vcloud.fit/abc", "", true))
        assertTrue(p.isDownloadAnchor("https://x.example/file.mp4", "", true))
        assertTrue(!p.isDownloadAnchor("https://x.example/file.mp4", "", false))
        assertTrue(!p.isDownloadAnchor("https://www.imdb.com/title/tt1/", "", true))
        assertTrue(!p.isDownloadAnchor("https://t.me/channel", "", true))
        assertTrue(!p.isDownloadAnchor("#comments", "", true))
    }

    @Test
    fun parseDetail_pageWithoutLinksIsEmpty() {
        val s = p.parseDetail(Jsoup.parse("<html><body><h1>Nothing</h1><a href='https://x/y'>z</a></body></html>"))
        assertTrue(s.groups.isEmpty())
    }

    @Test
    fun qualityAndNaming_rules() {
        assertEquals(720, LinkNaming.qualityInt("Season 1 {Hindi-English} 720p NF WEB-DL x264 [500MB/E]"))
        assertEquals(2160, LinkNaming.qualityInt("Movie (2019) {Hindi-English} 2160p 4k HDR x265 [7.7GB]"))
        val toks = LinkNaming.parseTokens("Movie (2019) {Hindi-English} 1080p BluRay x264 [4.3GB]")
        assertTrue(toks.contains("1080p"), toks.toString())
        assertTrue(toks.contains("{Hindi + English}"), toks.toString())
        val dl = LinkNaming.displayName(
            RawLink("https://vcloud.fit/abc123xyz", Servers.VCLOUD, "Season 1 {Hindi} 480p WEB-DL x264 [200MB/E]", true, 1, 2)
        )
        assertTrue(dl.startsWith("V-Cloud [Downloadable]"), dl)
        assertTrue(dl.contains("S01E02"), dl)
        assertEquals(null to 2, LinkNaming.seasonEpisodeFrom("Episode 02 {Hindi} 720p WEB-DL"))
    }

    @Test
    fun payload_jsonRoundTripPreservesAllFields() {
        val payload = LinkPayload(
            "https://kartoon.example/download-x/",
            listOf(
                PayloadLink("https://fastdl.zip/embed?download=T1", Servers.GDRIVE, "{Hindi} 720p x264 [1.7GB]", 0, false, 1, 2),
                PayloadLink("https://nexdrive.fit/genxfm1/", Servers.GATE, "", 0, true, null, null),
            ),
        )
        val back = LinkPayload.fromJson(payload.toJson())!!
        assertEquals(payload.pageUrl, back.pageUrl)
        assertEquals(2, back.links.size)
        assertEquals(Servers.GDRIVE, back.links[0].kind)
        assertEquals(1, back.links[0].season)
        assertEquals(2, back.links[0].episode)
        assertTrue(back.links[1].isGateway)
    }

    @Test
    fun resolvers_extractDirectAndDoubleAtob() {
        val body = """var reurl = "https://fastdl.zip/dl.php?link=https://video-downloads.googleusercontent.com/ABCdef123";"""
        assertEquals("https://video-downloads.googleusercontent.com/ABCdef123", NexdriveResolver.extractDirect(body))
        val inner = java.util.Base64.getEncoder().encodeToString("https://vcloud.fit/abc123?token=xyz".toByteArray())
        val outer = java.util.Base64.getEncoder().encodeToString(inner.toByteArray())
        assertEquals("https://vcloud.fit/abc123?token=xyz", VcloudResolver.decodeDoubleAtob(outer))
        assertNull(VcloudResolver.decodeDoubleAtob("not base64 at all ~~~"))
        assertNotNull(NexdriveResolver.extractDirect("""['https://fastdl.zip/dl.php?link=https://video-downloads.googleusercontent.com/XyZ_9-+==']"""))
    }
}
