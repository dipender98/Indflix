package com.indstream.shared

import android.util.Log
import com.indstream.util.FastStartCache
import com.indstream.util.FileHostKit
import com.indstream.util.catching
import com.indstream.util.manifestAudioLabel
import com.indstream.util.fetchText
import com.indstream.util.isImageSegment
import com.indstream.util.passesQualityFloor
import com.indstream.providers.ResolveSupport
import com.indstream.providers.addon.AddonResolver
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

import com.indstream.IndStream
import com.indstream.Settings
import com.indstream.catalog.HealthMonitor
import com.indstream.catalog.ServerFarm
import com.indstream.catalog.ServerIdType
import com.indstream.catalog.ServerSpec
import com.indstream.catalog.ServerSpeed
import com.indstream.catalog.ServerTier
import com.indstream.util.HttpKit
import com.indstream.util.LinkNaming
import com.indstream.util.LocalStreamBridge
import com.indstream.util.ManifestKit
import com.indstream.util.ManifestLanguageProxy
import com.indstream.util.PlaybackHeaders
import com.indstream.util.SubtitleKit

object StreamEngine {

    private const val PROBE_CONCURRENCY = 12
    private const val LIVENESS_CONCURRENCY = 12
    private const val SUBTITLE_PROBE_CONCURRENCY = 6
    private const val SUBTITLE_PROBE_TIMEOUT_MS = 2_500L

    private data class ResolveAttempt(
        val streams: List<RawStream>,
        val crash: Throwable? = null,
        val cleanMiss: Boolean = false,
    )

    private fun selectServers(tmdbId: Int, type: String, season: Int, episode: Int): List<ServerSpec> {
        val enabled = ServerFarm.allServers.filter { Settings.serverEnabled(it.id) }
        val healthy = enabled.filter { HealthMonitor.isHealthy(it.id) }
        Log.d("IndStream", "healthy: ${healthy.size}/$enabled enabled")
        val addon = listOfNotNull(AddonResolver.serverSpec())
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
                        if (dual && outcome != null && streams.isEmpty() && crashed == null && !cleanMiss) {
                            Log.w("IndStream", "${spec.id}: no streams (recording failure)")
                            if (spec.recordHealth) HealthMonitor.recordFailure(spec.id)
                        }
                        if (streams.isNotEmpty()) {
                            if (dual && spec.recordHealth) HealthMonitor.recordSuccess(spec.id)
                            Log.i("IndStream", "${spec.id}: LANDED ${streams.size} streams at " +
                                "${System.currentTimeMillis() - serverStart}ms")
                            onBatch(spec.id, streams)
                        }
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

    class EmitGuard {
        internal val urls = java.util.Collections.synchronizedSet(HashSet<String>())
        internal val qualities = java.util.Collections.synchronizedSet(HashSet<String>())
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
        guard: EmitGuard = EmitGuard(),
    ): Set<String> {
        val emitted = java.util.Collections.synchronizedSet(HashSet<String>())
        if (streams.isEmpty()) return emitted

        val uniqueStreams = streams.distinctBy { it.url }
        var liveSet = uniqueStreams.filterNot { FileHostKit.isImageOnlyHls(it.url) }
        if (!probeManifests) {
            val dead = withTimeoutOrNull(3000L) {
                val permits = Semaphore(LIVENESS_CONCURRENCY)
                coroutineScope {
                    uniqueStreams.filter { it.url.isNotBlank() && it.inlineManifest.isNullOrBlank() }
                        .map { raw ->
                            async {
                                permits.withPermit {
                                    HttpKit.aliveCheck(
                                        raw.url, raw.referer, raw.extraHeaders,
                                        strict = raw.strictLiveness,
                                    ).takeIf { it == false }?.let { raw.url }
                                }
                            }
                        }.awaitAll().filterNotNull()
                }
            }.orEmpty()
            if (dead.isNotEmpty()) {
                Log.i("IndStream", "replay liveness: dropped ${dead.size} dead cached url(s)")
                val deadSet = dead.toHashSet()
                liveSet = uniqueStreams.filter { it.url !in deadSet }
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
            val qualityHeights: List<Int> = emptyList(),
            val audioLanguages: List<String> = emptyList(),
            val playlist: ManifestKit.MasterPlaylist? = null,
        )
        val resolvedAll = java.util.Collections.synchronizedList(mutableListOf<ResolvedEmit>())
        val floorDroppedByServer = java.util.concurrent.ConcurrentHashMap<String, Int>()
        val emittedByServer = java.util.concurrent.ConcurrentHashMap<String, Int>()
        val emittedQualityKeys = HashSet<String>()
        val emittedContent = HashSet<String>()
        val emitMutex = kotlinx.coroutines.sync.Mutex()

        suspend fun tryEmit(r: ResolvedEmit) {
            if (r.imageOnly) return
            val raw = r.raw
            if (!passesQualityFloor(r.fullHeight)) {
                floorDroppedByServer.merge(raw.serverId, 1, Int::plus)
                return
            }
            val quality = r.fullHeight.takeIf { it > 0 }
                ?: LinkNaming.qualityHeight(raw.mediaLabel, raw.serverName)
                    .takeIf { it > 0 }
                ?: ManifestKit.resolutionFromUrl(raw.url)
            emitMutex.withLock {
                if (emitted.contains(raw.url)) return@withLock
                emittedByServer.merge(raw.serverId, 1, Int::plus)

                val linkHeaders = PlaybackHeaders.forStream(raw.referer, raw.extraHeaders)

                val isAdaptive = raw.isM3u8
                val linkType = if (raw.isDash) ExtractorLinkType.DASH
                else if (isAdaptive) ExtractorLinkType.M3U8
                else ExtractorLinkType.VIDEO

                val master = (r.masterText ?: raw.inlineManifest)?.takeIf { !raw.isDash && isAdaptive }
                val languages = r.audioLanguages.ifEmpty {
                    master?.let { ManifestLanguageProxy.declaredLanguages(it) }.orEmpty()
                }
                val audioTag = when {
                    languages.size == 1 -> languages.first()
                    languages.size > 1 -> languages.joinToString(", ")
                    else -> r.tagLabel
                }
                run emitOne@ {
                    // Play direct whenever the player can render the master; the loopback rewrite is
                    // only needed for audio groups that declare no LANGUAGE (no track to select).
                    val playUrl = if (master != null && ManifestLanguageProxy.needsLanguageRewrite(master)) {
                        ManifestLanguageProxy.urlFor(master, raw.url) ?: raw.url
                    } else raw.url
                    // Two embed routes can hand out the same CDN file with different tokens.
                    if (!emittedContent.add(raw.url.substringBefore('?').substringBefore('#'))) return@emitOne
                    // Same CDN at the same height with the same audio is the same choice for the
                    // viewer, whichever embed route or rotating subdomain produced it.
                    val qualityKey = quality.takeIf { it > 0 }?.let {
                        val host = FileHostKit.hostOf(raw.url).split('.').takeLast(2).joinToString(".")
                        "$host|$it|$audioTag"
                    }
                    if (qualityKey != null &&
                        (!emittedQualityKeys.add(qualityKey) || !guard.qualities.add(qualityKey))
                    ) return@emitOne
                    if (!emitted.add(playUrl) || !guard.urls.add(playUrl)) return@emitOne
                    val label = LinkNaming.displayName(
                        serverName = raw.serverName,
                        audioLabel = audioTag,
                        sizeLabel = raw.sizeLabel.takeIf { it.isNotBlank() },
                        mediaLabel = raw.mediaLabel.takeIf { it.isNotBlank() },
                        originalLang = originalLang,
                        hostLabel = LinkNaming.hostLabel(playUrl),
                        qualityLabel = if (quality > 0) null else LinkNaming.qualityLabel(r.qualityHeights),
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
                        source = sourceLabel,
                        name = label,
                        url = bridged, type = linkType,
                    ) {
                        referer = PlaybackHeaders.header(linkHeaders, "Referer").orEmpty()
                        this.quality = quality
                        this.headers = linkHeaders
                    })
                }
            }
        }

        val probePermits = Semaphore(PROBE_CONCURRENCY)
        coroutineScope {
            ranked.map { raw ->
                async {
                    probePermits.withPermit {
                        val r = when {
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
                                val playlist = ManifestKit.parseMaster(masterText, raw.url)
                                val h = (playlist?.let { ManifestKit.bestHeight(it.variants) }
                                    ?.takeIf { it > 0 } ?: raw.qualityHint).coerceAtLeast(0)
                                val tag = playlist?.let { ManifestKit.audioLanguageLabel(it) }
                                    .orEmpty()
                                    .ifBlank { raw.audioLabel }
                                val imageOnly = hlsLooksLikeImageOrAd(raw, masterText, playlist)
                                ResolvedEmit(
                                    raw = raw,
                                    fullHeight = h,
                                    tagLabel = tag,
                                    fetchMs = fetchMs,
                                    masterText = masterText,
                                    imageOnly = imageOnly,
                                    qualityHeights = playlist?.variants
                                        ?.map { ManifestKit.normalizeHeight(it.width, it.height) }
                                        .orEmpty(),
                                    audioLanguages = ManifestLanguageProxy.declaredLanguages(masterText.orEmpty()),
                                    playlist = playlist,
                                )
                            }
                            !raw.isM3u8 && probeManifests -> {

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
                                val tag = raw.audioLabel.ifBlank { LinkNaming.languageLabel(raw.mediaLabel) }
                                ResolvedEmit(raw, h, tag, fetchMs)
                            }
                            else -> {
                                var fullHeight = if (!raw.isM3u8 && raw.qualityHint <= 0) -1 else raw.qualityHint
                                if (raw.isM3u8 && fullHeight < 0) fullHeight = 0
                                val inline = raw.inlineManifest?.takeIf { raw.isM3u8 && !raw.isDash }
                                if (fullHeight <= 0 && !inline.isNullOrBlank()) {
                                    val h = ManifestKit.bestHeightOf(inline, raw.url).takeIf { it > 0 } ?: 0
                                    if (h > 0) fullHeight = h
                                }
                                val tagLabel = raw.audioLabel.ifBlank {
                                    manifestAudioLabel(inline).ifBlank { LinkNaming.languageLabel(raw.mediaLabel) }
                                }
                                ResolvedEmit(
                                    raw = raw,
                                    fullHeight = fullHeight,
                                    tagLabel = tagLabel,
                                    qualityHeights = ManifestKit.availableHeights(inline),
                                    audioLanguages = ManifestLanguageProxy.declaredLanguages(inline.orEmpty()),
                                )
                            }
                        }
                        resolvedAll.add(r)
                    }
                }
            }.awaitAll()
        }

        val verifiedServers = resolvedAll
            .filter { it.raw.verified && !it.imageOnly && passesQualityFloor(it.fullHeight) }
            .mapTo(HashSet()) { it.raw.serverName }
        val candidates = resolvedAll
            .filter { it.raw.verified || it.raw.serverName !in verifiedServers }
            .sortedWith(
                compareByDescending<ResolvedEmit> { it.raw.verified }
                    .thenBy { it.imageOnly }
                    .thenByDescending { it.fullHeight }
                    .thenBy { it.fetchMs ?: Long.MAX_VALUE }
            )
        for (r in candidates) tryEmit(r)

        val imageDropped = resolvedAll.count { it.imageOnly }
        if (imageDropped > 0) {
            Log.i("IndStream", "dropped $imageDropped image/ad HLS link(s)")
        }
        if (probeManifests) {
            if (onResolved != null) {
                val probed = resolvedAll
                    .filter { it.tagLabel.isNotBlank() && it.tagLabel != it.raw.audioLabel }
                    .associate { it.raw.url to it.tagLabel }
                if (probed.isNotEmpty()) onResolved(probed)
            }
            if (onManifest != null) {
                val manifests = HashMap<String, String>()
                for (r in resolvedAll) {
                    val text = r.masterText ?: continue
                    if (!r.raw.isM3u8 || r.raw.isDash) continue
                    val languages = r.audioLanguages.ifEmpty {
                        ManifestLanguageProxy.declaredLanguages(text)
                    }
                    if (languages.size <= 1) continue
                    manifests[r.raw.url] = text
                }
                if (manifests.isNotEmpty()) onManifest(manifests)
            }
            if (onHeight != null) {
                val heights = HashMap<String, Int>()
                for (r in resolvedAll) {
                    if (r.fullHeight > 0) heights[r.raw.url] = r.fullHeight
                }
                if (heights.isNotEmpty()) onHeight(heights)
            }
        }
        floorDroppedByServer.forEach { (sid, n) ->
            if ((emittedByServer[sid] ?: 0) == 0) {
                Log.i("IndStream", "$sid streams dropped by 720p floor ($n candidates, none =720p)")
            }
        }
        if (onSubtitle != null) {
            val playable = resolvedAll.filterNot { it.imageOnly }
            emitSubtitles(
                liveSet,
                playable.associate { it.raw.url to it.masterText },
                onSubtitle,
                playable.mapNotNull { r -> r.playlist?.let { r.raw.url to it } }.toMap(),
            )
        }
        return emitted
    }

    suspend fun cacheSubtitles(streams: List<RawStream>) {
        emitSubtitles(streams, emptyMap(), null)
    }

    suspend fun warmAudioLabels(streams: List<RawStream>, cacheKey: String) {
        val targets = streams
            .filter { it.url.isNotBlank() && (it.isM3u8 || it.isDash) }
            .distinctBy { it.url }
        if (targets.isEmpty()) return
        val labels = java.util.concurrent.ConcurrentHashMap<String, String>()
        val manifests = java.util.concurrent.ConcurrentHashMap<String, String>()
        val heights = java.util.concurrent.ConcurrentHashMap<String, Int>()
        coroutineScope {
            targets.map { raw ->
                async {
                    val text = fetchMasterText(raw)
                    if (!text.isNullOrBlank()) {
                        val playlist = if (raw.isDash) null else ManifestKit.parseMaster(text, raw.url)
                        val label = when {
                            raw.isDash -> manifestAudioLabel(text)
                            playlist != null -> ManifestKit.audioLanguageLabel(playlist).orEmpty()
                            else -> manifestAudioLabel(text)
                        }
                        label.takeIf { it.isNotBlank() }?.let { labels[raw.url] = it }
                        if (raw.isM3u8 && !raw.isDash &&
                            ManifestLanguageProxy.declaredLanguages(text).size > 1
                        ) {
                            manifests[raw.url] = text
                        }
                        val height = playlist?.let { ManifestKit.bestHeight(it.variants) }
                            ?: ManifestKit.bestHeightOf(text, raw.url)
                        height.takeIf { it > 0 }?.let { heights[raw.url] = it }
                    }
                }
            }.awaitAll()
        }
        FastStartCache.patchLabels(cacheKey, labels)
        FastStartCache.patchManifests(cacheKey, manifests)
        FastStartCache.patchHeights(cacheKey, heights)
    }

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
        playlists: Map<String, ManifestKit.MasterPlaylist> = emptyMap(),
    ) {
        if (streams.isEmpty()) return
        val uniqueStreams = streams.distinctBy { it.url }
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

        for (raw in uniqueStreams) {
            val inline = raw.inlineManifest ?: masterTexts[raw.url]
            val playlist = playlists[raw.url] ?: ManifestKit.parseMaster(inline, raw.url)
            val fromMaster = SubtitleKit.fromMaster(playlist, raw.url)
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

        val permits = Semaphore(SUBTITLE_PROBE_CONCURRENCY)
        coroutineScope {
            pending.map { raw ->
                async {
                    permits.withPermit {
                        val text = withTimeoutOrNull(SUBTITLE_PROBE_TIMEOUT_MS) {
                            catching {
                                app.get(raw.url, timeout = 3, headers = subtitleProbeHeaders(raw)).text
                            }.getOrNull()
                        }
                        if (text.isNullOrBlank()) return@withPermit
                        val tracks = SubtitleKit.fromMaster(ManifestKit.parseMaster(text, raw.url), raw.url)
                        FastStartCache.markSubtitlesProbed(raw.url)
                        if (tracks.isEmpty()) return@withPermit
                        FastStartCache.putSubtitles(raw.url, tracks)
                        deliver(raw, tracks)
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
    ): List<RawStream> = ResolveSupport.resolveOne(spec, tmdbId, imdbId, type, season, episode, keyType)

    internal suspend fun probeServer(spec: ServerSpec): Boolean {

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

    private fun validMediaUrl(value: String): Boolean {
        val uri = runCatching { java.net.URI(value.trim()) }.getOrNull() ?: return false
        if (uri.scheme?.lowercase() !in setOf("http", "https")) return false
        val host = uri.host?.trim()?.trim('.') ?: return false
        return host.isNotEmpty() && host.contains('.')
    }

    private suspend fun hlsLooksLikeImageOrAd(
        raw: RawStream,
        master: String?,
        parsed: ManifestKit.MasterPlaylist? = null,
    ): Boolean {
        if (!raw.verifyHlsContent) return false
        if (raw.verified) return false
        if (FileHostKit.isImageOnlyHls(raw.url)) return true
        val headers = LinkedHashMap(raw.extraHeaders)
        if (!headers.keys.any { it.equals("Referer", true) } && !raw.referer.isNullOrBlank()) {
            headers["Referer"] = raw.referer
        }
        if (!headers.keys.any { it.equals("Origin", true) }) {
            PlaybackHeaders.originOf(raw.referer ?: headers.entries.firstOrNull { it.key.equals("Referer", true) }?.value)
                ?.let { headers["Origin"] = it }
        }
        val playlist = parsed ?: run {
            val playlistText = master ?: fetchText(raw.url, raw.referer, 5, headers) ?: return true
            ManifestKit.parseMaster(playlistText, raw.url)
        } ?: return false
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

    private val lastFarmProbeAt = java.util.concurrent.atomic.AtomicLong(0L)
    private const val FARM_REPROBE_COOLDOWN_MS = 15_000L

    const val FAST_START_MAX_MS: Long = 45_000L

    const val LIVE_FILL_MS: Long = 90_000L
}
