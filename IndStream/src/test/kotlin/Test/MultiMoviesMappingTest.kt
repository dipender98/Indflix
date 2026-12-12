package Test

import com.indstream.providers.multimovies.MultiMoviesResolver
import com.indstream.shared.StreamEngine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MultiMoviesMappingTest {

    @Test
    fun apiHitsKeepOnlyRequestedTypeAndCarryYear() {
        val json = """{"results":[
            {"title":"Inception","type":"movie","year":2010,"url":"/movie/inception-8559"},
            {"title":"Inception","type":"tv","year":2014,"url":"/series/inception-1"}
        ]}"""
        val movies = MultiMoviesResolver.multimoviesApiHits(json, "https://m1.multimovies.courses", "movie")
        assertEquals(listOf("https://m1.multimovies.courses/movie/inception-8559" to "Inception (2010)"), movies)
        val shows = MultiMoviesResolver.multimoviesApiHits(json, "https://m1.multimovies.courses", "tv")
        assertEquals(listOf("https://m1.multimovies.courses/series/inception-1" to "Inception (2014)"), shows)
    }

    @Test
    fun apiHitsUseNameWhenTitleMissing() {
        val json = """{"tv_shows":[{"name":"Dark Desire","type":"tv","year":2020,"url":"/series/dark-desire-22708"}]}"""
        val hits = MultiMoviesResolver.multimoviesApiHits(json, "https://m1.multimovies.courses", "series")
        assertEquals(listOf("https://m1.multimovies.courses/series/dark-desire-22708" to "Dark Desire (2020)"), hits)
    }

    @Test
    fun knownEmbedHostsUseDedicatedResolvers() {
        assertEquals("vidrift", MultiMoviesResolver.multimoviesEmbedProvider("https://embed.vidrift.net/embed/movie/27205"))
        assertEquals("vidbolt", MultiMoviesResolver.multimoviesEmbedProvider("https://vidbolt.xyz/movie/27205"))
        assertEquals("vidout", MultiMoviesResolver.multimoviesEmbedProvider("https://vidout.pages.dev/movie/tt1375666"))
        assertEquals(
            "gdmirror",
            MultiMoviesResolver.multimoviesEmbedProvider("https://streams.iqsmartgames.com/embed/tv/220542/3/2?key=test#"),
        )
        assertNull(MultiMoviesResolver.multimoviesEmbedProvider("https://www.moviesnexus.fun/movie/27205"))
    }

    @Test
    fun serverChipsBecomeEmbeds() {
        val html = """
            <div class="servers">
              <button class="server-chip" data-url="https://streams.theneozen.com/embed/movie/tt26439764?key=abc"></button>
              <button class="server-chip" data-url="https://hdplay4u.tv/watch/tt26439764?embed=1"></button>
              <button class="server-chip" data-url="https://unknown-host.example/watch/1"></button>
            </div>
        """.trimIndent()
        assertEquals(
            listOf(
                "https://streams.theneozen.com/embed/movie/tt26439764?key=abc",
                "https://hdplay4u.tv/watch/tt26439764?embed=1",
            ),
            MultiMoviesResolver.multimoviesEmbeds(html, "https://m1.multimovies.bar/movie/x-1"),
        )
    }

    @Test
    fun gdMirrorFollowsRotatedFrontDomain() {
        assertEquals(
            "gdmirror",
            MultiMoviesResolver.multimoviesEmbedProvider(
                "https://streams.theneozen.com/embed/movie/tt26439764?key=e11a",
            ),
        )
    }

    @Test
    fun vidoutBodyFindsNestedMediaUrls() {
        val body = """{"sources":{"a":{"file":"https://cdn.example/a.m3u8?token=1"},"b":"not a url"}}"""
        assertEquals(listOf("https://cdn.example/a.m3u8?token=1"), MultiMoviesResolver.vidoutUrls(body))
    }

    @Test
    fun cineverseProviderRecognizesModiplay() {
        assertEquals(
            "cineverse",
            MultiMoviesResolver.multimoviesEmbedProvider(
                "https://rozgarlelo.modiplay.xyz/embed/tmdb/movie?id=518497",
            ),
        )
    }

    @Test
    fun cineverseLinksConvertToStreamingEndpoints() {
        val links = LinkedHashSet<String>()
        MultiMoviesResolver.collectCineverseLinks(
            """<a href="https://hanerix.com/f/nczgdu6lzbn0">StreamHG</a>
               <a href="https://minochinos.com/download/y7oq45innbsd">EarnVids</a>
               <a href="https://morencius.com/v/abc123">EarnVids</a>""",
            links,
        )
        assertEquals(
            setOf(
                "https://hanerix.com/e/nczgdu6lzbn0",
                "https://minochinos.com/embed/y7oq45innbsd",
                "https://morencius.com/v/abc123",
            ),
            links,
        )
    }

    @Test
    fun cineverseDownloadPagesFollowEpisodeNaming() {
        assertEquals(
            listOf("https://rozgarlelo.modiplay.xyz/download/liar-game-s01e01"),
            MultiMoviesResolver.cineverseDownloadPages("Liar Game", null, "tv", 1, 1),
        )
        assertEquals(
            listOf("https://rozgarlelo.modiplay.xyz/download/liar-game-s10e12"),
            MultiMoviesResolver.cineverseDownloadPages("Liar Game", null, "tv", 10, 12),
        )
        assertEquals(
            listOf("https://rozgarlelo.modiplay.xyz/download/liar-game-s01e01"),
            MultiMoviesResolver.cineverseDownloadPages("Liar Game (2026)", null, "tv", 1, 1),
        )
        assertEquals(
            listOf(
                "https://rozgarlelo.modiplay.xyz/download/inception",
                "https://rozgarlelo.modiplay.xyz/download/inception-2010",
            ),
            MultiMoviesResolver.cineverseDownloadPages("Inception", "2010", "movie", 0, 0),
        )
    }

    @Test
    fun searchQueriesNarrowLongSubtitledTitles() {
        assertEquals(
            listOf("Kantara - A Legend: Chapter 1", "Kantara", "Kantara - A Legend"),
            MultiMoviesResolver.searchQueries("Kantara - A Legend: Chapter 1"),
        )
        assertEquals(
            listOf("Mission: Impossible - The Final Reckoning", "Mission: Impossible", "Mission"),
            MultiMoviesResolver.searchQueries("Mission: Impossible - The Final Reckoning"),
        )
        assertEquals(
            listOf("Inception"),
            MultiMoviesResolver.searchQueries("Inception"),
        )
    }

    @Test
    fun rankPostsAcceptsSiteTitleForSubtitledTmdbTitle() {
        val hits = listOf(
            "https://m1.multimovies.bar/movie/kantara-chapter-1-106772" to "Kantara: Chapter 1 (2025)",
            "https://m1.multimovies.bar/movie/kantara-18042" to "Kantara (2022)",
        )
        assertEquals(
            "https://m1.multimovies.bar/movie/kantara-chapter-1-106772",
            MultiMoviesResolver.rankPosts(hits, "Kantara - A Legend: Chapter 1", "2025").first(),
        )
    }

    @Test
    fun rankPostsDropsUnrelatedHits() {
        val hits = listOf(
            "https://m1.multimovies.bar/movie/other" to "Completely Different Film (2021)",
        )
        assertTrue(MultiMoviesResolver.rankPosts(hits, "Kantara - A Legend: Chapter 1", "2025").isEmpty())
    }
}
