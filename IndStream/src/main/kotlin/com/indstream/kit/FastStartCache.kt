package com.indstream.kit

import com.indstream.RawStream
import com.indstream.SubtitleKit

    object FastStartCache {
        private const val TTL_MS = 5 * 60 * 1000L
        private const val MAX_ENTRIES = 64
        private const val MAX_SUBTITLE_ENTRIES = 256
        private data class Entry(val streams: List<RawStream>, val expiresAt: Long)
        private data class SubtitleEntry(val tracks: List<SubtitleKit.Track>, val expiresAt: Long)
        private val map = java.util.concurrent.ConcurrentHashMap<String, Entry>()
        private val subtitles = java.util.concurrent.ConcurrentHashMap<String, SubtitleEntry>()
        private val subtitleProbes = java.util.concurrent.ConcurrentHashMap<String, Long>()

        fun key(tmdbId: Int, type: String, season: Int, episode: Int) = "$tmdbId|$type|$season|$episode"

        fun get(key: String): List<RawStream>? {
            val e = map[key] ?: return null
            if (System.currentTimeMillis() > e.expiresAt) { map.remove(key); return null }
            return e.streams
        }

        fun ageMs(key: String): Long {
            val e = map[key] ?: return -1L
            return (System.currentTimeMillis() - (e.expiresAt - TTL_MS)).coerceAtLeast(0)
        }

        fun put(key: String, streams: List<RawStream>) {
            if (streams.isEmpty()) return
            val now = System.currentTimeMillis()
            map.compute(key) { _, e ->
                val existing = e?.takeIf { now <= it.expiresAt }?.streams.orEmpty()
                // GD mirror tokens are single-use: issuing a new link invalidates the old one.
                val kept = if (streams.any { it.serverId.equals("gdmirror", true) }) {
                    existing.filterNot { it.serverId.equals("gdmirror", true) }
                } else existing
                Entry((kept + streams).distinctBy { it.url }, now + TTL_MS)
            }
            if (map.size > MAX_ENTRIES) {
                map.entries.removeIf { now > it.value.expiresAt }
                while (map.size > MAX_ENTRIES) {
                    map.entries.minByOrNull { it.value.expiresAt }
                        ?.let { map.remove(it.key) } ?: break
                }
            }
        }

        fun patchLabels(key: String, labels: Map<String, String>) {
            if (labels.isEmpty()) return
            val now = System.currentTimeMillis()
            map.computeIfPresent(key) { _, e ->
                if (now > e.expiresAt) e
                else Entry(
                    e.streams.map { s ->
                        labels[s.url]?.takeIf { it.isNotBlank() }?.let { s.copy(audioLabel = it) } ?: s
                    },
                    e.expiresAt,
                )
            }
        }

        fun patchManifests(key: String, manifests: Map<String, String>) {
            if (manifests.isEmpty()) return
            val now = System.currentTimeMillis()
            map.computeIfPresent(key) { _, e ->
                if (now > e.expiresAt) e
                else Entry(
                    e.streams.map { s ->
                        val text = manifests[s.url]?.takeIf { it.isNotBlank() }
                        if (text != null && s.inlineManifest.isNullOrBlank()) s.copy(inlineManifest = text) else s
                    },
                    e.expiresAt,
                )
            }
        }

        fun patchHeights(key: String, heights: Map<String, Int>) {
            if (heights.isEmpty()) return
            val now = System.currentTimeMillis()
            map.computeIfPresent(key) { _, e ->
                if (now > e.expiresAt) e
                else Entry(
                    e.streams.map { s ->
                        val h = heights[s.url] ?: return@map s
                        if (h > s.qualityHint) s.copy(qualityHint = h) else s
                    },
                    e.expiresAt,
                )
            }
        }

        fun subtitlesFor(url: String): List<SubtitleKit.Track> {
            val e = subtitles[url] ?: return emptyList()
            if (System.currentTimeMillis() > e.expiresAt) {
                subtitles.remove(url, e)
                return emptyList()
            }
            return e.tracks
        }

        fun subtitlesProbed(url: String): Boolean {
            val at = subtitleProbes[url] ?: return false
            if (System.currentTimeMillis() - at > TTL_MS) {
                subtitleProbes.remove(url)
                return false
            }
            return true
        }

        fun markSubtitlesProbed(url: String) {
            if (url.isBlank()) return
            subtitleProbes[url] = System.currentTimeMillis()
            while (subtitleProbes.size > MAX_SUBTITLE_ENTRIES * 2) {
                val oldest = subtitleProbes.minByOrNull { it.value }?.key ?: break
                subtitleProbes.remove(oldest)
            }
        }

        fun putSubtitles(url: String, tracks: List<SubtitleKit.Track>) {
            if (url.isBlank() || tracks.isEmpty()) return
            val now = System.currentTimeMillis()
            subtitles[url] = SubtitleEntry(tracks, now + TTL_MS)
            if (subtitles.size > MAX_SUBTITLE_ENTRIES) {
                subtitles.entries.removeIf { now > it.value.expiresAt }
                while (subtitles.size > MAX_SUBTITLE_ENTRIES) {
                    val oldest = subtitles.minByOrNull { it.value.expiresAt }?.key ?: break
                    subtitles.remove(oldest)
                }
            }
        }
    }
