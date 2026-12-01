package com.indstream


import android.util.Log
import com.indstream.kit.Reporting
import com.indstream.resolvers.ResolverRegistry
import com.indstream.resolvers.ResolveContext
import com.indstream.resolvers.VidBoltResolver
import com.indstream.resolvers.GdMirrorResolver
import com.indstream.resolvers.VidriftResolver
import com.indstream.resolvers.MovieBoxResolver
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.Jsoup

object StreamEngine {

    private const val STREAMING_WORKERS = 4
    private const val DOWNLOAD_WORKERS = 4
    private const val ANIME_WORKERS = 2
    private const val MAX_UNWRAP = 4
    private const val ANIMATION_GENRE_ID = 16
    private const val SUBTITLE_PROBE_CONCURRENCY = 6
    private const val SUBTITLE_PROBE_TIMEOUT_MS = 2_500L

    private val STREAM_REGEX = listOf(
        Regex("""https?://[^\s"'<>\\]+\.m3u8[^\s"'<>\\]*"""),
        Regex("""https?://[^\s"'<>\\]+\.mp4[^\s"'<>\\]*"""),
        Regex("""https?://[^\s"'<>\\]+\.webm[^\s"'<>\\]*"""),
    )

    private val HEIGHT_HINT = Regex("""(\d{3,4})[pP]""")
    private val HEIGHT_NUM = Regex("""(\d{3,4})""")


    data class SubjectRef(
        val id: String,
        val seasonEnd: Int,
        val language: String?,
        val detailPath: String,
    )

    private data class ResolveAttempt(
        val streams: List<RawStream>,
        val crash: Throwable? = null,
        val cleanMiss: Boolean = false,
    )

    private fun selectServers(tmdbId: Int, type: String, season: Int, episode: Int): List<ServerSpec> {
        val enabled = ServerFarm.allServers.filter { Settings.serverEnabled(it.id) }
        val healthy = enabled.filter { HealthMonitor.isHealthy(it.id) }
        Log.d("IndStream", "healthy: ${healthy.size}/$enabled enabled")
        val addon = listOfNotNull(StremioNuvioAddons.serverSpec())
        val candidates = if (healthy.isEmpty()) {
            val now = System.currentTimeMillis()
            val last = lastFarmProbeAt.get()
            val claimed = now - last >= FARM_REPROBE_COOLDOWN_MS && lastFarmProbeAt.compareAndSet(last, now)
            if (!claimed) {
                Log.w("IndStream", "all enabled servers tripped; re-probe cooldown active " +
                    "(${(FARM_REPROBE_COOLDOWN_MS - (now - last)) / 1000}s left)")
                addon
            } else {
                Log.w("IndStream", "all ${enabled.size} enabled servers tripped -- clearing trips, re-probing enabled")
                HealthMonitor.resetTrips()
                enabled + addon
            }
        } else healthy + addon
        val servers = candidates
        Log.d("IndStream", "selectServers tmdb=$tmdbId type=$type s=$season e=$episode -> ${servers.size} servers (neutral order)")
        return servers
    }

    suspend fun resolveRealtime(
        tmdbId: Int, type: String, season: Int = -1, episode: Int = -1,
        imdbId: String? = null,
        imdbIdProvider: (suspend () -> String?)? = null,
        tmdbOnly: Boolean = false,
        onBatch: suspend (serverId: String, streams: List<RawStream>) -> Unit,
    ) {
        if (tmdbId <= 0 && (imdbId == null || !imdbId.startsWith("tt")) && imdbIdProvider == null) {
            Log.w("IndStream", "resolveRealtime skipped: no usable id (tmdbId=$tmdbId)")
            return
        }
        val imdbOnly = tmdbId <= 0
        val servers = selectServers(tmdbId, type, season, episode).filter { spec ->
            when {
                tmdbOnly -> spec.idType != ServerIdType.IMDB
                !imdbOnly -> true
                else -> spec.idType == ServerIdType.IMDB || spec.supportsImdb(type)
            }
        }
        if (servers.isEmpty()) return
        val semaphores = mapOf(
            ServerTier.STREAMING to Semaphore(STREAMING_WORKERS),
            ServerTier.ANIME to Semaphore(ANIME_WORKERS),
            ServerTier.DOWNLOAD to Semaphore(DOWNLOAD_WORKERS),
        )
        val tierRank = mapOf(
            ServerTier.STREAMING to 0,
            ServerTier.ANIME to 1,
            ServerTier.DOWNLOAD to 2,
        )
        val orderedServers = servers.sortedWith(
            compareBy<ServerSpec> { tierRank[it.tier] ?: 3 }
                .thenBy { speedRank(it.speed) },
        )
        coroutineScope {
            orderedServers.map { spec ->
                async {
                    val sem = semaphores.getValue(spec.tier)
                    sem.acquire()
                    try {
                        val serverStart = System.currentTimeMillis()
                        val dual = spec.supportsImdb(type)
                        val raceSpec = if (dual) spec.copy(recordHealth = false) else spec
                        val serverImdb = when {
                            spec.idType == ServerIdType.IMDB -> imdbId ?: imdbIdProvider?.invoke()
                            dual && imdbOnly -> imdbId ?: imdbIdProvider?.invoke()
                            else -> imdbId
                        }
                        if (spec.idType == ServerIdType.IMDB || (dual && imdbOnly)) {
                            Log.i("IndStream", "${spec.id}: imdb=${serverImdb ?: "MISSING"} after " +
                                "${System.currentTimeMillis() - serverStart}ms wait")
                        }
                        var crashed: Throwable? = null
                        var cleanMiss = false
                        val outcome = withTimeoutOrNull(spec.timeoutSec * 1000L) {
                            suspend fun attempt(keyType: ServerIdType, keyId: String?): ResolveAttempt {
                                if (keyType == ServerIdType.TMDB && tmdbId <= 0)
                                    return ResolveAttempt(emptyList(), cleanMiss = true)
                                if (keyType == ServerIdType.IMDB && (keyId == null || !keyId.startsWith("tt")))
                                    return ResolveAttempt(emptyList(), cleanMiss = true)
                                return try {
                                    ResolveAttempt(resolveOne(raceSpec, tmdbId, keyId, type, season, episode, keyType))
                                } catch (t: CleanMissException) {
                                    Log.i("IndStream", "${spec.id}: clean miss - ${t.message} (no breaker trip)")
                                    ResolveAttempt(emptyList(), cleanMiss = true)
                                } catch (c: kotlinx.coroutines.CancellationException) {
                                    throw c
                                } catch (t: Throwable) {
                                    Log.w("IndStream", "${spec.id}: resolver crashed: " +
                                        "${t.javaClass.simpleName}: ${t.message}")
                                    ResolveAttempt(emptyList(), t)
                                }
                            }
                            val primaryType = if (tmdbId > 0) ServerIdType.TMDB else ServerIdType.IMDB
                            val primary = async { attempt(primaryType, serverImdb) }
                            val alt = if (dual && tmdbId > 0) {
                                async {
                                    val altId = catching { imdbId ?: imdbIdProvider?.invoke() }.getOrNull()
                                    attempt(ServerIdType.IMDB, altId)
                                }
                            } else null
                            val won = if (alt == null) {
                                primary.await()
                            } else {
                                val altJob = alt
                                var result: ResolveAttempt? = null
                                select<Unit> {
                                    primary.onAwait { p ->
                                        if (p.streams.isNotEmpty()) result = p
                                        else {
                                            val a = altJob.await()
                                            result = if (a.streams.isNotEmpty()) a
                                            else if (p.crash != null) p
                                            else if (!p.cleanMiss) p else a
                                        }
                                    }
                                    altJob.onAwait { a ->
                                        if (a.streams.isNotEmpty()) result = a
                                        else {
                                            val p = primary.await()
                                            result = if (p.streams.isNotEmpty()) p
                                            else if (p.crash != null) p
                                            else if (!p.cleanMiss) p else a
                                        }
                                    }
                                }
                                primary.cancel()
                                altJob.cancel()
                                result ?: ResolveAttempt(emptyList())
                            }
                            crashed = won.crash
                            cleanMiss = won.cleanMiss
                            won.streams
                        }
                        if (outcome == null || crashed != null) {
                            val ms = System.currentTimeMillis() - serverStart
                            val crash = crashed
                            if (crash != null) {
                                Log.w("IndStream", "${spec.id}: crashed after ${ms}ms: " +
                                    "${crash.javaClass.simpleName}: ${crash.message}")
                                if (spec.recordHealth) HealthMonitor.recordFailure(spec.id)
                            } else {
                                Log.w("IndStream", "${spec.id}: TIMEOUT - no result after ${spec.timeoutSec}s")
                                if (spec.recordHealth) HealthMonitor.recordFailure(spec.id)
                            }
                        }
                        var streams = outcome.orEmpty()
                        if (streams.isEmpty() && spec.fallbackId != null) {
                            val fallback = ServerFarm.allServers.firstOrNull { it.id == spec.fallbackId }
                            if (fallback != null && fallback.id != spec.id &&
                                Settings.serverEnabled(fallback.id) && HealthMonitor.isHealthy(fallback.id)
                            ) {
                                val fallbackStreams = withTimeoutOrNull(fallback.timeoutSec * 1000L) {
                                    catching {
                                        resolveOne(fallback, tmdbId, serverImdb, type, season, episode,
                                            if (tmdbId > 0) ServerIdType.TMDB else ServerIdType.IMDB)
                                    }.getOrNull()
                                }.orEmpty()
                                if (fallbackStreams.isNotEmpty()) {
                                    Log.i("IndStream", "${spec.id}: fallback ${fallback.id} landed ${fallbackStreams.size} streams")
                                    streams = fallbackStreams
                                }
                            }
                        }
                        if (dual && streams.isEmpty() && crashed == null && !cleanMiss) {
                            Log.w("IndStream", "${spec.id}: no streams (recording failure)")
                            if (spec.recordHealth) HealthMonitor.recordFailure(spec.id)
                        }
                        if (streams.isNotEmpty()) {
                            if (dual && spec.recordHealth) HealthMonitor.recordSuccess(spec.id)
                            Log.i("IndStream", "${spec.id}: LANDED ${streams.size} streams at " +
                                "${System.currentTimeMillis() - serverStart}ms")
                            onBatch(spec.id, streams)
                        }
                    } finally { sem.release() }
                }
            }.awaitAll()
        }
    }

    private fun speedRank(speed: ServerSpeed): Int = when (speed) {
        ServerSpeed.VERY_FAST -> 0
        ServerSpeed.FAST -> 1
        ServerSpeed.NORMAL -> 2
        ServerSpeed.SLOW -> 3
    }

    suspend fun emit(
        streams: List<RawStream>,
        onLink: (ExtractorLink) -> Unit,
        originalLang: String? = null,
        probeManifests: Boolean = true,
        onSubtitle: (suspend (SubtitleFile) -> Unit)? = null,
        onResolved: ((Map<String, String>) -> Unit)? = null,
        onManifest: ((Map<String, String>) -> Unit)? = null,
        onHeight: ((Map<String, Int>) -> Unit)? = null,
    ): Set<String> {
        val emitted = java.util.Collections.synchronizedSet(HashSet<String>())
        if (streams.isEmpty()) return emitted

        var liveSet = streams.filterNot { knownImageHls(it) }
        if (!probeManifests) {
            val dead = withTimeoutOrNull(3000L) {
                coroutineScope {
                    val gate = Semaphore(6)
                    streams.filter { it.url.isNotBlank() && it.inlineManifest.isNullOrBlank() }
                        .map { raw ->
                            async {
                                gate.acquire()
                                try {
                                    HttpKit.aliveCheck(
                                        raw.url, raw.referer, raw.extraHeaders,
                                        strict = raw.serverId.equals("gdmirror", true),
                                    ).takeIf { it == false }?.let { raw.url }
                                } finally {
                                    gate.release()
                                }
                            }
                        }.awaitAll().filterNotNull()
                }
            }.orEmpty()
            if (dead.isNotEmpty()) {
                Log.i("IndStream", "replay liveness: dropped ${dead.size} dead cached url(s)")
                val deadSet = dead.toHashSet()
                liveSet = streams.filter { it.url !in deadSet }
            }
        }

        val ranked = liveSet.filter { it.url.isNotBlank() && validMediaUrl(it.url) }

        data class ResolvedEmit(
            val raw: RawStream,
            val fullHeight: Int,
            val tagLabel: String,
            val fetchMs: Long? = null,
            val masterText: String? = null,
            val imageOnly: Boolean = false,
        )
        val preResolved = coroutineScope {
            val probeGate = Semaphore(4)
            ranked.map { raw ->
                async {
                    probeGate.withPermit {
                        when {
                            raw.isDash && probeManifests -> {
                                val t0 = System.currentTimeMillis()
                                val mpdText = fetchMasterText(raw, timeoutSec = 4)
                                val measured = mpdText?.let { ManifestKit.bestHeightOf(it, raw.url) } ?: 0
                                val fetchMs = System.currentTimeMillis() - t0
                                val h = maxOf(measured, raw.qualityHint).takeIf { it > 0 }
                                    ?: run {
                                    val fromUrl = ManifestKit.resolutionFromUrl(raw.url)
                                    if (fromUrl > 0) fromUrl else -1
                                }
                                val tag = audioTagOf(raw, mpdText)
                                ResolvedEmit(raw, h, tag, fetchMs)
                            }
                            raw.isM3u8 && probeManifests -> {
                                val t0 = System.currentTimeMillis()
                                val masterText = fetchMasterText(raw, timeoutSec = 5)
                                val fetchMs = when {
                                    raw.probeMs > 0 -> raw.probeMs
                                    raw.inlineManifest != null -> 0L
                                    else -> masterText?.let { System.currentTimeMillis() - t0 }
                                }
                                val h = (ManifestKit.bestHeightOf(masterText, raw.url).takeIf { it > 0 } ?: raw.qualityHint).coerceAtLeast(0)
                                // The manifest's own audio declaration is the most specific data; it
                                // overrides a coarser label stamped earlier in the chain.
                                val tag = audioTagOf(raw, masterText)
                                val imageOnly = hlsLooksLikeImageOrAd(raw, masterText)
                                ResolvedEmit(raw, h, tag, fetchMs, masterText, imageOnly)
                            }
                            !raw.isM3u8 && probeManifests -> {
                                // Skip the network probe when quality is already known from the label.
                                val t0 = System.currentTimeMillis()
                                val measured = if (raw.qualityHint > 0) 0
                                else HttpKit.resolveHeight(raw.url, raw.referer, raw.extraHeaders)
                                val fetchMs = if (raw.qualityHint > 0) 0L
                                else (System.currentTimeMillis() - t0).takeIf { measured > 0 }
                                val h = maxOf(measured, raw.qualityHint).takeIf { it > 0 }
                                    ?: run {
                                    val fromUrl = ManifestKit.resolutionFromUrl(raw.url)
                                    if (fromUrl > 0) fromUrl else -1
                                }
                                val tag = raw.audioLabel
                                ResolvedEmit(raw, h, tag, fetchMs)
                            }
                            else -> {
                                var fullHeight = if (!raw.isM3u8 && raw.qualityHint <= 0) -1 else raw.qualityHint
                                if (raw.isM3u8 && fullHeight < 0) fullHeight = 0
                                if (raw.isM3u8 && fullHeight <= 0 && !raw.inlineManifest.isNullOrBlank()) {
                                    val h = ManifestKit.bestHeightOf(raw.inlineManifest, raw.url).takeIf { it > 0 } ?: 0
                                    if (h > 0) fullHeight = h
                                }
                                val tag = raw.audioLabel
                                ResolvedEmit(raw, fullHeight, tag)
                            }
                        }
                    }
                }
            }.awaitAll()
        }
        if (probeManifests) {
            if (onResolved != null) {
                val probed = preResolved
                    .filter { it.tagLabel.isNotBlank() && it.tagLabel != it.raw.audioLabel }
                    .associate { it.raw.url to it.tagLabel }
                if (probed.isNotEmpty()) onResolved(probed)
            }
            if (onManifest != null) {
                val manifests = HashMap<String, String>()
                for (r in preResolved) {
                    val text = r.masterText ?: continue
                    if (!r.raw.isM3u8 || r.raw.isDash) continue
                    if (ManifestLanguageProxy.declaredLanguages(text).size <= 1) continue
                    manifests[r.raw.url] = text
                }
                if (manifests.isNotEmpty()) onManifest(manifests)
            }
            if (onHeight != null) {
                val heights = HashMap<String, Int>()
                for (r in preResolved) {
                    if (r.fullHeight > 0) heights[r.raw.url] = r.fullHeight
                }
                if (heights.isNotEmpty()) onHeight(heights)
            }
        }
        val playable = preResolved.filterNot { it.imageOnly }
        if (playable.size < preResolved.size) {
            Log.i("IndStream", "dropped ${preResolved.size - playable.size} image/ad HLS link(s)")
        }
        val ordered = playable.sortedBy { speedRankMs(it.fetchMs, it.tagLabel) }

        val floorDroppedByServer = HashMap<String, Int>()
        val emittedByServer = HashMap<String, Int>()

        ordered.forEach { r ->
            val raw = r.raw
            if (!passesQualityFloor(raw.isM3u8, r.fullHeight)) {
                floorDroppedByServer.merge(raw.serverId, 1, Int::plus)
                return@forEach
            }
            if (emitted.contains(raw.url)) return@forEach
            emitted.add(raw.url)
            emittedByServer.merge(raw.serverId, 1, Int::plus)

            val linkHeaders = PlaybackHeaders.forStream(raw.referer, raw.extraHeaders)

            val isAdaptive = raw.isM3u8
            val quality = r.fullHeight.takeIf { it > 0 }
                ?: LinkNaming.qualityHeight(raw.mediaLabel, raw.serverName)
            val linkType = if (raw.isDash) ExtractorLinkType.DASH
            else if (isAdaptive) ExtractorLinkType.M3U8
            else ExtractorLinkType.VIDEO

            val master = (r.masterText ?: raw.inlineManifest)?.takeIf { !raw.isDash && isAdaptive }
            val languages = master?.let { ManifestLanguageProxy.declaredLanguages(it) }.orEmpty()
            val splitAudio = raw.serverId.equals("multimovies", true) || raw.serverId.equals("gdmirror", true)
            val variants = if (!splitAudio && languages.size > 1) {
                languages.map { lang ->
                    lang to (master?.let { ManifestLanguageProxy.urlFor(it, raw.url, lang) } ?: raw.url)
                }
            } else {
                // GD/MultiMovies manifests already carry valid relative URIs and their
                // segment hosts are sensitive to the player Referer. Keep the original
                // manifest and let the local bridge add headers to every child request.
                listOf("" to raw.url)
            }
            val playUrls = HashSet<String>()
            variants.forEach { (lang, playUrl) ->
                if (!playUrls.add(playUrl)) return@forEach
                emitted.add(playUrl)
                val audioTag = lang.ifBlank { r.tagLabel }
                val label = LinkNaming.displayName(
                    serverName = raw.serverName,
                    audioLabel = audioTag,
                    sizeLabel = raw.sizeLabel.takeIf { it.isNotBlank() },
                    mediaLabel = raw.mediaLabel.takeIf { it.isNotBlank() },
                    originalLang = originalLang,
                    hostLabel = LinkNaming.hostLabel(playUrl),
                )
                val sourceLabel = LinkNaming.priorityName(
                    serverName = raw.serverName,
                    audioLabel = audioTag,
                    mediaLabel = raw.mediaLabel.takeIf { it.isNotBlank() },
                    originalLang = originalLang,
                )
                val bridged = if (LocalStreamBridge.shouldBridge(
                        playUrl, linkHeaders, isAdaptive, raw.obfuscationKey, raw.requiresBridge,
                    )
                ) {
                    LocalStreamBridge.register(playUrl, linkHeaders, isAdaptive, raw.obfuscationKey) ?: playUrl
                } else playUrl
                onLink(newExtractorLink(
                    source = sourceLabel, name = label,
                    url = bridged, type = linkType,
                ) {
                    referer = PlaybackHeaders.header(linkHeaders, "Referer").orEmpty()
                    this.quality = quality
                    this.headers = linkHeaders
                })
            }
        }
        floorDroppedByServer.forEach { (sid, n) ->
            if ((emittedByServer[sid] ?: 0) == 0) {
                Log.i("IndStream", "$sid streams dropped by 720p floor ($n candidates, none =720p)")
            }
        }
        if (onSubtitle != null) {
            emitSubtitles(liveSet, ordered.associate { it.raw.url to it.masterText }, onSubtitle)
        }
        return emitted
    }

    /** Warms the subtitle cache without emitting anything, used by background preloads. */
    suspend fun cacheSubtitles(streams: List<RawStream>) {
        emitSubtitles(streams, emptyMap(), null)
    }

    /**
     * Resolves manifest audio declarations and patches cached labels, manifests and heights,
     * so later cache replays keep the accurate data instead of the coarser harvest metadata.
     */
    suspend fun warmAudioLabels(streams: List<RawStream>, cacheKey: String) {
        val targets = streams.filter { it.url.isNotBlank() && (it.isM3u8 || it.isDash) }
        if (targets.isEmpty()) return
        val labels = java.util.concurrent.ConcurrentHashMap<String, String>()
        val manifests = java.util.concurrent.ConcurrentHashMap<String, String>()
        val heights = java.util.concurrent.ConcurrentHashMap<String, Int>()
        coroutineScope {
            targets.map { raw ->
                async {
                    warmLabelGate.acquire()
                    try {
                        val text = fetchMasterText(raw)
                        if (!text.isNullOrBlank()) {
                            manifestAudioLabel(text).takeIf { it.isNotBlank() }?.let { labels[raw.url] = it }
                            if (raw.isM3u8 && !raw.isDash &&
                                ManifestLanguageProxy.declaredLanguages(text).size > 1
                            ) {
                                manifests[raw.url] = text
                            }
                            ManifestKit.bestHeightOf(text, raw.url).takeIf { it > 0 }
                                ?.let { heights[raw.url] = it }
                        }
                    } finally {
                        warmLabelGate.release()
                    }
                }
            }.awaitAll()
        }
        FastStartCache.patchLabels(cacheKey, labels)
        FastStartCache.patchManifests(cacheKey, manifests)
        FastStartCache.patchHeights(cacheKey, heights)
    }

    private val warmLabelGate = Semaphore(6)


    /**
     * Audio tag for an emitted stream: the manifest's own declaration first, a declared source
     * label as fallback. Undetermined declarations resolve to blank, so nothing is guessed.
     */
    internal fun audioTagOf(raw: RawStream, masterText: String?): String =
        manifestAudioLabel(masterText).ifBlank { raw.audioLabel }.orEmpty()


    private suspend fun fetchMasterText(raw: RawStream, timeoutSec: Int = 3): String? {
        if (!raw.obfuscationKey.isNullOrBlank()) return raw.inlineManifest
        val headers = LinkedHashMap<String, String>()
        headers.putAll(raw.extraHeaders)
        if (!headers.containsKey("Referer") && !raw.referer.isNullOrBlank()) headers["Referer"] = raw.referer
        return raw.inlineManifest ?: withTimeoutOrNull(timeoutSec * 1000L) {
            catching { app.get(raw.url, timeout = timeoutSec.toLong(), headers = headers).text }.getOrNull()
        }
    }

    private suspend fun emitSubtitles(
        streams: List<RawStream>,
        masterTexts: Map<String, String?>,
        onSubtitle: (suspend (SubtitleFile) -> Unit)?,
    ) {
        if (streams.isEmpty()) return
        val seen = java.util.Collections.synchronizedSet(HashSet<String>())
        val pending = mutableListOf<RawStream>()

        suspend fun deliver(raw: RawStream, tracks: List<SubtitleKit.Track>) {
            if (onSubtitle == null) return
            val headers = subtitleProbeHeaders(raw)
            for (track in tracks) {
                val url = track.url.trim()
                if (url.isEmpty() || !seen.add(url)) continue
                onSubtitle(subtitleFileOf(raw.serverName, track, headers))
            }
        }

        for (raw in streams) {
            val inline = raw.inlineManifest ?: masterTexts[raw.url]
            val fromMaster = SubtitleKit.fromMaster(ManifestKit.parseMaster(inline, raw.url), raw.url)
            val known = SubtitleKit.merge(
                SubtitleKit.merge(raw.subtitles, FastStartCache.subtitlesFor(raw.url)),
                fromMaster,
            )
            if (known.isEmpty() && raw.isM3u8 && !raw.isDash && !FastStartCache.subtitlesProbed(raw.url)) {
                pending += raw
                continue
            }
            deliver(raw, known)
        }
        if (pending.isEmpty()) return

        coroutineScope {
            val gate = Semaphore(SUBTITLE_PROBE_CONCURRENCY)
            pending.map { raw ->
                async {
                    gate.acquire()
                    try {
                        val text = withTimeoutOrNull(SUBTITLE_PROBE_TIMEOUT_MS) {
                            catching { app.get(raw.url, timeout = 3, headers = subtitleProbeHeaders(raw)).text }
                                .getOrNull()
                        }
                        if (text.isNullOrBlank()) return@async
                        val tracks = SubtitleKit.fromMaster(ManifestKit.parseMaster(text, raw.url), raw.url)
                        FastStartCache.markSubtitlesProbed(raw.url)
                        if (tracks.isEmpty()) return@async
                        FastStartCache.putSubtitles(raw.url, tracks)
                        deliver(raw, tracks)
                    } finally {
                        gate.release()
                    }
                }
            }.awaitAll()
        }
    }

    private fun subtitleProbeHeaders(raw: RawStream): Map<String, String> =
        PlaybackHeaders.forStream(raw.referer, raw.extraHeaders)

    internal fun subtitleFileOf(
        serverName: String,
        track: SubtitleKit.Track,
        headers: Map<String, String> = emptyMap(),
    ): SubtitleFile {
        val canonical = LinkNaming.canonicalSubtitleName(track.language)
        val file = SubtitleFile(LinkNaming.taggedSubtitleName(canonical, serverName), track.url)
        if (headers.isNotEmpty()) file.headers = headers
        return file
    }


    internal fun speedRankMs(fetchMs: Long?, tagLabel: String): Double {
        if (fetchMs == null) return Double.MAX_VALUE
        val boost = when (LinkNaming.languageTag(tagLabel)) {
            "Hindi" -> 1.1
            "Multi" -> 1.05
            in ManifestKit.INDIAN_DUB_LANGUAGES.map { it.canonical } -> 1.05
            else -> 1.0
        }
        return fetchMs / boost
    }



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





        return resolveDefaultFallback(spec, embedUrl, referer, start)
    }

    internal suspend fun resolveDefaultFallback(
        spec: ServerSpec,
        embedUrl: String,
        referer: String,
        start: Long,
    ): List<RawStream> {
        if (spec.isJsonApi) {
            val result = resolveJsonApi(spec, embedUrl, referer)
            if (result.isNotEmpty()) { Reporting.okServer(spec, start, "json api", result.size); return result }
            Reporting.failServer(spec, "json api returned no source")
            return emptyList()
        }

        val rawText = withTimeoutOrNull((spec.timeoutSec - 2).coerceAtLeast(3) * 1000L) {
            catching {
                app.get(embedUrl, timeout = (spec.timeoutSec - 2).coerceAtLeast(3).toLong(), headers = okHeaders(referer)).text
            }.getOrNull()
        }
        if (rawText.isNullOrBlank()) { Reporting.failServer(spec, "embed fetch blank/timeout: $embedUrl"); return emptyList() }
        Log.d("IndStream", "${spec.id}: embed fetched, ${rawText.length}B")

        val (unwrapped, unwrappedUrl) = unwrapPages(rawText, embedUrl, spec.timeoutSec)
        if (unwrapped !== rawText) Log.d("IndStream", "${spec.id}: unwrapped to $unwrappedUrl, ${unwrapped.length}B")

        val direct = harvestUrls(unwrapped)
        if (direct.isNotEmpty()) {
            Log.d("IndStream", "${spec.id}: direct harvest found ${direct.size} urls")
            val result = direct.map { url ->
                val (label, h) = probeAudioHeight(url, referer)
                val dash = url.contains(".mpd", ignoreCase = true)
                RawStream(spec.id, spec.name, url, url.contains(".m3u8", ignoreCase = true) || dash, referer, h,
                    audioLabel = label, isDash = dash)
            }
            Reporting.okServer(spec, start, "direct harvest", result.size)
            return result
        } else {
            Log.d("IndStream", "${spec.id}: no direct urls in page")
        }

        val regLinks = mutableListOf<ExtractorLink>()
        val regSubs = java.util.Collections.synchronizedList(mutableListOf<SubtitleFile>())
        val regOk = catching {
            loadExtractor(url = embedUrl, referer = referer, subtitleCallback = { regSubs.add(it) }, callback = { regLinks.add(it) })
        }.getOrDefault(false)
        if (unwrappedUrl != embedUrl) {
            catching {
                loadExtractor(url = unwrappedUrl, referer = embedUrl, subtitleCallback = { regSubs.add(it) }, callback = { regLinks.add(it) })
            }
        }
        if (regLinks.isNotEmpty()) {
            Log.d("IndStream", "${spec.id}: extractor registry returned ${regLinks.size} links (outerOk=$regOk unwrapped=$unwrappedUrl)")
            val regTracks = regSubs.mapNotNull { file ->
                file.url.trim().takeIf { it.isNotBlank() }?.let { SubtitleKit.Track(file.lang, it) }
            }.distinctBy { it.url }
            val result = regLinks.map { link ->
                val (label, h) = probeAudioHeight(link.url, link.referer)
                val dash = link.type == ExtractorLinkType.DASH || link.url.contains(".mpd", ignoreCase = true)
                RawStream(spec.id, spec.name, link.url, link.type == ExtractorLinkType.M3U8 || dash, link.referer,
                    ManifestKit.maxQuality(link.quality, h),
                    audioLabel = label, isDash = dash, subtitles = regTracks)
            }
            Reporting.okServer(spec, start, "extractor registry", result.size)
            return result
        } else {
            Log.d("IndStream", "${spec.id}: extractor registry returned no links (outerOk=$regOk unwrapped=$unwrappedUrl)")
        }

        val jsUrls = harvestJsUrls(unwrapped)
        if (jsUrls.isNotEmpty()) {
            Log.d("IndStream", "${spec.id}: js harvest found ${jsUrls.size} urls")
            val result = jsUrls.map { url ->
                val (label, h) = probeAudioHeight(url, referer)
                val dash = url.contains(".mpd", ignoreCase = true)
                RawStream(spec.id, spec.name, url, url.contains(".m3u8", ignoreCase = true) || dash, referer, h,
                    audioLabel = label, isDash = dash)
            }
            Reporting.okServer(spec, start, "js config harvest", result.size)
            return result
        } else {
            Log.d("IndStream", "${spec.id}: no js harvest")
        }

        val videoSrc = harvestVideoSource(unwrapped, embedUrl)
        if (videoSrc != null) {
            Log.d("IndStream", "${spec.id}: video tag found: $videoSrc")
            val (label, h) = probeAudioHeight(videoSrc, referer)
            Reporting.okServer(spec, start, "video tag", 1)
            val dash = videoSrc.contains(".mpd", ignoreCase = true)
            return listOf(RawStream(spec.id, spec.name, videoSrc, videoSrc.contains(".m3u8", ignoreCase = true) || dash, referer, h,
                audioLabel = label, isDash = dash))
        } else {
            Log.d("IndStream", "${spec.id}: no video tag")
        }

        Reporting.failServer(spec, "no harvestable stream across full pipeline")
        return emptyList()
    }

    internal suspend fun probeAudioHeight(url: String, referer: String?): Pair<String, Int> {
        val isAdaptive = url.contains(".m3u8", ignoreCase = true) || url.contains(".mpd", ignoreCase = true)
        if (!isAdaptive) return "" to 0
        val text = withTimeoutOrNull(3000L) {
            catching { app.get(url, timeout = 3, headers = mapOf("Referer" to (referer ?: ""))).text }.getOrNull()
        } ?: return "" to 0
        val height = ManifestKit.bestHeightOf(text, url)
        val master = ManifestKit.parseMaster(text, url)
        val tracks = SubtitleKit.fromMaster(master, url)
        if (tracks.isNotEmpty()) FastStartCache.putSubtitles(url, tracks)
        FastStartCache.markSubtitlesProbed(url)
        val label = manifestAudioLabel(text)
        val langs = master?.audio?.map { r -> "lang=${r.language ?: "none"} name=${r.name}" }.orEmpty()
        Log.d("IndStream", "probeAudioHeight url=${url.take(80)} label=$label height=$height renditions=$langs")
        return label to height
    }

    internal fun probeAudioInlineHeight(manifestText: String?): Pair<String, Int> {
        if (manifestText.isNullOrBlank()) return "" to 0
        return manifestAudioLabel(manifestText) to ManifestKit.bestHeightOf(manifestText, "")
    }


    /** Kept for IndStreamPlugin; delegates to the MovieBox resolver's token store. */
    suspend fun prewarmMovieBoxToken(): String? = MovieBoxResolver.fetchMovieBoxBearer(forceRefresh = false)

    internal suspend fun probeServer(spec: ServerSpec): Boolean {
        // A provider is considered up when at least one of the sample titles
        // (2 movies + 1 series) returns streams; down only if all return nothing.
        val targets = if (spec.animeOnly) listOf(
            Triple(PROBE_ANIME_TMDB_ID.toInt(), null, "movie"),
            Triple(PROBE_ANIME_MOVIE2_TMDB_ID, null, "movie"),
            Triple(PROBE_ANIME_SERIES_TMDB_ID, null, "tv"),
        ) else listOf(
            Triple(PROBE_TMDB_ID.toInt(), PROBE_IMDB_ID, "movie"),
            Triple(PROBE_MOVIE2_TMDB_ID, PROBE_MOVIE2_IMDB_ID, "movie"),
            Triple(PROBE_SERIES_TMDB_ID, PROBE_SERIES_IMDB_ID, "tv"),
        )
        val budget = spec.timeoutSec.coerceIn(20, 70).toLong() * 1000L
        val probeSpec = spec.copy(recordHealth = false)
        for ((tmdbId, imdbId, type) in targets) {
            val season = if (type == "tv") 1 else 0
            val episode = if (type == "tv") 1 else 0
            val streams = withTimeoutOrNull(budget) {
                catching {
                    resolveOne(probeSpec, tmdbId, imdbId, type, season, episode)
                }.getOrNull()
            }
            // Up if at least one sample title returns streams.
            if (!streams.isNullOrEmpty()) return true
        }
        return false
    }

    private const val PROBE_TMDB_ID = "27205"
    private const val PROBE_IMDB_ID = "tt1375666"
    private const val PROBE_MOVIE2_TMDB_ID = 550
    private const val PROBE_MOVIE2_IMDB_ID = "tt0137523"
    private const val PROBE_SERIES_TMDB_ID = 1399
    private const val PROBE_SERIES_IMDB_ID = "tt0944947"
    private const val PROBE_ANIME_TMDB_ID = "129"
    private const val PROBE_ANIME_MOVIE2_TMDB_ID = 372058
    private const val PROBE_ANIME_SERIES_TMDB_ID = 31911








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




    internal fun heightHintOf(text: String): Int {
        HEIGHT_HINT.find(text)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        return when {
            text.contains("4k", true) || text.contains("2160", true) -> 2160
            text.contains("1440", true) -> 1440
            else -> 0
        }
    }

    private fun validMediaUrl(value: String): Boolean {
        val uri = runCatching { java.net.URI(value.trim()) }.getOrNull() ?: return false
        if (uri.scheme?.lowercase() !in setOf("http", "https")) return false
        val host = uri.host?.trim()?.trim('.') ?: return false
        return host.isNotEmpty() && host.contains('.')
    }

    private fun knownImageHls(raw: RawStream): Boolean {
        val u = raw.url.lowercase()
        return u.contains("proxy.vidbolt.xyz") ||
            u.contains("hanerix.com") ||
            u.contains("morencius.com") ||
            u.contains("dailytechdiscovery.cyou") ||
            (u.contains("hscow.com") && (u.contains("/myhls/") || u.contains("/hls_mps/")))
    }

    private suspend fun hlsLooksLikeImageOrAd(raw: RawStream, master: String?): Boolean {
        if (!raw.serverId.equals("multimovies", true) && !raw.serverId.equals("gdmirror", true)) return false
        if (raw.verified) return false
        if (knownImageHls(raw)) return true
        val headers = LinkedHashMap(raw.extraHeaders)
        if (!headers.keys.any { it.equals("Referer", true) } && !raw.referer.isNullOrBlank()) {
            headers["Referer"] = raw.referer
        }
        if (!headers.keys.any { it.equals("Origin", true) }) {
            PlaybackHeaders.originOf(raw.referer ?: headers.entries.firstOrNull { it.key.equals("Referer", true) }?.value)
                ?.let { headers["Origin"] = it }
        }
        val playlistText = master ?: fetchText(raw.url, raw.referer, 5, headers) ?: return true
        val playlist = ManifestKit.parseMaster(playlistText, raw.url) ?: return false
        val variant = playlist.variants.maxByOrNull { it.height } ?: return false
        val child = fetchText(variant.url, raw.referer, 5, headers) ?: return true
        val first = child.lineSequence().map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") } ?: return true
        if (isImageSegment(first)) return true
        val probe = withTimeoutOrNull(4_000L) {
            catching {
                val response = app.get(
                    first, timeout = 4,
                    headers = headers + ("Range" to "bytes=0-15"),
                )
                Triple(response.code, response.headers["Content-Type"].orEmpty(), response)
            }.getOrNull()
        } ?: return true
        val code = probe.first
        val type = probe.second.lowercase()
        if (code !in 200..299) return true
        return type.startsWith("image/") || type.contains("text/html") || type.contains("application/json")
    }

    private suspend fun resolveJsonApi(
        spec: ServerSpec,
        apiUrl: String,
        referer: String,
    ): List<RawStream> {
        Log.d("IndStream", "${spec.id}: jsonApi GET $apiUrl")
        val jsonText = withTimeoutOrNull((spec.timeoutSec - 2).coerceAtLeast(3) * 1000L) {
            catching {
                app.get(apiUrl, timeout = (spec.timeoutSec - 2).coerceAtLeast(3).toLong(), headers = okHeaders(referer)).text
            }.getOrNull()
        }
        if (jsonText.isNullOrBlank()) {
            Log.w("IndStream", "${spec.id}: no JSON response (timeout/HTTP error) from $apiUrl")
            return emptyList()
        }

        Log.d("IndStream", "${spec.id}: jsonApi response ${jsonText.length}B, preview=${safeSnippet(jsonText)}")

        val root = catching { org.json.JSONObject(jsonText) }.getOrElse {
            Log.w("IndStream", "${spec.id}: non-JSON response from $apiUrl (${jsonText.length}B, starts: ${safeSnippet(jsonText)})")
            return emptyList()
        }
        val source = root.optJSONObject("source") ?: run {
            val nullSource = root.isNull("source")
            Log.w("IndStream", "${spec.id}: missing \"source\" (${if (nullSource) "null -- id not known to this server" else "absent"}); root keys=${namesOf(root)}")
            return emptyList()
        }

        val out = mutableListOf<RawStream>()

        val masterUrl = source.optString("url").takeIf { it.isNotBlank() }
        val inlineManifest = source.optString("manifest").takeIf { it.isNotBlank() && it.contains("#EXT-X-STREAM-INF") }
        if (masterUrl != null || inlineManifest != null) {
            val url = masterUrl ?: ""
            val isHls = inlineManifest != null || url.contains(".m3u8", ignoreCase = true)
            val (label, height) = when {
                inlineManifest != null -> probeAudioInlineHeight(inlineManifest)
                isHls && url.isNotBlank() -> probeAudioHeight(url, referer)
                else -> "" to 0
            }
            out.add(RawStream(
                serverId = spec.id, serverName = spec.name,
                url = url, isM3u8 = isHls, referer = referer,
                qualityHint = height,
                audioLabel = label, inlineManifest = inlineManifest,
            ))
        }

        source.optJSONArray("qualities")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                val q = arr.optJSONObject(i) ?: return@mapNotNull null
                val qUrl = q.optString("url").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val qLabel = q.optString("quality").takeIf { it.isNotBlank() }
                val height = qLabel?.let { HEIGHT_NUM.find(it)?.groupValues?.get(1)?.toIntOrNull() } ?: 0
                val audio = listOf("language", "lang", "audio", "label", "title")
                    .mapNotNull { key -> q.optString(key).takeIf { it.isNotBlank() } }
                    .joinToString(", ")
                    .let { LinkNaming.languageLabel(it) }
                RawStream(
                    serverId = spec.id, serverName = spec.name,
                    url = qUrl, isM3u8 = false, referer = referer,
                    qualityHint = height,
                    audioPriority = if (audio == "Hindi") 4 else 0,
                    audioLabel = audio,
                )
            }.let { out.addAll(it) }
        }

        if (out.isEmpty()) {
            Log.w("IndStream", "${spec.id}: source present but carried no url/manifest/qualities; source keys=${namesOf(source)}")
        }
        return resolveSubtitleEndpoints(out, listOf(root), apiUrl, okHeaders(referer))
    }

    private suspend fun unwrapPages(html: String, baseUrl: String, timeoutSec: Int): Pair<String, String> {
        var curHtml = html; var curUrl = baseUrl
        repeat(MAX_UNWRAP) {
            val src = firstIframeUrl(curHtml) ?: return curHtml to curUrl
            val resolved = relUrl(curUrl, src)
            if (resolved == curUrl) return curHtml to curUrl
            curUrl = resolved
            val next = withTimeoutOrNull((timeoutSec - 2).coerceAtLeast(3) * 1000L) {
                catching { app.get(curUrl, timeout = (timeoutSec - 2).coerceAtLeast(3).toLong(), headers = okHeaders(curUrl)).text }.getOrNull()
            } ?: return curHtml to curUrl
            if (next.isBlank()) return curHtml to curUrl
            curHtml = next
        }
        return curHtml to curUrl
    }

    private fun firstIframeUrl(html: String): String? {
        val attrs = listOf("src", "data-src", "data-lazy-src", "data-litespeed-src", "data-iframe-src", "data-url", "data-video")
        for (frame in Jsoup.parse(html).select("iframe")) {
            for (attr in attrs) {
                val v = frame.attr(attr).trim()
                if (v.isEmpty()) continue
                if (v.equals("about:blank", ignoreCase = true) || v.startsWith("javascript:", ignoreCase = true)) continue
                if (!v.startsWith("http", ignoreCase = true) && !v.startsWith("//") && !v.startsWith("/")) continue
                return v
            }
        }
        return null
    }

    private fun harvestUrls(text: String?): List<String> {
        if (text.isNullOrBlank()) return emptyList()
        val n = text.replace("\\/", "/").replace("\\\"", "\"")
        return STREAM_REGEX.flatMap { r -> r.findAll(n).map { it.groupValues[0].trim('"', '\'') }.filter { it.startsWith("http") } }.distinct()
    }

    private fun harvestJsUrls(text: String?): List<String> {
        if (text.isNullOrBlank()) return emptyList()
        val n = text.replace("\\/", "/")
        val patterns = listOf(
            Regex("""["']?(?:file|url|src|hlsUrl|hls_source|streamUrl|stream_url|playUrl|play_url|file_url|source_url|videoUrl|video_url|stream)["']?\s*[:=]\s*["']([^"']+\.(?:m3u8|mp4)[^"']*)["']""", RegexOption.IGNORE_CASE),
            Regex("""sources\s*[:=]\s*\[\s*\{\s*["']?file["']?\s*[:=]\s*["']([^"']+\.(?:m3u8|mp4)[^"']*)["']""", RegexOption.IGNORE_CASE),
            Regex("""sources\s*[:=]\s*\[\s*\{\s*["']?(?:url|src|source)["']?\s*[:=]\s*["']([^"']+\.(?:m3u8|mp4)[^"']*)["']""", RegexOption.IGNORE_CASE),
            Regex("""["'](?:source|src)["']\s*[:=]\s*["']([^"']+\.(?:m3u8|mp4)[^"']*)["']""", RegexOption.IGNORE_CASE),
            Regex("""\.setup\s*\(\s*\{[^}]*?["']?file["']?\s*[:=]\s*["']([^"']+\.(?:m3u8|mp4)[^"']*)["']""", RegexOption.IGNORE_CASE),
        )
        return patterns.flatMap { p -> p.findAll(n).map { it.groupValues[1].trim() }.filter { it.startsWith("http") } }.distinct()
    }

    private fun harvestVideoSource(text: String, baseUrl: String): String? {
        val src = Jsoup.parse(text).selectFirst("video[src], video source[src], source[src]")?.attr("src")?.trim() ?: return null
        return relUrl(baseUrl, src).takeIf { it.startsWith("http") }
    }


    private val lastFarmProbeAt = java.util.concurrent.atomic.AtomicLong(0L)
    private const val FARM_REPROBE_COOLDOWN_MS = 15_000L

    object FastStartCache {
        private const val TTL_MS = 5 * 60 * 1000L
        private const val MAX_ENTRIES = 64
        private const val MAX_SUBTITLE_ENTRIES = 256
        private data class Entry(val streams: List<RawStream>, val expiresAt: Long)
        private val map = java.util.concurrent.ConcurrentHashMap<String, Entry>()
        private val subtitles = java.util.concurrent.ConcurrentHashMap<String, List<SubtitleKit.Track>>()
        private val subtitleProbes = java.util.concurrent.ConcurrentHashMap<String, Long>()

        fun key(tmdbId: Int, type: String, season: Int, episode: Int) = "$tmdbId|$type|$season|$episode"

        fun get(key: String): List<RawStream>? {
            val e = map[key] ?: return null
            if (System.currentTimeMillis() > e.expiresAt) { map.remove(key); return null }
            return e.streams
        }

        fun ageMs(key: String): Long {
            val e = map[key] ?: return -1L
            return (System.currentTimeMillis() - (e.expiresAt - TTL_MS)).coerceAtLeast(0)
        }

        fun put(key: String, streams: List<RawStream>) {
            if (streams.isEmpty()) return
            val now = System.currentTimeMillis()
            map.compute(key) { _, e ->
                val existing = e?.takeIf { now <= it.expiresAt }?.streams.orEmpty()
                // GD mirror tokens are single-use: issuing a new link invalidates the old one.
                val kept = if (streams.any { it.serverId.equals("gdmirror", true) }) {
                    existing.filterNot { it.serverId.equals("gdmirror", true) }
                } else existing
                Entry((kept + streams).distinctBy { it.url }, now + TTL_MS)
            }
            if (map.size > MAX_ENTRIES) {
                map.entries.removeIf { now > it.value.expiresAt }
                while (map.size > MAX_ENTRIES) {
                    map.entries.minByOrNull { it.value.expiresAt }
                        ?.let { map.remove(it.key) } ?: break
                }
            }
        }

        fun patchLabels(key: String, labels: Map<String, String>) {
            if (labels.isEmpty()) return
            val now = System.currentTimeMillis()
            map.computeIfPresent(key) { _, e ->
                if (now > e.expiresAt) e
                else Entry(
                    e.streams.map { s ->
                        labels[s.url]?.takeIf { it.isNotBlank() }?.let { s.copy(audioLabel = it) } ?: s
                    },
                    e.expiresAt,
                )
            }
        }

        fun patchManifests(key: String, manifests: Map<String, String>) {
            if (manifests.isEmpty()) return
            val now = System.currentTimeMillis()
            map.computeIfPresent(key) { _, e ->
                if (now > e.expiresAt) e
                else Entry(
                    e.streams.map { s ->
                        val text = manifests[s.url]?.takeIf { it.isNotBlank() }
                        if (text != null && s.inlineManifest.isNullOrBlank()) s.copy(inlineManifest = text) else s
                    },
                    e.expiresAt,
                )
            }
        }

        fun patchHeights(key: String, heights: Map<String, Int>) {
            if (heights.isEmpty()) return
            val now = System.currentTimeMillis()
            map.computeIfPresent(key) { _, e ->
                if (now > e.expiresAt) e
                else Entry(
                    e.streams.map { s ->
                        val h = heights[s.url] ?: return@map s
                        if (h > s.qualityHint) s.copy(qualityHint = h) else s
                    },
                    e.expiresAt,
                )
            }
        }

        fun subtitlesFor(url: String): List<SubtitleKit.Track> = subtitles[url].orEmpty()

        fun subtitlesProbed(url: String): Boolean {
            val at = subtitleProbes[url] ?: return false
            if (System.currentTimeMillis() - at > TTL_MS) {
                subtitleProbes.remove(url)
                return false
            }
            return true
        }

        fun markSubtitlesProbed(url: String) {
            if (url.isBlank()) return
            subtitleProbes[url] = System.currentTimeMillis()
            while (subtitleProbes.size > MAX_SUBTITLE_ENTRIES * 2) {
                val oldest = subtitleProbes.minByOrNull { it.value }?.key ?: break
                subtitleProbes.remove(oldest)
            }
        }

        fun putSubtitles(url: String, tracks: List<SubtitleKit.Track>) {
            if (url.isBlank() || tracks.isEmpty()) return
            subtitles[url] = tracks
            while (subtitles.size > MAX_SUBTITLE_ENTRIES) {
                val oldest = subtitles.keys.firstOrNull() ?: break
                subtitles.remove(oldest)
            }
        }
    }

    const val FAST_START_MAX_MS: Long = 45_000L

    const val LIVE_FILL_MS: Long = 90_000L
}
