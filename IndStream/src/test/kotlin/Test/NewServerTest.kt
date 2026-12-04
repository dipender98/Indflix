package Test

import com.indstream.catalog.ServerFarm
import com.indstream.catalog.ServerSpec
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NewServerTest {

    private fun spec(id: String): ServerSpec = ServerFarm.allServers.first { it.id == id }

}
