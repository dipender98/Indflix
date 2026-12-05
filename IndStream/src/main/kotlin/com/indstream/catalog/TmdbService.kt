package com.indstream.catalog

import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.*
import java.math.BigInteger
import java.net.URLEncoder
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

import com.indstream.IndStream
import com.indstream.Settings
import com.indstream.util.HttpKit

object TmdbService {

    private const val API_KEY_PRIMARY = "e6333b32409e02a4a6eba6fb7ff866bb"
    private const val API_KEY_FALLBACK = "a721dd910292becd0d78ed436463db21"
    private const val API = "https://api.themoviedb.org/3"
    private const val API_ALIAS = "https://api.tmdb.org/3"
    private val API_HOSTS = listOf(API, API_ALIAS)
    private const val IMG_BASE = "https://image.tmdb.org/t/p/w500"
    private const val IMG_BACKDROP = "https://image.tmdb.org/t/p/w1280"
    private const val LOG_TAG = "IndStream"

    private const val SEARCH_CACHE_TTL_MS = 15 * 60 * 1000L
    private const val SEARCH_CACHE_MAX = 64
    private const val SEARCH_INFLIGHT_WAIT_MS = 11_000L
    private const val SEARCH_MAX_PAGES = 3
    private const val SEARCH_QUERY_VARIANTS = 3
    private const val SEARCH_CANDIDATE_CAP = 60
    private const val ALIAS_TOP = 4
    private const val ALIAS_TIMEOUT_MS = 2500L
    private const val ALIAS_CACHE_TTL_MS = 60 * 60 * 1000L
    private const val ALIAS_CACHE_MAX = 128
    private const val ALIAS_MAX_TITLES = 40
    private const val NEGATIVE_TTL_MS = 60_000L
    private const val CATALOG_TTL_MS = 10 * 60 * 1000L
    private const val DETAIL_CACHE_MAX = 128
    private const val SEASON_CACHE_MAX = 256
    private const val SEASON_LIST_CACHE_MAX = 64
    private const val CATALOG_CACHE_MAX = 64
    private const val FIND_CACHE_MAX = 128
    private const val NEGATIVE_CACHE_MAX = 256
    private const val BREAKER_THRESHOLD = 3
    private const val BREAKER_COOLDOWN_MS = 60_000L
    private const val BREAKER_WINDOW_MS = 30_000L
    private const val SEASON_CONCURRENCY = 3
    private const val REQUEST_TIMEOUT_SEC = 8L
    private const val TRANSPORT_RETRIES = 4
    private const val TRANSPORT_RETRY_DELAY_MS = 150L
    private const val TRANSPORT_RETRY_MAX_ELAPSED_MS = 2500L

    private val detailCache = ConcurrentHashMap<String, TmdbDetail>()
    private val imdbFindCache = ConcurrentHashMap<String, Pair<Int, String>>()
    private val seasonCache = ConcurrentHashMap<String, List<TmdbEpisode>>()
    private val seasonListCache = ConcurrentHashMap<String, List<Int>>()
    private val catalogCache = ConcurrentHashMap<String, Pair<List<TmdbItem>, Long>>()
    private val genreNameCache = ConcurrentHashMap<String, Map<Int, String>>()
    private val negativeCache = ConcurrentHashMap<String, Long>()

    private data class TmdbReply(val body: String? = null, val unreachable: Boolean = false)

    data class TmdbItem(
        val tmdbId: Int?,
        val imdbId: String?,
        val type: String,
        val name: String,
        val year: String?,
        val poster: String?,
        val rating: Double?,
        val genreIds: List<Int> = emptyList(),
        val popularity: Double = 0.0,
        val voteCount: Int = 0,
        val originalLanguage: String? = null,
        val overview: String? = null,
        val originalName: String? = null,
        val aliases: List<String> = emptyList(),
        val originCountry: List<String> = emptyList(),
    )

    data class TmdbDetail(
        val tmdbId: Int? = null,
        val imdbId: String? = null,
        val name: String? = null,
        val originalLanguage: String? = null,
        val poster: String? = null,
        val backdrop: String? = null,
        val logo: String? = null,
        val trailer: String? = null,
        val year: String? = null,
        val rating: Double? = null,
        val overview: String? = null,
        val genres: List<String>? = null,
        val genreIds: List<Int> = emptyList(),
        val cast: List<ActorData>? = null,
        val runtime: Int? = null,
        val totalSeasons: Int? = null,
    )

    data class TmdbEpisode(
        val seasonNumber: Int = -1,
        val episodeNumber: Int = -1,
        val name: String? = null,
        val overview: String? = null,
        val released: String? = null,
        val thumbnail: String? = null,
        val rating: Double? = null,
        val runtime: Int? = null,
    )

    suspend fun search(query: String): List<TmdbItem> {
        if (query.isBlank()) return emptyList()
        val key = SearchRank.canonical(query).ifBlank { query.trim().lowercase() }
        searchCache[key]?.let {
            if (System.currentTimeMillis() <= it.expiresAt) return it.items
            searchCache.remove(key)
        }
        if (recentlyFailed("search:$key")) return emptyList()
        val hits = withTimeoutOrNull(SEARCH_INFLIGHT_WAIT_MS) {
            lead(key, searchInFlight) {
                val queries = SearchRank.recallQueries(query, SEARCH_QUERY_VARIANTS)
                val replies = coroutineScope {
                    queries.flatMapIndexed { index, variant ->
                        val pages = if (index == 0) SEARCH_MAX_PAGES else 1
                        (1..pages).map { page -> async { searchRemote(variant, page) } }
                    }.awaitAll()
                }
                val found = replies.mapNotNull { it.first }.flatten()
                if (found.isEmpty()) {
                    if (replies.isNotEmpty() && replies.all { it.first == null }) {
                        markFailedLookup("search:$key", replies.all { it.second })
                    }
                    emptyList()
                } else {
                    val merged = found.dedupedByTitle().take(SEARCH_CANDIDATE_CAP)
                    val final = rankCandidates(query, merged)
                    if (searchCache.size >= SEARCH_CACHE_MAX) {
                        val oldest = searchCache.entries.minByOrNull { e -> e.value.expiresAt }
                        oldest?.let { e -> searchCache.remove(e.key) }
                    }
                    searchCache[key] = SearchEntry(final, System.currentTimeMillis() + SEARCH_CACHE_TTL_MS)
                    final
                }
            }
        }
        return hits ?: emptyList()
    }

    private suspend fun rankCandidates(query: String, items: List<TmdbItem>): List<TmdbItem> {
        val ranked = SearchRank.rank(query, items)
        if (ranked.isEmpty()) return items.take(12)
        if (SearchRank.score(query, ranked.first()).tier >= 98.0) return ranked
        val aliases = aliasesFor(ranked.take(ALIAS_TOP))
        if (aliases.isEmpty()) return ranked
        return SearchRank.rank(
            query,
            ranked.map { item -> aliases[item.tmdbId]?.let { item.copy(aliases = it) } ?: item },
        ).ifEmpty { ranked }
    }

    private suspend fun aliasesFor(items: List<TmdbItem>): Map<Int, List<String>> {
        val byId = items.mapNotNull { item -> item.tmdbId?.let { it to item } }.toMap()
        if (byId.isEmpty()) return emptyMap()
        return withTimeoutOrNull(ALIAS_TIMEOUT_MS) {
            coroutineScope {
                byId.map { (id, item) ->
                    async {
                        val kind = if (item.type == "movie") "movie" else "tv"
                        id to fetchAliases(kind, id)
                    }
                }.awaitAll().filter { it.second.isNotEmpty() }.toMap()
            }
        }.orEmpty()
    }

    private suspend fun fetchAliases(kind: String, id: Int): List<String> {
        aliasCache[id]?.let {
            if (System.currentTimeMillis() <= it.expiresAt) return it.titles
            aliasCache.remove(id)
        }
        val reply = tmdbGet("alt titles $kind=$id", "/$kind/$id/alternative_titles", "language=en-US")
        val titles = reply.body?.let { parseAlternativeTitles(it) }.orEmpty()
        if (titles.isNotEmpty()) {
            if (aliasCache.size >= ALIAS_CACHE_MAX) {
                aliasCache.entries.minByOrNull { e -> e.value.expiresAt }?.let { e -> aliasCache.remove(e.key) }
            }
            aliasCache[id] = AliasEntry(titles, System.currentTimeMillis() + ALIAS_CACHE_TTL_MS)
        }
        return titles
    }

    internal fun parseAlternativeTitles(json: String): List<String> = try {
        val root = JSONObject(json)
        val arr = root.optJSONArray("titles") ?: root.optJSONArray("results") ?: return emptyList()
        (0 until arr.length())
            .mapNotNull { i -> arr.optJSONObject(i)?.let { str(it, "title") } }
            .distinct()
            .take(ALIAS_MAX_TITLES)
    } catch (e: Exception) { emptyList() }

    private suspend fun searchRemote(query: String, page: Int): Pair<List<TmdbItem>?, Boolean> {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val reply = tmdbGet(
            "search q='$query' p=$page",
            "/search/multi",
            "query=$encoded&language=en-US&include_adult=false&page=$page",
        )
        val json = reply.body ?: return null to reply.unreachable
        return parseTmdbMultiSearch(json) to false
    }

    internal fun shouldTryNextKey(httpCode: Int, tmdbTripStatus: Int?): Boolean =
        tmdbTripStatus != null ||
            httpCode == 401 ||
            httpCode == 403 ||
            httpCode >= 500

    internal const val TMDB_429_RETRY_DELAY_MS = 1500L

    internal fun rateLimitRetryDelayMs(httpCode: Int, attempt: Int): Long? =
        if (httpCode == 429 && attempt == 0) TMDB_429_RETRY_DELAY_MS else null

    private suspend fun tmdbGet(op: String, path: String, query: String, timeout: Long = REQUEST_TIMEOUT_SEC): TmdbReply {
        if (breakerOpen()) {
            android.util.Log.w(LOG_TAG, "TMDB $op SKIPPED (breaker open)")
            return TmdbReply(unreachable = true)
        }
        val personal = Settings.tmdbApiKey()?.trim()?.takeIf { it.isNotEmpty() }
        val keys = buildList {
            personal?.let { add("personal" to it) }
            add("primary" to API_KEY_PRIMARY)
            add("fallback" to API_KEY_FALLBACK)
        }
        if (personal != null) android.util.Log.d(LOG_TAG, "TMDB $op using personal key")
        var lastReason = "no keys configured"
        for ((index, pair) in keys.withIndex()) {
            val (label, key) = pair
            var attempt = 0
            var netAttempt = 0
            while (true) {
                val url = "${API_HOSTS[netAttempt % API_HOSTS.size]}$path?api_key=$key&$query"
                val startedAt = System.currentTimeMillis()
                val responded: Pair<Int, String> = try {
                    val r = app.get(url, timeout = timeout, headers = HttpKit.commonHeaders)
                    r.code to r.text
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    val fastFailure = System.currentTimeMillis() - startedAt <= TRANSPORT_RETRY_MAX_ELAPSED_MS
                    if (fastFailure && netAttempt < TRANSPORT_RETRIES) {
                        netAttempt++
                        val retryMs = TRANSPORT_RETRY_DELAY_MS * netAttempt
                        android.util.Log.w(LOG_TAG, "TMDB $op $label NET-FAIL(${t.javaClass.simpleName}): retry $netAttempt/$TRANSPORT_RETRIES in ${retryMs}ms")
                        delay(retryMs)
                        continue
                    }
                    lastReason = "$label NET-FAIL(${t.javaClass.simpleName}: ${(t.message ?: "").take(120)})"
                    android.util.Log.w(LOG_TAG, "TMDB $op $lastReason (transport failure after $TRANSPORT_RETRIES retries: no key rotation)")
                    recordTransportFailure()
                    return TmdbReply(unreachable = true)
                }
                val (code, body) = responded
                val retryMs = rateLimitRetryDelayMs(code, attempt)
                if (retryMs != null) {
                    attempt++
                    android.util.Log.w(LOG_TAG, "TMDB $op $label HTTP 429: retrying same key in ${retryMs}ms")
                    delay(retryMs)
                    continue
                }
                if (code == 429) {
                    lastReason = "$label HTTP 429 (rate limited)"
                    android.util.Log.w(LOG_TAG, "TMDB $op $lastReason: ${safeSnippet(body)}")
                    recordTransportFailure()
                    return TmdbReply()
                }
                val trip = if (code in 200..299) tmdbKeyTripCode(body) else null
                if (shouldTryNextKey(code, trip)) {
                    lastReason = "$label HTTP $code${trip?.let { " tmdb_status=$it" } ?: ""}: ${safeSnippet(body)}"
                    android.util.Log.w(LOG_TAG, "TMDB $op API-KEY-LIMITED $lastReason${fallingBack(index, keys)}")
                    break
                }
                if (code in 200..299) {
                    recordTransportSuccess()
                    return TmdbReply(body)
                }
                recordTransportSuccess()
                android.util.Log.w(LOG_TAG, "TMDB $op $label HTTP $code (not a key issue: no fallback): ${safeSnippet(body)}")
                return TmdbReply(body)
            }
        }
        recordTransportFailure()
        android.util.Log.e(LOG_TAG, "TMDB $op ABANDONED after ${keys.size} keys: $lastReason")
        return TmdbReply()
    }

    private fun fallingBack(index: Int, keys: List<Pair<String, String>>): String =
        if (index < keys.lastIndex) " → trying ${keys[index + 1].first}" else " → no keys left"

    suspend fun testTmdbKey(raw: String): String {
        val key = raw.trim()
        if (key.isEmpty()) return "Enter a key first"
        if (key.startsWith("eyJ")) return "That's the Read Access Token - paste the API Key (v3)"
        for (host in API_HOSTS) {
            val result = HttpKit.attempt {
                val r = app.get("$host/configuration?api_key=$key", timeout = 8, headers = HttpKit.commonHeaders)
                when (r.code) {
                    in 200..299 -> "Key works - TMDB connected"
                    401 -> "Key rejected (401) - check the API Key (v3)"
                    else -> "TMDB error (${r.code})"
                }
            }
            if (result != null) return result
        }
        return "Verify failed - no network?"
    }

    internal fun tmdbKeyTripCode(body: String): Int? {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        if (root.optBoolean("success", true)) return null
        return when (val sc = root.optInt("status_code", 0)) {
            7, 10, 30 -> sc
            else -> null
        }
    }

    private fun safeSnippet(s: String): String {
        var out = s.filter { !it.isISOControl() }
            .replace(API_KEY_PRIMARY, "***")
            .replace(API_KEY_FALLBACK, "***")
        Settings.tmdbApiKey()?.let { out = out.replace(it, "***") }
        return out.take(200).trim()
    }

    private data class SearchEntry(val items: List<TmdbItem>, val expiresAt: Long)
    private data class AliasEntry(val titles: List<String>, val expiresAt: Long)

    private val searchCache = ConcurrentHashMap<String, SearchEntry>()
    private val aliasCache = ConcurrentHashMap<Int, AliasEntry>()
    private val searchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val searchInFlight = ConcurrentHashMap<String, Deferred<List<TmdbItem>>>()
    private val metaInFlight = ConcurrentHashMap<String, Deferred<TmdbDetail?>>()
    private val findInFlight = ConcurrentHashMap<String, Deferred<Pair<Int, String>?>>()
    private val seasonInFlight = ConcurrentHashMap<String, Deferred<List<TmdbEpisode>?>>()
    private val seasonListInFlight = ConcurrentHashMap<String, Deferred<List<Int>>>()

    private val breakerLock = Any()
    private var breakerFailures = 0
    private var breakerOpenUntil = 0L
    private var breakerLastFailureAt = 0L

    private suspend fun <T> lead(
        key: String,
        inflight: ConcurrentHashMap<String, Deferred<T>>,
        block: suspend () -> T,
    ): T {
        val mine = searchScope.async(start = CoroutineStart.LAZY) { block() }
        val existing = inflight.putIfAbsent(key, mine)
        if (existing != null) {
            mine.cancel()
            return existing.await()
        }
        mine.invokeOnCompletion { inflight.remove(key, mine) }
        mine.start()
        return mine.await()
    }

    private fun breakerOpen(): Boolean = synchronized(breakerLock) {
        System.currentTimeMillis() < breakerOpenUntil
    }

    private fun recordTransportFailure() = synchronized(breakerLock) {
        val now = System.currentTimeMillis()
        if (now - breakerLastFailureAt > BREAKER_WINDOW_MS) breakerFailures = 0
        breakerLastFailureAt = now
        breakerFailures++
        if (breakerFailures >= BREAKER_THRESHOLD) {
            breakerOpenUntil = now + BREAKER_COOLDOWN_MS
            breakerFailures = 0
            android.util.Log.w(LOG_TAG, "TMDB breaker OPEN for ${BREAKER_COOLDOWN_MS / 1000}s")
        }
    }

    private fun recordTransportSuccess() = synchronized(breakerLock) { breakerFailures = 0 }

    private fun recentlyFailed(key: String): Boolean {
        val exp = negativeCache[key] ?: return false
        if (System.currentTimeMillis() > exp) {
            negativeCache.remove(key)
            return false
        }
        return true
    }

    private fun markFailed(key: String) {
        if (negativeCache.size >= NEGATIVE_CACHE_MAX) {
            negativeCache.entries.minByOrNull { it.value }?.let { negativeCache.remove(it.key) }
        }
        negativeCache[key] = System.currentTimeMillis() + NEGATIVE_TTL_MS
    }

    private fun markFailedLookup(key: String, unreachable: Boolean = false) {
        if (!unreachable) markFailed(key)
    }

    suspend fun trending(type: String, page: Int = 1): List<TmdbItem> =
        catalog("trending:$type:$page", type) { tmdbGet("trending $type", "/trending/$type/week", "language=en-US&page=$page") }

    suspend fun popular(type: String, page: Int = 1): List<TmdbItem> =
        catalog("popular:$type:$page", type) { tmdbGet("popular $type", "/$type/popular", "language=en-US&page=$page") }

    suspend fun recommendations(tmdbId: Int, type: String): List<TmdbItem> {
        if (tmdbId <= 0) return emptyList()
        val kind = if (type == "movie") "movie" else "tv"
        return catalog("recs:$kind:$tmdbId", kind) {
            tmdbGet("recs $kind=$tmdbId", "/$kind/$tmdbId/recommendations", "language=en-US&page=1")
        }
    }

    suspend fun similar(tmdbId: Int, type: String): List<TmdbItem> {
        if (tmdbId <= 0) return emptyList()
        val kind = if (type == "movie") "movie" else "tv"
        return catalog("similar:$kind:$tmdbId", kind) {
            tmdbGet("similar $kind=$tmdbId", "/$kind/$tmdbId/similar", "language=en-US&page=1")
        }
    }

    suspend fun discover(
        type: String,
        genreIds: List<Int>,
        page: Int = 1,
        language: String? = null,
        sortBy: String = "popularity.desc",
        minVotes: Int = 0,
        originCountry: String? = null,
        keywordIds: List<Int> = emptyList(),
    ): List<TmdbItem> {
        val kind = if (type == "movie") "movie" else "tv"
        val genres = genreIds.take(3).joinToString("|")
        val keywords = keywordIds.take(3).joinToString("|")
        if (genres.isBlank() && keywords.isBlank() &&
            language.isNullOrBlank() && originCountry.isNullOrBlank()
        ) return emptyList()
        val query = buildString {
            append("language=en-US&page=$page&sort_by=$sortBy&include_adult=false")
            if (genres.isNotBlank()) append("&with_genres=$genres")
            if (keywords.isNotBlank()) append("&with_keywords=$keywords")
            if (!language.isNullOrBlank()) append("&with_original_language=$language")
            if (!originCountry.isNullOrBlank()) append("&with_origin_country=$originCountry")
            if (minVotes > 0) append("&vote_count.gte=$minVotes")
        }
        val key = "discover:$kind:$genres:$keywords:$page:$sortBy:${language.orEmpty()}:" +
            "$minVotes:${originCountry.orEmpty()}"
        return catalog(key, kind) {
            tmdbGet("discover $kind", "/discover/$kind", query)
        }
    }

    suspend fun genreNames(type: String): Map<Int, String> {
        val kind = if (type == "movie") "movie" else "tv"
        genreNameCache[kind]?.let { return it }
        if (recentlyFailed("genres:$kind")) return emptyMap()
        val json = tmdbGet("genres $kind", "/genre/$kind/list", "language=en-US")
        if (json.body == null) {
            markFailedLookup("genres:$kind", json.unreachable)
            return emptyMap()
        }
        val map = parseGenreNames(json.body)
        if (map.isNotEmpty()) genreNameCache[kind] = map
        return map
    }

    internal fun parseGenreNames(json: String): Map<Int, String> = try {
        val root = JSONObject(json)
        val arr = root.optJSONArray("genres") ?: return emptyMap()
        (0 until arr.length()).mapNotNull { i ->
            val g = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = g.optInt("id", -1).takeIf { it > 0 } ?: return@mapNotNull null
            val name = g.optString("name").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            id to name
        }.toMap()
    } catch (e: Exception) {
        emptyMap()
    }

    private suspend fun catalog(key: String, type: String, fetch: suspend () -> TmdbReply): List<TmdbItem> {
        catalogCache[key]?.let { (items, expiresAt) ->
            if (System.currentTimeMillis() <= expiresAt) return items
            catalogCache.remove(key)
        }
        if (recentlyFailed("cat:$key")) return emptyList()
        val reply = fetch()
        val json = reply.body
        if (json == null) {
            markFailedLookup("cat:$key", reply.unreachable)
            return emptyList()
        }
        val items = parseResults(json, type)
        if (items.isNotEmpty()) {
            if (catalogCache.size >= CATALOG_CACHE_MAX) {
                catalogCache.entries.minByOrNull { it.value.second }?.let { catalogCache.remove(it.key) }
            }
            catalogCache[key] = items to (System.currentTimeMillis() + CATALOG_TTL_MS)
        }
        return items
    }

    suspend fun fetchTvSeasons(tmdbId: Int): List<Int> {
        if (tmdbId <= 0) return emptyList()
        val cacheKey = "seasons:$tmdbId"
        seasonListCache[cacheKey]?.let { return it }
        if (recentlyFailed(cacheKey)) return emptyList()
        return lead(cacheKey, seasonListInFlight) {
            val reply = tmdbGet("seasons tv=$tmdbId", "/tv/$tmdbId", "language=en-US")
            val json = reply.body
            if (json == null) {
                markFailedLookup(cacheKey, reply.unreachable)
                emptyList()
            } else {
                val seasons = parseSeasons(json)
                if (seasons.isNotEmpty()) {
                    if (seasonListCache.size >= SEASON_LIST_CACHE_MAX) {
                        seasonListCache.keys.firstOrNull()?.let { seasonListCache.remove(it) }
                    }
                    seasonListCache[cacheKey] = seasons
                }
                seasons
            }
        }
    }

    internal fun parseSeasons(json: String): List<Int> = try {
        val root = JSONObject(json)
        root.optJSONArray("seasons")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                val s = arr.optJSONObject(i) ?: return@mapNotNull null
                s.optInt("season_number", -1).takeIf { it > 0 }
            }
        } ?: emptyList()
    } catch (e: Exception) { emptyList() }

    suspend fun fetchMeta(tmdbId: Int, type: String): TmdbDetail? {
        if (tmdbId <= 0) return null
        val kind = if (type == "movie") "movie" else "tv"
        val cacheKey = "$tmdbId|$kind"
        detailCache[cacheKey]?.let { return it }
        if (recentlyFailed(cacheKey)) return null
        return lead(cacheKey, metaInFlight) {
            val reply = tmdbGet("meta $kind=$tmdbId", "/$kind/$tmdbId", "language=en-US&append_to_response=external_ids,credits,images,videos")
            val json = reply.body
            val detail = json?.let { parseTmdbDetail(it, kind) }
            if (detail != null) {
                if (detailCache.size >= DETAIL_CACHE_MAX) {
                    detailCache.keys.firstOrNull()?.let { detailCache.remove(it) }
                }
                detailCache[cacheKey] = detail
            } else {
                markFailedLookup(cacheKey, reply.unreachable)
            }
            detail
        }
    }

    suspend fun findByImdb(imdbId: String): Pair<Int, String>? {
        if (!imdbId.startsWith("tt")) return null
        imdbFindCache[imdbId]?.let { return it }
        if (recentlyFailed("find:$imdbId")) return null
        return lead(imdbId, findInFlight) {
            val reply = tmdbGet("find imdb=$imdbId", "/find/$imdbId", "external_source=imdb_id&language=en-US")
            val json = reply.body
            val result = json?.let { parseFindResult(it) }
            if (result != null) {
                if (imdbFindCache.size >= FIND_CACHE_MAX) {
                    imdbFindCache.keys.firstOrNull()?.let { imdbFindCache.remove(it) }
                }
                imdbFindCache[imdbId] = result
            } else {
                markFailedLookup("find:$imdbId", reply.unreachable)
            }
            result
        }
    }

    internal fun parseFindResult(json: String): Pair<Int, String>? = try {
        val root = JSONObject(json)
        val movie = root.optJSONArray("movie_results")?.optJSONObject(0)
        val tv = root.optJSONArray("tv_results")?.optJSONObject(0)
        when {
            movie != null -> movie.optInt("id", -1).takeIf { it > 0 }?.let { it to "movie" }
            tv != null -> tv.optInt("id", -1).takeIf { it > 0 }?.let { it to "series" }
            else -> null
        }
    } catch (e: Exception) { null }

    suspend fun fetchSeasons(tmdbId: Int, seasons: List<Int>): List<TmdbEpisode> {
        if (tmdbId <= 0 || seasons.isEmpty()) return emptyList()
        val gate = Semaphore(SEASON_CONCURRENCY)
        return coroutineScope {
            seasons.distinct().map { season ->
                async {
                    gate.acquire()
                    try {
                        fetchSeason(tmdbId, season).orEmpty()
                    } finally {
                        gate.release()
                    }
                }
            }.awaitAll().flatten().sortedWith(compareBy({ it.seasonNumber }, { it.episodeNumber }))
        }
    }

    internal fun List<TmdbItem>.dedupedByTitle(): List<TmdbItem> {
        val best = LinkedHashMap<String, TmdbItem>()
        for (item in this) {
            val key = SearchRank.normalizeTitle(item.name) + "|" + (item.year ?: "")
            val current = best[key]
            if (current == null || (item.rating ?: 0.0) > (current.rating ?: 0.0)) {
                best[key] = item
            }
        }
        return best.values.toList()
    }

    internal fun parseTmdbMultiSearch(json: String): List<TmdbItem> {
        return try {
            val root = JSONObject(json)
            val results = root.optJSONArray("results") ?: return emptyList()
            (0 until results.length()).mapNotNull { i ->
                val r = results.optJSONObject(i) ?: return@mapNotNull null
                val mediaType = str(r, "media_type") ?: return@mapNotNull null
                if (mediaType != "movie" && mediaType != "tv") return@mapNotNull null
                val type = if (mediaType == "movie") "movie" else "series"
                val name = str(r, "title") ?: str(r, "name") ?: return@mapNotNull null
                TmdbItem(
                    tmdbId = r.optInt("id", -1).takeIf { it > 0 },
                    imdbId = null,
                    type = type,
                    name = name,
                    year = (str(r, "release_date") ?: str(r, "first_air_date"))?.take(4),
                    poster = str(r, "poster_path")?.let { "$IMG_BASE$it" },
                    rating = r.optDouble("vote_average", -1.0).takeIf { it > 0 },
                    genreIds = genreIdsOf(r),
                    popularity = r.optDouble("popularity", 0.0),
                    voteCount = r.optInt("vote_count", 0).coerceAtLeast(0),
                    originalLanguage = str(r, "original_language"),
                    overview = str(r, "overview"),
                    originalName = str(r, "original_title") ?: str(r, "original_name"),
                    originCountry = originCountriesOf(r),
                )
            }.dedupedByTitle()
        } catch (e: Exception) {
            emptyList()
        }
    }

    internal fun parseTmdbDetail(raw: String?, type: String): TmdbDetail? {
        if (raw.isNullOrBlank()) return null
        return try {
            val m = JSONObject(raw)
            val name = str(m, "title") ?: str(m, "name") ?: return null
            val cast = m.optJSONObject("credits")?.optJSONArray("cast")?.let { arr ->
                (0 until minOf(arr.length(), 20)).mapNotNull { i ->
                    val c = arr.optJSONObject(i) ?: return@mapNotNull null
                    val cname = str(c, "name") ?: return@mapNotNull null
                    ActorData(
                        Actor(cname, str(c, "profile_path")?.let { "$IMG_BASE$it" } ?: ""),
                        roleString = str(c, "character"),
                    )
                }
            }
            TmdbDetail(
                tmdbId = m.optInt("id", -1).takeIf { it > 0 },
                imdbId = m.optJSONObject("external_ids")?.let { str(it, "imdb_id") },
                name = name,
                originalLanguage = m.optString("original_language").takeIf { it.isNotBlank() && it != "null" },
                poster = str(m, "poster_path")?.let { "$IMG_BASE$it" },
                backdrop = str(m, "backdrop_path")?.let { "$IMG_BACKDROP$it" },
                logo = bestLogo(m),
                trailer = bestTrailer(m),
                year = (str(m, "release_date") ?: str(m, "first_air_date"))?.take(4),
                rating = m.optDouble("vote_average", -1.0).takeIf { it > 0 },
                overview = str(m, "overview"),
                genres = m.optJSONArray("genres")?.let { arr ->
                    (0 until arr.length()).mapNotNull { i -> str(arr.optJSONObject(i), "name") }
                },
                genreIds = m.optJSONArray("genres")?.let { arr ->
                    (0 until arr.length()).mapNotNull { i ->
                        arr.optJSONObject(i)?.optInt("id", -1)?.takeIf { it > 0 }
                    }
                }.orEmpty(),
                cast = cast,
                runtime = m.optInt("runtime", -1).takeIf { it > 0 }
                    ?: m.optJSONArray("episode_run_time")?.optInt(0, -1)?.takeIf { it > 0 },
                totalSeasons = m.optInt("number_of_seasons", -1).takeIf { it > 0 },
            )
        } catch (e: Exception) {
            null
        }
    }

    private fun bestLogo(root: JSONObject): String? {
        val logos = root.optJSONObject("images")?.optJSONArray("logos") ?: return null
        val items = (0 until logos.length()).mapNotNull { i -> logos.optJSONObject(i) ?: return@mapNotNull null }
        val chosen = items.firstOrNull { it.optString("iso_639_1") == "en" }
            ?: items.firstOrNull { it.optString("iso_639_1").isBlank() }
            ?: items.firstOrNull()
        return chosen?.optString("file_path")?.takeIf { it.isNotBlank() }?.let { "$IMG_BASE$it" }
    }

    private fun bestTrailer(root: JSONObject): String? {
        val results = root.optJSONObject("videos")?.optJSONArray("results") ?: return null
        val videos = (0 until results.length()).mapNotNull { i -> results.optJSONObject(i) ?: return@mapNotNull null }
        val chosen = videos.firstOrNull {
            it.optString("site") == "YouTube" && it.optString("type") == "Trailer" && it.optBoolean("official")
        } ?: videos.firstOrNull { it.optString("site") == "YouTube" && it.optString("type") == "Trailer" }
            ?: videos.firstOrNull { it.optString("site") == "YouTube" }
        val key = chosen?.optString("key")?.takeIf { it.isNotBlank() } ?: return null
        return "https://www.youtube.com/watch?v=$key"
    }

    private suspend fun fetchSeason(tmdbId: Int, season: Int): List<TmdbEpisode>? {
        val cacheKey = "$tmdbId|$season"
        seasonCache[cacheKey]?.let { return it }
        if (recentlyFailed(cacheKey)) return null
        return lead(cacheKey, seasonInFlight) {
            val reply = tmdbGet("season tv=$tmdbId s=$season", "/tv/$tmdbId/season/$season", "language=en-US")
            val json = reply.body
            if (json == null) {
                markFailedLookup(cacheKey, reply.unreachable)
                null
            } else {
                val episodes = parseSeasonEpisodes(json, season)
                if (episodes != null) {
                    if (episodes.isNotEmpty()) {
                        if (seasonCache.size >= SEASON_CACHE_MAX) {
                            seasonCache.keys.firstOrNull()?.let { seasonCache.remove(it) }
                        }
                        seasonCache[cacheKey] = episodes
                    }
                }
                episodes
            }
        }
    }

    internal fun parseSeasonEpisodes(json: String, season: Int): List<TmdbEpisode>? = try {
        val root = JSONObject(json)
        root.optJSONArray("episodes")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                val e = arr.optJSONObject(i) ?: return@mapNotNull null
                val epNum = e.optInt("episode_number", -1).takeIf { it > 0 } ?: return@mapNotNull null
                TmdbEpisode(
                    seasonNumber = season,
                    episodeNumber = epNum,
                    name = str(e, "name"),
                    overview = str(e, "overview"),
                    released = str(e, "air_date"),
                    thumbnail = str(e, "still_path")?.let { "$IMG_BASE$it" },
                    rating = e.optDouble("vote_average", -1.0).takeIf { it > 0 },
                    runtime = e.optInt("runtime", -1).takeIf { it > 0 },
                )
            }
        }
    } catch (e: Exception) { null }

    private fun str(obj: JSONObject, key: String): String? {
        val v = obj.optString(key)
        return if (v.isBlank()) null else v
    }

    private fun genreIdsOf(obj: JSONObject): List<Int> =
        obj.optJSONArray("genre_ids")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                (arr.opt(i) as? Number)?.toInt()?.takeIf { it > 0 }
            }
        } ?: emptyList()

    private fun originCountriesOf(obj: JSONObject): List<String> =
        obj.optJSONArray("origin_country")?.let { arr ->
            (0 until arr.length()).mapNotNull { i -> arr.optString(i).takeIf { it.isNotBlank() } }
        } ?: emptyList()

    private fun parseResults(json: String, type: String): List<TmdbItem> {
        return try {
            val root = JSONObject(json)
            val results = root.optJSONArray("results") ?: return emptyList()
            (0 until results.length()).mapNotNull { i ->
                val r = results.optJSONObject(i) ?: return@mapNotNull null
                val name = str(r, "title") ?: str(r, "name") ?: return@mapNotNull null
                val mediaType = if (type == "movie") "movie" else "series"
                TmdbItem(
                    tmdbId = r.optInt("id", -1).takeIf { it > 0 },
                    imdbId = null,
                    type = mediaType,
                    name = name,
                    year = (str(r, "release_date") ?: str(r, "first_air_date"))?.take(4),
                    poster = str(r, "poster_path")?.let { "$IMG_BASE$it" },
                    rating = r.optDouble("vote_average", -1.0).takeIf { it > 0 },
                    genreIds = genreIdsOf(r),
                    popularity = r.optDouble("popularity", 0.0),
                    voteCount = r.optInt("vote_count", 0).coerceAtLeast(0),
                    originalLanguage = str(r, "original_language"),
                    overview = str(r, "overview"),
                    originalName = str(r, "original_title") ?: str(r, "original_name"),
                    originCountry = originCountriesOf(r),
                )
            }
        } catch (e: Exception) { emptyList() }
    }
}
