package Test

import com.indstream.ServerFarm
import com.indstream.Settings
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ProviderOrderTest {

    @Test
    fun defaultOrderStartsWithTooniboy() {
        val order = Settings.defaultProviderPriorityOrder()
        assertEquals("tooniboy", order.first())
        assertEquals("tooniboy", ServerFarm.allServers.first().id)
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
    fun migrationPromotesTooniboyWithoutLosingOrder() {
        val order = listOf("vidlink", "multimovies", "tooniboy", "vidsrc")
        val promoted = Settings.promoteProviderFirst(order, "tooniboy")
        assertEquals(listOf("tooniboy", "vidlink", "multimovies", "vidsrc"), promoted)
        assertEquals(order, Settings.promoteProviderFirst(order, "missing"))
    }
}
