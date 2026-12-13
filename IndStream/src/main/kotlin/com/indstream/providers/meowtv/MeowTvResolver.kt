package com.indstream.providers.meowtv

import com.indstream.Config
import android.util.Log
import com.indstream.util.HttpKit
import com.indstream.util.LinkNaming
import com.indstream.util.ManifestKit
import com.indstream.shared.RawStream
import com.indstream.util.SubtitleKit
import com.indstream.util.catching
import com.indstream.util.fetchText
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import com.indstream.providers.ProviderResolver
import com.indstream.providers.ResolveContext

object MeowTvResolver : ProviderResolver {

    override val id = "meowtv"
    override val needsEpisodeGuard = true
    override val missIsClean = true
    override val stageLabel = "meowtv streams"
    override val missMessage = "meowtv returned no streams (soft miss, no breaker trip)"

    private const val ORIGIN = "https://meowtv.ru"
    private const val API = "https://api.meowtv.ru"
    private const val STREAM_KEY = "10eE3wyyhkF38rwLFwisRYgwP2bbTL_Y"

    internal data class MeowStream(
        val language: String,
        val url: String,
        val headers: Map<String, String>,
    )

    internal fun meowStreams(plainText: String?): List<MeowStream> {
        if (plainText.isNullOrBlank()) return emptyList()
        val root = catching { org.json.JSONObject(plainText) }.getOrNull() ?: return emptyList()
        val arr = root.optJSONArray("streams") ?: return emptyList()
        val out = ArrayList<MeowStream>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val url = o.optString("url").trim()
            if (!url.startsWith("http")) continue
            val hdrs = LinkedHashMap<String, String>()
            val h = o.optJSONObject("headers")
            if (h != null) {
                val names = h.names()
                if (names != null) {
                    for (j in 0 until names.length()) {
                        val k = names.optString(j)
                        val v = h.optString(k).trim()
                        if (k.isNotBlank() && v.isNotBlank()) hdrs[k] = v
                    }
                }
            }
            out += MeowStream(o.optString("language").trim(), url, hdrs)
        }
        return out
    }

    internal fun decryptStreams(nonce: String?, data: String?): String? {
        val n = nonce?.trim().orEmpty()
        val d = data?.trim().orEmpty()
        if (n.isBlank() || d.isBlank()) return null
        val digest = try {
            java.security.MessageDigest.getInstance("SHA-256")
                .digest(STREAM_KEY.toByteArray(Charsets.US_ASCII) + n.toByteArray(Charsets.UTF_8))
        } catch (t: Throwable) {
            return null
        }
        val ct = cleanBase64Decode(d) ?: return null
        val pt = ByteArray(ct.size)
        for (i in ct.indices) pt[i] = (ct[i].toInt() xor digest[i % 32].toInt()).toByte()
        return catching { String(pt, Charsets.UTF_8) }.getOrNull()
    }

    private fun cleanBase64Decode(text: String): ByteArray? {
        val clean = text.filter {
            it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '+' || it == '/'
        }
        if (clean.isEmpty()) return null
        val out = ArrayList<Byte>(clean.length * 3 / 4 + 3)
        var acc = 0
        var nbits = 0
        for (ch in clean) {
            val v = when (ch) {
                in 'A'..'Z' -> ch.code - 'A'.code
                in 'a'..'z' -> ch.code - 'a'.code + 26
                in '0'..'9' -> ch.code - '0'.code + 52
                '+' -> 62
                '/' -> 63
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

    private fun apiHeaders(extra: Map<String, String> = emptyMap()): Map<String, String> =
        mapOf(
            "User-Agent" to HttpKit.userAgent,
            "Origin" to ORIGIN,
            "Content-Type" to "application/json",
            "Accept" to "application/json",
        ) + extra

    private suspend fun mintTicket(): String? {
        val resp = withTimeoutOrNull(10_000L) {
            catching {
                app.post(
                    "$API/streams/ticket",
                    timeout = 10,
                    headers = apiHeaders(),
                    requestBody = "{}".toRequestBody("application/json".toMediaType()),
                )
            }.getOrNull()
        } ?: return null
        if (resp.code !in 200..299) return null
        val root = catching { org.json.JSONObject(resp.text) }.getOrNull() ?: return null
        return root.optString("ticket").trim().takeIf { it.isNotBlank() }
    }

    override suspend fun resolve(ctx: ResolveContext): List<RawStream> {
        val spec = ctx.spec
        val path = if (ctx.type == "movie") "/streams/movie/${ctx.tmdbId}?s=acme&list=1"
        else "/streams/tv/${ctx.tmdbId}/${ctx.season}/${ctx.episode}?s=acme&list=1"
        val ticket = mintTicket() ?: run {
            Log.w("IndStream", "${spec.id}: no ticket")
            return emptyList()
        }
        val text = withTimeoutOrNull(12_000L) {
            catching {
                fetchText(
                    "$API$path",
                    referer = "$ORIGIN/",
                    timeoutSec = 12,
                    headers = apiHeaders(mapOf("x-stream-ticket" to ticket)),
                )
            }.getOrNull()
        } ?: run { Log.w("IndStream", "${spec.id}: streams no response"); return emptyList() }
        val root = catching { org.json.JSONObject(text) }.getOrNull()
        val plain = decryptStreams(
            root?.optString("n"),
            root?.optString("d"),
        ) ?: run {
            Log.w("IndStream", "${spec.id}: decrypt failed")
            return emptyList()
        }
        val streams = meowStreams(plain)
        if (streams.isEmpty()) {
            Log.w("IndStream", "${spec.id}: no streams in payload")
            return emptyList()
        }
        val out = ArrayList<RawStream>()
        for (stream in streams) {
            if (out.any { it.url == stream.url }) continue
            val referer = stream.headers.entries.firstOrNull { it.key.equals("Referer", true) }?.value
                ?: "$ORIGIN/"
            val masterText = withTimeoutOrNull(8_000L) {
                catching { fetchText(stream.url, referer, timeoutSec = 8) }.getOrNull()
            }
            val master = ManifestKit.parseMaster(masterText, stream.url)
            val height = master?.let { ManifestKit.bestHeight(it.variants) } ?: 0
            if (height in 1 until Config.MIN_HEIGHT) continue
            val audio = LinkNaming.languageLabel(stream.language)
                .ifBlank { master?.let { ManifestKit.audioLanguageLabel(it) }.orEmpty() }
            out += RawStream(
                serverId = spec.id, serverName = spec.name,
                url = stream.url, isM3u8 = true,
                referer = referer,
                qualityHint = height,
                audioPriority = when {
                    audio.startsWith("Hindi") -> 4
                    audio.isBlank() -> 0
                    else -> 1
                },
                audioLabel = audio,
                inlineManifest = masterText?.takeIf { master != null },
                extraHeaders = stream.headers + ("User-Agent" to HttpKit.userAgent),
                subtitles = SubtitleKit.fromMaster(master, stream.url),
            )
        }
        if (out.isEmpty()) Log.w("IndStream", "${spec.id}: no playable streams for ${ctx.type}/${ctx.tmdbId}")
        else Log.d("IndStream", "${spec.id}: ${out.size} streams for ${ctx.type}/${ctx.tmdbId}")
        return out
    }
}
