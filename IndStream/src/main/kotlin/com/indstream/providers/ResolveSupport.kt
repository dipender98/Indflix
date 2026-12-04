package com.indstream.providers

import android.util.Log
import com.indstream.shared.CleanMissException
import com.indstream.shared.RawStream
import com.indstream.catalog.ServerFarm
import com.indstream.catalog.ServerIdType
import com.indstream.catalog.ServerSpec
import com.indstream.catalog.TmdbService
import com.indstream.util.Reporting

import com.indstream.providers.default.DefaultResolver

internal object ResolveSupport {

    private const val ANIMATION_GENRE_ID = 16

    internal suspend fun resolveOne(
        spec: ServerSpec,
        tmdbId: Int,
        imdbId: String?,
        type: String,
        season: Int,
        episode: Int,
        keyType: ServerIdType = spec.idType,
    ): List<RawStream> {
        val start = System.currentTimeMillis()
        val id = if (keyType == ServerIdType.IMDB)
            (imdbId ?: throw CleanMissException("${spec.id}: IMDB id unavailable (TMDB lookup miss) - host stays in farm"))
        else tmdbId.toString()

        val embedUrl = if (type == "movie") ServerFarm.buildMovieUrl(spec, id)
        else ServerFarm.buildTvUrl(spec, id, season, episode)
        val referer = spec.referer ?: embedUrl.substringBefore("?")

        if (spec.animeOnly && !isAnimationTitle(tmdbId, type)) {
            Reporting.failServer(spec, "not an animation title (soft miss, no breaker trip)", isCleanMiss = true)
            return emptyList()
        }

        val resolver = ResolverRegistry[spec.id]
        if (resolver != null) {
            if (resolver.needsEpisodeGuard && type != "movie" && (season <= 0 || episode <= 0)) {
                Log.w("IndStream", "${spec.id}: tv request without season/episode (s=$season e=$episode), skipping")
                return emptyList()
            }
            val result = resolver.resolve(
                ResolveContext(spec, tmdbId, imdbId, type, season, episode, keyType, id, embedUrl, referer),
            )
            if (result.isNotEmpty()) { Reporting.okServer(spec, start, resolver.stageLabel, result.size); return result }
            Reporting.failServer(spec, resolver.missMessage, isCleanMiss = resolver.missIsClean)
            return emptyList()
        }

        return DefaultResolver.resolveDefaultFallback(spec, embedUrl, referer, start)
    }

    private suspend fun isAnimationTitle(tmdbId: Int, type: String): Boolean {
        val meta = try {
            TmdbService.fetchMeta(tmdbId, type)
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            null
        }
        val genres = meta?.genreIds
        return genres?.contains(ANIMATION_GENRE_ID) == true
    }
}
