package Test

import com.indstream.Settings
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ProviderOrderTest {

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
}
