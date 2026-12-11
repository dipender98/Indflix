package Test

import com.indstream.catalog.ServerFarm
import com.indstream.catalog.ServerIdType
import com.indstream.catalog.ServerSpeed
import com.indstream.providers.animedekho.AnimeDekhoResolver
import org.json.JSONObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AnimeDekhoTest {

    @Test
    fun animedekho_presentAndTmdbKeyed() {
        val spec = ServerFarm.allServers.first { it.id == "animedekho" }
        assertEquals("AnimeDekho", spec.name)
        assertEquals(ServerIdType.TMDB, spec.idType)
        assertEquals("https://animedekho.tv/", spec.referer)
        assertEquals(ServerSpeed.FAST, spec.speed)
        assertEquals(45, spec.timeoutSec)
        assertTrue(spec.animeOnly, "anime site must not run for live-action titles")
        assertEquals("https://animedekho.tv/browse/?q={id}", spec.movieUrl)
        assertTrue(ServerFarm.buildTvUrl(spec, "10763", 4, 10).contains("10763"))
    }

    private val searchHtml = """
        <div class="dgt-grid">
        <a class="dgt-card" href="https://animedekho.tv/series/classroom-of-the-elite/" data-id="10763"><div class="dgt-card__poster">
        <img data-src="https://image.tmdb.org/t/p/w342/x.jpg" alt="">
        <span class="dgt-badge dgt-badge--ep">S4 E10</span></div><div class="dgt-card__title">Classroom of the Elite</div><div class="dgt-card__meta">2017 · Series</div>
        </a>
        <a class="dgt-card" href="https://animedekho.tv/movie/demon-slayer-infinity-castle/" data-id="12514"><div class="dgt-card__poster">
        <img data-src="https://image.tmdb.org/t/p/w342/y.jpg" alt=""></div><div class="dgt-card__title">Demon Slayer &amp; Infinity Castle</div><div class="dgt-card__meta">2025 · Movie</div>
        </a>
        <a class="dgt-card" href="https://animedekho.tv/dmca/" data-id="1"><div class="dgt-card__title">DMCA</div><div class="dgt-card__meta">2026</div></a>
        </div>
    """.trimIndent()

    @Test
    fun animedekho_cards_keepSeriesAndMoviesOnly() {
        val cards = AnimeDekhoResolver.parseCards(searchHtml)
        assertEquals(2, cards.size)
        assertEquals(10763, cards[0].id)
        assertEquals("Classroom of the Elite", cards[0].title)
        assertEquals(2017, cards[0].year)
        assertTrue(!cards[0].movie)
        assertEquals("Demon Slayer & Infinity Castle", cards[1].title)
        assertTrue(cards[1].movie)
    }

    @Test
    fun animedekho_pick_respectsTypeAndYear() {
        val cards = AnimeDekhoResolver.parseCards(searchHtml)
        assertEquals(10763, AnimeDekhoResolver.pickCard(cards, "Classroom of the Elite", 2017, movie = false)?.id)
        assertEquals(12514, AnimeDekhoResolver.pickCard(cards, "Demon Slayer Infinity Castle", 2025, movie = true)?.id)
        assertNull(AnimeDekhoResolver.pickCard(cards, "Classroom of the Elite", 2017, movie = true))
        assertNull(AnimeDekhoResolver.pickCard(cards, "Something Else Entirely", 2017, movie = false))
    }

    @Test
    fun animedekho_sources_keepEmbedOnly() {
        val payload = JSONObject(
            """{"sources":[
                {"kind":"embed","server":"HydraX","language":"1080p","quality":"Hindi Dub","embed":"https://animedekho.tv/player.php?url=a","show_embed":true},
                {"kind":"embed","server":"Vidstream","language":"","quality":"","embed":"https://animedekho.tv/embed/72517/4-10","show_embed":true},
                {"kind":"embed","server":"Hidden","embed":"https://animedekho.tv/player.php?url=b","show_embed":false},
                {"kind":"download","server":"GDFlix","embed":"https://animedekho.tv/download.php?url=c"},
                {"kind":"embed","server":"Broken","embed":""}
            ]}""",
        )
        val sources = AnimeDekhoResolver.parseSources(payload)
        assertEquals(2, sources.size)
        assertEquals("HydraX", sources[0].server)
        assertEquals("Hindi Dub", sources[0].audio)
        assertEquals("https://animedekho.tv/embed/72517/4-10", sources[1].embed)
        assertTrue(AnimeDekhoResolver.parseSources(JSONObject("""{"sources":[]}""")).isEmpty())
    }

    @Test
    fun animedekho_play2_id_decodes() {
        assertEquals(
            "https://abyssplayer.com/Nr5GdiDvx",
            AnimeDekhoResolver.decodePlay2(
                "https://animedekho.tv/aaa/myth/play2.php?id=aHR0cHM6Ly9hYnlzc3BsYXllci5jb20vTnI1R2RpRHZ4",
            ),
        )
        assertEquals(
            "https://play.abyssplayer.com/9cwG4z0tb",
            AnimeDekhoResolver.decodePlay2(
                "https://animedekho.tv/aaa/myth/play2.php?id=aHR0cHM6Ly9wbGF5LmFieXNzcGxheWVyLmNvbS85Y3dHNHowdGI%3D",
            ),
        )
        assertNull(AnimeDekhoResolver.decodePlay2("https://animedekho.tv/aaa/myth/play2.php?id=%%%"))
    }
}
