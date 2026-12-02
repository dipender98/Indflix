package com.indstream.resolvers

import android.util.Log
import com.indstream.HttpKit
import com.indstream.ManifestKit
import com.indstream.RawStream
import com.indstream.SubtitleKit
import com.indstream.kit.catching
import com.indstream.kit.hexToBytes
import com.indstream.kit.passesQualityFloor
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

object AtlanticResolver : ProviderResolver {

    override val id = "atlantic"
    override val needsEpisodeGuard = true
    override val missIsClean = true
    override val stageLabel = "atlantic hls"
    override val missMessage = "atlantic returned no streams (soft miss, no breaker trip)"

    private const val ATLANTIC_REFERER = "https://atlantic.st/"
    private const val ATLANTIC_FALLBACK_KEY_HEX =
        "55060a042823f51a94c296894a58a0db15f3baef807155140983083fa799ef47"

    internal fun atlanticCdnUrl(jsonText: String?): String? {
        if (jsonText.isNullOrBlank()) return null
        val root = catching { org.json.JSONObject(jsonText) }.getOrNull() ?: return null
        if (!root.optBoolean("ready", false)) return null
        return root.optString("url").trim().takeIf { it.startsWith("http") }
    }

    internal fun atlanticSourceUrl(jsonText: String?): String? {
        if (jsonText.isNullOrBlank()) return null
        val root = catching { org.json.JSONObject(jsonText) }.getOrNull() ?: return null
        val sources = root.optJSONObject("sources")
        val fromSources = sources?.names()?.let { names ->
            (0 until names.length()).firstNotNullOfOrNull { i ->
                sources.optJSONObject(names.optString(i))
                    ?.optString("url")
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
            }
        }
        return fromSources ?: root.optString("url").trim().takeIf { it.startsWith("ms_") }
    }

    internal fun atlanticDecryptSource(
        encoded: String?,
        keyHex: String = ATLANTIC_FALLBACK_KEY_HEX,
    ): String? {
        val payload = encoded?.trim()?.removePrefix("ms_")?.takeIf { it.isNotEmpty() } ?: return null
        val bytes = catching { hexToBytes(payload) }.getOrNull() ?: return null
        if (bytes.size <= 28) return null
        return catching {
            val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                javax.crypto.Cipher.DECRYPT_MODE,
                javax.crypto.spec.SecretKeySpec(hexToBytes(keyHex), "AES"),
                javax.crypto.spec.GCMParameterSpec(128, bytes.copyOfRange(0, 12)),
            )
            String(
                cipher.doFinal(bytes.copyOfRange(12, bytes.size)),
                Charsets.UTF_8,
            ).trim().takeIf { it.startsWith("http") }
        }.getOrNull()
    }

    override suspend fun resolve(ctx: ResolveContext): List<RawStream> {
        val spec = ctx.spec
        val tmdbId = ctx.tmdbId
        val type = ctx.type
        val season = ctx.season
        val episode = ctx.episode
        val embedUrl = ctx.embedUrl
        val headers = mapOf("Referer" to ATLANTIC_REFERER, "User-Agent" to HttpKit.userAgent)

        suspend fun masterStream(url: String, stage: String): RawStream? {
            val text = withTimeoutOrNull(8_000L) {
                catching { app.get(url, timeout = 8, headers = headers).text }.getOrNull()
            }
            val master = ManifestKit.parseMaster(text, url) ?: run {
                Log.w("IndStream", "${spec.id}: $stage master unreadable")
                return null
            }
            val height = ManifestKit.bestHeight(master.variants)
            if (!passesQualityFloor(height = height)) {
                Log.i("IndStream", "${spec.id}: $stage peak ${ManifestKit.qualityLabel(height)} below floor")
                return null
            }
            Log.d("IndStream", "${spec.id}: $stage ${ManifestKit.qualityLabel(height)} (${master.variants.size} variants)")
            return RawStream(
                serverId = spec.id,
                serverName = spec.name,
                url = url,
                isM3u8 = true,
                referer = ATLANTIC_REFERER,
                qualityHint = height,
                audioLabel = ManifestKit.audioLanguageLabel(master).orEmpty(),
                inlineManifest = text,
                extraHeaders = headers,
            )
        }

        val providers = listOf("vidbox", "q62", "amnesty", "shegu", "moscow", "mbox")
        val attempts = coroutineScope {
            providers.map { provider ->
                async {
                    val base = if (type == "tv")
                        "https://stream.hls.lol/$provider?tmdbId=$tmdbId&type=tv&seasonId=$season&episodeId=$episode"
                    else
                        "https://stream.hls.lol/$provider?tmdbId=$tmdbId&type=movie"
                    val jsonText = withTimeoutOrNull(8_000L) {
                        catching { app.get(base, timeout = 8, headers = headers).text }.getOrNull()
                    } ?: return@async null
                    val root = catching { org.json.JSONObject(jsonText) }.getOrNull() ?: return@async null
                    val sources = root.optJSONObject("sources")
                    var bestUrl: String? = null
                    if (sources != null) {
                        val names = sources.names() ?: return@async null
                        for (i in 0 until names.length()) {
                            val o = sources.optJSONObject(names.optString(i)) ?: continue
                            val u = o.optString("url").takeIf { it.startsWith("http") } ?: continue
                            val t = o.optString("type")
                            if (t == "hls") { bestUrl = u; break }
                            if (bestUrl == null) bestUrl = u
                        }
                    }
                    val url = bestUrl ?: root.optString("url").takeIf { it.startsWith("http") }
                        ?: return@async null
                    val subs = mutableListOf<SubtitleKit.Track>()
                    root.optJSONArray("subtitles")?.let { arr ->
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            val f = o.optString("file").takeIf { it.startsWith("http") } ?: continue
                            subs += SubtitleKit.Track(o.optString("label").ifBlank { o.optString("language") }, f)
                        }
                    }
                    url to subs
                }
            }.awaitAll()
        }
        for ((provider, result) in providers.zip(attempts)) {
            if (result == null) continue
            val stream = masterStream(result.first, provider)
            if (stream != null) {
                return listOf(stream.copy(subtitles = result.second))
            }
        }

        val primaryJson = withTimeoutOrNull(8_000L) {
            catching { app.get(embedUrl, timeout = 8, headers = headers).text }.getOrNull()
        }
        atlanticCdnUrl(primaryJson)?.let { primary ->
            masterStream(primary, "primary")?.let { return listOf(it) }
        }
        return emptyList()
    }
}
