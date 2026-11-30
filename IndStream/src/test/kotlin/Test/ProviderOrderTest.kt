package Test

import com.indstream.ServerFarm
import com.indstream.Settings
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ProviderOrderTest {

    private val expectedTop = listOf(
        "moviebox", "vidbolt", "vidy", "tooniboy", "gdmirror", "cineverse",
        "vidly", "vidrift", "vidlink", "netmirror", "bingr", "atlantic",
        "multimovies", "movy", "4khdhub", "bollyflix",
    )

    @Test
    fun defaultOrderMatchesRequestedPriority() {
        val order = Settings.defaultProviderPriorityOrder()
        assertEquals(expectedTop, order.take(expectedTop.size))
        assertEquals(order, ServerFarm.allServers.map { it.id })
    }

    @Test
    fun defaultOrderKeepsMultiMoviesNearTheMiddle() {
        val order = Settings.defaultProviderPriorityOrder()
        val index = order.indexOf("multimovies")
        assertTrue(index > 0 && index < order.lastIndex)
        assertTrue(abs(index - order.size / 2) <= 1)
    }

    @Test
    fun workerCountDefaultsToEight() {
        assertEquals(8, Settings.workerCount())
    }

    @Test
    fun migrationPromotesDefaultProviderWithoutLosingOrder() {
        val order = listOf("vidlink", "multimovies", "moviebox", "vidsrc")
        val promoted = Settings.promoteProviderFirst(order, "moviebox")
        assertEquals(listOf("moviebox", "vidlink", "multimovies", "vidsrc"), promoted)
        assertEquals(order, Settings.promoteProviderFirst(order, "missing"))
    }
}
