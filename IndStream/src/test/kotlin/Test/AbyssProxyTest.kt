package Test

import com.indstream.providers.abyss.AbyssProxy
import kotlin.test.Test
import kotlin.test.assertEquals

class AbyssProxyTest {

    @Test
    fun tokenMatchesPlayerFormat() {
        assertEquals(
            "S3lPRnZPWXZwL1dyS2RtY3IveGJmalJIS0N2ZnZQTnVrRzFZNjkvb01zLzhJUQ",
            AbyssProxy.tokenFor("/mp4/123456/4/1909578991/2097152/0", 1_909_578_991L),
        )
    }

    @Test
    fun tokenHandlesSingleChunkFiles() {
        assertEquals(
            "TUJaTTlSWVJCajZyQmNlQ1MrMmk4NEhuVUZKcVprN1o2VDA",
            AbyssProxy.tokenFor("/mp4/1/2/1000000/1000000/0", 1_000_000L),
        )
    }
}
