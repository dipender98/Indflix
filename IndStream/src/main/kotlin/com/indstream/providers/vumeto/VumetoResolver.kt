package com.indstream.providers.vumeto

import com.indstream.Config
import android.util.Log
import com.indstream.util.HttpKit
import com.indstream.util.LinkNaming
import com.indstream.util.ManifestKit
import com.indstream.shared.RawStream
import com.indstream.util.SubtitleKit
import com.indstream.util.catching
import com.indstream.util.fetchText
import com.indstream.util.heightHintOf
import kotlinx.coroutines.withTimeoutOrNull
import com.indstream.providers.ProviderResolver
import com.indstream.providers.ResolveContext

object VumetoResolver : ProviderResolver {

    override val id = "vumeto"
    override val needsEpisodeGuard = true
    override val missIsClean = true
    override val stageLabel = "vumeto resolve"
    override val missMessage = "vumeto returned no streams (soft miss, no breaker trip)"

    private const val ORIGIN = "https://player.vumeto.live"
    private const val PAGE_REFERER = "https://vumeto.live/"

    internal val PROVIDERS = listOf("uwu", "play4u", "cinelite-vault", "stream-library")

    private val SESSION_RE = Regex("""<meta name="vumeto-session" content="([^"]+)"""")

    internal fun vumetoSessionToken(html: String?): String? =
        html?.let { SESSION_RE.find(it)?.groupValues?.get(1) }?.takeIf { it.isNotBlank() }

    internal data class VumetoSource(
        val url: String,
        val quality: String,
        val language: String,
        val provider: String,
        val subtitles: List<SubtitleKit.Track>,
    )

    internal fun vumetoSources(jsonText: String?): List<VumetoSource> {
        if (jsonText.isNullOrBlank()) return emptyList()
        val root = catching { org.json.JSONObject(jsonText) }.getOrNull() ?: return emptyList()
        val arr = root.optJSONArray("sources") ?: return emptyList()
        val out = ArrayList<VumetoSource>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val rawUrl = o.optString("url").trim()
            if (rawUrl.isBlank()) continue
            val url = if (rawUrl.startsWith("http")) rawUrl else ORIGIN + rawUrl
            val subs = ArrayList<SubtitleKit.Track>()
            val subArr = o.optJSONArray("subtitles")
            if (subArr != null) {
                for (j in 0 until subArr.length()) {
                    val s = subArr.optJSONObject(j) ?: continue
                    val subUrl = s.optString("url").trim()
                    if (!subUrl.startsWith("http") && !subUrl.startsWith("/")) continue
                    val abs = if (subUrl.startsWith("http")) subUrl else ORIGIN + subUrl
                    subs += SubtitleKit.Track(
                        s.optString("label").trim().ifBlank { s.optString("lang").trim() }.ifBlank { "Subtitle" },
                        abs,
                        s.optString("label").trim(),
                    )
                }
            }
            out += VumetoSource(
                url = url,
                quality = o.optString("quality").trim(),
                language = o.optString("language").trim(),
                provider = o.optString("provider").trim(),
                subtitles = subs,
            )
        }
        return out
    }

    private fun sessionHeaders(token: String, page: String): Map<String, String> = mapOf(
        "X-Vumeto-Session" to token,
        "Origin" to ORIGIN,
        "Sec-Fetch-Dest" to "empty",
        "Sec-Fetch-Mode" to "cors",
        "Sec-Fetch-Site" to "same-origin",
        "Referer" to page,
    )

    override suspend fun resolve(ctx: ResolveContext): List<RawStream> {
        val spec = ctx.spec
        val page = if (ctx.type == "movie") "$ORIGIN/embed/movie/${ctx.tmdbId}"
        else "$ORIGIN/embed/tv/${ctx.tmdbId}/${ctx.season}/${ctx.episode}"
        val html = withTimeoutOrNull(12_000L) {
            catching { fetchText(page, PAGE_REFERER, timeoutSec = 12) }.getOrNull()
        } ?: run { Log.w("IndStream", "${spec.id}: embed page no response"); return emptyList() }
        val token = vumetoSessionToken(html) ?: run {
            Log.w("IndStream", "${spec.id}: no session on embed page")
            return emptyList()
        }
        val headers = sessionHeaders(token, page)
        val typeParam = if (ctx.type == "movie") "movie" else "tv"
        val query = buildString {
            append("type=").append(typeParam).append("&id=").append(ctx.tmdbId)
            if (ctx.type != "movie") append("&season=").append(ctx.season).append("&episode=").append(ctx.episode)
        }
        val out = LinkedHashMap<String, RawStream>()
        for (provider in PROVIDERS) {
            val jsonText = withTimeoutOrNull(10_000L) {
                catching {
                    fetchText("$ORIGIN/_player/resolve?$query&provider=$provider", page, timeoutSec = 10, headers = headers)
                }.getOrNull()
            } ?: continue
            for (src in vumetoSources(jsonText)) {
                if (out.containsKey(src.url)) continue
                val declared = heightHintOf(src.quality)
                if (declared in 1 until Config.MIN_HEIGHT) continue
                val masterText = withTimeoutOrNull(8_000L) {
                    catching { fetchText(src.url, page, timeoutSec = 8, headers = headers) }.getOrNull()
                }
                val master = ManifestKit.parseMaster(masterText, src.url)
                val height = master?.let { ManifestKit.bestHeight(it.variants) } ?: 0
                if (height in 1 until Config.MIN_HEIGHT) continue
                val audio = LinkNaming.languageLabel(src.language)
                    .ifBlank { master?.let { ManifestKit.audioLanguageLabel(it) }.orEmpty() }
                out[src.url] = RawStream(
                    serverId = spec.id, serverName = spec.name,
                    url = src.url, isM3u8 = true,
                    referer = page,
                    qualityHint = maxOf(declared, height),
                    audioPriority = when {
                        audio.contains(',') || audio == "Multi" -> 2
                        audio.startsWith("Hindi") -> 4
                        else -> 1
                    },
                    audioLabel = audio,
                    mediaLabel = src.provider,
                    inlineManifest = masterText?.takeIf { master != null },
                    extraHeaders = headers + ("User-Agent" to HttpKit.userAgent),
                    subtitles = (src.subtitles + SubtitleKit.fromMaster(master, src.url)).distinctBy { it.url },
                )
            }
        }
        if (out.isEmpty()) Log.w("IndStream", "${spec.id}: no sources for ${ctx.type}/${ctx.tmdbId}")
        else Log.d("IndStream", "${spec.id}: ${out.size} streams for ${ctx.type}/${ctx.tmdbId}")
        return out.values.toList()
    }
}
