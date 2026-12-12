package com.indstream

import com.lagradost.cloudstream3.app
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

import com.indstream.util.HttpKit

object Domains {
    private const val PRIMARY = "https://raw.githubusercontent.com/phisher98/TVVVV/refs/heads/main/domains.json"
    private const val SECONDARY = "https://raw.githubusercontent.com/SaurabhKaperwan/Utils/refs/heads/main/urls.json"
    private const val TTL_MS = Config.DOMAIN_TTL_MS
    private const val RETRY_MS = Config.DOMAIN_RETRY_MS
    private val INVALID_HOST = Regex("""^(?:www\.)?(?:google|bing|yahoo|duckduckgo|yandex)\.""", RegexOption.IGNORE_CASE)

    private val FALLBACK = mapOf(
        "multimovies" to "https://m1.multimovies.courses",
        "bollyflix" to "https://new1.bollyflix.tours",
        "vegamovies" to "https://vegamovies20.co.in",
        "rogmovies" to "https://rogmovies.beauty",
        "reanime" to "https://reanime.cz",
        "4khdhub" to "https://4khdhub.one",
        "hdhub4u" to "https://new8.hdhub4u.cl",
        "moviesdrive" to "https://new3.moviesdrive.beer",
        "mkvbase" to "https://mkvbase.site",
    )

    private val map = ConcurrentHashMap<String, String>()
    private val refreshLock = Mutex()
    @Volatile private var fetchedAt = 0L
    @Volatile private var failedAt = 0L

    suspend fun base(key: String): String? {
        refresh()
        val id = key.lowercase()
        return map[id] ?: FALLBACK[id]
    }

    private suspend fun refresh() {
        val now = System.currentTimeMillis()
        if (now - fetchedAt < TTL_MS) return
        if (now - failedAt < RETRY_MS) return
        refreshLock.withLock {
            val lockedAt = System.currentTimeMillis()
            if (lockedAt - fetchedAt < TTL_MS) return
            if (lockedAt - failedAt < RETRY_MS) return
            val merged = LinkedHashMap<String, String>()
            for (url in listOf(SECONDARY, PRIMARY)) {
                val body = try {
                    app.get(url, timeout = 10, headers = HttpKit.commonHeaders).text
                } catch (c: kotlinx.coroutines.CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    null
                } ?: continue
                val root = try {
                    JSONObject(body)
                } catch (t: Throwable) {
                    null
                } ?: continue
                val keys = root.keys()
                while (keys.hasNext()) {
                    val name = keys.next()
                    val value = root.optString(name).trim()
                    val host = value.substringAfter("://").substringBefore('/')
                    if (value.startsWith("http") && !INVALID_HOST.containsMatchIn(host)) {
                        merged[name.lowercase()] = value.trimEnd('/')
                    }
                }
            }
            if (merged.isNotEmpty()) {
                map.putAll(merged)
                fetchedAt = System.currentTimeMillis()
                failedAt = 0L
            } else {
                failedAt = System.currentTimeMillis()
            }
        }
    }
}
