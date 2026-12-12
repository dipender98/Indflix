package com.indstream.providers.netmirror

import android.util.Log
import com.indstream.shared.CleanMissException
import com.indstream.util.LinkNaming
import com.indstream.util.ManifestKit
import com.indstream.shared.RawStream
import com.indstream.util.catching
import com.indstream.util.namesOf
import com.indstream.util.okHeaders
import com.indstream.util.withJsonSubtitles
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

import com.indstream.providers.ProviderResolver
import com.indstream.providers.ResolveContext

object NetMirrorResolver : ProviderResolver {

    override val id = "netmirror"
    override val needsEpisodeGuard = false
    override val missIsClean = false
    override val stageLabel = "netmirror api"
    override val missMessage = "netmirror returned no streams"

    override suspend fun resolve(ctx: ResolveContext): List<RawStream> {
        val spec = ctx.spec
        val tmdbId = ctx.tmdbId
        val type = ctx.type
        val season = ctx.season
        val episode = ctx.episode
        if (type != "movie" && (season <= 0 || episode <= 0)) return emptyList()
        return catching { resolveNetmirrorDirect(spec, tmdbId, type, season, episode) }
            .getOrElse { err ->
                if (err is CleanMissException) throw err
                Log.w("NetMirror", "primary failed: ${err.javaClass.simpleName}")
                emptyList()
            }
    }

    private suspend fun resolveNetmirrorDirect(
        spec: com.indstream.catalog.ServerSpec,
        tmdbId: Int?,
        type: String,
        season: Int,
        episode: Int,
    ): List<RawStream> {
        val id = tmdbId?.toString() ?: return emptyList()
        val playReferer = "https://videodownloader.site/"
        val base = spec.referer?.trimEnd('/')?.takeIf { it.startsWith("http") } ?: return emptyList()
        val headers = okHeaders("$base/")
        val tvParams = if (type == "tv") "&se=$season&ep=$episode" else ""
        var etToken = ""

        suspend fun refreshEt() {
            val watch = if (type == "tv") {
                "$base/watch-tmdb/$id?type=tv&se=$season&ep=$episode"
            } else {
                "$base/watch-tmdb/$id?type=movie"
            }
            val html = withTimeoutOrNull(10_000L) {
                catching { app.get(watch, timeout = 10, headers = headers).text }.getOrNull()
            }
            embedTokenOf(html).takeIf { it.isNotBlank() }?.let { etToken = it }
        }

        suspend fun fetchEmbed(dub: String?, dubdp: String?): org.json.JSONObject? {
            val query = buildString {
                if (type == "tv") append("?type=tv").append(tvParams)
                else append("?type=movie")
                if (dub != null) { append("&dub=").append(dub); append("&dubdp=").append(dubdp) }
                if (etToken.isNotBlank()) {
                    append("&et=").append(java.net.URLEncoder.encode(etToken, "UTF-8"))
                }
            }
            repeat(2) { attempt ->
                val jsonText = withTimeoutOrNull(12_000L) {
                    catching {
                        app.get("$base/api/embed-tmdb/$id$query",
                            timeout = 12, headers = headers).text
                    }.getOrNull()
                }
                if (jsonText != null) {
                    val obj = catching { org.json.JSONObject(jsonText) }.getOrNull()
                    if (obj != null) return obj
                }
                if (attempt == 0) delay(400L)
            }
            return null
        }

        fun streamsOf(root: org.json.JSONObject?, label: String?): List<RawStream> {
            if (root == null || !root.optBoolean("ok", false)) return emptyList()
            val out = mutableListOf<RawStream>()
            val arr = root.optJSONArray("streams")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val url = o.optString("url").takeIf { it.isNotBlank() && it.startsWith("http") } ?: continue
                    out += RawStream(
                        serverId = spec.id, serverName = spec.name,
                        url = url, isM3u8 = false, referer = playReferer,
                        qualityHint = o.optInt("resolution", 0),
                        audioLabel = label ?: "",
                    )
                }
            }
            if (out.isEmpty()) {
                root.optString("mp4").takeIf { it.isNotBlank() && it.startsWith("http") }?.let { u ->
                    out += RawStream(
                        serverId = spec.id, serverName = spec.name,
                        url = u, isM3u8 = false, referer = playReferer,
                        qualityHint = root.optInt("resolution", 0),
                        audioLabel = label ?: "",
                    )
                }
            }
            return withJsonSubtitles(out, root, base)
        }

        refreshEt()
        val (defaultRoot, vText) = coroutineScope {
            val rootA = async { fetchEmbed(null, null) }
            val varsA = async {
                var text: String? = null
                val vQuery = if (type == "tv") "?se=$season&ep=$episode" else ""
                for (attempt in 0 until 2) {
                    text = withTimeoutOrNull(6_000L) {
                        catching {
                            app.get("$base/api/variants-tmdb/$type/$id$vQuery",
                                timeout = 6, headers = headers).text
                        }.getOrNull()
                    }
                    if (text != null) break
                    if (attempt == 0) delay(300L)
                }
                text
            }
            rootA.await() to varsA.await()
        }
        var defaultRootFinal = defaultRoot
        if (defaultRootFinal?.optBoolean("needToken", false) == true) {
            refreshEt()
            defaultRootFinal = fetchEmbed(null, null)
        }
        val defaultStreams = streamsOf(defaultRootFinal, null)

        val dubList = catching {
            org.json.JSONObject(vText ?: return@catching emptyList()).optJSONArray("variants").let { arr ->
                (0 until (arr?.length() ?: 0)).mapNotNull { i ->
                    val v = arr?.optJSONObject(i) ?: return@mapNotNull null
                    val lang = v.optString("language")
                    val sid = v.optString("dubSubjectId")
                    val dp = v.optString("detailPath")
                    val label = netmirrorDubLabel(lang, v.optBoolean("isOriginal", false))
                    if (sid.isNotBlank() && dp.isNotBlank()) Triple(sid, dp, label ?: "") else null
                }
            }
        }.getOrDefault(emptyList())
        val seen = HashSet<String>()
        val dubs = coroutineScope {
            dubList.filter { (sid, _, _) -> seen.add(sid) }.take(12)
                .map { (sid, dp, lang) ->
                    async {
                        catching { streamsOf(fetchEmbed(sid, dp), lang) }.getOrDefault(emptyList())
                    }
                }.awaitAll().flatten()
        }

        val byFile = LinkedHashMap<String, RawStream>()
        for (st in defaultStreams + dubs) {
            val key = st.url.substringBefore("?")
            val prev = byFile[key]
            when {
                prev == null -> byFile[key] = st
                prev.audioLabel.isBlank() && st.audioLabel.isNotBlank() -> byFile[key] = st
            }
        }
        val out = ArrayList<RawStream>(byFile.size)
        out += byFile.values
        if (out.isEmpty()) {
            if (defaultRootFinal == null) {
                Log.w("NetMirror", "no API response for $id ($type)")
                return emptyList()
            }
            if (!defaultRootFinal.optBoolean("ok", false)) {
                throw CleanMissException("netmirror: not mirrored (ok=false) for $id")
            }
            Log.w("NetMirror", "ok=true but no stream urls; keys=${namesOf(defaultRootFinal)}")
            return emptyList()
        }
        Log.d("NetMirror",
            "default=${defaultStreams.size} dubs=[${dubs.map { it.audioLabel }.filter { it.isNotBlank() }.distinct()}]")
        out.sortByDescending { it.qualityHint }
        return out
    }

    internal fun embedTokenOf(html: String?): String =
        html?.let { DATA_ET.find(it)?.groupValues?.get(1) }.orEmpty()

    private val DATA_ET = Regex("data-et=\"([^\"]+)\"")

    internal fun netmirrorDubLabel(language: String?, isOriginal: Boolean): String? {
        if (isOriginal) return "Original"
        val raw = language?.trim().orEmpty()
        if (raw.isBlank()) return null
        val m = Regex("""^(.*\S)\s+(?:dub|sub)$""", RegexOption.IGNORE_CASE)
            .find(raw)?.groupValues?.get(1)?.trim().orEmpty()
        val base = if (m.isNotBlank()) m else raw
        if (base.equals("english", true) || base.equals("eng", true) || base.equals("en", true)) return "English"
        ManifestKit.INDIAN_DUB_LANGUAGES.firstOrNull { d ->
            d.canonical.equals(base, ignoreCase = true) || d.names.any { it.equals(base, ignoreCase = true) }
        }?.canonical?.let { return it }

        return LinkNaming.languageNameOrNull(base)
    }
}
