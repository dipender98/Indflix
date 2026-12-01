package Test

import com.indstream.resolvers.gateway.MultiMoviesResolver

import com.indstream.StreamEngine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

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
    fun vidoutBodyFindsNestedMediaUrls() {
        val body = """{"sources":{"a":{"file":"https://cdn.example/a.m3u8?token=1"},"b":"not a url"}}"""
        assertEquals(listOf("https://cdn.example/a.m3u8?token=1"), MultiMoviesResolver.vidoutUrls(body))
    }
}
