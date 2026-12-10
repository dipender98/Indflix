package com.mkvbase


import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.app
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

internal fun str(obj: JSONObject, key: String): String? {
    val v: String = obj.optString(key)
    return if (v.isBlank()) null else v
}

object MetadataService {

    private const val TMDB_API_KEY = "e6333b32409e02a4a6eba6fb7ff866bb"
    private const val TMDB_API = "https://api.themoviedb.org/3"
    private const val IMG_BASE = "https://image.tmdb.org/t/p/w500"
    private const val IMG_BACKDROP = "https://image.tmdb.org/t/p/w1280"

    private val detailCache = ConcurrentHashMap<String, TmdbDetail>()
    private val imdbFindCache = ConcurrentHashMap<String, Pair<Int, String>>()

    data class TmdbItem(
        val tmdbId: Int?,
        val imdbId: String?,
        val type: String,
        val name: String,
        val year: String?,
        val poster: String?,
        val rating: Double?,
        val votes: Int = 0,
        val popularity: Double = 0.0,
    )

    data class TmdbDetail(
        val tmdbId: Int? = null,
        val imdbId: String? = null,
        val name: String? = null,
        val poster: String? = null,
        val backdrop: String? = null,
        val year: String? = null,
        val rating: Double? = null,
        val overview: String? = null,
        val genres: List<String>? = null,
        val cast: List<ActorData>? = null,
        val originalLanguage: String? = null,
    )

    suspend fun search(query: String, limit: Int = 8): List<TmdbItem> {
        if (query.isBlank()) return emptyList()
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val json = runCatching {
            app.get(
                "$TMDB_API/search/multi?api_key=$TMDB_API_KEY&query=$encoded&language=en-US&include_adult=false&page=1",
                timeout = 6,
            ).text
        }.getOrNull() ?: return emptyList()
        return parseMultiSearch(json).take(limit)
    }

    suspend fun fetchMeta(tmdbId: Int, type: String): TmdbDetail? {
        if (tmdbId <= 0) return null
        val cacheKey = "$tmdbId|$type"
        detailCache[cacheKey]?.let { return it }
        val path = if (type == "movie") "movie" else "tv"
        val url = "$TMDB_API/$path/$tmdbId?api_key=$TMDB_API_KEY&language=en-US&append_to_response=external_ids,credits"
        val detail = runCatching { parseDetail(app.get(url, timeout = 6).text) }.getOrNull()
        if (detail != null) detailCache[cacheKey] = detail
        return detail
    }

    suspend fun findByImdb(imdbId: String): Pair<Int, String>? {
        if (!imdbId.startsWith("tt")) return null
        imdbFindCache[imdbId]?.let { return it }
        val url = "$TMDB_API/find/$imdbId?api_key=$TMDB_API_KEY&external_source=imdb_id&language=en-US"
        val result = runCatching {
            val root = JSONObject(app.get(url, timeout = 5).text)
            val movie = root.optJSONArray("movie_results")?.optJSONObject(0)
            val tv = root.optJSONArray("tv_results")?.optJSONObject(0)
            when {
                movie != null -> movie.optInt("id", -1).takeIf { it > 0 }?.let { it to "movie" }
                tv != null -> tv.optInt("id", -1).takeIf { it > 0 }?.let { it to "series" }
                else -> null
            }
        }.getOrNull()
        if (result != null) imdbFindCache[imdbId] = result
        return result
    }

    data class TmdbEpisode(
        val name: String? = null,
        val overview: String? = null,
        val thumbnail: String? = null,
        val runTime: Int? = null,
        val aired: String? = null,
    )

    private val episodeCache = ConcurrentHashMap<String, Map<Int, TmdbEpisode>>()

    suspend fun episodesForSeason(imdbId: String?, tmdbIdHint: Int?, season: Int): Map<Int, TmdbEpisode> {
        if (season <= 0) return emptyMap()
        val tvId = tmdbIdHint
            ?: imdbId?.takeIf { it.startsWith("tt") }?.let { findByImdb(it)?.first }
        if (tvId == null || tvId <= 0) return emptyMap()
        val ck = "$tvId|$season"
        episodeCache[ck]?.let { return it }
        val url = "$TMDB_API/tv/$tvId/season/$season?api_key=$TMDB_API_KEY&language=en-US"
        var map: Map<Int, TmdbEpisode> = emptyMap()
        for (attempt in 1..2) {
            val root = runCatching { JSONObject(app.get(url, timeout = 8).text) }.getOrNull() ?: continue
            map = root.optJSONArray("episodes")?.let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    val e = arr.optJSONObject(i) ?: return@mapNotNull null
                    val ep = e.optInt("episode_number", -1)
                    if (ep <= 0) return@mapNotNull null
                    ep to TmdbEpisode(
                        name = str(e, "name"),
                        overview = str(e, "overview"),
                        thumbnail = str(e, "still_path")?.let { "$IMG_BASE$it" },
                        runTime = e.optInt("runtime", -1).takeIf { it > 0 },
                        aired = str(e, "air_date"),
                    )
                }
            }.orEmpty().toMap()
            if (map.isNotEmpty()) break
        }
        if (map.isNotEmpty() && episodeCache.size < 64) episodeCache[ck] = map
        return map
    }

    suspend fun enrich(title: String, year: String?, imdbId: String?): TmdbDetail? {
        imdbId?.takeIf { it.startsWith("tt") }?.let { id ->
            findByImdb(id)?.let { (tmdbId, type) ->
                fetchMeta(tmdbId, type)?.let { return it }
            }
        }
        val hit = search(title).firstOrNull { year == null || it.year == null || it.year == year }
            ?: search(title).firstOrNull()
        val tmdbId = hit?.tmdbId ?: return null
        return fetchMeta(tmdbId, hit.type)
    }

    fun parseMultiSearch(raw: String?): List<TmdbItem> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val root = JSONObject(raw)
            val results = root.optJSONArray("results") ?: return emptyList()
            (0 until results.length()).mapNotNull { i ->
                val m = results.optJSONObject(i) ?: return@mapNotNull null
                val mediaType = m.optString("media_type")
                if (mediaType != "movie" && mediaType != "tv") return@mapNotNull null
                val id = m.optInt("id", -1)
                if (id <= 0) return@mapNotNull null
                val name = str(m, "title") ?: str(m, "name") ?: return@mapNotNull null
                TmdbItem(
                    tmdbId = id,
                    imdbId = null,
                    type = if (mediaType == "movie") "movie" else "series",
                    name = name,
                    year = (str(m, "release_date") ?: str(m, "first_air_date"))?.take(4),
                    poster = str(m, "poster_path")?.let { "$IMG_BASE$it" },
                    rating = m.optDouble("vote_average", -1.0).takeIf { it > 0 },
                    votes = m.optInt("vote_count", 0),
                    popularity = m.optDouble("popularity", 0.0),
                )
            }.dedupedByTitle()
        } catch (e: Exception) {
            emptyList()
        }
    }

    internal fun List<TmdbItem>.dedupedByTitle(): List<TmdbItem> {
        val best = LinkedHashMap<String, TmdbItem>()
        for (item in this) {
            val key = item.name.trim().lowercase() + "|" + (item.year ?: "")
            val current = best[key]
            if (current == null || (item.rating ?: 0.0) > (current.rating ?: 0.0)) {
                best[key] = item
            }
        }
        return best.values.toList()
    }

    fun parseDetail(raw: String?): TmdbDetail? {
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
                poster = str(m, "poster_path")?.let { "$IMG_BASE$it" },
                backdrop = str(m, "backdrop_path")?.let { "$IMG_BACKDROP$it" },
                year = (str(m, "release_date") ?: str(m, "first_air_date"))?.take(4),
                rating = m.optDouble("vote_average", -1.0).takeIf { it > 0 },
                overview = str(m, "overview"),
                genres = m.optJSONArray("genres")?.let { arr ->
                    (0 until arr.length()).mapNotNull { i -> str(arr.optJSONObject(i), "name") }
                },
                cast = cast,
                originalLanguage = str(m, "original_language"),
            )
        } catch (e: Exception) {
            null
        }
    }
}
