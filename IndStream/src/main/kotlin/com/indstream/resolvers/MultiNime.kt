package com.indstream.resolvers

import android.util.Base64
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

import com.indstream.RawStream
import com.indstream.SubtitleKit
import com.indstream.TitleMatch
import com.indstream.TmdbService
import com.indstream.WasmByteMixer
/**
 * Exposes a stable JSON catalogue plus third-party embeds. The embeds hide playlists
 * behind two layers: the API token is AES encrypted, and the resulting HLS playlists
 * are XOR-obfuscated with a key stored in the player WASM module.
 */
object MultiNime {

    private const val BASE = "https://multinime.site"
    private const val UA =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"
    private data class Card(
        val title: String,
        val slug: String,
        val anilistId: Int,
        val episodes: Int,
        val dub: Int,
    )

    private data class Server(
        val name: String,
        val embed: String,
        val lang: String,
    )

    private data class EmbedStream(
        val url: String,
        val label: String,
        val subtitles: List<SubtitleKit.Track>,
    )

    suspend fun resolve(
        tmdbId: Int,
        type: String,
        season: Int,
        episode: Int,
        displayName: String,
    ): List<RawStream> {
        val meta = runCatching { TmdbService.fetchMeta(tmdbId, type) }.getOrNull()
        val title = meta?.name?.takeIf { it.isNotBlank() } ?: displayName
        val year = meta?.year?.take(4)?.toIntOrNull()
        val cards = search(title)
        if (cards.isEmpty()) return emptyList()
        val card = pick(cards, title, year, type, season) ?: return emptyList()
        val episodeCount = maxOf(card.episodes, card.dub)
        val ep = if (type == "movie" || episodeCount <= 1) 1 else episode.coerceAtLeast(1)
        val servers = buildList {
            addAll(servers(card.slug, ep, "sub", card.anilistId))
            if (card.dub > 0) addAll(servers(card.slug, ep, "dub", card.anilistId))
        }
        if (servers.isEmpty()) return emptyList()

        val labels = servers.groupBy { it.embed }.mapValues { (_, list) ->
            list.map { it.lang }.distinct().joinToString("/") { it.replaceFirstChar(Char::uppercase) }
        }
        val streams = servers.distinctBy { it.embed }.mapNotNull { server ->
            withTimeoutOrNull(18_000L) {
                val play = flixResolve(server.embed) ?: return@withTimeoutOrNull null
                val label = labels[server.embed].orEmpty()
                RawStream(
                    serverId = "multinime",
                    serverName = "MultiNime ${server.name}",
                    url = play.url,
                    isM3u8 = true,
                    referer = "https://flixcloud.cc/",
                    extraHeaders = mapOf(
                        "Referer" to "https://flixcloud.cc/",
                        "Origin" to "https://flixcloud.cc",
                        "User-Agent" to UA,
                    ),
                    qualityHint = play.height,
                    audioPriority = when {
                        label == "Sub/Dub" -> 3
                        label == "Dub" -> 2
                        else -> 1
                    },
                    audioLabel = label,
                    mediaLabel = "${card.title} E$ep",
                    subtitles = play.subtitles,
                    obfuscationKey = play.obfuscationKey,
                )
            }
        }
        return streams
    }

    private suspend fun search(title: String): List<Card> {
        val query = URLEncoder.encode(title, "UTF-8")
        val body = withTimeoutOrNull(12_000L) {
            runCatching {
                app.get("$BASE/api/search.php?q=$query", timeout = 12, headers = headers()).text
            }.getOrNull()
        } ?: return emptyList()
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
        val results = root.optJSONArray("results") ?: return emptyList()
        val out = ArrayList<Card>(results.length())
        for (i in 0 until results.length()) {
            val o = results.optJSONObject(i) ?: continue
            val slug = o.optString("slug").trim()
            val name = o.optString("title").trim()
            if (slug.isBlank() || name.isBlank()) continue
            out += Card(
                title = name,
                slug = slug,
                anilistId = o.optInt("anilist_id"),
                episodes = o.optInt("sub"),
                dub = o.optInt("dub"),
            )
        }
        return out
    }

    private fun pick(
        cards: List<Card>,
        title: String,
        year: Int?,
        type: String,
        season: Int,
    ): Card? {
        val movie = type == "movie"
        val wantedSeason = if (movie) null else season.coerceAtLeast(1)
        return cards
            .map { card ->
                val seasonInTitle = seasonNumber(card.title)
                val seasonScore = when {
                    movie -> 0
                    wantedSeason == null -> 0
                    seasonInTitle == null -> if (wantedSeason == 1) 1 else 0
                    seasonInTitle == wantedSeason -> 4
                    else -> -2
                }
                card to (TitleMatch.titleDistance(title, card.title) + seasonScore * 0.1)
            }
            .filter { (card, score) ->
                score >= 0.62 &&
                    (movie || card.episodes > 0 || card.dub > 0) &&
                    (movie || seasonNumber(card.title) == null || seasonNumber(card.title) == wantedSeason)
            }
            .maxByOrNull { it.second }
            ?.first
    }

    private fun seasonNumber(title: String): Int? =
        Regex("""(?i)\bseason\s*0?(\d+)\b|\bS(\d{1,2})\b""")
            .find(title)
            ?.groupValues
            ?.drop(1)
            ?.firstNotNullOfOrNull { it.toIntOrNull() }

    private suspend fun servers(slug: String, episode: Int, lang: String, aid: Int): List<Server> {
        val enc = URLEncoder.encode(slug, "UTF-8")
        val url = "$BASE/api/servers.php?slug=$enc&ep=$episode&lang=$lang&aid=$aid"
        val body = withTimeoutOrNull(12_000L) {
            runCatching { app.get(url, timeout = 12, headers = headers("$BASE/")).text }.getOrNull()
        } ?: return emptyList()
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
        val out = ArrayList<Server>()
        val arrays = listOf("servers", if (lang == "dub") "dub_servers" else "sub_servers")
        arrays.forEach { key ->
            val arr = root.optJSONArray(key) ?: return@forEach
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val embed = o.optString("embedUrl").trim()
                if (!embed.startsWith("http")) continue
                out += Server(
                    name = o.optString("serverName").ifBlank { "HD" },
                    embed = embed,
                    lang = o.optString("lang").ifBlank { lang },
                )
            }
        }
        return out.distinctBy { it.embed }
    }

    private fun headers(referer: String = "$BASE/"): Map<String, String> = mapOf(
        "User-Agent" to UA,
        "Referer" to referer,
        "Accept" to "application/json, text/html;q=0.9, */*;q=0.8",
    )

    private data class Play(
        val url: String,
        val height: Int,
        val subtitles: List<SubtitleKit.Track>,
        val obfuscationKey: String?,
    )

    private suspend fun flixResolve(embed: String): Play? {
        val html = withTimeoutOrNull(15_000L) {
            runCatching {
                app.get(embed, timeout = 15, headers = headers("$BASE/")).text
            }.getOrNull()
        } ?: return null
        val seed = Regex("""obfuscation_seed\s*:\s*"([^"]+)"""")
            .find(html)?.groupValues?.get(1) ?: return null
        val wasmPayload = Base64.decode(field(html, "w_payload") ?: return null, Base64.DEFAULT)
        val xorKey = WasmByteMixer.xorKey(wasmPayload) ?: return null
        var fieldSeed = seed
        repeat(3) { fieldSeed = shaHex(fieldSeed + it) }
        var fragSeed = fieldSeed
        repeat(3) { fragSeed = shaHex(fragSeed + it) }

        val keyField = "kf_" + fieldSeed.substring(8, 16)
        val ivField = "ivf_" + fieldSeed.substring(16, 24)
        val tokenField = fieldSeed.substring(48, 64) + "_" + fieldSeed.substring(56, 64)
        val frag2Field = fragSeed.substring(0, 16) + "_" + fragSeed.substring(16, 24)

        val token = field(html, tokenField) ?: return null
        val frag1 = runCatching { Base64.decode(field(html, keyField) ?: return null, Base64.DEFAULT) }.getOrNull() ?: return null
        val frag2 = runCatching { Base64.decode(field(html, frag2Field) ?: return null, Base64.DEFAULT) }.getOrNull() ?: return null
        val iv = runCatching { Base64.decode(field(html, ivField) ?: return null, Base64.DEFAULT) }.getOrNull() ?: return null
        if (frag1.isEmpty() || frag2.isEmpty() || iv.isEmpty()) return null

        val api = withTimeoutOrNull(15_000L) {
            runCatching {
                app.get("https://flixcloud.cc/api/m3u8/$token", timeout = 15, headers = headers("$BASE/")).text
            }.getOrNull()
        } ?: return null
        val root = runCatching { JSONObject(api) }.getOrNull() ?: return null
        val vidKey = shaHex(token + "vid").take(10)
        val keyKey = shaHex(token + "key").take(10)
        val encrypted = runCatching { Base64.decode(root.optString(vidKey), Base64.DEFAULT) }.getOrNull() ?: return null
        val frag3 = runCatching { Base64.decode(root.optString(keyKey), Base64.DEFAULT) }.getOrNull() ?: return null
        if (encrypted.isEmpty() || frag3.isEmpty()) return null

        val seedInt = seed.take(8).toLongOrNull(16)?.toInt() ?: return null
        val material = WasmByteMixer.mix(wasmPayload, listOf(frag1, frag2, frag3), seedInt)
        val password = pbkdf2(material, seed.toByteArray(Charsets.UTF_8), 1000, 32)
        for (i in 0 until 32) {
            val keyChar = seed[i % seed.length].code and 0xff
            password[i] = (password[i].toInt() xor keyChar).toByte()
        }
        val aesKey = MessageDigest.getInstance("SHA-256").digest(password)
        val url = runCatching {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), IvParameterSpec(iv))
            String(cipher.doFinal(encrypted), Charsets.UTF_8).trim()
        }.getOrNull()?.takeIf { it.startsWith("http") } ?: return null

        val height = Regex("""\b(2160|1440|1080|720|480)p\b""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        return Play(url, height, subtitles(html), Base64.encodeToString(xorKey, Base64.NO_WRAP))
    }

    private fun field(html: String, name: String): String? =
        Regex("\"?" + Regex.escape(name) + "\"?\\s*:\\s*\"([^\"]+)\"")
            .find(html)?.groupValues?.get(1)

    private fun subtitles(html: String): List<SubtitleKit.Track> {
        val out = LinkedHashMap<String, SubtitleKit.Track>()
        val re = Regex("""https?://[^\s"'<>\\]+\.(?:srt|vtt|ass|ssa)(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE)
        re.findAll(html).forEach { match ->
            val url = match.value.replace("\\/", "/")
            val before = html.substring(maxOf(0, match.range.first - 160), match.range.first)
            val lang = Regex(""""language"\s*:\s*"([^"]+)"""").find(before)?.groupValues?.get(1)
                ?: Regex("""\b(English|Hindi|Tamil|Telugu|Japanese|Korean|Spanish|French)\b""", RegexOption.IGNORE_CASE)
                    .find(before)?.value
                ?: "Subtitle"
            out.putIfAbsent(url, SubtitleKit.Track(lang, url))
        }
        return out.values.toList()
    }

    private fun shaHex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun pbkdf2(password: ByteArray, salt: ByteArray, iterations: Int, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(password, "HmacSHA256"))
        val out = ByteArray(length)
        var offset = 0
        var block = 1
        while (offset < length) {
            mac.reset()
            mac.update(salt)
            mac.update(
                byteArrayOf(
                    (block ushr 24).toByte(),
                    (block ushr 16).toByte(),
                    (block ushr 8).toByte(),
                    block.toByte(),
                ),
            )
            var u = mac.doFinal()
            val t = u.copyOf()
            repeat(iterations - 1) {
                mac.reset()
                u = mac.doFinal(u)
                for (i in t.indices) t[i] = (t[i].toInt() xor u[i].toInt()).toByte()
            }
            val take = minOf(t.size, length - offset)
            System.arraycopy(t, 0, out, offset, take)
            offset += take
            block++
        }
        return out
    }
}

object MultiNimeResolver : ProviderResolver {
    override val id = "multinime"
    override val needsEpisodeGuard = false
    override val missIsClean = true
    override val stageLabel = "multinime flixcloud"
    override val missMessage = "multinime returned no streams (soft miss, no breaker trip)"
    override suspend fun resolve(ctx: ResolveContext): List<RawStream> =
        MultiNime.resolve(ctx.tmdbId, ctx.type, ctx.season, ctx.episode, ctx.spec.name)
}

