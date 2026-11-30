package Test

import com.indstream.ServerFarm
import com.indstream.Tooniboy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TooniboyTest {

    @Test
    fun registry_isAnimeOnly() {
        val spec = ServerFarm.allServers.first { it.id == "tooniboy" }
        assertEquals("Tooniboy", spec.name)
        assertTrue(spec.animeOnly)
        assertEquals("https://tooniboy.xyz/", spec.referer)
    }

    @Test
    fun parsesSearchJson() {
        val cards = Tooniboy.parseSearch(
            """{"count":2,"data":[{"title":"Naruto","type":"series","url":"/series/naruto"},{"title":"Naruto the Movie","type":"movie","url":"/movies/naruto-the-movie"}]}""",
        )
        assertEquals(2, cards.size)
        assertEquals("/series/naruto", cards[0].url)
        assertFalse(cards[0].movie)
        assertTrue(cards[1].movie)
        assertTrue(Tooniboy.parseSearch("not json").isEmpty())
        assertTrue(Tooniboy.parseSearch(null).isEmpty())
    }

    @Test
    fun picksSeriesBeforeSequelWhenTitleIsExact() {
        val cards = Tooniboy.parseSearch(
            """{"data":[{"title":"Naruto Shippuden","type":"series","url":"/series/naruto-shippuden"},{"title":"Naruto","type":"series","url":"/series/naruto"}]}""",
        )
        assertEquals("/series/naruto", Tooniboy.pick(cards, "Naruto", null, false)?.url)
        assertNull(Tooniboy.pick(cards, "Bleach", null, false))
    }

    @Test
    fun extractsAndPrioritizesEmbeds() {
        val html = """
            <div data-src="https://filesforever.link/embed/a"></div>
            <div data-src="https://vidmoly.net/embed-b.html"></div>
            <iframe src="https://cloudy.upns.one/#token"></iframe>
            <div data-src="https://filesforever.link/embed/a"></div>
        """.trimIndent()
        val embeds = Tooniboy.parseEmbeds(html)
        assertEquals(3, embeds.size)
        assertEquals(
            listOf("https://vidmoly.net/embed-c.html"),
            Tooniboy.parseEmbeds("""<div data-src="//vidmoly.net/embed-c.html"></div>"""),
        )
        assertEquals(0, Tooniboy.embedPriority("https://vidmoly.net/embed-b.html"))
        assertEquals(1, Tooniboy.embedPriority("https://cloudy.upns.one/#token"))
        assertTrue(Tooniboy.embedPriority("https://filesforever.link/embed/a") > 1)
    }
}
