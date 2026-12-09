package Test

import com.kartoon.KartoonProvider
import com.kartoon.LinkPayload
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class KartoonLiveTest {

    private val p = KartoonProvider()

    @Test
    fun live_search() = runBlocking {
        try {
            val res = p.search("shinchan") ?: return@runBlocking println("LIVE SEARCH returned null")
            res.take(8).forEachIndexed { i, r -> println("  [$i] ${r.name} ${r.url.take(80)}") }
            val first = res.firstOrNull() ?: return@runBlocking println("LIVE SEARCH no hits")
            val loaded = runCatching { p.load(first.url) }.getOrNull()
            println("LIVE LOAD type=${loaded?.javaClass?.simpleName} name=${loaded?.name?.take(60)} poster=${loaded?.posterUrl?.take(50)}")
            val data = (loaded as? com.lagradost.cloudstream3.MovieLoadResponse)?.dataUrl
                ?: (loaded as? com.lagradost.cloudstream3.TvSeriesLoadResponse)?.episodes?.firstOrNull()?.data
            val payload = data?.let { LinkPayload.fromJson(it) }
            println("LIVE PAYLOAD links=${payload?.links?.size ?: -1}")
            if (payload == null || payload.links.isEmpty()) return@runBlocking
            val all = ArrayList<com.lagradost.cloudstream3.utils.ExtractorLink>()
            val ok = runCatching { p.loadLinks(data!!, false, { }, { all.add(it) }) }.getOrDefault(false)
            println("LIVE LOADLINKS ok=$ok n=${all.size}")
            all.take(6).forEach { println("    [q=${it.quality}] ${it.name.take(70)}") }
            val bad = all.filter { it.quality in 1..719 }
            println("LIVE BELOW720=${bad.size}")
        } catch (e: Throwable) {
            println("LIVE ISSUE (non-fatal): ${e.message?.take(160)}")
        }
    }
}
