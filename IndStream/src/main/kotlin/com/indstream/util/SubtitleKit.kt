package com.indstream.util

import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.*
import java.math.BigInteger
import java.net.URLEncoder
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

object SubtitleKit {

    data class Track(
        val language: String,
        val url: String,
        val name: String = "",
    )

    private const val MAX_JSON_DEPTH = 8

    private val SUBTITLE_EXTENSIONS = listOf(
        ".srt", ".vtt", ".ass", ".ssa", ".ttml", ".dfxp", ".sub", ".sbv",
    )
    private val URL_FIELDS = listOf(
        "url", "file", "src", "link", "path", "source", "subtitleUrl", "subtitle_url", "sub_url",
    )
    private val LANGUAGE_FIELDS = listOf(
        "label", "name", "title", "languageName", "language_name", "language", "lang", "srclang", "locale",
    )
    private val NAME_FIELDS = listOf("name", "label", "title")

    fun fromMaster(master: ManifestKit.MasterPlaylist?, baseUrl: String): List<Track> {
        if (master == null) return emptyList()
        return master.subtitles.mapNotNull { rendition ->
            val uri = rendition.uri?.trim()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val language = rendition.language?.trim()?.takeIf { it.isNotBlank() }
                ?: rendition.name.trim().takeIf { it.isNotBlank() }
                ?: "Subtitle"
            Track(language, ManifestKit.resolveUrl(baseUrl, uri), rendition.name)
        }.distinctBy { it.url }
    }

    fun fromJson(root: Any?, baseUrl: String): List<Track> {
        if (root == null) return emptyList()
        val found = LinkedHashMap<String, Track>()

        fun add(urlRaw: String?, language: String?, name: String?) {
            val raw = urlRaw?.trim()?.replace("\\/", "/")?.takeIf { it.isNotBlank() } ?: return
            if (!looksLikeSubtitle(raw)) return
            val url = ManifestKit.resolveUrl(baseUrl, raw)
            if (found.containsKey(url)) return
            val lang = language?.trim().orEmpty().ifBlank { name?.trim().orEmpty() }.ifBlank { "Subtitle" }
            found[url] = Track(lang, url, name?.trim().orEmpty())
        }

        fun walk(node: Any?, depth: Int) {
            if (depth > MAX_JSON_DEPTH) return
            when (node) {
                is org.json.JSONObject -> {
                    val names = node.names() ?: return
                    for (i in 0 until names.length()) {
                        val key = names.optString(i)
                        val value = node.opt(key) ?: continue
                        if (value == org.json.JSONObject.NULL) continue
                        when (value) {
                            is org.json.JSONArray -> {
                                val subtitleList = isSubtitleKey(key)
                                for (j in 0 until value.length()) {
                                    when (val entry = value.opt(j)) {
                                        is org.json.JSONObject -> {
                                            if (subtitleList) add(entry.urlField(), entry.languageField(), entry.nameField())
                                            walk(entry, depth + 1)
                                        }
                                        is String -> if (subtitleList) add(entry, null, null)
                                        is org.json.JSONArray -> walk(entry, depth + 1)
                                    }
                                }
                            }
                            is org.json.JSONObject -> {
                                if (isSubtitleKey(key)) add(value.urlField(), value.languageField(), value.nameField())
                                walk(value, depth + 1)
                            }
                            is String -> if (isSubtitleKey(key)) add(value, null, null)
                        }
                    }
                }
                is org.json.JSONArray -> {
                    for (i in 0 until node.length()) {
                        val entry = node.opt(i)
                        if (entry is org.json.JSONObject) {
                            val u = entry.urlField()
                            if (u != null && looksLikeSubtitle(u)) {
                                add(u, entry.languageField(), entry.nameField())
                            }
                        }
                        walk(entry, depth + 1)
                    }
                }
            }
        }

        walk(root, 0)
        return found.values.toList()
    }

    fun merge(existing: List<Track>, extra: List<Track>): List<Track> {
        if (extra.isEmpty()) return existing
        if (existing.isEmpty()) return extra
        return (existing + extra).distinctBy { it.url }
    }

    fun splitSubtitleEndpoints(roots: List<Any?>): Pair<List<Any>, List<String>> {
        val endpoints = LinkedHashSet<String>()
        fun collect(node: Any?, depth: Int) {
            if (depth > MAX_JSON_DEPTH || node == null) return
            when (node) {
                is org.json.JSONObject -> {
                    val names = node.names() ?: return
                    for (i in 0 until names.length()) {
                        val key = names.optString(i)
                        val value = node.opt(key) ?: continue
                        if (value is String && isSubtitleKey(key)) endpoints.add(value)
                        collect(value, depth + 1)
                    }
                }
                is org.json.JSONArray -> for (i in 0 until node.length()) collect(node.opt(i), depth + 1)
            }
        }
        roots.forEach { collect(it, 0) }
        val cleaned = roots.mapNotNull { stripEndpointStrings(it) }
        return cleaned to endpoints.toList()
    }

    private fun stripEndpointStrings(node: Any?, depth: Int = 0): Any? {
        if (depth > MAX_JSON_DEPTH || node == null) return node
        return when (node) {
            is org.json.JSONObject -> {
                val out = org.json.JSONObject()
                val names = node.names() ?: return node
                for (i in 0 until names.length()) {
                    val key = names.optString(i)
                    val value = node.opt(key) ?: continue
                    if (value is String && isSubtitleKey(key)) continue
                    stripEndpointStrings(value, depth + 1)?.let { out.put(key, it) }
                }
                out
            }
            is org.json.JSONArray -> {
                val out = org.json.JSONArray()
                for (i in 0 until node.length()) {
                    stripEndpointStrings(node.opt(i), depth + 1)?.let { out.put(it) }
                }
                out
            }
            else -> node
        }
    }

    private fun org.json.JSONObject.urlField(): String? {
        for (key in URL_FIELDS) {
            val v = optString(key).trim()
            if (v.isNotBlank()) return v
        }
        return null
    }

    private fun org.json.JSONObject.languageField(): String? {
        for (key in LANGUAGE_FIELDS) {
            val v = optString(key).trim()
            if (v.isNotBlank()) return v
        }
        return null
    }

    private fun org.json.JSONObject.nameField(): String? {
        for (key in NAME_FIELDS) {
            val v = optString(key).trim()
            if (v.isNotBlank()) return v
        }
        return null
    }

    private fun isSubtitleKey(key: String): Boolean {
        val k = key.lowercase().replace("_", "").replace("-", "")
        return k == "sub" || k.endsWith("subs") || k.contains("subtitle") ||
            k.contains("caption") || k == "track" || k == "tracks" || k == "texttracks"
    }

    private fun looksLikeSubtitle(raw: String): Boolean {
        val lower = raw.lowercase()
        if (SUBTITLE_EXTENSIONS.any { lower.contains(it) }) return true
        val path = raw.substringBefore('?').substringBefore('#').lowercase()
        return path.contains("/subtitle") || path.contains("/caption") || path.contains("/subs/")
    }
}
