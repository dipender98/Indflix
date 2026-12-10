package com.mkvbase

import android.util.Log
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.CloudflareKiller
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
    val createdAt: String,
)

/** Pure signing helpers for the search endpoint. */
internal object SearchSigning {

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

    /** Smallest nonce whose chained hash carries the requested zero prefix. */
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

/**
 * Client for the link-vault JSON API. A plain request primes the session
 * cookies; signed searches replay them with a proof-of-work nonce and an
 * HMAC signature. The web-challenge fallback reuses the app solver.
 */
internal class VaultClient(
    private val base: String,
) {

    companion object {
        const val TAG = "Vault"
        // The web client accumulates this from trusted pointer/key events;
        // a typed search lands far above the bare floor, so send a mid-range value.
        const val ENTROPY_SENT = 250
        private val SESSION_KEYS = listOf("mkv_client_key", "mkv_challenge", "mkv_seq")
        private val REPLAY_KEYS = SESSION_KEYS + "cf_clearance"
    }

    private val sessionCookies = ConcurrentHashMap<String, String>()
    private var cfKiller: CloudflareKiller? = null

    // Signed searches consume a server-side sequence number, so they must not race.
    private val searchMutex = Mutex()

    private val commonHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/138.0.0.0 Safari/537.36",
        "Accept-Language" to "en-US,en;q=0.9",
    )

    private fun seedSavedCookies() {
        val saved = parseCookieHeader(MkvbaseSettings.cookies())
        for ((k, v) in saved) {
            if (v.isNotBlank() && sessionCookies[k].isNullOrBlank()) {
                sessionCookies[k] = v
            }
        }
    }

    private fun cookieHeader(): String? {
        seedSavedCookies()
        val parts = LinkedHashMap<String, String>()
        for (k in REPLAY_KEYS) {
            sessionCookies[k]?.takeIf { it.isNotBlank() }?.let { parts[k] = it }
        }
        val saved = parseCookieHeader(MkvbaseSettings.cookies())
        for ((k, v) in saved) {
            if (v.isNotBlank() && !parts.containsKey(k)) parts[k] = v
        }
        return parts.entries.takeIf { it.isNotEmpty() }?.joinToString("; ") { "${it.key}=${it.value}" }
    }

    /**
     * After a solver-backed response, harvest the clearance cookie it earned
     * and replay it on plain requests. Without it every request re-enters
     * the solver, whose page load consumes the one-shot sequence number a
     * signed search was built with, so the retried request always mismatches.
     */
    private fun captureSolverCookies() {
        val killer = cfKiller ?: return
        runCatching {
            val fromHeaders = runCatching {
                killer.getCookieHeaders(base).toMultimap()["Cookie"]?.firstOrNull()
            }.getOrNull()
            val saved = killer.savedCookies
            val savedEntry = saved[base]
                ?: saved["mkvbase.site"]
                ?: saved["https://mkvbase.site/"]
                ?: saved.values.singleOrNull()
            val parsed = LinkedHashMap<String, String>()
            fromHeaders?.let { parsed.putAll(parseCookieHeader(it)) }
            savedEntry?.let { parsed.putAll(it) }
            parsed["cf_clearance"]?.takeIf { it.isNotBlank() }?.let {
                sessionCookies["cf_clearance"] = it
            }
            for (k in SESSION_KEYS) {
                if (sessionCookies[k].isNullOrBlank()) {
                    parsed[k]?.takeIf { it.isNotBlank() }?.let { sessionCookies[k] = it }
                }
            }
            val toStore = LinkedHashMap<String, String>()
            for (k in REPLAY_KEYS) {
                sessionCookies[k]?.takeIf { it.isNotBlank() }?.let { toStore[k] = it }
            }
            if (toStore.isNotEmpty()) MkvbaseSettings.saveCookiesFromResponse(toStore)
        }
    }

    private fun captureCookies(text: String, url: String, cookies: Map<String, String>) {
        for (k in REPLAY_KEYS) {
            val v = cookies[k]?.takeIf { it.isNotBlank() }
            if (v != null) {
                sessionCookies[k] = v
            }
        }
        for (k in REPLAY_KEYS) {
            if (!sessionCookies[k].isNullOrBlank()) continue
            val m = Regex("""(?:^|,\s*)$k=([^;]+)""").find(text) ?: continue
            sessionCookies[k] = m.groupValues[1].trim()
        }
        if (url.contains("/api/links") && SESSION_KEYS.any { sessionCookies[it].isNullOrBlank() }) {
            Log.w(TAG, "search: session incomplete after priming")
        }
        val toStore = REPLAY_KEYS.mapNotNull { k ->
            sessionCookies[k]?.takeIf { it.isNotBlank() }?.let { k to it }
        }.toMap()
        if (toStore.isNotEmpty()) MkvbaseSettings.saveCookiesFromResponse(toStore)
    }

    private fun isChallengeBody(text: String): Boolean {
        val head = text.take(2500).lowercase()
        return head.contains("just a moment") || head.contains("checking your browser") ||
            head.contains("cf-chl-") || head.contains("challenge-platform")
    }

    private data class ApiResponse(val text: String, val code: Int)

    private suspend fun getApi(url: String, extraHeaders: Map<String, String> = emptyMap()): ApiResponse? {
        val headers = commonHeaders + extraHeaders +
            (cookieHeader()?.let { mapOf("Cookie" to it) } ?: emptyMap())
        val direct = runCatching {
            app.get(url, timeout = 14, headers = headers)
        }.getOrNull()
        if (direct != null && direct.code in 200..299 && !isChallengeBody(direct.text)) {
            captureCookies(responseCookieText(direct), url, direct.cookies)
            return ApiResponse(direct.text, direct.code)
        }

        val killer = cfKiller ?: CloudflareKiller().also { cfKiller = it }
        // Solve on the home page so the WebView gets a normal HTML challenge page.
        val solveUrl = if (url == base || url == "$base/") url else "$base/"
        val solveHeaders = commonHeaders +
            (cookieHeader()?.let { mapOf("Cookie" to it) } ?: emptyMap())
        val solved = runCatching {
            app.get(solveUrl, timeout = 35, headers = solveHeaders, interceptor = killer)
        }.getOrNull()
        if (solved != null) {
            captureCookies(responseCookieText(solved), solved.url, solved.cookies)
            captureSolverCookies()
        } else {
            cfKiller = null
        }

        val retryHeaders = commonHeaders + extraHeaders +
            (cookieHeader()?.let { mapOf("Cookie" to it) } ?: emptyMap())
        val target = if (solveUrl == url) solved else runCatching {
            app.get(url, timeout = 14, headers = retryHeaders)
        }.getOrNull()
        if (target != null && target.code in 200..299 && !isChallengeBody(target.text)) {
            captureCookies(responseCookieText(target), url, target.cookies)
            return ApiResponse(target.text, target.code)
        }

        if (direct != null && !isChallengeBody(direct.text)) {
            captureCookies(responseCookieText(direct), url, direct.cookies)
            return ApiResponse(direct.text, direct.code)
        }
        return null
    }

    private fun responseCookieText(res: com.lagradost.nicehttp.NiceResponse): String =
        runCatching { res.okhttpResponse.headers.values("Set-Cookie").joinToString(",") }
            .getOrDefault("")

    suspend fun recentLinks(): List<VaultLink> {
        val res = getApi("$base/api/links") ?: return emptyList()
        return parseResults(res.text)
    }

    suspend fun trending(): List<String> {
        val res = getApi("$base/api/trending") ?: return emptyList()
        return parseTrending(res.text)
    }

    suspend fun searchLinks(query: String): List<VaultLink> = searchMutex.withLock {
        val clean = query.trim()
        if (clean.isEmpty()) return@withLock emptyList()
        if (!hasSession()) recentLinks()
        if (!hasSession()) {
            Log.w(TAG, "search: session priming failed")
            return@withLock emptyList()
        }
        runSignedSearch(clean)?.let { return@withLock it }
        // Signature/session mismatch: re-prime once, mirroring the web client.
        // Keep the clearance cookie so the retry stays on the plain path.
        for (k in SESSION_KEYS) sessionCookies.remove(k)
        recentLinks()
        if (!hasSession()) return@withLock emptyList()
        runSignedSearch(clean) ?: emptyList()
    }

    private fun hasSession(): Boolean =
        !sessionCookies["mkv_client_key"].isNullOrBlank() &&
            !sessionCookies["mkv_challenge"].isNullOrBlank()

    private suspend fun runSignedSearch(query: String): List<VaultLink>? {
        val clientKey = sessionCookies["mkv_client_key"] ?: return null
        val challenge = sessionCookies["mkv_challenge"] ?: return null
        val seq = sessionCookies["mkv_seq"] ?: "1"
        val parts = challenge.split(":", limit = 2)
        val prefix = parts[0]
        val difficulty = parts.getOrNull(1)?.toIntOrNull() ?: 2

        val t = System.currentTimeMillis()
        val encQuery = SearchSigning.xorHex(query, t)
        val pow = SearchSigning.powNonce(prefix, difficulty, encQuery)
        val ent = ENTROPY_SENT
        val sig = SearchSigning.hmacHex(clientKey, "$encQuery:$t:$seq:$pow:$ent")
        val url = "$base/api/links?q=$encQuery&t=$t&seq=$seq&pow=$pow&ent=$ent&sig=$sig"

        val res = getApi(url, mapOf("X-Requested-With" to "XMLHttpRequest")) ?: return null
        val root = runCatching { JSONObject(res.text) }.getOrNull() ?: return null
        if (root.has("error")) {
            Log.w(TAG, "search: endpoint answered an error")
            return null
        }
        return parseResults(res.text)
    }

    internal fun parseResults(json: String): List<VaultLink> {
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return emptyList()
        val arr = root.optJSONArray("results") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val title = o.optString("title").trim()
            val url = o.optString("url").trim()
            if (title.isBlank() || !url.startsWith("http")) return@mapNotNull null
            VaultLink(
                id = o.optLong("id", 0L),
                title = title,
                url = url,
                createdAt = o.optString("created_at"),
            )
        }
    }

    internal fun parseTrending(json: String): List<String> {
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return emptyList()
        val arr = root.optJSONArray("trending") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            arr.optString(i).replace(Regex("""\s+"""), " ").trim().takeIf { it.isNotBlank() }
        }
    }
}

internal fun parseCookieHeader(line: String): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    for (part in line.split(';')) {
        val eq = part.indexOf('=')
        if (eq <= 0) continue
        val name = part.substring(0, eq).trim()
        val value = part.substring(eq + 1).trim()
        if (name.isNotBlank()) out[name] = value
    }
    return out
}
