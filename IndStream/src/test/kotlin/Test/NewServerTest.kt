package Test

import com.indstream.ServerFarm
import com.indstream.ServerSpec
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NewServerTest {

    private fun spec(id: String): ServerSpec = ServerFarm.allServers.first { it.id == id }

}
