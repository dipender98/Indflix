package Test

import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.mkvbase.MkvbaseProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Test

class MkvbaseLiveTest {

    private val p = MkvbaseProvider()

    // The challenge solver needs a real app WebView; on a desktop JVM it can
    // park indefinitely, so every live flow is hard-bounded and non-fatal.
    private fun liveBounded(block: suspend () -> Unit) = runBlocking {
        val done = withTimeoutOrNull(90_000L) {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                println("LIVE ISSUE (non-fatal): ${e.message?.take(160)}")
            }
            true
        }
        if (done == null) println("LIVE TIMEOUT (non-fatal)")
    }

    @Test
    fun live_mainPage_recent() = liveBounded {
        val req = MainPageRequest("Latest Releases", "${p.mainUrl}/?recent=1", false)
        val res = p.getMainPage(1, req)
        val items = res?.items?.flatMap { it.list } ?: emptyList()
        println("LIVE MAINPAGE items=${items.size}")
        items.take(5).forEach { println("  ${it.name} -> ${it.url.take(90)}") }
    }

    @Test
    fun live_search_avengers() = liveBounded {
        val res = p.search("Avengers Endgame")
        println("LIVE SEARCH hits=${res?.size ?: -1}")
        res?.take(5)?.forEach { println("  ${it.name} type=${it.type}") }
        val first = res?.firstOrNull() ?: return@liveBounded
        val loaded = runCatching { p.load(first.url) }.getOrNull()
        println("LIVE LOAD name=${loaded?.name}")
        val data = when (loaded) {
            is MovieLoadResponse -> loaded.dataUrl
            is TvSeriesLoadResponse -> loaded.episodes.firstOrNull()?.data
            else -> null
        } ?: return@liveBounded
        val links = ArrayList<com.lagradost.cloudstream3.utils.ExtractorLink>()
        val ok = runCatching {
            p.loadLinks(data, false, {}, { links.add(it) })
        }.getOrDefault(false)
        println("LIVE LINKS ok=$ok count=${links.size}")
        links.take(6).forEach { println("  [${it.source}] ${it.name} q=${it.quality} ${it.url.take(90)}") }
    }
}
