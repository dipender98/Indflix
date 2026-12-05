package com.indstream.util

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

object Btttr {
    private const val BASE = "https://btttr.cc"
    private const val TTL_MS = 6 * 60 * 60 * 1000L
    private const val MAX_ENTRIES = 256

    data class Meta(
        val poster: String?,
        val logo: String?,
        val background: String?,
        val trailers: List<String> = emptyList(),
    )

    private data class Entry(val at: Long, val meta: Meta)
    private val cache = ConcurrentHashMap<String, Entry>()

    suspend fun meta(tmdbId: Int, type: String, timeoutSec: Long = 3): Meta? {
        if (tmdbId <= 0) return null
        val kind = if (type == "movie") "movie" else "series"
        val key = "$kind:$tmdbId"
        cache[key]?.takeIf { System.currentTimeMillis() - it.at < TTL_MS }?.let { return it.meta }
        val body = withTimeoutOrNull(timeoutSec * 1000L) {
            runCatching {
                HttpKit.get("$BASE/meta/$kind/tmdb:$tmdbId.json", timeoutSec)
            }.getOrNull()
        } ?: return null
        val meta = parse(body) ?: return null
        cache[key] = Entry(System.currentTimeMillis(), meta)
        if (cache.size > MAX_ENTRIES) {
            cache.entries.minByOrNull { it.value.at }?.let { cache.remove(it.key) }
        }
        return meta
    }

    private fun parse(body: String): Meta? {
        val meta = runCatching { JSONObject(body).optJSONObject("meta") }.getOrNull() ?: return null
        val trailers = LinkedHashSet<String>()
        meta.optJSONArray("trailerStreams")?.let { array ->
            for (i in 0 until array.length()) {
                val id = array.optJSONObject(i)?.optString("ytId").orEmpty().trim()
                if (id.isNotBlank()) trailers += "https://www.youtube.com/watch?v=$id"
            }
        }
        meta.optJSONArray("trailers")?.let { array ->
            for (i in 0 until array.length()) {
                val id = array.optJSONObject(i)?.optString("source").orEmpty().trim()
                if (id.isNotBlank()) trailers += "https://www.youtube.com/watch?v=$id"
            }
        }
        return Meta(
            poster = meta.optString("poster").takeIf { it.startsWith("http") && !it.contains("/none.", true) },
            logo = meta.optString("logo").takeIf { it.startsWith("http") },
            background = meta.optString("background").takeIf { it.startsWith("http") },
            trailers = trailers.toList(),
        )
    }
}
