package com.indstream

import com.lagradost.cloudstream3.*

import android.content.Context
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.LoadResponse.Companion.addScore
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.utils.*
import com.indstream.foryou.ForYouEngine
import com.indstream.foryou.SimklHistory
import java.util.Collections
import java.util.HashSet
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.selects.select

import com.indstream.providers.moviebox.MovieBoxResolver
import com.indstream.util.FastStartCache

import com.indstream.catalog.Catalogue
import com.indstream.catalog.ImdbService
import com.indstream.catalog.SearchRank
import com.indstream.catalog.ServerFarm
import com.indstream.catalog.ServerIdType
import com.indstream.catalog.TmdbService
import com.indstream.catalog.TmdbUrlParser
import com.indstream.shared.RawStream
import com.indstream.shared.StreamEngine
import com.indstream.util.Btttr
import com.indstream.util.HttpKit
import com.indstream.util.LocalStreamBridge
import com.indstream.util.M3uPlaylists
import com.indstream.util.ManifestKit
import com.indstream.util.ManifestLanguageProxy
import com.indstream.util.SubtitlesProvider
import com.indstream.util.WyzieSubs

@CloudstreamPlugin
class IndStream : Plugin() {
    override fun load(context: Context) {
        Settings.init(context)
        registerMainAPI(IndStreamProvider())
        openSettings = { ctx -> Settings.openSettings(ctx) }
        LocalStreamBridge.prewarm()
        ManifestLanguageProxy.prewarm()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            HttpKit.attempt { MovieBoxResolver.prewarmMovieBoxToken() }
        }
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching { SimklHistory.refresh() }
        }
    }
}

internal fun mergeEpisodes(
    tmdb: List<TmdbService.TmdbEpisode>,
    cinemeta: List<TmdbService.TmdbEpisode>,
): List<TmdbService.TmdbEpisode> {
    if (tmdb.isEmpty()) return sortEpisodes(cinemeta)
    if (cinemeta.isEmpty()) return sortEpisodes(tmdb)
    val cineByKey = cinemeta.associateBy { it.seasonNumber to it.episodeNumber }
    val merged = tmdb.map { t ->
        val c = cineByKey[t.seasonNumber to t.episodeNumber] ?: return@map t
        t.copy(
            name = t.name?.takeIf { it.isNotBlank() } ?: c.name,
            overview = t.overview?.takeIf { it.isNotBlank() } ?: c.overview,
            released = t.released?.takeIf { it.isNotBlank() } ?: c.released,
            thumbnail = t.thumbnail?.takeIf { it.isNotBlank() } ?: c.thumbnail,
            rating = t.rating ?: c.rating,
            runtime = t.runtime ?: c.runtime,
        )
    }
    val seen = HashSet<Pair<Int, Int>>(tmdb.size)
    for (t in tmdb) seen.add(t.seasonNumber to t.episodeNumber)
    return sortEpisodes(merged + cinemeta.filter { (it.seasonNumber to it.episodeNumber) !in seen })
}

private fun sortEpisodes(
    episodes: List<TmdbService.TmdbEpisode>,
): List<TmdbService.TmdbEpisode> =
    episodes.sortedWith(compareBy({ it.seasonNumber }, { it.episodeNumber }))

class IndStreamProvider : MainAPI() {

    private val fastStartScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val prewarmed = java.util.Collections.synchronizedSet(HashSet<String>())

    private val tmdbSearchGraceMs = 2_500L
    private val tailPollMs = 120L
    private val subtitleWaitMs = 3_000L

    private val warmFarms = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Job>()

    override var mainUrl = "https://www.themoviedb.org"
    override var name = "IndStream"
    override var lang = "hi"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Live)

    override val mainPage: List<MainPageData>
        get() {
            val catalogue = Catalogue.homeRows().map { (key, title) ->
                MainPageData(name = title, data = key, horizontalImages = false)
            }
            val playlists = M3uPlaylists.rows().map { (key, title) ->
                MainPageData(name = title, data = key, horizontalImages = true)
            }
            return catalogue + playlists
        }

    override suspend fun search(query: String): List<SearchResponse>? = coroutineScope {
        if (query.isBlank()) return@coroutineScope null
        val playlistHits = async { HttpKit.attempt { M3uPlaylists.search(query) }.orEmpty() }
        val vod = searchVod(query)
        val live = playlistHits.await().mapNotNull { it.toPlaylistCard() }
        if (live.isEmpty()) return@coroutineScope vod
        return@coroutineScope vod.orEmpty() + live
    }

    private suspend fun searchVod(query: String): List<SearchResponse>? = coroutineScope {
        if (query.isBlank()) return@coroutineScope null
        val imdbDef = async { imdbSearchFuzzy(query) }
        val tmdbDef = async { withTimeoutOrNull(12000L) { TmdbService.search(query) }.orEmpty() }
        var imdbHits: List<ImdbService.ImdbHit>? = null
        var tmdbHits: List<TmdbService.TmdbItem>? = null
        select<Unit> {
            imdbDef.onAwait { h ->
                if (h.isNotEmpty()) imdbHits = h else tmdbHits = tmdbDef.await()
            }
            tmdbDef.onAwait { t ->
                if (t.isNotEmpty()) tmdbHits = t else imdbHits = imdbDef.await()
            }
        }
        if (tmdbHits.isNullOrEmpty() && !imdbHits.isNullOrEmpty()) {
            val late = withTimeoutOrNull(tmdbSearchGraceMs) { tmdbDef.await() }.orEmpty()
            if (late.isNotEmpty()) tmdbHits = late
        }
        imdbDef.cancel()
        tmdbDef.cancel()
        tmdbHits?.let { hits ->
            return@coroutineScope hits.mapNotNull { it.toSearchResponse() }.take(12).takeIf { it.isNotEmpty() }
        }
        val hits = imdbHits.orEmpty()
        if (hits.isEmpty()) return@coroutineScope null
        val ratings = ImdbService.fetchRatings(hits.take(12).map { it.imdbId to it.type })
        return@coroutineScope hits.sortedWith(
            compareByDescending<ImdbService.ImdbHit> { SearchRank.combined(query, it.title, it.rank, null) }
                .thenByDescending { it.year ?: 0 },
        ).take(12).mapNotNull { h ->
            newCard(h.title, TmdbUrlParser.imdbUrl(h.imdbId, h.type, null), h.type, h.year, h.poster, ratings[h.imdbId])
        }.takeIf { it.isNotEmpty() }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse>? = searchVod(query)

    private suspend fun imdbSearchFuzzy(query: String): List<ImdbService.ImdbHit> = coroutineScope {
        val queries = SearchRank.recallQueries(query, max = 2)
        if (queries.size <= 1) return@coroutineScope ImdbService.suggest(query)
        queries.map { q -> async { ImdbService.suggest(q) } }
            .awaitAll().flatten().distinctBy { it.imdbId }
    }

    private fun newCard(
        name: String,
        url: String,
        type: String,
        year: Int?,
        poster: String?,
        rating: Double?,
    ): SearchResponse? {
        if (name.isBlank()) return null
        val tvType = if (type == "movie") TvType.Movie else TvType.TvSeries
        return if (tvType == TvType.Movie) {
            newMovieSearchResponse(name, url, tvType) {
                this.posterUrl = poster
                this.year = year
                rating?.let { this.score = Score.from10(it) }
            }
        } else {
            newTvSeriesSearchResponse(name, url, tvType) {
                this.posterUrl = poster
                this.year = year
                rating?.let { this.score = Score.from10(it) }
            }
        }
    }

    private fun TmdbService.TmdbItem.toSearchResponse(): SearchResponse? {
        if (name.isBlank()) return null
        val type = TmdbUrlParser.normType(this.type)
        val url = if (tmdbId != null) {
            TmdbUrlParser.tmdbUrl(tmdbId, type, imdbId)
        } else {
            imdbId?.let { TmdbUrlParser.imdbUrl(it, type, null) } ?: return null
        }
        return newCard(name, url, type, year?.toIntOrNull(), poster, rating)
    }

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse? {
        if (request.data.startsWith("m3u|")) {
            val entries = withTimeoutOrNull(20_000L) { M3uPlaylists.fetch(request.data, page) }.orEmpty()
            val cards = entries.mapNotNull { it.toPlaylistCard() }
            if (cards.isEmpty()) return null
            return newHomePageResponse(request, cards)
        }
        val row = Catalogue.parseRow(request.data)
        val parts = request.data.split("|")
        val kind = parts[0].trim()
        val items = withTimeoutOrNull(if (kind == "foryou") 35_000L else 12_000L) {
            if (row != null) {
                Catalogue.fetch(row.first, row.second, page)
            } else if (kind == "foryou") {
                val tmdbType = if (parts.getOrNull(1)?.trim() == "tv") "tv" else "movie"
                ForYouEngine.row(tmdbType, page)
            } else {
                emptyList()
            }
        }.orEmpty()
        if (items.isEmpty()) return null
        val responses = items.mapNotNull { it.toSearchResponse() }
        if (responses.isEmpty()) return null
        return newHomePageResponse(
            request,
            if (Settings.shuffleRows()) responses.shuffled() else responses,
        )
    }

    override suspend fun load(url: String): LoadResponse? {
        M3uPlaylists.decode(url)?.let { return playlistResponse(it) }
        return loadVod(url)
    }

    private suspend fun playlistResponse(entry: M3uPlaylists.Entry): LoadResponse {
        M3uPlaylists.remember(entry)
        android.util.Log.i("IndStream", "M3U load '${entry.name}' -> ${entry.url}")
        val quality = if (entry.height > 0) ManifestKit.qualityLabel(entry.height) else ""
        val plot = listOfNotNull(
            entry.groups.joinToString(", ").takeIf { it.isNotBlank() },
            quality.takeIf { it.isNotBlank() }?.let { "Quality: $it" },
        ).joinToString("\n")
        return newLiveStreamLoadResponse(entry.name, M3uPlaylists.encode(entry), entry.url) {
            this.posterUrl = entry.logo
            this.plot = plot.ifBlank { null }
            this.tags = entry.groups
        }
    }

    private fun M3uPlaylists.Entry.toPlaylistCard(): SearchResponse? {
        if (name.isBlank() || url.isBlank()) return null
        return newLiveSearchResponse(name, M3uPlaylists.encode(this), TvType.Live, false) {
            this.posterUrl = logo
            this.quality = playlistQuality(height)
        }
    }

    private fun playlistQuality(height: Int): SearchQuality? = when {
        height >= 2160 -> SearchQuality.FourK
        height >= 1080 -> SearchQuality.HQ
        height >= Config.MIN_HEIGHT -> SearchQuality.HD
        height > 0 -> SearchQuality.SD
        else -> null
    }

    private suspend fun emitPlaylistLink(entry: M3uPlaylists.Entry, callback: (ExtractorLink) -> Unit) {
        val type = when {
            entry.url.contains(".mpd", ignoreCase = true) -> ExtractorLinkType.DASH
            entry.url.contains(".m3u8", ignoreCase = true) -> ExtractorLinkType.M3U8
            else -> ExtractorLinkType.VIDEO
        }
        callback(newExtractorLink(entry.name, entry.name, entry.url, type) {
            entry.height.takeIf { it > 0 }?.let { quality = it }
        })
    }

    private fun isDirectMediaUrl(url: String?): Boolean {
        val text = url?.trim().orEmpty()
        return text.startsWith("http://", ignoreCase = true) ||
            text.startsWith("https://", ignoreCase = true)
    }

    private fun directMediaEntry(url: String): M3uPlaylists.Entry = M3uPlaylists.Entry(
        name = M3uPlaylists.sourceLabel(url),
        url = url,
        logo = null,
        groups = emptyList(),
        height = M3uPlaylists.heightOf(null, url),
    )

    private suspend fun loadVod(url: String): LoadResponse? = coroutineScope {
        val ref = TmdbUrlParser.parseTitleUrl(url) ?: return@coroutineScope null
        val urlImdb = ref.imdbId

        val quickTmdb = if (ref.tmdbId == null && urlImdb != null && ref.type == null) {
            withTimeoutOrNull(1500L) { TmdbService.findByImdb(urlImdb) }
        } else null
        val tmdbId: Int? = ref.tmdbId ?: quickTmdb?.first
        val initialType: String? = ref.type ?: quickTmdb?.second?.let { TmdbUrlParser.normType(it) }
        val typeRef = java.util.concurrent.atomic.AtomicReference<String?>(initialType)

        val resolvedTmdbId = java.util.concurrent.atomic.AtomicReference<Int?>(tmdbId)
        val tmdbMetaJob = async {
            val found = if (tmdbId == null && urlImdb != null) {
                HttpKit.attempt { withTimeoutOrNull(6000L) { TmdbService.findByImdb(urlImdb) } }
            } else null
            found?.let {
                resolvedTmdbId.set(it.first)
                typeRef.compareAndSet(null, TmdbUrlParser.normType(it.second))
            }
            val id = tmdbId ?: found?.first
            if (id == null) return@async null
            withTimeoutOrNull(12000L) { TmdbService.fetchMeta(id, typeRef.get() ?: "movie") }
        }
        val cineJob = async {
            val iid = urlImdb ?: tmdbId?.let { id ->
                HttpKit.attempt {
                    withTimeoutOrNull(6000L) { TmdbService.fetchMeta(id, typeRef.get() ?: "movie")?.imdbId }
                }?.takeIf { it.startsWith("tt") }
            } ?: return@async null
            val detail = withTimeoutOrNull(9000L) { ImdbService.fetchMeta(iid, typeRef.get() ?: "movie") }
            detail to iid
        }
        var tmdbMeta: TmdbService.TmdbDetail? = null
        var cineMeta: ImdbService.MetaDetail? = null
        var cineIid: String? = null
        select<Unit> {
            tmdbMetaJob.onAwait { m ->
                if (!m?.name.isNullOrBlank()) tmdbMeta = m
                else cineJob.await()?.let { cineMeta = it.first; cineIid = it.second }
            }
            cineJob.onAwait { c ->
                c?.let { hit ->
                    if (!hit.first?.name.isNullOrBlank()) { cineMeta = hit.first; cineIid = hit.second }
                    else tmdbMeta = tmdbMetaJob.await()
                }
            }
        }
        tmdbMetaJob.cancel()
        cineJob.cancel()
        var resolvedImdb: String? = tmdbMeta?.imdbId ?: cineIid ?: urlImdb

        val lateLookup = if (resolvedTmdbId.get() == null && tmdbMeta?.tmdbId == null && resolvedImdb != null) {
            HttpKit.attempt { withTimeoutOrNull(800L) { TmdbService.findByImdb(resolvedImdb!!) } }
        } else null
        lateLookup?.let { typeRef.compareAndSet(null, TmdbUrlParser.normType(it.second)) }

        val effectiveTmdbId: Int? = resolvedTmdbId.get()
            ?: tmdbMeta?.tmdbId
            ?: lateLookup?.first

        val type: String = typeRef.get() ?: "movie"
        if (initialType == null && type != "movie") {
            val id = effectiveTmdbId
            if (id != null && id > 0) {
                tmdbMeta = withTimeoutOrNull(12000L) { TmdbService.fetchMeta(id, type) }
            }
            if (cineMeta == null) {
                val iid = resolvedImdb ?: tmdbMeta?.imdbId
                if (iid != null) {
                    cineMeta = withTimeoutOrNull(9000L) { ImdbService.fetchMeta(iid, type) }
                    if (cineMeta != null) resolvedImdb = iid
                }
            }
        }

        val preIid = resolvedImdb
        if (effectiveTmdbId == null && preIid != null) {
            fastStartScope.launch {
                HttpKit.attempt { withTimeoutOrNull(6000L) { TmdbService.findByImdb(preIid) } }
            }
        }

        val title: String
        val poster: String?
        val backdrop: String?
        val year: Int?
        val plot: String?
        val tags: List<String>?
        val score: Double?
        val cast: List<ActorData>?
        val duration: Int?
        val won = tmdbMeta
        if (won != null) {
            title = won.name ?: return@coroutineScope null
            poster = won.poster
            backdrop = won.backdrop
            year = won.year?.toIntOrNull()
            plot = won.overview
            tags = won.genres
            score = won.rating
            cast = won.cast
            duration = won.runtime
        } else {
            val wonCine = cineMeta ?: return@coroutineScope null
            title = wonCine.name ?: return@coroutineScope null
            poster = wonCine.poster
            backdrop = wonCine.backdrop
            year = wonCine.year?.toIntOrNull()
            plot = wonCine.overview
            tags = wonCine.genres
            score = wonCine.rating
            cast = extendImdbCast(wonCine, effectiveTmdbId, type)
            duration = wonCine.runtime
        }
        val dataUrl = if (effectiveTmdbId != null) TmdbUrlParser.tmdbUrl(effectiveTmdbId, type, resolvedImdb)
        else TmdbUrlParser.imdbUrl(resolvedImdb ?: return@coroutineScope null, type, null)
        val isMovie = type == "movie"
        val art = effectiveTmdbId?.takeIf { Settings.betterPostersEnabled() }?.let {
            withTimeoutOrNull(3000L) { Btttr.meta(it, type) }
        }
        val displayPoster = art?.poster ?: poster
        val displayBackdrop = art?.background ?: backdrop
        val displayLogo = art?.logo ?: won?.logo
        val trailers = (listOfNotNull(won?.trailer) + art?.trailers.orEmpty()).distinct()

        if (isMovie) prewarm(effectiveTmdbId ?: 0, resolvedImdb, type)

        if (isMovie) {
            return@coroutineScope newMovieLoadResponse(title, url, TvType.Movie, dataUrl) {
                this.posterUrl = displayPoster
                this.backgroundPosterUrl = displayBackdrop
                this.logoUrl = displayLogo
                this.year = year
                this.plot = plot
                this.tags = tags
                this.actors = cast
                this.duration = duration
                resolvedImdb?.let { addImdbId(it) }
                score?.let { addScore(it.toString(), 10) }
                if (trailers.isNotEmpty()) addTrailer(trailers, referer = null)
            }
        }

        val episodes = seriesEpisodes(effectiveTmdbId, resolvedImdb, type)
        if (episodes.isEmpty()) return@coroutineScope null
        val epList = episodes.map { ep ->
            val epUrl = if (effectiveTmdbId != null) TmdbUrlParser.tmdbEpisodeUrl(effectiveTmdbId, resolvedImdb, ep.seasonNumber, ep.episodeNumber)
            else TmdbUrlParser.imdbEpisodeUrl(resolvedImdb ?: "", ep.seasonNumber, ep.episodeNumber, null)
            newEpisode(epUrl) {
                this.name = ep.name?.takeIf { it.isNotBlank() } ?: "Episode ${ep.episodeNumber}"
                this.season = ep.seasonNumber
                this.episode = ep.episodeNumber
                this.description = ep.overview
                ep.released?.take(10)?.takeIf { it.isNotBlank() }?.let { runCatching { addDate(it) } }
                ep.thumbnail?.let { this.posterUrl = it }
                ep.rating?.let { this.score = Score.from10(it) }
                ep.runtime?.let { this.runTime = it }
            }
        }

        return@coroutineScope newTvSeriesLoadResponse(title, url, TvType.TvSeries, epList) {
            this.posterUrl = displayPoster
            this.backgroundPosterUrl = displayBackdrop
            this.logoUrl = displayLogo
            this.year = year
            this.plot = plot
            this.tags = tags
            this.actors = cast
            this.duration = duration
            resolvedImdb?.let { addImdbId(it) }
            score?.let { addScore(it.toString(), 10) }
            if (trailers.isNotEmpty()) addTrailer(trailers, referer = null)
        }
    }

    private suspend fun extendImdbCast(
        wonCine: ImdbService.MetaDetail,
        tmdbId: Int?,
        type: String,
    ): List<ActorData>? {
        if (tmdbId == null || tmdbId <= 0) return wonCine.cast
        val tmdbCast = withTimeoutOrNull(4000L) {
            TmdbService.fetchMeta(tmdbId, type)?.cast
        }.orEmpty()
        return ImdbService.mergeCast(wonCine.cast, tmdbCast)
    }

    private suspend fun seriesEpisodes(
        tmdbId: Int?,
        imdbId: String?,
        type: String,
    ): List<TmdbService.TmdbEpisode> = coroutineScope {
        val tmdbJob = async {
            if (tmdbId == null || tmdbId <= 0) return@async emptyList()
            val seasons = withTimeoutOrNull(15000L) { TmdbService.fetchTvSeasons(tmdbId) }.orEmpty()
            if (seasons.isEmpty()) return@async emptyList()
            withTimeoutOrNull(30000L) { TmdbService.fetchSeasons(tmdbId, seasons) }.orEmpty()
        }
        val cineJob = async {
            if (imdbId == null) return@async emptyList()
            val raw = withTimeoutOrNull(9000L) { ImdbService.fetchSeriesRaw(imdbId) }
            ImdbService.parseCinemetaEpisodes(raw)
        }
        val tmdb = HttpKit.attempt { tmdbJob.await() }.orEmpty()
        val cine = HttpKit.attempt { cineJob.await() }.orEmpty()
        mergeEpisodes(tmdb, cine)
    }

    private val tapSeq = java.util.concurrent.atomic.AtomicInteger(0)

    private class FarmHandle(val job: kotlinx.coroutines.Job)
    private val inFlightFarms = java.util.concurrent.ConcurrentHashMap<String, FarmHandle>()

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val tap = tapSeq.incrementAndGet()
        val t0 = System.currentTimeMillis()
        android.util.Log.i("IndStream", "TAP#$tap loadLinks start casting=$isCasting")
        val result = try {
            loadLinksInner(tap, data, subtitleCallback, callback)
        } catch (c: kotlinx.coroutines.CancellationException) {
            android.util.Log.w("IndStream", "TAP#$tap loadLinks CANCELLED by the app after " +
                "${System.currentTimeMillis() - t0}ms (${c.message ?: c.javaClass.simpleName})")
            throw c
        }
        android.util.Log.i("IndStream", "TAP#$tap loadLinks END result=$result in " +
            "${System.currentTimeMillis() - t0}ms")
        return result
    }

    private suspend fun imdbWithRetry(
        first: suspend () -> String?,
        tmdbId: Int,
        type: String,
        urlImdb: String?,
    ): String? {
        urlImdb?.takeIf { it.startsWith("tt") }?.let { return it }
        HttpKit.attempt { withTimeoutOrNull(8000L) { first() } }
            ?.takeIf { it.startsWith("tt") }?.let { return it }
        if (tmdbId <= 0) return null
        return HttpKit.attempt { withTimeoutOrNull(8000L) { TmdbService.fetchMeta(tmdbId, type)?.imdbId } }
            ?.takeIf { it.startsWith("tt") }
    }

    private suspend fun loadLinksInner(
        tap: Int,
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        M3uPlaylists.decode(data)?.let { entry ->
            emitPlaylistLink(entry, callback)
            return true
        }

        val ref = TmdbUrlParser.parseTitleUrl(data)
        if (ref == null) {
            if (isDirectMediaUrl(data)) {
                val entry = M3uPlaylists.remembered(data) ?: directMediaEntry(data)
                android.util.Log.i("IndStream", "TAP#$tap live direct url -> '${entry.name}' (${entry.url})")
                emitPlaylistLink(entry, callback)
                return true
            }
            android.util.Log.w("IndStream", "loadLinks: unparsable url: $data")
            return false
        }
        val type = ref.type ?: "movie"
        val tmdbId = ref.tmdbId ?: 0
        val urlImdb = ref.imdbId

        val (season, episode) = TmdbUrlParser.parseSeasonEpisode(data)

        val needsImdb = ServerFarm.allServers.any { it.idType == ServerIdType.IMDB }
        val originalLangRef = java.util.concurrent.atomic.AtomicReference<String?>()
        val metaDeferred = fastStartScope.async {
            if (tmdbId <= 0) return@async null
            val d = withTimeoutOrNull(4000L) { TmdbService.fetchMeta(tmdbId, type) }
            originalLangRef.set(d?.originalLanguage)
            d
        }
        val originalLangNow: () -> String? = { originalLangRef.get() }
        val cacheKey = if (tmdbId > 0) FastStartCache.key(tmdbId, type, season, episode)
        else "imdb:${urlImdb ?: "none"}|$type|$season|$episode"
        val imdbDeferred = fastStartScope.async {
            if (!needsImdb) return@async urlImdb
            urlImdb?.let { return@async it }
            metaDeferred.await()?.imdbId
        }
        val emitted = java.util.concurrent.atomic.AtomicInteger(0)
        val emitGuard = StreamEngine.EmitGuard()
        val subtitleSink = SubtitleSink(subtitleCallback)

        fun releaseMeta(cancelPending: Boolean = true) {
            if (!cancelPending) return
            metaDeferred.cancel()
            imdbDeferred.cancel()
        }

        val liveFarm = inFlightFarms[cacheKey]?.takeIf { it.job.isActive }?.job
        val warm = liveFarm ?: warmFarms[cacheKey]
        val cached = FastStartCache.get(cacheKey)
        if (cached != null && cached.isNotEmpty()) {
            android.util.Log.i("IndStream", "TAP#$tap replay from FastStartCache " +
                "(age=${FastStartCache.ageMs(cacheKey)}ms, ${cached.size} streams, " +
                "farmStillRunning=${warm != null})")
            val replayPushed = Collections.synchronizedSet(HashSet<String>())
            cached.forEach { replayPushed += it.url }
            StreamEngine.emit(
                cached,
                { emitted.incrementAndGet(); callback(it) },
                originalLangNow(),
                probeManifests = false,
                onSubtitle = subtitleSink::emit,
                guard = emitGuard,
            )
            val subsJob = fastStartScope.async {
                val imdb = imdbWithRetry({ metaDeferred.await()?.imdbId }, tmdbId, type, urlImdb)
                topUpLogged(imdb, season, episode, originalLangNow(), subtitleSink)
            }
            if (warm != null) {
                val tailStart = System.currentTimeMillis()
                var lastNewAt = tailStart
                while (warm.isActive) {
                    delay(tailPollMs)
                    val grown = FastStartCache.get(cacheKey)
                    val fresh = grown?.filter { replayPushed.add(it.url) } ?: emptyList()
                    if (fresh.isNotEmpty()) {
                        StreamEngine.emit(
                            fresh,
                            { emitted.incrementAndGet(); callback(it) },
                            originalLangNow(),
                            probeManifests = false,
                            onSubtitle = subtitleSink::emit,
                            guard = emitGuard,
                        )
                        lastNewAt = System.currentTimeMillis()
                    }
                    val now = System.currentTimeMillis()
                    if (now - lastNewAt >= StreamEngine.LIVE_QUIET_MS ||
                        now - tailStart >= StreamEngine.LIVE_FILL_MS
                    ) break
                }
                val grown = FastStartCache.get(cacheKey)
                val fresh = grown?.filter { replayPushed.add(it.url) } ?: emptyList()
                if (fresh.isNotEmpty()) StreamEngine.emit(
                    fresh,
                    { emitted.incrementAndGet(); callback(it) },
                    originalLangNow(),
                    probeManifests = false,
                    onSubtitle = subtitleSink::emit,
                    guard = emitGuard,
                )
            }
            android.util.Log.i("IndStream", "TAP#$tap replay done (+live tail: ${if (warm != null) "yes" else "no"}), " +
                "${emitted.get()} streams for tmdb=$tmdbId/$type s=$season e=$episode")
            awaitSubs(subsJob, tap)
            releaseMeta()
            return emitted.get() > 0
        }

        val pushedUrls = Collections.synchronizedSet(HashSet<String>())
        val windowOpen = java.util.concurrent.atomic.AtomicBoolean(true)
        val loadStartMs = System.currentTimeMillis()

        run {
            val running: kotlinx.coroutines.Job? =
                inFlightFarms[cacheKey]?.takeIf { it.job.isActive }?.job
                    ?: warmFarms[cacheKey]?.takeIf { it.isActive }
            if (running != null) {
                android.util.Log.i("IndStream", "TAP#$tap joining in-flight farm for $cacheKey (no second launch)")
                val subsJob = fastStartScope.async {
                    val imdb = imdbWithRetry({ imdbDeferred.await() }, tmdbId, type, urlImdb)
                    topUpLogged(imdb, season, episode, originalLangNow(), subtitleSink)
                }
                val joined = Collections.synchronizedSet(HashSet<String>())
                suspend fun tail(): Boolean {
                    val fresh = FastStartCache.get(cacheKey)
                        ?.filter { joined.add(it.url) }.orEmpty()
                    if (fresh.isEmpty()) return false
                    StreamEngine.emit(
                        fresh,
                        { emitted.incrementAndGet(); callback(it) },
                        originalLangNow(),
                        probeManifests = false,
                        onSubtitle = subtitleSink::emit,
                        guard = emitGuard,
                    )
                    return true
                }
                var firstLinkAt = 0L
                var lastNewAt = loadStartMs
                while (true) {
                    val gotFresh = tail()
                    val now = System.currentTimeMillis()
                    if (emitted.get() > 0 && firstLinkAt == 0L) {
                        firstLinkAt = now
                        lastNewAt = now
                    }
                    if (gotFresh && firstLinkAt > 0L) lastNewAt = now
                    if (!running.isActive) { tail(); break }
                    if (emitted.get() == 0) {
                        if (now - loadStartMs > StreamEngine.FAST_START_MAX_MS) {
                            android.util.Log.w("IndStream", "TAP#$tap joined farm produced nothing in " +
                                "${StreamEngine.FAST_START_MAX_MS}ms")
                            awaitSubs(subsJob, tap)
                            releaseMeta()
                            return false
                        }
                    } else if (now - lastNewAt >= StreamEngine.LIVE_QUIET_MS ||
                        now - firstLinkAt >= StreamEngine.LIVE_FILL_MS
                    ) break
                    delay(tailPollMs)
                }
                awaitSubs(subsJob, tap)
                android.util.Log.i("IndStream", "TAP#$tap joined farm -> ${emitted.get()} live links " +
                    "in ${System.currentTimeMillis() - loadStartMs}ms")
                releaseMeta()
                return emitted.get() > 0
            }
        }

        suspend fun emitBatch(sid: String, streams: List<RawStream>) {
            val fresh = streams.filter { it.url.isNotBlank() && pushedUrls.add(it.url) }
            if (fresh.isEmpty()) return
            FastStartCache.put(cacheKey, fresh)
            if (!windowOpen.get()) {
                fastStartScope.launch { StreamEngine.warmAudioLabels(fresh, cacheKey) }
                return
            }
            android.util.Log.i("IndStream", "TAP#$tap +${fresh.size} from $sid at " +
                "${System.currentTimeMillis() - loadStartMs}ms (window open)")
            StreamEngine.emit(
                fresh,
                {
                    synchronized(windowOpen) {
                        if (windowOpen.get()) {
                            emitted.incrementAndGet()
                            callback(it)
                        }
                    }
                },
                originalLangNow(),
                onSubtitle = {
                    val open = synchronized(windowOpen) { windowOpen.get() }
                    if (open) subtitleSink.emit(it)
                },
                onResolved = { labels -> FastStartCache.patchLabels(cacheKey, labels) },
                onManifest = { manifests -> FastStartCache.patchManifests(cacheKey, manifests) },
                onHeight = { heights -> FastStartCache.patchHeights(cacheKey, heights) },
                guard = emitGuard,
            )
        }

        val farmDone = fastStartScope.async {
            try {
                StreamEngine.resolveRealtime(tmdbId, type, season, episode, urlImdb, imdbIdProvider = { imdbDeferred.await() }) { sid, streams ->
                    emitBatch(sid, streams)
                }
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (t: Throwable) {
                android.util.Log.w("IndStream", "live resolve failed: ${t.message}")
            }
        }
        run {
            val handle = FarmHandle(farmDone)
            inFlightFarms[cacheKey] = handle
            farmDone.invokeOnCompletion { inFlightFarms.remove(cacheKey, handle) }
        }

        val tmdbWave = if (tmdbId <= 0 && urlImdb != null) {
            fastStartScope.async {
                val id2 = HttpKit.attempt { withTimeoutOrNull(6000L) { TmdbService.findByImdb(urlImdb) } }
                    ?.first?.takeIf { it > 0 }
                if (id2 == null) {
                    android.util.Log.i("IndStream", "TAP#$tap no TMDB id for $urlImdb (TMDB wave skipped)")
                    return@async
                }
                android.util.Log.i("IndStream", "TAP#$tap TMDB id $id2 resolved, launching TMDB wave")
                try {
                    StreamEngine.resolveRealtime(id2, type, season, episode, urlImdb, tmdbOnly = true) { sid, streams ->
                        emitBatch(sid, streams)
                    }
                } catch (c: kotlinx.coroutines.CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    android.util.Log.w("IndStream", "TAP#$tap TMDB wave failed: ${t.message}")
                }
            }
        } else null

        val subsJob = fastStartScope.async {
            val imdb = imdbWithRetry({ imdbDeferred.await() }, tmdbId, type, urlImdb)
            topUpLogged(imdb, season, episode, originalLangNow(), subtitleSink)
        }

        val firstStreamArrived = CompletableDeferred<Unit>()
        val arrivalWatcher = fastStartScope.launch {
            while (emitted.get() == 0 && (!farmDone.isCompleted || tmdbWave?.isCompleted == false)) delay(50)
            firstStreamArrived.complete(Unit)
        }

        if (withTimeoutOrNull(StreamEngine.FAST_START_MAX_MS) { firstStreamArrived.await() } == null) {
            android.util.Log.w("IndStream", "TAP#$tap farm produced no streams in ${StreamEngine.FAST_START_MAX_MS}ms " +
                "(detached farm keeps filling FastStartCache; next tap replays + tails it)")
            arrivalWatcher.cancel()
            synchronized(windowOpen) { windowOpen.set(false) }
            awaitSubs(subsJob, tap)
            releaseMeta(cancelPending = false)
            return false
        }

        val firstLinkAt = System.currentTimeMillis()
        var lastEmitAt = firstLinkAt
        var lastCount = emitted.get()
        while (true) {
            val now = System.currentTimeMillis()
            val current = emitted.get()
            if (current != lastCount) {
                lastCount = current
                lastEmitAt = now
            }
            val farmFinished = farmDone.isCompleted && tmdbWave?.isCompleted != false
            if (farmFinished ||
                now - lastEmitAt >= StreamEngine.LIVE_QUIET_MS ||
                now - firstLinkAt >= StreamEngine.LIVE_FILL_MS
            ) break
            delay(tailPollMs)
        }
        synchronized(windowOpen) { windowOpen.set(false) }
        awaitSubs(subsJob, tap)

        android.util.Log.i("IndStream", "TAP#$tap live window: tmdb=$tmdbId/$type s=$season e=$episode -> " +
            "${emitted.get()} links live in ${System.currentTimeMillis() - loadStartMs}ms (farm=${if (farmDone.isCompleted) "done" else "detached"})")
        releaseMeta(cancelPending = !farmDone.isActive && tmdbWave?.isActive != true)
        return emitted.get() > 0
    }

    private suspend fun awaitSubs(job: kotlinx.coroutines.Job, tap: Int) {
        if (withTimeoutOrNull(subtitleWaitMs) { job.join() } == null) {
            job.cancel()
            android.util.Log.i("IndStream", "TAP#$tap subtitle top-up exceeded ${subtitleWaitMs}ms (links returned)")
        }
    }

    private fun prewarm(tmdbId: Int, imdbId: String?, type: String) {
        val key = if (tmdbId > 0) FastStartCache.key(tmdbId, type, -1, -1)
        else "imdb:${imdbId ?: "none"}|$type|-1|-1"
        if (FastStartCache.get(key) != null) return
        if (!prewarmed.add(key)) return
        val job = fastStartScope.launch {
            try {
                StreamEngine.resolveRealtime(tmdbId, type, -1, -1, imdbId, imdbIdProvider = { imdbId }) { _, streams ->
                    if (streams.isNotEmpty()) {
                        FastStartCache.put(key, streams)
                        StreamEngine.warmAudioLabels(streams, key)
                        StreamEngine.cacheSubtitles(streams)
                    }
                }
                if (tmdbId <= 0 && imdbId != null) {
                    val id2 = HttpKit.attempt { withTimeoutOrNull(6000L) { TmdbService.findByImdb(imdbId) } }
                        ?.first?.takeIf { it > 0 }
                    if (id2 != null) {
                        StreamEngine.resolveRealtime(id2, type, -1, -1, imdbId, tmdbOnly = true) { _, streams ->
                            if (streams.isNotEmpty()) {
                                FastStartCache.put(key, streams)
                                StreamEngine.warmAudioLabels(streams, key)
                                StreamEngine.cacheSubtitles(streams)
                            }
                        }
                    }
                }
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (t: Throwable) {
                android.util.Log.w("IndStream", "prewarm failed: ${t.message}")
            }
        }
        warmFarms[key] = job
        job.invokeOnCompletion {
            warmFarms.remove(key, job)
            prewarmed.remove(key)
        }
    }

    private class SubtitleSink(private val callback: (SubtitleFile) -> Unit) {
        private val seen = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
        private val lock = Mutex()

        suspend fun emit(file: SubtitleFile) {
            val url = file.url.trim()
            if (url.isBlank() || !seen.add(url)) return
            lock.withLock { runCatching { callback(file) } }
        }
    }

    private suspend fun topUpLogged(
        imdbId: String?,
        season: Int,
        episode: Int,
        originalLang: String?,
        sink: SubtitleSink,
    ) {
        try {
            topUpSubtitles(imdbId, season, episode, originalLang, sink)
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            android.util.Log.w("IndStream", "fallback subs failed: ${t.message}")
        }
    }

    private suspend fun topUpSubtitles(
        imdbId: String?,
        season: Int,
        episode: Int,
        originalLang: String?,
        sink: SubtitleSink,
    ) {
        val wanted = SubtitlesProvider.desiredLanguages(originalLang)
        coroutineScope {
            Settings.apiKey()?.let { key ->
                launch {
                    HttpKit.attempt {
                        WyzieSubs.fetchAndDeliver(imdbId, season, episode, wanted, key) { sink.emit(it) }
                    }
                }
            }
            launch {
                HttpKit.attempt {
                    SubtitlesProvider.fetchAndDeliver(imdbId, season, episode, wanted, originalLang) { sink.emit(it) }
                }
            }
        }
    }
}
