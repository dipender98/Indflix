package Test

import com.indstream.catalog.ServerFarm
import com.indstream.providers.addon.AddonResolver
import com.indstream.providers.ResolverRegistry
import kotlin.test.Test
import kotlin.test.assertEquals

class RegistryCoverageTest {

    @Test
    fun everyServerFarmId_hasARegisteredResolver() {
        val ids = ServerFarm.allServers.map { it.id } + AddonResolver.SERVER_ID
        val missing = ids.filter { ResolverRegistry[it] == null }
        assertEquals(emptyList<String>(), missing, "server-farm ids without a registered resolver")
    }
}
