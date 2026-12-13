package com.indstream.providers.cno

import android.util.Log
import com.indstream.Config
import com.indstream.catalog.ServerFarm
import com.indstream.providers.ProviderResolver
import com.indstream.providers.ResolveContext
import com.indstream.shared.RawStream
import com.indstream.util.HttpKit
import com.indstream.util.ManifestKit
import com.indstream.util.SubtitleKit
import com.indstream.util.fetchText

object CnoResolver : ProviderResolver {

    override val id = "cno"
    override val needsEpisodeGuard = true
    override val missIsClean = true
    override val stageLabel = "cno screen"
    override val missMessage = "cno returned no streams (soft miss, no breaker trip)"

    private const val ORIGIN = "https://beta.cno.to"

    internal fun cnoWatchUrl(type: String, tmdbId: Int, season: Int, episode: Int): String =
        if (type == "movie") "$ORIGIN/watch/movie/$tmdbId"
        else "$ORIGIN/watch/tv/$tmdbId/$season/$episode"

    internal fun cnoFetchHeaders(): Map<String, String> = mapOf(
        "x-anitv-peek" to "1",
        "Origin" to ORIGIN,
        "Sec-Fetch-Dest" to "empty",
        "Sec-Fetch-Mode" to "cors",
        "Sec-Fetch-Site" to "same-origin",
    )

    override suspend fun resolve(ctx: ResolveContext): List<RawStream> {
        return try {
            val spec = ctx.spec
            val masterUrl = if (ctx.type == "movie") {
                ServerFarm.buildMovieUrl(spec, ctx.tmdbId.toString())
            } else {
                ServerFarm.buildTvUrl(spec, ctx.tmdbId.toString(), ctx.season, ctx.episode)
            }
            val watchUrl = cnoWatchUrl(ctx.type, ctx.tmdbId, ctx.season, ctx.episode)
            fetchText(watchUrl, "$ORIGIN/", timeoutSec = 10)
            val masterText = fetchText(
                masterUrl,
                referer = watchUrl,
                timeoutSec = 12,
                headers = cnoFetchHeaders(),
            )
            if (masterText.isNullOrBlank()) {
                Log.w("IndStream", "${spec.id}: no response for ${ctx.type}/${ctx.tmdbId}")
                return emptyList()
            }
            val master = ManifestKit.parseMaster(masterText, masterUrl)
            if (master == null) {
                Log.w("IndStream", "${spec.id}: no master for ${ctx.type}/${ctx.tmdbId}")
                return emptyList()
            }
            val height = ManifestKit.bestHeight(master.variants)
            if (height in 1 until Config.MIN_HEIGHT) {
                Log.w("IndStream", "${spec.id}: best height ${height}p below minimum")
                return emptyList()
            }
            Log.d("IndStream", "${spec.id}: ${height}p for ${ctx.type}/${ctx.tmdbId}")
            listOf(
                RawStream(
                    serverId = spec.id,
                    serverName = spec.name,
                    url = masterUrl,
                    isM3u8 = true,
                    referer = "$ORIGIN/",
                    qualityHint = height,
                    audioLabel = ManifestKit.audioLanguageLabel(master).orEmpty(),
                    inlineManifest = masterText,
                    extraHeaders = cnoFetchHeaders() + mapOf(
                        "User-Agent" to HttpKit.userAgent,
                        "Referer" to watchUrl,
                    ),
                    subtitles = SubtitleKit.fromMaster(master, masterUrl),
                )
            )
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (_: Throwable) {
            emptyList()
        }
    }
}
