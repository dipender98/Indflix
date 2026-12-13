package com.indstream.providers.bikiniflix

import android.util.Log
import com.indstream.Config
import com.indstream.catalog.ServerFarm
import com.indstream.providers.ProviderResolver
import com.indstream.providers.ResolveContext
import com.indstream.shared.RawStream
import com.indstream.util.HttpKit
import com.indstream.util.ManifestKit
import com.indstream.util.SubtitleKit
import com.indstream.util.catching
import com.indstream.util.fetchText

object BikiniflixResolver : ProviderResolver {

    override val id = "bikiniflix"
    override val needsEpisodeGuard = true
    override val missIsClean = true
    override val stageLabel = "bikiniflix api"
    override val missMessage = "bikiniflix returned no streams (soft miss, no breaker trip)"

    private const val ORIGIN = "https://bikiniflix.xyz"
    private const val MEDIA_BASE = "https://media.bikiniflix.xyz"

    internal data class BikiniAsset(
        val url: String,
        val captions: List<SubtitleKit.Track>,
    )

    internal fun bikiniAsset(jsonText: String?, base: String): BikiniAsset? {
        if (jsonText.isNullOrBlank()) return null
        val root = catching { org.json.JSONObject(jsonText) }.getOrNull() ?: return null
        val rawUrl = root.optString("url").trim()
        if (rawUrl.isBlank()) return null
        val captions = ArrayList<SubtitleKit.Track>()
        val arr = root.optJSONArray("captions") ?: root.optJSONArray("subtitles")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val cap = arr.optJSONObject(i) ?: continue
                val capUrl = cap.optString("url").trim()
                    .ifBlank { cap.optString("file").trim() }
                    .ifBlank { cap.optString("src").trim() }
                if (capUrl.isBlank()) continue
                val label = cap.optString("label").trim()
                val language = cap.optString("language").trim()
                    .ifBlank { label }
                    .ifBlank { cap.optString("lang").trim() }
                    .ifBlank { "Subtitle" }
                captions += SubtitleKit.Track(
                    language,
                    ManifestKit.resolveUrl(base, capUrl),
                    label,
                )
            }
        }
        return BikiniAsset(
            ManifestKit.resolveUrl(base, rawUrl),
            captions.distinctBy { it.url },
        )
    }

    override suspend fun resolve(ctx: ResolveContext): List<RawStream> {
        return try {
            val spec = ctx.spec
            val apiUrl = if (ctx.type == "movie") {
                ServerFarm.buildMovieUrl(spec, ctx.tmdbId.toString())
            } else {
                ServerFarm.buildTvUrl(spec, ctx.tmdbId.toString(), ctx.season, ctx.episode)
            }
            val watchReferer = if (ctx.type == "movie") {
                "$ORIGIN/watch/movie/${ctx.tmdbId}"
            } else {
                "$ORIGIN/watch/tv/${ctx.tmdbId}/${ctx.season}/${ctx.episode}"
            }
            val jsonText = fetchText(
                apiUrl,
                referer = watchReferer,
                timeoutSec = 12,
                headers = mapOf("Origin" to ORIGIN),
            )
            val asset = bikiniAsset(jsonText, MEDIA_BASE)
            if (asset == null) {
                Log.w("IndStream", "${spec.id}: no asset for ${ctx.type}/${ctx.tmdbId}")
                return emptyList()
            }
            val masterText = fetchText(asset.url, referer = "$ORIGIN/", timeoutSec = 10)
            val master = ManifestKit.parseMaster(masterText, asset.url)
            val height = master?.let { ManifestKit.bestHeight(it.variants) } ?: 0
            if (height in 1 until Config.MIN_HEIGHT) {
                Log.w("IndStream", "${spec.id}: best height ${height}p below minimum")
                return emptyList()
            }
            Log.d("IndStream", "${spec.id}: ${height}p for ${ctx.type}/${ctx.tmdbId}")
            listOf(
                RawStream(
                    serverId = spec.id,
                    serverName = spec.name,
                    url = asset.url,
                    isM3u8 = true,
                    referer = "$MEDIA_BASE/",
                    qualityHint = height,
                    audioLabel = master?.let { ManifestKit.audioLanguageLabel(it) }.orEmpty(),
                    inlineManifest = masterText?.takeIf { master != null },
                    extraHeaders = mapOf(
                        "User-Agent" to HttpKit.userAgent,
                        "Referer" to "$ORIGIN/",
                    ),
                    subtitles = (asset.captions + SubtitleKit.fromMaster(master, asset.url))
                        .distinctBy { it.url },
                )
            )
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (_: Throwable) {
            emptyList()
        }
    }
}
