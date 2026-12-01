package com.indstream.kit

import com.lagradost.cloudstream3.app
import kotlinx.coroutines.withTimeoutOrNull

import com.indstream.ManifestKit
import com.indstream.RawStream
import com.indstream.SubtitleKit
/** Attaches subtitle tracks found anywhere in a provider payload to every stream of that provider. */
internal fun withJsonSubtitles(
    streams: List<RawStream>,
    payload: Any?,
    baseUrl: String,
): List<RawStream> {
    if (streams.isEmpty() || payload == null) return streams
    val tracks = SubtitleKit.fromJson(payload, baseUrl)
    if (tracks.isEmpty()) return streams
    return streams.map { it.copy(subtitles = SubtitleKit.merge(it.subtitles, tracks)) }
}

internal suspend fun resolveSubtitleEndpoints(
    streams: List<RawStream>,
    roots: List<Any?>,
    baseUrl: String,
    headers: Map<String, String> = emptyMap(),
): List<RawStream> {
    if (streams.isEmpty() || roots.isEmpty()) return streams
    val (cleaned, endpoints) = SubtitleKit.splitSubtitleEndpoints(roots)
    val direct = withJsonSubtitles(streams, org.json.JSONArray().apply { cleaned.forEach { put(it) } }, baseUrl)
    if (endpoints.isEmpty()) return direct
    val fetched = mutableListOf<Any>()
    for (rawUrl in endpoints.distinct().take(2)) {
        val url = ManifestKit.resolveUrl(baseUrl, rawUrl)
        val text = withTimeoutOrNull(6_000L) {
            catching { app.get(url, timeout = 6, headers = headers).text }.getOrNull()
        } ?: continue
        val parsed = catching { org.json.JSONArray(text) }.getOrNull()
            ?: catching { org.json.JSONObject(text) }.getOrNull() ?: continue
        fetched += parsed
    }
    if (fetched.isEmpty()) return direct
    return withJsonSubtitles(direct, org.json.JSONArray().apply { fetched.forEach { put(it) } }, baseUrl)
}
