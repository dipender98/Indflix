package com.indstream.providers.moviebox

import com.indstream.Config

import android.util.Log
import com.indstream.shared.CleanMissException
import com.indstream.util.HttpKit
import com.indstream.util.LinkNaming
import com.indstream.shared.RawStream
import com.indstream.catalog.ServerSpec
import com.indstream.catalog.TmdbService
import com.indstream.util.catching
import com.indstream.util.withJsonSubtitles
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

import com.indstream.providers.ProviderResolver
import com.indstream.providers.ResolveContext

object MovieBoxResolver : ProviderResolver {

    override val id = "moviebox"
    override val needsEpisodeGuard = false
    override val missIsClean = true
    override val stageLabel = "moviebox"
    override val missMessage = "moviebox returned no streams (soft miss, no breaker trip)"

    override suspend fun resolve(ctx: ResolveContext): List<RawStream> =
        resolveMovieBox(ctx.spec, ctx.tmdbId, ctx.type, ctx.season, ctx.episode)

    @Volatile private var movieBoxToken: String? = null
    @Volatile private var movieBoxTokenAt: Long = 0L
    private const val MOVIEBOX_TOKEN_TTL_MS = 6 * 60 * 60 * 1000L
    private const val MOVIEBOX_THROTTLE_RETRY_MS = 2_000L

    private val NON_ALNUM_LOWER = Regex("""[^a-z0-9]""")
    private val MOVIEBOX_SEASON_END = Regex("""\s+S(\d+)(?:\s*-\s*S?(\d+))?$""", RegexOption.IGNORE_CASE)
    private val MOVIEBOX_SEASON_SUFFIX = Regex("""\s+S\d+(?:\s*-\s*S?\d+)?$""", RegexOption.IGNORE_CASE)
    private val MOVIEBOX_BRACKETS = Regex("""[\[(]([^\])]+)[\])]""", RegexOption.IGNORE_CASE)
    private val MOVIEBOX_BRACKET_REMOVE = Regex("""\s*[\(\[][^)\]]*[\)\]]""")
    private val MOVIEBOX_YEAR = Regex("""\s*\d{4}""")

internal suspend fun fetchMovieBoxBearer(forceRefresh: Boolean): String? {
        if (!forceRefresh) {
            movieBoxToken?.takeIf {
                System.currentTimeMillis() - movieBoxTokenAt < MOVIEBOX_TOKEN_TTL_MS
            }?.let { return it }
        }
        val base = "https://h5-api.aoneroom.com"
        val xUser = withTimeoutOrNull(8_000L) {
            catching {
                app.get("$base/wefeed-h5api-bff/app/get-latest-app-pkgs?app_name=moviebox",
                    timeout = 8)
            }.getOrNull()
        }?.headers?.get("x-user") ?: run { Log.w("MovieBox", "no x-user header"); return null }
        val t = catching { org.json.JSONObject(xUser).optString("token", "") }
            .getOrNull()?.takeIf { it.isNotBlank() }
            ?: run { Log.w("MovieBox", "no token in x-user"); return null }
        movieBoxToken = t
        movieBoxTokenAt = System.currentTimeMillis()
        return t
    }

    suspend fun prewarmMovieBoxToken(): String? = fetchMovieBoxBearer(forceRefresh = false)

    internal fun movieboxAuthRejected(httpCode: Int, jsonCode: String): Boolean =
        httpCode != 429 && (httpCode == 401 || httpCode == 403 || jsonCode != "0")

    internal fun movieboxSeasonEnd(rawTitle: String): Int? {
        val m = MOVIEBOX_SEASON_END.find(rawTitle) ?: return null
        return m.groupValues[2].toIntOrNull() ?: m.groupValues[1].toIntOrNull()
    }

    private val movieBoxPlayGate = Semaphore(1)
    @Volatile private var movieBoxPlayLastAt = 0L
    private const val MOVIEBOX_PLAY_STAGGER_MS = 1_500L

    internal const val MOVIEBOX_REFERER = "https://movieboxonline.net/"

    internal fun cloudFrontCookie(signCookie: String?): String? {
        if (signCookie.isNullOrBlank()) return null
        val parts = signCookie.split(";").map { it.trim().trim('"') }
            .filter { it.contains("=") && it.substringAfter("=").isNotBlank() }
        if (parts.isEmpty()) return null
        return parts.joinToString("; ")
    }

    internal fun isMovieboxNoticeUrl(url: String): Boolean =
        url.contains("macdn.aoneroom.com/other/", ignoreCase = true)

    private const val MOVIEBOX_MOBILE_SIGN_KEY = "NzZpUmwwN3MweFNOOWpxbUVXQXQ3OUVCSlp1bElRSXNWNjRGWnIyTw=="

    private val MOVIEBOX_MOBILE_HOSTS = listOf(
        "https://api6.aoneroom.com", "https://api5.aoneroom.com", "https://api4.aoneroom.com",
        "https://api4sg.aoneroom.com", "https://api3.aoneroom.com", "https://api6sg.aoneroom.com",
        "https://apig.inmoviebox.com", "https://apii.inmoviebox.com", "https://api7.aoneroom.com",
        "https://api.inmoviebox.com",
    )
    private const val MOVIEBOX_MOBILE_UA =
        "com.community.oneroom/50020042 (Linux; U; Android 14; en_IN; 22101316G; " +
            "Build/UD1A.230803.041; Cronet/145.0.7582.0)"
    private val MOVIEBOX_MOBILE_CLIENT_INFO = org.json.JSONObject()
        .put("package_name", "com.community.oneroom")
        .put("version_name", "3.0.03.0529.03")
        .put("version_code", 50020042)
        .put("os", "android")
        .put("os_version", "14")
        .put("device_id", (1..32).map { "0123456789abcdef"[(0..15).random()] }.joinToString(""))
        .put("install_store", "official")
        .put("gaid", "1b2212c1-dadf-43c3-a0c8-bd6ce48ae22d")
        .put("brand", "xiaomi")
        .put("model", "22101316G")
        .put("system_language", "en")
        .put("net", "NETWORK_WIFI")
        .put("region", "IN")
        .put("timezone", "Asia/Calcutta")
        .put("sp_code", "")
        .toString()
    @Volatile private var movieBoxMobileToken: String? = null
    @Volatile private var movieBoxMobileTokenAt = 0L
    private const val MOVIEBOX_MOBILE_TOKEN_TTL_MS = 6 * 60 * 60 * 1000L

    private fun movieBoxMd5Hex(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("MD5").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    internal fun movieBoxCanonicalUrl(url: String): String {
        val uri = java.net.URI.create(url)
        val path = uri.path.ifBlank { "/" }
        val query = uri.rawQuery ?: return path
        val pairs = query.split('&').filter { it.isNotEmpty() }.map { part ->
            val cut = part.indexOf('=')
            if (cut < 0) part to "" else part.substring(0, cut) to part.substring(cut + 1)
        }.sortedWith(compareBy({ it.first }, { it.second }))
        return if (pairs.isEmpty()) path else "$path?" + pairs.joinToString("&") { "${it.first}=${it.second}" }
    }

    private fun movieBoxSignature(
        method: String,
        accept: String,
        contentType: String,
        url: String,
        body: String?,
        ts: Long,
    ): String {
        val bytes = body?.takeIf { it.isNotEmpty() }?.toByteArray(Charsets.UTF_8)
        val bodyHash = bytes?.let { movieBoxMd5Hex(it.copyOfRange(0, minOf(it.size, 102400))) }.orEmpty()
        val bodyLength = bytes?.size?.toString().orEmpty()
        val canonical = listOf(
            method.uppercase(), accept, contentType, bodyLength, ts.toString(), bodyHash,
            movieBoxCanonicalUrl(url),
        ).joinToString("\n")
        val outer = String(android.util.Base64.decode(MOVIEBOX_MOBILE_SIGN_KEY, android.util.Base64.DEFAULT), Charsets.UTF_8)
        val key = android.util.Base64.decode(outer, android.util.Base64.DEFAULT)
        val mac = javax.crypto.Mac.getInstance("HmacMD5")
        mac.init(javax.crypto.spec.SecretKeySpec(key, "HmacMD5"))
        return "$ts|2|" + android.util.Base64.encodeToString(
            mac.doFinal(canonical.toByteArray(Charsets.UTF_8)),
            android.util.Base64.NO_WRAP,
        )
    }

    private suspend fun movieBoxMobileRequest(
        pathWithQuery: String,
        method: String = "GET",
        body: String? = null,
        bootstrap: Boolean = false,
    ): org.json.JSONObject? {
        val accept = "application/json"
        val contentType = "application/json; charset=utf-8"
        for (host in MOVIEBOX_MOBILE_HOSTS) {
            val url = host + pathWithQuery
            val ts = System.currentTimeMillis()
            val headers = LinkedHashMap<String, String>()
            headers["User-Agent"] = MOVIEBOX_MOBILE_UA
            headers["Accept"] = accept
            headers["Content-Type"] = contentType
            headers["x-client-token"] = "$ts," + movieBoxMd5Hex(ts.toString().reversed().toByteArray(Charsets.UTF_8))
            headers["x-tr-signature"] = movieBoxSignature(method, accept, contentType, url, body, ts)
            headers["x-client-info"] = MOVIEBOX_MOBILE_CLIENT_INFO
            headers["x-client-status"] = "0"
            if (!bootstrap) movieBoxMobileToken?.let { headers["Authorization"] = "Bearer $it" }
            val resp = catching {
                if (method == "POST") {
                    app.post(url, timeout = 12, headers = headers,
                        requestBody = body.orEmpty().toRequestBody(contentType.toMediaType()))
                } else {
                    app.get(url, timeout = 12, headers = headers)
                }
            }.getOrNull() ?: continue
            resp.headers["x-user"]?.let { raw ->
                catching { org.json.JSONObject(raw).optString("token", "") }.getOrNull()
                    ?.takeIf { it.isNotBlank() }?.let {
                        movieBoxMobileToken = it
                        movieBoxMobileTokenAt = System.currentTimeMillis()
                    }
            }
            if (resp.code == 200) return catching { org.json.JSONObject(resp.text) }.getOrNull()
            if (resp.code !in setOf(403, 407, 429, 500, 502, 503, 504)) break
        }
        return null
    }

    private suspend fun movieBoxMobileBearer(): String? {
        movieBoxMobileToken?.takeIf {
            System.currentTimeMillis() - movieBoxMobileTokenAt < MOVIEBOX_MOBILE_TOKEN_TTL_MS
        }?.let { return it }
        movieBoxMobileRequest(
            "/wefeed-mobile-bff/tab-operating?page=1&tabId=0&version=",
            bootstrap = true,
        ) ?: return null
        return movieBoxMobileToken
    }

    private val MOVIEBOX_DUB_LANGUAGES = mapOf(
        "hi" to "Hindi", "ta" to "Tamil", "te" to "Telugu", "bn" to "Bengali",
        "mr" to "Marathi", "pa" to "Punjabi", "ml" to "Malayalam", "kn" to "Kannada", "en" to "English",
    )

    private fun movieBoxDubLanguage(detail: org.json.JSONObject, subjectId: String): String {
        val dubs = detail.optJSONArray("dubs") ?: return ""
        for (i in 0 until dubs.length()) {
            val dub = dubs.optJSONObject(i) ?: continue
            if (dub.optString("subjectId", "") != subjectId) continue
            if (dub.optBoolean("original", false)) return ""
            MOVIEBOX_DUB_LANGUAGES[dub.optString("lanCode", "").lowercase()]?.let { return it }
            val named = dub.optString("lanName", "")
                .replace(Regex("""\s*dub\b""", RegexOption.IGNORE_CASE), "").trim()

            val code = dub.optString("lanCode", "").takeIf { it.isNotBlank() }
            val canonical = LinkNaming.languageNameOrNull(named) ?: code?.let { LinkNaming.languageNameOrNull(it) }
            return canonical ?: LinkNaming.canonicalSubtitleName(named)
                .takeIf { it in MOVIEBOX_DUB_LANGUAGES.values } ?: ""
        }
        return ""
    }

    internal fun movieBoxMobileStreams(
        detail: org.json.JSONObject,
        spec: ServerSpec,
        language: String,
    ): Pair<List<RawStream>, org.json.JSONArray> {
        val out = mutableListOf<RawStream>()
        val captions = org.json.JSONArray()
        val detectors = detail.optJSONArray("resourceDetectors") ?: return out to captions
        val seen = HashSet<String>()
        for (i in 0 until detectors.length()) {
            val rungs = detectors.optJSONObject(i)?.optJSONArray("resolutionList") ?: continue
            for (j in 0 until rungs.length()) {
                val rung = rungs.optJSONObject(j) ?: continue
                val url = rung.optString("resourceLink", "").takeIf { it.startsWith("http") } ?: continue
                val height = rung.optInt("resolution", 0)
                if (height in 1 until Config.MIN_HEIGHT || rung.optInt("requireMemberType", 0) != 0) continue
                if (isMovieboxNoticeUrl(url) || !seen.add(url)) continue
                rung.optJSONArray("extCaptions")?.let { caps ->
                    for (k in 0 until caps.length()) caps.optJSONObject(k)?.let { captions.put(it) }
                }
                val bytes = rung.optString("size", "").toLongOrNull() ?: 0L
                val sizeLabel = when {
                    bytes >= 1_000_000_000L -> java.lang.String.format(
                        java.util.Locale.US, "%.1fGB", bytes / 1_000_000_000.0,
                    )
                    bytes >= 1_000_000L -> java.lang.String.format(
                        java.util.Locale.US, "%.0fMB", bytes / 1_000_000.0,
                    )
                    else -> ""
                }
                val isHls = url.contains(".m3u8", ignoreCase = true)
                val isMpd = url.contains(".mpd", ignoreCase = true)
                out += RawStream(
                    serverId = spec.id,
                    serverName = spec.name,
                    url = url,
                    isM3u8 = isHls || isMpd,
                    qualityHint = height,
                    audioPriority = if (language.equals("Hindi", ignoreCase = true)) 4 else 2,
                    audioLabel = language,
                    sizeLabel = sizeLabel,
                    extraHeaders = mapOf("User-Agent" to MOVIEBOX_MOBILE_UA),
                    isDash = isMpd,
                )
            }
        }
        return out to captions
    }

    private suspend fun resolveMovieBoxMobile(
        spec: ServerSpec,
        title: String,
    ): List<RawStream> = withTimeoutOrNull(45_000L) {
        if (movieBoxMobileBearer() == null) return@withTimeoutOrNull emptyList()
        val searchBody = org.json.JSONObject()
            .put("page", 1).put("perPage", 20).put("keyword", title).toString()
        val root = movieBoxMobileRequest("/wefeed-mobile-bff/subject-api/search/v2", "POST", searchBody)
            ?: return@withTimeoutOrNull emptyList()
        val data = root.optJSONObject("data") ?: root
        val subjects = mutableListOf<org.json.JSONObject>()
        data.optJSONArray("items")?.let { arr ->
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { subjects += it }
        }
        data.optJSONArray("results")?.let { results ->
            for (i in 0 until results.length()) {
                results.optJSONObject(i)?.optJSONArray("subjects")?.let { arr ->
                    for (j in 0 until arr.length()) arr.optJSONObject(j)?.let { subjects += it }
                }
            }
        }
        val norm: (String) -> String = { t -> t.lowercase().replace(NON_ALNUM_LOWER, "") }
        val titleNorm = norm(title)
        val matched = subjects.filter { item ->
            val clean = item.optString("title", "")
                .replace(MOVIEBOX_SEASON_SUFFIX, "")
                .replace(MOVIEBOX_BRACKET_REMOVE, "")
                .replace(MOVIEBOX_YEAR, "")
                .trim()
            val candidate = norm(clean)
            candidate == titleNorm || (titleNorm.length >= 4 && candidate.startsWith(titleNorm))
        }.mapNotNull { it.optString("subjectId", "").takeIf { id -> id.isNotBlank() } }.distinct()
        if (matched.isEmpty()) return@withTimeoutOrNull emptyList()

        val out = java.util.Collections.synchronizedList(mutableListOf<RawStream>())
        val captions = org.json.JSONArray()
        coroutineScope {
            matched.take(6).map { sid ->
                async {
                    val detail = movieBoxMobileRequest("/wefeed-mobile-bff/subject-api/get?subjectId=$sid")
                        ?.let { it.optJSONObject("data") ?: it } ?: return@async
                    val (streams, subs) = movieBoxMobileStreams(detail, spec, movieBoxDubLanguage(detail, sid))
                    out += streams
                    for (i in 0 until subs.length()) captions.put(subs.opt(i))
                }
            }.awaitAll()
        }
        withJsonSubtitles(out.toList(), captions, "https://movie-box.co/")
    } ?: emptyList()

    internal fun decodeBase64Standard(input: String): ByteArray? = catching {
        val alpha = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val rev = IntArray(128) { -1 }
        alpha.forEachIndexed { i, c -> rev[c.code] = i }
        val s = input.filterNot { it.isWhitespace() }.trimEnd('=')
        require(s.isNotEmpty() && s.length % 4 != 1) { "bad b64" }
        require(s.all { it.code < 128 && rev[it.code] >= 0 }) { "bad b64" }
        val out = ByteArray(s.length * 3 / 4 + 3)
        var w = 0
        var i = 0
        while (i < s.length) {
            val c0 = rev[s[i].code]
            val c1 = if (i + 1 < s.length) rev[s[i + 1].code] else 0
            val c2 = if (i + 2 < s.length) rev[s[i + 2].code] else 0
            val c3 = if (i + 3 < s.length) rev[s[i + 3].code] else 0
            out[w++] = ((c0 shl 2) or (c1 shr 4)).toByte()
            if (i + 2 < s.length) out[w++] = (((c1 and 0xF) shl 4) or (c2 shr 2)).toByte()
            if (i + 3 < s.length) out[w++] = (((c2 and 0x3) shl 6) or c3).toByte()
            i += 4
        }
        out.copyOf(w)
    }.getOrNull()

    internal fun dashManifestFromPolicy(signCookie: String?): String? = catching {
        if (signCookie.isNullOrBlank()) return@catching null
        val raw = signCookie.split(";").map { it.trim() }
            .firstOrNull { it.startsWith("CloudFront-Policy=") }
            ?.substringAfter("=")?.trim()?.trim('"')?.takeIf { it.isNotBlank() }
            ?: return@catching null
        var std = raw.replace('-', '+').replace('~', '/').replace('_', '=')
        std = std.filterNot { it.isWhitespace() }
        if (std.isEmpty()) return@catching null
        val stripped = std.trimEnd('=')
        if (stripped.isEmpty() || stripped.contains('=')) return@catching null
        if (stripped.length % 4 == 1) return@catching null
        val pad = (4 - stripped.length % 4) % 4
        std = stripped + "=".repeat(pad)
        val json = decodeBase64Standard(std)?.let { String(it, Charsets.UTF_8) }
            ?: return@catching null
        val res = org.json.JSONObject(json)
            .optJSONArray("Statement")?.optJSONObject(0)?.optString("Resource")
            ?.takeIf { it.isNotBlank() } ?: return@catching null
        val base = res.trim().trimEnd('*').trimEnd('/')
        if (base.isBlank() || !base.startsWith("http")) return@catching null
        if (base.endsWith(".mpd", ignoreCase = true)) base else "$base/index.mpd"
    }.getOrNull()

    internal suspend fun <T> withMovieBoxPlayPermit(block: suspend () -> T): T {
        movieBoxPlayGate.acquire()
        try {
            val wait = MOVIEBOX_PLAY_STAGGER_MS - (System.currentTimeMillis() - movieBoxPlayLastAt)
            if (wait > 0) delay(wait)
            try {
                return block()
            } finally {
                movieBoxPlayLastAt = System.currentTimeMillis()
            }
        } finally {
            movieBoxPlayGate.release()
        }
    }

    private suspend fun resolveMovieBox(
        spec: ServerSpec,
        tmdbId: Int?,
        type: String,
        season: Int,
        episode: Int,
    ): List<RawStream> {
        val meta = try {
            TmdbService.fetchMeta(tmdbId ?: 0, type)
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            null
        }
        val title = meta?.name ?: run {
            throw CleanMissException("no title for tmdb=$tmdbId (title-keyed API)")
        }
        val seasonKey = if (season > 0) season else 1
        val episodeKey = if (episode > 0) episode else 1

        if (type == "movie") {
            val mobile = try {
                resolveMovieBoxMobile(spec, title)
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.w("MovieBox", "direct source failed: ${t.javaClass.simpleName}")
                emptyList()
            }
            if (mobile.isNotEmpty()) {
                Log.d("MovieBox", "direct source got ${mobile.size} streams")
                return mobile
            }
        }

        val host = "h5-api.aoneroom.com"
        val base = "https://$host"

        suspend fun movieBoxBearer(forceRefresh: Boolean): String? =
            fetchMovieBoxBearer(forceRefresh)

        val subjectType = if (type == "movie") 1 else 2
        fun unwrapData(json: org.json.JSONObject): org.json.JSONObject {
            val d = json.optJSONObject("data") ?: return json
            return d.optJSONObject("data") ?: d
        }
        var baseHeaders: Map<String, String> = emptyMap()
        var searchItems: org.json.JSONArray? = null
        val mbStart = System.currentTimeMillis()
        for (attempt in 0 until 2) {
            val budgetSec = if (attempt == 0) 15L else 12L
            if (attempt == 1 && System.currentTimeMillis() - mbStart > 30_000) {
                Log.w("MovieBox", "skipping auth-retry (>30s already spent) \u2014 keeps the chain inside the 65s kill")
                break
            }
            val token = movieBoxBearer(forceRefresh = attempt > 0) ?: return emptyList()
            baseHeaders = mapOf(
                "X-Client-Info" to "{\"timezone\":\"Africa/Nairobi\"}",
                "Accept-Language" to "en-US,en;q=0.5",
                "Accept" to "application/json",
                "Referer" to base,
                "Host" to host,
                "Connection" to "keep-alive",
                "Authorization" to "Bearer $token",
                "User-Agent" to "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/138.0.0.0 Safari/537.36",
            )
            val resp = withTimeoutOrNull(budgetSec * 1000L) {
                catching {
                    app.post("$base/wefeed-h5api-bff/subject/search", timeout = budgetSec, headers = baseHeaders,
                        json = mapOf(
                            "keyword" to title, "page" to 1, "perPage" to 24,
                            "subjectType" to subjectType,
                        ))
                }.getOrNull()
            }
            if (resp == null) {
                Log.w("MovieBox", "search no answer in ${budgetSec}s (attempt ${attempt + 1})")
                break
            }
            val root = catching { org.json.JSONObject(resp.text) }.getOrNull()
            val found = root?.let { unwrapData(it).optJSONArray("items") }
            if (found != null && found.length() > 0) {
                searchItems = found
                break
            }
            val jsonCode = root?.optString("code", "")?.takeIf { it.isNotBlank() } ?: "0"
            if (resp.code == 429) {
                Log.w("MovieBox", "search throttled (HTTP 429) â€” retrying once after delay")
                delay(MOVIEBOX_THROTTLE_RETRY_MS)
                val retryItems = withTimeoutOrNull(10_000L) {
                    catching {
                        app.post("$base/wefeed-h5api-bff/subject/search", timeout = 10, headers = baseHeaders,
                            json = mapOf(
                                "keyword" to title, "page" to 1, "perPage" to 24,
                                "subjectType" to subjectType,
                            ))
                    }.getOrNull()
                }?.let { r -> catching { org.json.JSONObject(r.text) }.getOrNull() }
                    ?.let { unwrapData(it).optJSONArray("items") }
                if (retryItems != null && retryItems.length() > 0) {
                    searchItems = retryItems
                } else {
                    Log.w("MovieBox", "throttle retry answered with no items")
                }
                break
            }
            val authRejected = movieboxAuthRejected(resp.code, jsonCode)
            if (!authRejected) {
                Log.w("MovieBox", "search answered with no items")
                break
            }
            if (attempt > 0) break
            Log.w("MovieBox", "search rejected (HTTP ${resp.code}, code=$jsonCode)" +
                " - retrying once with a fresh bearer token")
            movieBoxToken = null
        }
        val items = searchItems ?: run { Log.w("MovieBox", "no search items"); return emptyList() }

        val norm: (String) -> String = { t -> t.lowercase().replace(NON_ALNUM_LOWER, "") }
        val titleNorm = norm(title)
        val subjects = mutableListOf<SubjectRef>()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val id = item.optString("subjectId").takeIf { it.isNotBlank() } ?: continue
            val rawTitle = item.optString("title", "")
            val seasonEnd = movieboxSeasonEnd(rawTitle)
            val audioTag = MOVIEBOX_BRACKETS.findAll(rawTitle)
                .map { it.groupValues[1] }
                .firstOrNull { it.any { c -> c.isLetter() } && !it.any { c -> c.isDigit() } }
            val clean = rawTitle
                .replace(MOVIEBOX_SEASON_SUFFIX, "")
                .replace(MOVIEBOX_BRACKET_REMOVE, "")
                .replace(MOVIEBOX_YEAR, "")
                .trim()
            val cleanNorm = norm(clean)
            val matched = cleanNorm == titleNorm ||
                (titleNorm.length >= 4 && cleanNorm.startsWith(titleNorm))
            if (!matched) continue
            subjects += SubjectRef(id, seasonEnd ?: 0, audioTag, item.optString("detailPath", ""))
        }
        if (subjects.isEmpty()) {
            throw CleanMissException("no exact title match for '$title' in ${items.length()} search rows")
        }
        Log.d("MovieBox", "subjects=${subjects.map { it.id + ":S-end" + it.seasonEnd + ":" + (it.language ?: "orig") }}")

        val refererBase = MOVIEBOX_REFERER
        val out = mutableListOf<RawStream>()
        val seenUrls = java.util.Collections.synchronizedSet(mutableSetOf<String>())

        val subjectResults = kotlinx.coroutines.coroutineScope {
            subjects.map { ref ->
                async {
                    val subjectId = ref.id
                    val language = ref.language
                    if (type != "movie" && ref.seasonEnd in 1 until season) return@async emptyList<RawStream>()

                    val detailPath = ref.detailPath.takeIf { it.isNotBlank() } ?: withTimeoutOrNull(8_000L) {
                        catching {
                            app.get("https://h5.aoneroom.com/wefeed-h5-bff/web/post/list/subject?id=$subjectId",
                                timeout = 8).text
                        }.getOrNull()
                    }?.let { t ->
                        catching { org.json.JSONObject(t) }.getOrNull()
                            ?.optJSONObject("data")
                            ?.optJSONArray("items")?.optJSONObject(0)
                            ?.optJSONObject("subject")
                            ?.optString("detailPath", "").orEmpty()
                    }.orEmpty()
                    if (detailPath.isBlank()) return@async emptyList<RawStream>()

                    val reqHeaders = baseHeaders + mapOf(
                        "Referer" to "https://fmoviesunblocked.net/spa/videoPlayPage/movies/$detailPath?id=$subjectId&type=/movie/detail",
                        "Origin" to "https://fmoviesunblocked.net",
                    )
                    val params = buildString {
                        append("subjectId=$subjectId")
                        if (type != "movie") append("&se=$seasonKey&ep=$episodeKey")
                        append("&detailPath=$detailPath")
                    }

                    val (downloadObj, playObj) = kotlinx.coroutines.coroutineScope {
                        val d = async {
                            withTimeoutOrNull(8_000L) {
                                catching {
                                    app.get("$base/wefeed-h5api-bff/subject/download?$params",
                                        timeout = 8, headers = reqHeaders).text
                                }.getOrNull()
                            }?.let { t -> catching { org.json.JSONObject(t) }.getOrNull() }
                        }
                        val p = async {
                            withMovieBoxPlayPermit {
                                withTimeoutOrNull(8_000L) {
                                    catching {
                                        app.get("$base/wefeed-h5api-bff/subject/play?$params",
                                            timeout = 8, headers = reqHeaders).text
                                    }.getOrNull()
                                }?.let { t -> catching { org.json.JSONObject(t) }.getOrNull() }
                            }
                        }
                        (d.await() ?: org.json.JSONObject()) to (p.await() ?: org.json.JSONObject())
                    }

                    var lockedTotal = 0
                    fun addStreams(arr: org.json.JSONArray?, dash: Boolean): List<RawStream> {
                        if (arr == null) return emptyList()
                        val added = mutableListOf<RawStream>()
                        for (i in 0 until arr.length()) {
                            val s = arr.optJSONObject(i) ?: continue
                            if (s.optBoolean("vipLocked", false)) { lockedTotal++; continue }
                            val rawUrl = s.optString("url").takeIf { it.isNotBlank() } ?: continue
                            val sign = s.optString("signCookie").takeIf { it.isNotBlank() }
                            val cookie = cloudFrontCookie(sign)
                            var finalUrl = rawUrl
                            var isDashEntry = dash
                            if (dash) {
                                val manifest = dashManifestFromPolicy(sign)
                                if (manifest != null) {
                                    finalUrl = manifest
                                } else if (!rawUrl.contains(".mpd", ignoreCase = true) ||
                                    isMovieboxNoticeUrl(rawUrl)
                                ) {
                                    continue
                                }
                                isDashEntry = true
                            } else {
                                if (isMovieboxNoticeUrl(rawUrl)) continue
                                if (rawUrl.contains(".mpd", ignoreCase = true)) isDashEntry = true
                            }
                            if (!seenUrls.add(finalUrl)) continue
                            val resolution = s.optString("resolutions", "").toIntOrNull()
                                ?: s.optInt("resolution", 0)
                            val audio = LinkNaming.languageLabel(language)
                            val isHindi = audio.contains("Hindi")
                            val headers = LinkedHashMap<String, String>()
                            headers["Referer"] = refererBase
                            headers["User-Agent"] = HttpKit.userAgent
                            if (cookie != null) headers["Cookie"] = cookie
                            val isHls = finalUrl.contains(".m3u8", ignoreCase = true)
                            val isMpd = isDashEntry || finalUrl.contains(".mpd", ignoreCase = true)
                            added += RawStream(
                                serverId = spec.id,
                                serverName = spec.name,
                                url = finalUrl,
                                isM3u8 = isHls || isMpd,
                                referer = refererBase,
                                qualityHint = resolution,
                                audioPriority = if (isHindi) 4 else 2,
                                audioLabel = audio,
                                extraHeaders = headers,
                                isDash = isMpd,
                            )
                        }
                        return added
                    }
                    val downloads = unwrapData(downloadObj)
                    val play = unwrapData(playObj)
                    val streams = addStreams(downloads.optJSONArray("downloads"), dash = false) +
                        addStreams(play.optJSONArray("streams"), dash = false) +
                        addStreams(play.optJSONArray("dash"), dash = true)
                    if (lockedTotal > 0) Log.i("MovieBox", "$subjectId: $lockedTotal VIP-locked rendition(s) skipped")
                    withJsonSubtitles(streams, org.json.JSONArray().apply { put(downloads); put(play) }, base)
                }
            }.awaitAll()
        }
        subjectResults.forEach { out += it }
        if (out.isEmpty() && type != "movie" && subjects.isNotEmpty() &&
            subjects.all { it.seasonEnd in 1 until season }
        ) {
            throw CleanMissException("subjects cover up to S${subjects.maxOf { it.seasonEnd }}, requested S$season")
        }

        Log.d("MovieBox", "got ${out.size} streams from ${subjects.size} subjects")
        return out
    }
}

data class SubjectRef(
    val id: String,
    val seasonEnd: Int,
    val language: String?,
    val detailPath: String,
)
