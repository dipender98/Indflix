package Test

import com.indstream.providers.multimovies.MultiMoviesResolver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CineverseLinksTest {

    @Test
    fun collectsProxyAndEmbedLinks() {
        val html = """
            <a href="/proxy.php?p=streamhg&c=nczgdu6lzbn0&title=LIAR+GAME">StreamHG</a>
            <iframe data-url="https://minochinos.com/embed/y7oq45innbsd"></iframe>
            <a href="https://translate.google.com/website?sl=auto&tl=en&hl=en&u=https://hanerix.com/f/abc123">x</a>
        """.trimIndent()
        val links = LinkedHashSet<String>()
        MultiMoviesResolver.collectCineverseLinks(html, links)
        assertEquals(
            setOf(
                "https://hanerix.com/e/nczgdu6lzbn0",
                "https://minochinos.com/embed/y7oq45innbsd",
                "https://hanerix.com/e/abc123",
            ),
            links,
        )
    }

    @Test
    fun buildsTranslateProxyUrl() {
        val url = "https://rozgarlelo.modiplay.xyz/embed/tmdb/tv?id=300126&s=1&e=1"
        assertEquals(
            "https://rozgarlelo-modiplay-xyz.translate.goog/embed/tmdb/tv?id=300126&s=1&e=1&_x_tr_sl=auto&_x_tr_tl=en&_x_tr_hl=en",
            MultiMoviesResolver.translateProxy(url),
        )
        assertTrue(MultiMoviesResolver.translateProxy("not a url") == null)
    }
}
