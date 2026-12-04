package Test

import com.indstream.util.AnimeKit
import com.indstream.catalog.ServerFarm
import com.indstream.catalog.ServerIdType
import com.indstream.shared.StreamEngine
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AnimeWorldTest {

    @Test
    fun animeWorld_presentAndTmdbKeyed() {
        val s = ServerFarm.allServers.first { it.id == "animeworld" }
        assertEquals("AnimeWorld", s.name)
        assertEquals(ServerIdType.TMDB, s.idType)
        assertEquals(45, s.timeoutSec)
        assertTrue(s.animeOnly, "anime catalog must not run for live-action titles")
        assertEquals("https://animesalt.cx/?s={id}", s.movieUrl)
        assertEquals("https://animesalt.cx/", s.referer)
        assertEquals(
            setOf("Hindi", "Tamil", "Telugu", "Malayalam", "Bengali", "English", "Japanese"),
            s.declaredLanguages,
        )
    }

    private val searchHtml = """
        <li id="post-314" class="post-314 series">
            <article class="post dfx fcl movies">
                <header class="entry-header">
                    <h2 class="entry-title" style="display: none;">Jujutsu Kaisen</h2>
                </header>
                <div class="post-thumbnail or-1"><img src="//image.tmdb.org/x.jpg" alt="Image"></div>
                <a href="https://watchanimeworld.one/series/jujutsu-kaisen/" class="lnk-blk"></a>
            </article>
        </li>
        <li id="post-313" class="post-313 movies">
            <article class="post dfx fcl movies">
                <header class="entry-header">
                    <h2 class="entry-title">Jujutsu Kaisen 0</h2>
                </header>
                <a href="https://watchanimeworld.one/movies/jujutsu-kaisen-0/" class="lnk-blk"></a>
            </article>
        </li>
        <li id="post-999" class="post-999 page">
            <article class="post dfx fcl page">
                <h2 class="entry-title">Contact Us</h2>
                <a href="https://watchanimeworld.one/contact/" class="lnk-blk"></a>
            </article>
        </li>
    """.trimIndent()

    @Test
    fun animeWorld_parseCards_keepsSeriesAndMoviesOnly() {
        val cards = AnimeKit.parseAnimeCards(searchHtml)
        assertEquals(2, cards.size)
        assertEquals("https://watchanimeworld.one/series/jujutsu-kaisen/", cards[0].url)
        assertEquals("Jujutsu Kaisen", cards[0].title)
        assertFalse(cards[0].movie)
        assertTrue(cards[1].movie)
        assertTrue(AnimeKit.parseAnimeCards("<html>empty</html>").isEmpty())
    }

    @Test
    fun animeWorld_pickCard_respectsMediaTypeAndYear() {
        val cards = AnimeKit.parseAnimeCards(searchHtml)
        assertEquals(
            "https://watchanimeworld.one/movies/jujutsu-kaisen-0/",
            AnimeKit.pickAnimeCard(cards, "Jujutsu Kaisen 0", 2021, movie = true)?.url,
        )
        assertEquals(
            "https://watchanimeworld.one/series/jujutsu-kaisen/",
            AnimeKit.pickAnimeCard(cards, "Jujutsu Kaisen", null, movie = false)?.url,
        )
        assertNull(AnimeKit.pickAnimeCard(cards, "Jujutsu Kaisen 0", null, movie = false))
        assertNull(AnimeKit.pickAnimeCard(emptyList(), "Jujutsu Kaisen", null, movie = true))
    }

    @Test
    fun animeWorld_titleCovers_needsEveryQueryWord() {
        assertTrue(AnimeKit.animeTitleCovers("Jujutsu Kaisen", "Jujutsu Kaisen (Hindi Dubbed)"))
        assertTrue(AnimeKit.animeTitleCovers("Naruto: Shippuden", "Naruto Shippuden"))
        assertFalse(AnimeKit.animeTitleCovers("Jujutsu Kaisen 0", "Jujutsu Kaisen"))
        assertFalse(AnimeKit.animeTitleCovers("Naruto", "Bleach"))
        assertFalse(AnimeKit.animeTitleCovers("", "Naruto"))
    }

    @Test
    fun animeWorld_pageIdsAndSeasonTabs() {
        val series = """
            <div class="aa-drp choose-season">
                <a data-post="352" data-season="1" href="javascript:void(0)"></a>
                <a data-post="352" data-season="2" href="javascript:void(0)"></a>
                <a data-post="352" data-season="16" href="javascript:void(0)"></a>
            </div>
        """.trimIndent()
        assertEquals("352", AnimeKit.animePostId(series))
        assertEquals(listOf(1, 2, 16), AnimeKit.animeSeasonNumbers(series))
        assertEquals(
            "314",
            AnimeKit.animePostId("""<li id="post-314" class="post-314 series">"""),
        )
        assertNull(AnimeKit.animePostId("<html>no ids</html>"))
    }

    private val bucket = """
        <a href="https://watchanimeworld.one/episode/one-piece-1x1/">1</a>
        <a href="https://watchanimeworld.one/episode/one-piece-1x2/">2</a>
        <a href="https://watchanimeworld.one/episode/one-piece-1x3/">3</a>
    """.trimIndent()

    @Test
    fun animeWorld_episodeLinkParsing() {
        val links = AnimeKit.animeEpisodeLinks(bucket)
        assertEquals(3, links.size)
        assertEquals(1, AnimeKit.animeEpisodeSeason(links[0]))
        assertEquals(2, AnimeKit.animeEpisodeNumber(links[1]))
        assertEquals(links[1], AnimeKit.pickAnimeEpisodeByNumber(links, 2))
        assertNull(AnimeKit.pickAnimeEpisodeByNumber(links, 9))
        assertNull(AnimeKit.animeEpisodeNumber("https://x/episode/no-number/"))
    }

    @Test
    fun animeWorld_pickByPosition_isRelativeToBucket() {
        val html = (25..36).joinToString("") {
            """<a href="https://watchanimeworld.one/episode/show-3x$it/">$it</a>"""
        }
        val links = AnimeKit.animeEpisodeLinks(html)
        assertEquals(
            "https://watchanimeworld.one/episode/show-3x29/",
            AnimeKit.pickAnimeEpisodeByPosition(links, 5),
        )
        assertNull(AnimeKit.pickAnimeEpisodeByPosition(links, 0))
        assertNull(AnimeKit.pickAnimeEpisodeByPosition(links, 99))
    }

    @Test
    fun animeWorld_bucketGuess_ladder() {
        assertEquals(16, AnimeKit.animeBucketGuess(360, 16, 360))
        assertEquals(1, AnimeKit.animeBucketGuess(1, 16, 360))
        assertEquals(1, AnimeKit.animeBucketGuess(360, 1, 360))
        assertTrue(AnimeKit.animeBucketGuess(180, 16, 360) in 8..9)
    }

    private val shippudenSeries = buildString {
        append("""<div class="aa-drp choose-season">""")
        for (s in 1..16) append("""<a data-post="352" data-season="$s" href="javascript:void(0)"></a>""")
        append("</div>")
        for (e in 349..360) append("""<a href="https://watchanimeworld.one/episode/naruto-shippuden-16x$e/">$e</a>""")
    }

    @Test
    fun animeWorld_findEpisode_absoluteNumberInRenderedBucket() = runBlocking {
        var fetches = 0
        val hit = AnimeKit.findAnimeEpisode(shippudenSeries, season = 1, episode = 360) {
            fetches++
            null
        }
        assertEquals("https://watchanimeworld.one/episode/naruto-shippuden-16x360/", hit)
        assertEquals(0, fetches, "the rendered bucket answers without any AJAX call")
    }

    @Test
    fun animeWorld_findEpisode_absoluteNumberNeedsOtherBucket() = runBlocking {
        val asked = mutableListOf<Int>()
        val hit = AnimeKit.findAnimeEpisode(shippudenSeries, season = 1, episode = 100) { s ->
            asked += s
            (89..112).joinToString("") {
                """<a href="https://watchanimeworld.one/episode/naruto-shippuden-5x$it/">$it</a>"""
            }
        }
        assertEquals("https://watchanimeworld.one/episode/naruto-shippuden-5x100/", hit)
        assertEquals(listOf(5), asked)
    }

    @Test
    fun animeWorld_findEpisode_splitSeasonUsesSlotPosition() = runBlocking {
        val series = buildString {
            append("""<div class="aa-drp choose-season">""")
            for (s in 1..4) append("""<a data-post="77" data-season="$s" href="javascript:void(0)"></a>""")
            append("</div>")
            for (e in 25..36) append("""<a href="https://watchanimeworld.one/episode/aot-3x$e/">$e</a>""")
        }
        val hit = AnimeKit.findAnimeEpisode(series, season = 3, episode = 5) { null }
        assertEquals("https://watchanimeworld.one/episode/aot-3x29/", hit)
    }

    @Test
    fun animeWorld_findEpisode_bailsOutOnMissWithinBudget() = runBlocking {
        var fetches = 0
        val hit = AnimeKit.findAnimeEpisode(shippudenSeries, season = 1, episode = 9999) {
            fetches++
            """<a href="https://watchanimeworld.one/episode/naruto-shippuden-1x1/">1</a>"""
        }
        assertNull(hit)
        assertTrue(fetches <= 4, "season AJAX probes must stay capped (was $fetches)")
    }

    @Test
    fun animeWorld_playerId_andUnescape() {
        val page = """<iframe src="https://play.zephyrix.org/video/68dad4509908e9a208274a1ca8135221"></iframe>"""
        assertEquals("68dad4509908e9a208274a1ca8135221", AnimeKit.animePlayerId(page))
        assertNull(AnimeKit.animePlayerId("<iframe src=\"/dub-player/t/1/\"></iframe>"))
        assertEquals("Kimi no Na wa", AnimeKit.animeUnescape("<b>Kimi no Na wa</b>"))
        assertEquals("A & B's Show", AnimeKit.animeUnescape("A &amp; B&#039;s Show"))
    }

    @Test
    fun animeWorld_abyssLinksParseLanguageAndHost() {
        val payload = """
            [{"language":"Hindi","link":"https://player.abyssplayer.com/uDCBfjPV0"},
             {"language":"English","link":"https://player.abyssplayer.com/m2w1h4Qch"}]
        """.trimIndent()
        val encoded = java.util.Base64.getEncoder().encodeToString(payload.toByteArray())
        val html = """<iframe data-src="https://animesalt.cx/wp-content/themes/torofilm/public/plyr/player.php?data=$encoded"></iframe>"""
        val links = AnimeKit.animeAbyssLinks(html)
        assertEquals(listOf("Hindi", "English"), links.map { it.language })
        assertEquals("https://player.abyssplayer.com/uDCBfjPV0", links[0].url)
        assertTrue(AnimeKit.animeAbyssLinks("<html>no player</html>").isEmpty())
    }

    @Test
    fun animeWorld_abyssLinksIgnoreOtherHosts() {
        val payload = """[{"language":"Hindi","link":"https://ravok.buzz/video/abc"}]"""
        val encoded = java.util.Base64.getEncoder().encodeToString(payload.toByteArray())
        assertTrue(AnimeKit.animeAbyssLinks("""<iframe src="player.php?data=$encoded"></iframe>""").isEmpty())
    }

    @Test
    fun animeWorld_abyssLinksReadEveryPlayerFrame() {
        val first = java.util.Base64.getEncoder().encodeToString(
            """[{"language":"Hindi","link":"https://player.abyssplayer.com/one"}]""".toByteArray(),
        )
        val second = java.util.Base64.getEncoder().encodeToString(
            """[{"language":"English","link":"https://player.abyssplayer.com/two"}]""".toByteArray(),
        )
        val html = """
            <iframe src="https://animesalt.cx/player.php?data=$first"></iframe>
            <iframe src="https://animesalt.cx/player.php?data=$second"></iframe>
        """.trimIndent()
        assertEquals(listOf("Hindi", "English"), AnimeKit.animeAbyssLinks(html).map { it.language })
    }

    @Test
    fun animeWorld_ravokPlayerId() {
        assertEquals(
            "ec23187ecc4e0c6eb40cd187db4a865c",
            AnimeKit.animeRavokId("""<iframe src="https://ravok.buzz/video/ec23187ecc4e0c6eb40cd187db4a865c"></iframe>"""),
        )
        assertNull(AnimeKit.animeRavokId("""<iframe src="https://animesalt.cx/"></iframe>"""))
    }
}
