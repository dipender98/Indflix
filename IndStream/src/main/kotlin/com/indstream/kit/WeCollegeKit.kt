package com.indstream.kit

import android.util.Log
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.withTimeoutOrNull

import com.indstream.Base64Kit
import com.indstream.HttpKit
import com.indstream.LinkNaming
import com.indstream.RawStream
import com.indstream.ServerSpec
import com.indstream.TmdbService
// Shared wecollege (movy/vidy) crypto and source cascade helpers.

    internal val MOVY_GOLDEN = 0x9e3779b9.toInt()
    internal val MOVY_MAGIC = byteArrayOf(109, 118, 109, 49)
    internal val MOVY_LANES = listOf(
        "miami", "boise", "seattle", "atlanta", "phoenix", "cancun",
        "denver", "portland", "paris", "austin", "dallas", "delhi", "munich", "orlando", "tampa", "berlin",
    )
    internal val VIDY_LANES = listOf(
        "miami", "boise", "seattle", "atlanta", "phoenix", "cancun",
        "vegas", "reno", "oakland", "portland", "austin", "dallas", "tampa", "orlando", "munich", "berlin", "paris", "delhi",
    )
    internal fun u32(v: Int): Long = v.toLong() and 0xFFFFFFFFL

    internal fun movyFmix(h0: Int): Int {
        var h = h0
        h = h xor (h ushr 16)
        h *= 0x85ebca6b.toInt()
        h = h xor (h ushr 13)
        h *= 0xc2b2ae35.toInt()
        h = h xor (h ushr 16)
        return h
    }

    internal fun movyRotl(x: Int, amount0: Int): Int {
        val amount = amount0 and 31
        return if (amount == 0) x else (x shl amount) or (x ushr (32 - amount))
    }

    internal fun movyKeyedFnV(value: String): Int {
        var hash = 0x811c9dc5.toInt()
        for (c in value) hash = (hash xor c.code) * 16777619
        return movyFmix(hash)
    }

    internal class MovyKeystream(val s: HashMap<Int, Int>, var acc: Int)

    internal fun movyInitKeystream(seed: String, mediaId: Int): MovyKeystream {
        val s = HashMap<Int, Int>()
        var n = movyFmix(movyKeyedFnV(seed) xor movyFmix(mediaId xor MOVY_GOLDEN))
        for (i in 0 until 8) {
            val slot = (u32(n) % 61).toInt()
            n = movyRotl(n + MOVY_GOLDEN, 7 + (7 and i))
            s[slot] = n xor movyFmix(n)
            n = movyFmix(n + slot)
        }
        return MovyKeystream(s, movyFmix(0xa5a5a5a5.toInt() xor n))
    }

    internal fun movyNextWord(ks: MovyKeystream, counter: Int): Int {
        val s = ks.s
        val acc = ks.acc
        val slot = (u32(acc) % 61).toInt()
        val inTable = if (s.containsKey(slot)) -1 else 0
        val r = s[slot] ?: 0
        val mixed = r xor (MOVY_GOLDEN * (counter + 1))
        val b = (acc xor mixed) or (acc and mixed and inTable)
        val next = movyFmix(
            (movyRotl(b + acc, 31 and slot) xor movyRotl(acc, 31 and (slot * 7))) + MOVY_GOLDEN
        )
        s[slot] = next
        ks.acc = next
        return next
    }

    internal fun movyBase64Url(payload: String): ByteArray {
        val normalized = payload.replace('-', '+').replace('_', '/')
        return Base64Kit.decode(normalized)
    }

    internal fun movyDecrypt(payload: String, seed: String, mediaId: Int): String? {
        return try {
            val cipher = movyBase64Url(payload)
            val ks = movyInitKeystream(seed, mediaId)
            val keystream = ByteArray(cipher.size)
            var counter = 0
            var i = 0
            while (i < cipher.size) {
                val word = movyNextWord(ks, counter++)
                if (i < cipher.size) keystream[i++] = (word and 0xFF).toByte()
                if (i < cipher.size) keystream[i++] = ((word ushr 8) and 0xFF).toByte()
                if (i < cipher.size) keystream[i++] = ((word ushr 16) and 0xFF).toByte()
                if (i < cipher.size) keystream[i++] = ((word ushr 24) and 0xFF).toByte()
            }
            for (j in MOVY_MAGIC.indices) {
                if (j >= cipher.size || (cipher[j].toInt() xor keystream[j].toInt()).toByte() != MOVY_MAGIC[j]) return null
            }
            val plain = ByteArray(cipher.size)
            for (j in cipher.indices) plain[j] = (cipher[j].toInt() xor keystream[j].toInt()).toByte()
            String(plain, MOVY_MAGIC.size, plain.size - MOVY_MAGIC.size, Charsets.UTF_8)
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (e: Exception) { null }
    }

    internal data class MovySource(val url: String, val quality: String)

    internal fun movySources(plaintext: String): List<MovySource> {
        val root = catching { org.json.JSONObject(plaintext) }.getOrNull() ?: return emptyList()
        val arr = root.optJSONArray("sources") ?: return emptyList()
        val out = ArrayList<MovySource>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val url = o.optString("url").takeIf { it.startsWith("http") } ?: continue
            out += MovySource(url, o.optString("quality", ""))
        }
        return out
    }

    internal val MOVY_QUALITY_P = Regex("""(\d{3,4})p""", RegexOption.IGNORE_CASE)

    internal fun movyHeight(quality: String): Int =
        MOVY_QUALITY_P.find(quality)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    internal fun movyAudio(quality: String): String {
        val q = quality.trim()
        if (q.isEmpty()) return ""
        val label = LinkNaming.languageLabel(q)
        if (label.isNotBlank()) return label
        return if (LinkNaming.hasMultiMarker(q)) "Multi" else ""
    }

    internal fun movyEncode(s: String): String {
        val once = java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")
        return java.net.URLEncoder.encode(once, "UTF-8").replace("+", "%20")
    }

    internal suspend fun resolveMovy(
        spec: ServerSpec, tmdbId: Int, type: String, season: Int, episode: Int,
    ): List<RawStream> {
        return resolveWecollegeSources(
            spec, tmdbId, type, season, episode,
            referer = "https://www.movy.sx/",
            lanes = MOVY_LANES,
            laneTimeoutSec = 7,
            logTag = "Movy",
        )
    }

    internal suspend fun resolveVidy(
        spec: ServerSpec, tmdbId: Int, type: String, season: Int, episode: Int,
    ): List<RawStream> {
        return resolveWecollegeSources(
            spec, tmdbId, type, season, episode,
            referer = "https://www.vidy.st/",
            lanes = VIDY_LANES,
            laneTimeoutSec = 6,
            logTag = "Vidy",
        )
    }

    internal suspend fun resolveWecollegeSources(
        spec: ServerSpec,
        tmdbId: Int,
        type: String,
        season: Int,
        episode: Int,
        referer: String,
        lanes: List<String>,
        laneTimeoutSec: Long,
        logTag: String,
    ): List<RawStream> {
        if (type != "movie" && (season <= 0 || episode <= 0)) return emptyList()
        val base = "https://api.wecollege.net"
        val origin = referer.trimEnd('/')
        val headers = mapOf(
            "Referer" to referer,
            "Origin" to origin,
            "User-Agent" to HttpKit.userAgent,
        )
        val seedText = withTimeoutOrNull(6_000L) {
            catching { app.get("$base/seed?mediaId=$tmdbId", timeout = 6, headers = headers).text }.getOrNull()
        } ?: run { Log.w(logTag, "seed no response"); return emptyList() }
        val seed = catching { org.json.JSONObject(seedText).optString("seed") }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: run { Log.w(logTag, "no seed in response"); return emptyList() }
        val meta = try {
            TmdbService.fetchMeta(tmdbId, type)
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            Log.w(logTag, "metadata lookup failed: ${t.javaClass.simpleName}")
            null
        }
        val params = listOf(
            "title" to movyEncode(meta?.name.orEmpty()),
            "mediaType" to (if (type == "movie") "movie" else "tv"),
            "year" to meta?.year.orEmpty(),
            "totalSeasons" to (meta?.totalSeasons?.toString() ?: "1"),
            "seasonId" to (if (type == "movie") 1 else season).toString(),
            "episodeId" to (if (type == "movie") 1 else episode).toString(),
            "tmdbId" to tmdbId.toString(),
            "imdbId" to meta?.imdbId.orEmpty(),
        )
        val out = LinkedHashMap<String, RawStream>()
        val deadline = System.currentTimeMillis() + 18_000L
        for (lane in lanes) {
            if (out.size >= 6 || System.currentTimeMillis() > deadline) break
            val query = params.joinToString("&") { "${it.first}=${it.second}" } + "&enc=2&seed=$seed"
            val cipher = withTimeoutOrNull(laneTimeoutSec * 1000L) {
                catching {
                    app.get("$base/$lane/sources?$query", timeout = laneTimeoutSec, headers = headers).text
                }.getOrNull()
            } ?: continue
            val plain = movyDecrypt(cipher, seed, tmdbId) ?: continue
            for (s in movySources(plain)) {
                if (out.containsKey(s.url)) continue
                val height = movyHeight(s.quality)
                if (height >= 720) {
                    val isDash = s.url.contains(".mpd", ignoreCase = true)
                    out[s.url] = RawStream(
                        serverId = spec.id, serverName = spec.name,
                        url = s.url, isM3u8 = s.url.contains(".m3u8", true) || isDash,
                        referer = referer, qualityHint = height,
                        audioLabel = movyAudio(s.quality),
                        extraHeaders = headers,
                        isDash = isDash,
                    )
                }
            }
        }
        Log.d(logTag, "cascade got ${out.size} sources for $type/$tmdbId")
        return out.values.toList()
    }
