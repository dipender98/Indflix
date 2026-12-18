package com.indstream.providers.vidly

import com.indstream.Config

import android.util.Log
import com.indstream.util.HttpKit
import com.indstream.util.ManifestKit
import com.indstream.shared.RawStream
import com.indstream.catalog.ServerFarm
import com.indstream.catalog.ServerSpec
import com.indstream.util.SubtitleKit
import com.indstream.util.catching
import com.indstream.util.fetchText
import com.indstream.util.okHeaders
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

import com.indstream.providers.ProviderResolver
import com.indstream.providers.ResolveContext

object VidlyResolver : ProviderResolver {

    override val id = "vidly"
    override val needsEpisodeGuard = true
    override val missIsClean = true
    override val stageLabel = "vidly embed"
    override val missMessage = "vidly returned no streams (soft miss, no breaker trip)"

    private const val SEAL_KEY = "vY7#qL2!mZ9@wK4\$"

    override suspend fun resolve(ctx: ResolveContext): List<RawStream> {
        val spec = ctx.spec
        val tmdbId = ctx.tmdbId
        val type = ctx.type
        val season = ctx.season
        val episode = ctx.episode
        val origin = spec.referer?.trimEnd('/')?.takeIf { it.startsWith("http") }
            ?: "https://vidly.pro"
        return try {
            val page = if (type == "movie") ServerFarm.buildMovieUrl(spec, tmdbId.toString())
            else ServerFarm.buildTvUrl(spec, tmdbId.toString(), season, episode)
            val html = withTimeoutOrNull(12_000L) {
                catching { app.get(page, timeout = 12, headers = okHeaders("$origin/")).text }.getOrNull()
            } ?: run { Log.w("Vidly", "embed no response"); return emptyList() }

            val payload = unsealPayload(sealedOf(html))
            val token = pageTokenOf(html).orEmpty()
            val servers = serverIdsOf(payload)
            var streams = if (payload != null && token.isNotBlank() && servers.isNotEmpty()) {
                val perServer = coroutineScope {
                    servers.map { serverId ->
                        async { catching { sourcesFor(spec, origin, page, token, serverId, type, tmdbId, season, episode) }.getOrDefault(emptyList()) }
                    }.awaitAll()
                }
                perServer.flatten().distinctBy { it.url }
            } else {
                emptyList()
            }
            if (streams.isEmpty() && token.isNotBlank()) {
                // The embed page may carry no sealed payload; the sources endpoint
                // without a provider returns the default server's sealed payload.
                val root = catching {
                    sourcesRoot(spec, origin, page, token, null, type, tmdbId, season, episode)
                }.getOrNull()
                val own = streamsOf(root, spec, origin)
                val ownId = root?.optJSONObject("provider")?.optString("id")?.trim().orEmpty()
                val extraIds = serverIdsOf(root).filter { it != ownId }
                val extra = if (extraIds.isEmpty()) emptyList() else coroutineScope {
                    extraIds.map { serverId ->
                        async { catching { sourcesFor(spec, origin, page, token, serverId, type, tmdbId, season, episode) }.getOrDefault(emptyList()) }
                    }.awaitAll()
                }.flatten()
                streams = (own + extra).distinctBy { it.url }
            }
            if (streams.isEmpty()) {
                streams = vidlyStreams(html).take(4).map { url ->
                    RawStream(
                        serverId = spec.id, serverName = spec.name, url = url, isM3u8 = true,
                        referer = "$origin/",
                        extraHeaders = mapOf("User-Agent" to HttpKit.userAgent, "Referer" to "$origin/"),
                    )
                }
            }
            if (streams.isEmpty()) {
                Log.w("Vidly", "no streams for $type/$tmdbId")
                return emptyList()
            }
            val enriched = coroutineScope {
                streams.map { raw ->
                    async { enrich(origin, raw) }
                }.awaitAll()
            }.filterNotNull()
            Log.d("Vidly", "parsed ${enriched.size} streams for $type/$tmdbId")
            enriched.distinctBy { it.url }
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            Log.w("Vidly", "resolve failed: ${t.javaClass.simpleName}: ${t.message}")
            emptyList()
        }
    }

    private suspend fun sourcesFor(
        spec: ServerSpec,
        origin: String,
        page: String,
        token: String,
        serverId: String,
        type: String,
        tmdbId: Int,
        season: Int,
        episode: Int,
    ): List<RawStream> = streamsOf(
        sourcesRoot(spec, origin, page, token, serverId, type, tmdbId, season, episode),
        spec,
        origin,
    )

    private suspend fun sourcesRoot(
        spec: ServerSpec,
        origin: String,
        page: String,
        token: String,
        serverId: String?,
        type: String,
        tmdbId: Int,
        season: Int,
        episode: Int,
    ): JSONObject? {
        fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
        val query = buildString {
            append("?kind=").append(type)
            if (!serverId.isNullOrBlank()) append("&provider=").append(enc(serverId))
            append("&t=").append(enc(token))
            append("&tmdb=").append(tmdbId)
            if (type == "tv") {
                append("&s=").append(season)
                append("&e=").append(episode)
            }
        }
        val url = "$origin/api/sources$query"
        repeat(2) { attempt ->
            val res = withTimeoutOrNull(10_000L) {
                catching { app.get(url, timeout = 10, headers = okHeaders(page)) }.getOrNull()
            } ?: return null
            when {
                res.code == 503 && attempt == 0 -> delay(1500L)
                res.code !in 200..299 -> return null
                else -> return unsealPayload(res.text)
            }
        }
        return null
    }

    internal fun streamsOf(root: JSONObject?, spec: ServerSpec, origin: String): List<RawStream> {
        val arr = root?.optJSONArray("streams") ?: return emptyList()
        val out = ArrayList<RawStream>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val url = o.optString("url").trim().takeIf { it.startsWith("http") } ?: continue
            val declared = qualityHeightOf(o.optString("quality"))
            if (declared in 1 until Config.MIN_HEIGHT) continue
            val subs = o.optJSONArray("subtitles")
            val tracks = ArrayList<SubtitleKit.Track>()
            if (subs != null) {
                for (j in 0 until subs.length()) {
                    val s = subs.optJSONObject(j) ?: continue
                    val subUrl = s.optString("url").trim().takeIf { it.startsWith("http") } ?: continue
                    val lang = s.optString("label").trim().ifBlank { s.optString("lang").trim() }
                        .ifBlank { "Subtitle" }
                    tracks += SubtitleKit.Track(lang, ManifestKit.resolveUrl(url, subUrl), s.optString("label").trim())
                }
            }
            val isHls = o.optString("type").equals("hls", true) || url.contains(".m3u8", true)
            // This CDN vhost rejects any Referer on direct files (HTTP 429 in the player).
            val host = runCatching { java.net.URI(url).host }.getOrNull().orEmpty()
            val noReferer = !isHls && host.startsWith("bcdnt.")
            out += RawStream(
                serverId = spec.id, serverName = spec.name,
                url = url,
                isM3u8 = isHls,
                referer = if (noReferer) null else "$origin/",
                qualityHint = declared,
                audioLabel = o.optString("language").trim(),
                mediaLabel = o.optString("label").trim(),
                extraHeaders = if (noReferer) {
                    mapOf("User-Agent" to HttpKit.userAgent)
                } else {
                    mapOf("User-Agent" to HttpKit.userAgent, "Referer" to "$origin/")
                },
                subtitles = tracks,
            )
        }
        return out
    }

    private suspend fun enrich(origin: String, raw: RawStream): RawStream? {
        val masterText = withTimeoutOrNull(6_000L) {
            catching { fetchText(raw.url, "$origin/", timeoutSec = 6) }.getOrNull()
        }
        val master = ManifestKit.parseMaster(masterText, raw.url) ?: return raw
        val height = ManifestKit.bestHeight(master.variants)
        if (height in 1 until Config.MIN_HEIGHT) return null
        return raw.copy(
            qualityHint = maxOf(raw.qualityHint, height),
            audioLabel = raw.audioLabel.ifBlank { ManifestKit.audioLanguageLabel(master).orEmpty() },
            inlineManifest = masterText,
            subtitles = (raw.subtitles + SubtitleKit.fromMaster(master, raw.url)).distinctBy { it.url },
        )
    }

    internal fun serverIdsOf(payload: JSONObject?): List<String> {
        if (payload == null) return emptyList()
        val ids = LinkedHashSet<String>()
        payload.optJSONObject("provider")?.optString("id")?.trim()
            ?.takeIf { it.isNotBlank() }?.let { ids += it }
        val arr = payload.optJSONArray("servers")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.optString("id")?.trim()
                    ?.takeIf { it.isNotBlank() }?.let { ids += it }
            }
        }
        return ids.toList()
    }

    internal fun sealedOf(html: String?): String? {
        val text = html?.replace("\\\"", "\"") ?: return null
        return SEALED_RE.find(text)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
    }

    internal fun pageTokenOf(html: String?): String? {
        val text = html?.replace("\\\"", "\"") ?: return null
        return TOKEN_RE.find(text)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
    }

    internal fun qualityHeightOf(quality: String?): Int =
        quality?.let { QUALITY_NUM.find(it)?.groupValues?.get(1)?.toIntOrNull() } ?: 0

    @OptIn(ExperimentalUnsignedTypes::class)
    internal fun unsealPayload(text: String?): JSONObject? {
        val sealed = text?.trim().orEmpty()
        if (!sealed.startsWith("v1.")) return null
        val raw = base64UrlDecode(sealed.substring(3)) ?: return null
        if (raw.size <= 12) return null
        val nonce = raw.copyOfRange(0, 12)
        val cipher = raw.copyOfRange(12, raw.size)
        val words = UIntArray(4)
        for (idx in 0..3) {
            var s = 0x811c9dc5u xor (0x9e3779b9u * idx.toUInt())
            for (ch in SEAL_KEY) s = (s xor ch.code.toUInt()) * 0x1000193u
            for (b in nonce) s = (s xor (b.toInt() and 0xFF).toUInt()) * 0x1000193u
            words[idx] = s
        }
        var nw = words[0]
        var sw = words[1]
        var lw = words[2]
        var aw = words[3]
        var r = 0u
        for (t in cipher.indices) {
            if ((t and 3) == 0) {
                val e0 = nw + sw
                nw = sw xor (sw shr 9)
                sw = lw + (lw shl 3)
                aw += 1u
                val e = e0 + aw
                lw = ((lw shl 21) or (lw shr 11)) + e
                r = e
            }
            cipher[t] = (cipher[t].toInt() xor ((r shr ((t and 3) * 8)).toInt() and 0xFF)).toByte()
        }
        return catching { JSONObject(String(cipher, Charsets.UTF_8)) }.getOrNull()
    }

    private fun base64UrlDecode(text: String): ByteArray? {
        val clean = text.trim().trimEnd('=')
        val out = ArrayList<Byte>(clean.length * 3 / 4 + 3)
        var acc = 0
        var nbits = 0
        for (ch in clean) {
            val v = when (ch) {
                in 'A'..'Z' -> ch.code - 'A'.code
                in 'a'..'z' -> ch.code - 'a'.code + 26
                in '0'..'9' -> ch.code - '0'.code + 52
                '-' -> 62
                '_' -> 63
                else -> return null
            }
            acc = (acc shl 6) or v
            nbits += 6
            if (nbits >= 8) {
                nbits -= 8
                out += ((acc shr nbits) and 0xFF).toByte()
            }
        }
        return out.toByteArray()
    }

    private val SEALED_RE = Regex(""""sealed"\s*:\s*"(v1\.[^"]+)"""")
    private val TOKEN_RE = Regex(""""token"\s*:\s*"([^"]+)"""")
    private val QUALITY_NUM = Regex("""(\d{3,4})""")
    private val VIDLY_M3U8 = Regex("""https?://[^"'\s<>\\]+\.m3u8[^"'\s<>\\]*""", RegexOption.IGNORE_CASE)

    internal fun vidlyStreams(html: String): List<String> {
        if (html.isBlank()) return emptyList()
        val text = html.replace("\\/", "/")
            .replace("\\u0026", "&")
            .replace("\\u003d", "=")
            .replace("\\u003f", "?")
        return VIDLY_M3U8.findAll(text)
            .map { it.value.trim() }
            .filter { it.startsWith("http") }
            .distinct()
            .toList()
    }
}
