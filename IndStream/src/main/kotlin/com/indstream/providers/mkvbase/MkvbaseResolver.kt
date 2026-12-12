package com.indstream.providers.mkvbase

import com.indstream.Domains
import com.indstream.shared.CleanMissException
import com.indstream.shared.RawStream
import com.indstream.catalog.TitleMatch
import com.indstream.util.GatewayKit
import com.indstream.util.catching
import com.indstream.util.okHeaders
import com.indstream.providers.ProviderResolver
import com.indstream.providers.ResolveContext
import com.lagradost.cloudstream3.app
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

internal data class VaultLink(
    val id: Long,
    val title: String,
    val url: String,
)

internal object VaultSigning {

    fun xorHex(query: String, t: Long): String {
        val key = (t % 256L).toInt()
        val bytes = query.toByteArray(Charsets.UTF_8)
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = (b.toInt() and 0xFF) xor key
            sb.append("0123456789abcdef"[v ushr 4]).append("0123456789abcdef"[v and 0xF])
        }
        return sb.toString()
    }

    fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    fun powNonce(prefix: String, difficulty: Int, encQuery: String): Int {
        val target = "0".repeat(difficulty.coerceIn(0, 8))
        var nonce = 0
        while (nonce <= 500_000) {
            val chained = sha256Hex(sha256Hex("$prefix:$nonce") + ":" + encQuery)
            if (chained.startsWith(target)) return nonce
            nonce++
        }
        return nonce
    }

    fun hmacHex(key: String, message: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(message.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }
}

object MkvbaseResolver : ProviderResolver {
    override val id = "mkvbase"
    override val needsEpisodeGuard = false
    override val missIsClean = true
    override val stageLabel = "vault file links"
    override val missMessage = "vault returned no streams (soft miss, no breaker trip)"

    private const val SEED = "https://mkvbase.site"
    private const val ENTROPY_SENT = 250
    private val SESSION_KEYS = listOf("mkv_client_key", "mkv_challenge", "mkv_seq")
    private val REPLAY_KEYS = SESSION_KEYS + "cf_clearance"
    private val sessionCookies = ConcurrentHashMap<String, String>()
    private val searchMutex = Mutex()

    override suspend fun resolve(ctx: ResolveContext): List<RawStream> {
        val spec = ctx.spec
        val (title, year) = GatewayKit.titleYear(ctx.tmdbId, ctx.type)
        val base = Domains.base("mkvbase") ?: SEED
        var links = searchLinks(base, title)
        if (links.isEmpty() && !year.isNullOrBlank()) {
            links = searchLinks(base, "$title ${year.take(4)}")
        }
        val picked = pickLinks(
            links, title, year?.take(4)?.toIntOrNull(), ctx.type, ctx.season, ctx.episode,
        )
        if (picked.isEmpty()) throw CleanMissException("no vault links")
        return GatewayKit.hostStreams(
            spec, picked.map { it.url to it.title }, "", "$base/", "", "",
        )
    }

    internal fun pickLinks(
        links: List<VaultLink>,
        title: String,
        year: Int?,
        type: String,
        season: Int,
        episode: Int,
    ): List<VaultLink> {
        val relevant = links.filter {
            TitleMatch.isRelevant(title, it.title, year, TitleMatch.parseYear(it.title))
        }
        val qualityOk = relevant.filter {
            val h = GatewayKit.releaseHeightOf(it.title)
            h == 0 || h >= 720
        }
        val episodic = GatewayKit.episodeOrSeason(qualityOk, { it.title }, type, season, episode)
        return episodic.sortedByDescending { GatewayKit.releaseHeightOf(it.title) }.take(8)
    }

    internal fun parseResults(json: String): List<VaultLink> {
        val root = catching { JSONObject(json) }.getOrNull() ?: return emptyList()
        val arr = root.optJSONArray("results") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val linkTitle = o.optString("title").trim()
            val url = o.optString("url").trim()
            if (linkTitle.isBlank() || !url.startsWith("http")) return@mapNotNull null
            VaultLink(id = o.optLong("id", 0L), title = linkTitle, url = url)
        }
    }

    private fun hasSession(): Boolean =
        !sessionCookies["mkv_client_key"].isNullOrBlank() &&
            !sessionCookies["mkv_challenge"].isNullOrBlank()

    private fun cookieHeader(): String? =
        REPLAY_KEYS.mapNotNull { k ->
            sessionCookies[k]?.takeIf { it.isNotBlank() }?.let { "$k=$it" }
        }.takeIf { it.isNotEmpty() }?.joinToString("; ")

    private fun captureCookies(res: com.lagradost.nicehttp.NiceResponse) {
        for (k in REPLAY_KEYS) {
            res.cookies[k]?.takeIf { it.isNotBlank() }?.let { sessionCookies[k] = it }
        }
        val headerText = runCatching {
            res.okhttpResponse.headers.values("Set-Cookie").joinToString(",")
        }.getOrDefault("")
        for (k in REPLAY_KEYS) {
            if (!sessionCookies[k].isNullOrBlank()) continue
            val m = Regex("""(?:^|,\s*)$k=([^;]+)""").find(headerText) ?: continue
            sessionCookies[k] = m.groupValues[1].trim()
        }
    }

    private fun isChallengeBody(text: String): Boolean {
        val head = text.take(2500).lowercase()
        return head.contains("just a moment") || head.contains("checking your browser") ||
            head.contains("cf-chl-") || head.contains("challenge-platform")
    }

    private suspend fun prime(base: String): Boolean {
        val res = catching {
            app.get(
                "$base/api/links", timeout = 10,
                headers = okHeaders(base) + (cookieHeader()?.let { mapOf("Cookie" to it) } ?: emptyMap()),
            )
        }.getOrNull() ?: return false
        if (res.code !in 200..299 || isChallengeBody(res.text)) return false
        captureCookies(res)
        return hasSession()
    }

    private suspend fun signedSearch(base: String, query: String): List<VaultLink>? {
        val clientKey = sessionCookies["mkv_client_key"] ?: return null
        val challenge = sessionCookies["mkv_challenge"] ?: return null
        val seq = sessionCookies["mkv_seq"] ?: "1"
        val parts = challenge.split(":", limit = 2)
        val difficulty = parts.getOrNull(1)?.toIntOrNull() ?: 2

        val t = System.currentTimeMillis()
        val encQuery = VaultSigning.xorHex(query, t)
        val pow = VaultSigning.powNonce(parts[0], difficulty, encQuery)
        val sig = VaultSigning.hmacHex(clientKey, "$encQuery:$t:$seq:$pow:$ENTROPY_SENT")
        val url = "$base/api/links?q=$encQuery&t=$t&seq=$seq&pow=$pow&ent=$ENTROPY_SENT&sig=$sig"

        val res = catching {
            app.get(
                url, timeout = 12,
                headers = okHeaders(base) +
                    (cookieHeader()?.let { mapOf("Cookie" to it) } ?: emptyMap()) +
                    mapOf("X-Requested-With" to "XMLHttpRequest"),
            )
        }.getOrNull() ?: return null
        if (res.code !in 200..299 || isChallengeBody(res.text)) return null
        captureCookies(res)
        val root = catching { JSONObject(res.text) }.getOrNull() ?: return null
        if (root.has("error")) return null
        return parseResults(res.text)
    }

    private suspend fun searchLinks(base: String, query: String): List<VaultLink> =
        searchMutex.withLock {
            val clean = query.trim()
            if (clean.isEmpty()) return@withLock emptyList()
            if (!hasSession() && !prime(base)) return@withLock emptyList()
            signedSearch(base, clean)?.let { return@withLock it }
            for (k in SESSION_KEYS) sessionCookies.remove(k)
            if (!prime(base)) return@withLock emptyList()
            signedSearch(base, clean) ?: emptyList()
        }
}
