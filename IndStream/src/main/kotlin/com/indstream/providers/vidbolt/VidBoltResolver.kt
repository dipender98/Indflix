package com.indstream.providers.vidbolt

import com.indstream.Config

import android.util.Log
import com.indstream.util.HttpKit
import com.indstream.util.LinkNaming
import com.indstream.util.ManifestKit
import com.indstream.shared.RawStream
import com.indstream.catalog.ServerFarm
import com.indstream.util.SubtitleKit
import com.indstream.util.catching
import com.indstream.util.fetchText
import com.indstream.util.manifestAudioLabel
import com.indstream.util.heightHintOf

import com.indstream.providers.ProviderResolver
import com.indstream.providers.ResolveContext

object VidBoltResolver : ProviderResolver {

    override val id = "vidbolt"
    override val needsEpisodeGuard = true
    override val missIsClean = true
    override val stageLabel = "vidbolt api"
    override val missMessage = "vidbolt returned no streams (soft miss, no breaker trip)"

    private const val VIDBOLT_ORIGIN = "https://vidbolt.xyz"
    internal val VIDBOLT_SERVERS = listOf("orion", "callisto", "vega", "quantum", "quasar")

    internal val TOKEN_RE = Regex("""__vbTok\s*=\s*"([^"]+)"""")

    internal fun vidboltToken(pageHtml: String?): String? =
        pageHtml?.let { TOKEN_RE.find(it)?.groupValues?.get(1) }
            ?.takeIf { it.isNotBlank() }

    private val EMBED_HEADERS = mapOf(
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.9",
        "Sec-Fetch-Dest" to "iframe",
        "Sec-Fetch-Mode" to "navigate",
        "Sec-Fetch-Site" to "same-origin",
        "Upgrade-Insecure-Requests" to "1",
    )

    private fun apiHeaders(token: String?): Map<String, String> {
        val h = LinkedHashMap<String, String>()
        h["Accept"] = "*/*"
        h["Accept-Language"] = "en-US,en;q=0.9"
        h["Sec-Fetch-Dest"] = "empty"
        h["Sec-Fetch-Mode"] = "cors"
        h["Sec-Fetch-Site"] = "same-origin"
        if (!token.isNullOrBlank()) h["X-VB-Token"] = token
        return h
    }

    internal data class VidboltSource(
        val url: String,
        val kind: String,
        val quality: String,
        val language: String,
        val label: String,
        val master: String,
    )

    internal fun vidboltSources(jsonText: String): List<VidboltSource> {
        val root = catching { org.json.JSONObject(jsonText) }.getOrNull() ?: return emptyList()
        val stream = root.optJSONObject("stream") ?: return emptyList()
        val sources = stream.optJSONArray("sources") ?: return emptyList()
        val out = ArrayList<VidboltSource>(sources.length())
        for (i in 0 until sources.length()) {
            val src = sources.optJSONObject(i) ?: continue
            val url = src.optString("url").trim()
            if (!url.startsWith("http")) continue
            out += VidboltSource(
                url = url,
                kind = src.optString("kind"),
                quality = src.optString("quality"),
                language = src.optString("language"),
                label = src.optString("label"),
                master = src.optString("master"),
            )
        }
        return out
    }

    override suspend fun resolve(ctx: ResolveContext): List<RawStream> {
        val spec = ctx.spec
        val tmdbId = ctx.tmdbId
        val type = ctx.type
        val season = ctx.season
        val episode = ctx.episode
        val origin = VIDBOLT_ORIGIN
        val api = if (type == "movie") ServerFarm.buildMovieUrl(spec, tmdbId.toString())
        else ServerFarm.buildTvUrl(spec, tmdbId.toString(), season, episode)
        val embed = if (type == "movie") "$origin/movie/$tmdbId"
        else "$origin/tv/$tmdbId/$season/$episode"
        val token = vidboltToken(fetchText(embed, "$origin/", timeoutSec = 8, headers = EMBED_HEADERS))
        val apiHeaders = apiHeaders(token)
        val payloads = ArrayList<String>(VIDBOLT_SERVERS.size)
        val first = fetchText(api, embed, timeoutSec = 8, headers = apiHeaders)
        if (first != null && vidboltSources(first).isNotEmpty()) payloads += first
        if (payloads.isEmpty()) {
            val deadline = System.currentTimeMillis() + 15_000L
            for (server in VIDBOLT_SERVERS) {
                if (System.currentTimeMillis() >= deadline) break
                val text = fetchText("$api&only=$server", embed, timeoutSec = 6, headers = apiHeaders) ?: continue
                if (vidboltSources(text).isNotEmpty()) payloads += text
            }
        }
        if (payloads.isEmpty()) {
            Log.w("VidBolt", "no sources for $type/$tmdbId")
            return emptyList()
        }
        val out = LinkedHashMap<String, RawStream>()
        for (payload in payloads) {
            for (src in vidboltSources(payload)) {
                if (out.containsKey(src.url)) continue
                val master = src.master.takeIf { it.contains("#EXTM3U") || it.contains("<MPD", true) }
                val playlist = ManifestKit.parseMaster(master, src.url)
                val manifestDash = master?.contains("<MPD", ignoreCase = true) == true
                val height = heightHintOf(src.quality).takeIf { it > 0 }
                    ?: ManifestKit.bestHeightOf(master, src.url)
                if (height in 1 until Config.MIN_HEIGHT) continue
                val audioRaw = src.language.takeUnless { it.contains("sub", true) }.orEmpty()
                val audioLabel = LinkNaming.languageLabel(audioRaw)
                    .ifBlank { manifestAudioLabel(master) }
                val isDash = manifestDash || src.kind.equals("dash", true) || src.url.contains(".mpd", true)
                out[src.url] = RawStream(
                    serverId = spec.id, serverName = spec.name,
                    url = src.url,
                    isM3u8 = src.kind.equals("hls", true) || src.url.contains(".m3u8", true) || isDash,
                    isDash = isDash,
                    referer = "$origin/",
                    qualityHint = height,
                    audioPriority = when {
                        audioLabel.contains(',') || audioLabel == "Multi" -> 2
                        audioLabel.startsWith("Hindi") -> 4
                        else -> 1
                    },
                    audioLabel = audioLabel,
                    mediaLabel = src.label.ifBlank { src.quality },
                    inlineManifest = master,
                    extraHeaders = mapOf("User-Agent" to HttpKit.userAgent, "Referer" to "$origin/"),
                    subtitles = playlist?.let { SubtitleKit.fromMaster(it, src.url) }.orEmpty(),
                )
            }
        }
        Log.d("VidBolt", "parsed ${out.size} streams for $type/$tmdbId")
        return out.values.toList()
    }
}
