package Test

import com.indstream.ServerFarm
import com.indstream.resolvers.StremioNuvioAddons
import com.indstream.resolvers.ResolverRegistry
import kotlin.test.Test
import kotlin.test.assertEquals

class RegistryCoverageTest {

    @Test
    fun everyServerFarmId_hasARegisteredResolver() {
        val ids = ServerFarm.allServers.map { it.id } + StremioNuvioAddons.SERVER_ID
        val missing = ids.filter { ResolverRegistry[it] == null }
        assertEquals(emptyList<String>(), missing, "server-farm ids without a registered resolver")
    }
}
