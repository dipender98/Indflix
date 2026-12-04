package com.indstream.providers.netnaija

import com.indstream.Config

import com.lagradost.cloudstream3.app
import java.net.URLEncoder
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

import com.indstream.util.Base64Kit
import com.indstream.util.HttpKit
import com.indstream.util.LinkNaming
import com.indstream.shared.RawStream
import com.indstream.catalog.ServerSpec
import com.indstream.catalog.TmdbService

import com.indstream.providers.ProviderResolver
import com.indstream.providers.ResolveContext

object NetNaijaResolver : ProviderResolver {

    override val id = "netnaija"
    override val needsEpisodeGuard = false
    override val missIsClean = true
    override val stageLabel = "netnaija api"
    override val missMessage = "netnaija returned no streams (soft miss, no breaker trip)"
    override suspend fun resolve(ctx: ResolveContext): List<RawStream> =
        resolveFor(ctx.spec, ctx.tmdbId, ctx.type, ctx.season, ctx.episode)

    private const val BASE = "https://h5-api.aoneroom.com"
    private const val H5 = "https://h5.aoneroom.com"
    private const val SITE = "https://netnaija.film"
    private const val SOURCE = "webNetNaijaSite"
    private const val TTL_MS = 30 * 60 * 1000L
    private val YEAR = Regex("""\b(?:19|20)\d{2}\b""")
    private val BRACKETS = Regex("""[\[(]([^\])]+)[\])]""")
    private val NON_ALNUM = Regex("""[^\p{L}\p{N}]+""")

    @Volatile private var token: String? = null
    @Volatile private var tokenAt = 0L

    private suspend fun resolveFor(
        spec: ServerSpec,
        tmdbId: Int,
        type: String,
        season: Int,
        episode: Int,
    ): List<RawStream> {
        val meta = TmdbService.fetchMeta(tmdbId, type) ?: return emptyList()
        val title = meta.name ?: return emptyList()
        return resolveByTitle(spec, title, meta.year, type, season, episode)
    }

    suspend fun resolveByTitle(
        spec: ServerSpec,
        title: String,
        year: String?,
        type: String,
        season: Int,
        episode: Int,
    ): List<RawStream> {
        val bearer = bearer(false) ?: return emptyList()
        val subjectType = if (type == "movie") 1 else 2
        var items = search(title, subjectType, bearer)
        if (items.length() == 0 && year != null) {
            items = search("$title $year", subjectType, bearer)
        }
        if (items.length() == 0) {
            token = null
            val fresh = bearer(true) ?: return emptyList()
            items = search(title, subjectType, fresh)
        }
        if (items.length() == 0) return emptyList()

        val wanted = normalize(title)
        val subjects = ArrayList<Subject>()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val id = item.optString("subjectId").trim().takeIf { it.isNotBlank() } ?: continue
            val rawTitle = item.optString("title")
            val clean = rawTitle.replace(BRACKETS, "").replace(YEAR, "").replace(Regex("""\s{2,}"""), " ").trim()
            val candidate = normalize(clean)
            if (candidate != wanted && !(wanted.length >= 4 && candidate.startsWith(wanted))) continue
            subjects += Subject(
                id = id,
                detailPath = item.optString("detailPath").trim(),
                seasonEnd = seasonEnd(rawTitle),
                language = languageOf(rawTitle),
            )
        }
        if (subjects.isEmpty()) return emptyList()

        val out = LinkedHashMap<String, RawStream>()
        for (subject in subjects.take(6)) {
            if (type != "movie" && subject.seasonEnd in 1 until season) continue
            val detailPath = subject.detailPath.ifBlank { detailPath(subject.id, bearer) }
            if (detailPath.isBlank()) continue
            val encoded = URLEncoder.encode(detailPath, "UTF-8")
            val params = "subjectId=${subject.id}&se=${if (type == "movie") 0 else season}" +
                "&ep=${if (type == "movie") 0 else episode}&detailPath=$encoded"
            val playHeaders = headers(bearer).toMutableMap().apply {
                put("Referer", "$SITE/videoPlayPage/$detailPath")
                put("Origin", SITE)
            }
            for (path in listOf("play", "download")) {
                val root = requestJson("$BASE/wefeed-h5api-bff/subject/$path?$params", playHeaders) ?: continue
                val data = unwrap(root)
                addStreams(spec, out, data.optJSONArray("streams"), subject.language, playHeaders)
                addStreams(spec, out, data.optJSONArray("hls"), subject.language, playHeaders)
                addStreams(spec, out, data.optJSONArray("dash"), subject.language, playHeaders)
                addStreams(spec, out, data.optJSONArray("downloads"), subject.language, playHeaders)
            }
            if (out.size >= 12) break
        }
        return out.values.toList()
    }

    private data class Subject(val id: String, val detailPath: String, val seasonEnd: Int, val language: String)

    private suspend fun bearer(force: Boolean): String? {
        if (!force) token?.takeIf { System.currentTimeMillis() - tokenAt < TTL_MS }?.let { return it }
        val response = runCatching {
            app.get(
                "$BASE/wefeed-h5api-bff/app/get-latest-app-pkgs?app_name=moviebox",
                headers = headers(null),
            )
        }.getOrNull() ?: return null
        val raw = response.headers["x-user"] ?: response.headers["X-User"] ?: return null
        val fresh = runCatching { JSONObject(raw).optString("token") }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: return null
        token = fresh
        tokenAt = System.currentTimeMillis()
        return fresh
    }

    private suspend fun search(title: String, subjectType: Int, bearer: String): JSONArray {
        val body = JSONObject()
            .put("keyword", title).put("page", 1).put("perPage", 24).put("subjectType", subjectType)
        val root = requestJson("$BASE/wefeed-h5api-bff/subject/search", headers(bearer), body.toString())
            ?: return JSONArray()
        return unwrap(root).optJSONArray("items") ?: JSONArray()
    }

    private suspend fun detailPath(subjectId: String, bearer: String): String {
        val body = requestJson(
            "$H5/wefeed-h5-bff/web/post/list/subject?id=$subjectId",
            headers(bearer),
        ) ?: return ""
        return body.optJSONObject("data")?.optJSONArray("items")?.optJSONObject(0)
            ?.optJSONObject("subject")?.optString("detailPath").orEmpty()
    }

    private suspend fun requestJson(url: String, headers: Map<String, String>, body: String? = null): JSONObject? {
        return runCatching {
            val response = if (body == null) app.get(url, headers = headers, timeout = 10)
            else app.post(
                url,
                headers = headers + ("Content-Type" to "application/json; charset=utf-8"),
                requestBody = body.toRequestBody("application/json".toMediaType()),
                timeout = 10,
            )
            if (response.isSuccessful) JSONObject(response.text) else null
        }.getOrNull()
    }

    private fun addStreams(
        spec: ServerSpec,
        out: MutableMap<String, RawStream>,
        array: JSONArray?,
        language: String,
        headers: Map<String, String>,
    ) {
        if (array == null) return
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            if (item.optBoolean("vipLocked", false)) continue
            val rawUrl = item.optString("url").trim()
            val signCookie = item.optString("signCookie")
            val policy = policyResource(signCookie)
            val url = (policy ?: rawUrl).takeIf { it.startsWith("http") } ?: continue
            if (url.contains("macdn.aoneroom.com/other/", true)) continue
            val quality = Regex("""(\d{3,4})""").find(item.optString("resolutions"))?.groupValues?.get(1)?.toIntOrNull()
                ?: item.optInt("resolution", 0).takeIf { it in 144..4320 }
                ?: 0
            if (quality in 1 until Config.MIN_HEIGHT) continue
            val hls = url.contains(".m3u8", true)
            val dash = url.contains(".mpd", true)
            val streamHeaders = headers.toMutableMap().apply {
                remove("Authorization")
                remove("Cookie")
                put("Accept", "*/*")
                put("Referer", "$SITE/")
                put("Origin", SITE)
                val signHeader = item.optString("signHeaderKey").trim()
                if (signHeader.isNotBlank() && signCookie.isNotBlank()) put(signHeader, signCookie)
                cloudFrontCookie(signCookie)?.let { put("Cookie", it) }
            }
            out.putIfAbsent(
                url,
                RawStream(
                    serverId = spec.id,
                    serverName = spec.name,
                    url = url,
                    isM3u8 = hls || dash,
                    referer = SITE,
                    qualityHint = quality,
                    audioLabel = language,
                    extraHeaders = streamHeaders,
                    isDash = dash,
                ),
            )
        }
    }

    private fun unwrap(root: JSONObject): JSONObject {
        val data = root.optJSONObject("data") ?: return root
        return data.optJSONObject("data") ?: data
    }

    private fun headers(bearer: String?): Map<String, String> = buildMap {
        put("User-Agent", HttpKit.userAgent)
        put("Accept", "application/json")
        put("Origin", SITE)
        put("Referer", "$SITE/")
        put("X-Request-Lang", "en")
        put("X-Client-Info", """{"timezone":"Asia/Calcutta"}""")
        put("Accept-Language", "en-US,en;q=0.9")
        put("X-Source", SOURCE)
        bearer?.takeIf { it.isNotBlank() }?.let {
            put("Authorization", "Bearer $it")
            put("Cookie", "token=$it")
        }
    }

    private fun policyResource(signCookie: String?): String? {
        if (signCookie.isNullOrBlank()) return null
        val encoded = Regex("""Edge-Cache-Cookie=urlprefix=([^:;\s]+)""").find(signCookie)
            ?.groupValues?.get(1) ?: return null
        val decoded = runCatching { String(Base64Kit.decode(encoded), Charsets.UTF_8) }.getOrNull()
            ?.trimEnd('/') ?: return null
        return if (decoded.endsWith(".mpd", true)) decoded else "$decoded/index.mpd"
    }

    private fun cloudFrontCookie(signCookie: String?): String? {
        if (signCookie.isNullOrBlank()) return null
        return signCookie.split(';').map { it.trim() }
            .filter { it.startsWith("CloudFront-") }
            .takeIf { it.isNotEmpty() }
            ?.joinToString("; ")
    }

    private fun normalize(value: String): String = NON_ALNUM.replace(value.lowercase(), "")

    private fun seasonEnd(title: String): Int =
        Regex("""(?i)\bS(?:eason)?\s*0?(\d{1,2})(?:\s*[-–]\s*S?0?(\d{1,2}))?\b""")
            .find(title)?.groupValues?.get(2)?.toIntOrNull()
            ?: Regex("""(?i)\bS(?:eason)?\s*0?(\d{1,2})\b""")
                .find(title)?.groupValues?.get(1)?.toIntOrNull()
            ?: 0

    private fun languageOf(title: String): String {
        val bracket = BRACKETS.findAll(title).map { it.groupValues[1] }
            .firstOrNull { value -> value.any { it.isLetter() } && value.none { it.isDigit() } }
            ?: return ""
        return LinkNaming.languageNameOrNull(bracket).orEmpty()
    }
}
