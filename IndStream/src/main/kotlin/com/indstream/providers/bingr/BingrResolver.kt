package com.indstream.providers.bingr

import com.indstream.Config
import android.util.Log
import com.indstream.util.ManifestKit
import com.indstream.shared.RawStream
import com.indstream.util.SubtitleKit
import com.indstream.util.catching
import com.indstream.util.fetchText
import kotlinx.coroutines.withTimeoutOrNull
import com.indstream.providers.ProviderResolver
import com.indstream.providers.ResolveContext

object BingrResolver : ProviderResolver {

    override val id = "bingr"
    override val needsEpisodeGuard = true
    override val missIsClean = true
    override val stageLabel = "bingr watch"
    override val missMessage = "bingr returned no streams (soft miss, no breaker trip)"

    private const val ORIGIN = "https://bingr.st"

    private val M3U8_RE = Regex("""https?://[^\s"'<>\\]+\.m3u8[^\s"'<>\\]*""", RegexOption.IGNORE_CASE)

    internal fun bingrMasterUrls(html: String?): List<String> {
        if (html.isNullOrBlank()) return emptyList()
        val text = html.replace("\\/", "/")
            .replace("\\u0026", "&")
            .replace("\\u003d", "=")
            .replace("\\u003f", "?")
        val found = M3U8_RE.findAll(text).map { it.value.trim() }
            .filter { it.startsWith("http") }
            .distinct()
            .toList()
        return found.sortedWith(compareByDescending { u ->
            when {
                u.contains("rousav.tech", true) -> 2
                u.contains("/media/", true) || u.contains("/tvshows/", true) -> 1
                else -> 0
            }
        })
    }

    override suspend fun resolve(ctx: ResolveContext): List<RawStream> {
        val spec = ctx.spec
        val page = if (ctx.type == "movie") "$ORIGIN/watch/movie/${ctx.tmdbId}"
        else "$ORIGIN/watch/tv/${ctx.tmdbId}/${ctx.season}/${ctx.episode}"
        val html = withTimeoutOrNull(12_000L) {
            catching { fetchText(page, "$ORIGIN/", timeoutSec = 12) }.getOrNull()
        } ?: run { Log.w("IndStream", "${spec.id}: watch page no response"); return emptyList() }
        val masterUrl = bingrMasterUrls(html).firstOrNull() ?: run {
            Log.w("IndStream", "${spec.id}: no master in watch page")
            return emptyList()
        }
        val masterText = withTimeoutOrNull(8_000L) {
            catching { fetchText(masterUrl, page, timeoutSec = 8) }.getOrNull()
        }
        val master = ManifestKit.parseMaster(masterText, masterUrl)
        val height = master?.let { ManifestKit.bestHeight(it.variants) } ?: 0
        if (height in 1 until Config.MIN_HEIGHT) {
            Log.w("IndStream", "${spec.id}: best height ${height}p below minimum")
            return emptyList()
        }
        Log.d("IndStream", "${spec.id}: ${height}p for ${ctx.type}/${ctx.tmdbId}")
        return listOf(
            RawStream(
                serverId = spec.id, serverName = spec.name,
                url = masterUrl, isM3u8 = true,
                referer = "$ORIGIN/",
                qualityHint = height,
                audioLabel = master?.let { ManifestKit.audioLanguageLabel(it) }.orEmpty(),
                inlineManifest = masterText?.takeIf { master != null },
                subtitles = SubtitleKit.fromMaster(master, masterUrl),
            )
        )
    }
}
