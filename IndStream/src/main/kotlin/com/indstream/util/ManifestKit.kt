package com.indstream.util

import com.indstream.Config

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

object ManifestKit {

    private val SCHEME_HOST = Regex("""^https?://[^/]+""")
    private val SCHEME_PREFIX = Regex("https?://")
    private val ATTR_RE = Regex("""([A-Za-z0-9-]+)=("([^"]*)"|[^,\s]*)""")

    fun isUndeterminedLanguage(value: String?): Boolean = value?.trim()?.equals("und", true) == true

    private val MPD_SET_RE = Regex("""<AdaptationSet\b([^>]*)>(.*?)</AdaptationSet>""", RegexOption.DOT_MATCHES_ALL)
    private val MPD_REP_RE = Regex("""<Representation\b([^>]*?)/?>""")
    private val XML_ATTR_RE = Regex("""([\w:.-]+)\s*=\s*"([^"]*)"""")
    private val DIGITS_RE = Regex("""\d+""")
    private val URL_HEIGHT_RE = Regex("""(?<!\d)(\d{3,4})p(?!\d)""", RegexOption.IGNORE_CASE)

    private val HLS_RESOLUTION = Regex("""RESOLUTION=(\d+x\d+)""", RegexOption.IGNORE_CASE)
    private val HLS_BANDWIDTH = Regex("""BANDWIDTH=(\d+)""", RegexOption.IGNORE_CASE)

    fun normalizeHls(text: String): String {
        if (!text.contains("#EXT", true)) return text
        var out = text
        val splitAttribute = Regex("""(="[^"\r\n]*)\r?\n([^"\r\n]*")""")
        while (splitAttribute.containsMatchIn(out)) {
            out = splitAttribute.replace(out) { it.groupValues[1] + " " + it.groupValues[2] }
        }
        return Regex("""(\bURI=")([^"]+)("\?)([^"\s,]*)""").replace(out) { match ->
            "${match.groupValues[1]}${match.groupValues[2]}?${match.groupValues[4]}\""
        }
    }

    fun availableHeights(text: String?): List<Int> {
        if (text.isNullOrBlank()) return emptyList()
        return normalizeHls(text).lineSequence()
            .filter { it.trimStart().startsWith("#EXT-X-STREAM-INF", true) }
            .mapNotNull { line ->
                HLS_RESOLUTION.find(line)?.groupValues?.get(1)
                    ?.substringAfter('x')?.substringAfter('X')?.toIntOrNull()
            }
            .filter { it > 0 }
            .distinct()
            .sortedDescending()
            .toList()
    }

    fun dedupeHlsMaster(text: String): String {
        val normalized = normalizeHls(text)
        if (!normalized.contains("#EXT-X-STREAM-INF", true)) return normalized
        val lines = normalized.lines()
        data class Variant(val start: Int, val end: Int, val key: String, val bandwidth: Long)

        val variants = ArrayList<Variant>()
        var i = 0
        while (i < lines.size) {
            val trimmed = lines[i].trim()
            if (trimmed.startsWith("#EXT-X-STREAM-INF", true)) {
                var j = i + 1
                while (j < lines.size && (lines[j].isBlank() || lines[j].trimStart().startsWith("#"))) j++
                if (j < lines.size) {
                    val key = HLS_RESOLUTION.find(trimmed)?.groupValues?.get(1)
                        ?: lines[j].trim()
                    val bandwidth = HLS_BANDWIDTH.find(trimmed)?.groupValues?.get(1)?.toLongOrNull() ?: 0
                    variants += Variant(i, j, key, bandwidth)
                    i = j + 1
                    continue
                }
            }
            i++
        }
        if (variants.isEmpty()) return text

        val best = HashMap<String, Variant>()
        for (variant in variants) {
            val current = best[variant.key]
            if (current == null || variant.bandwidth > current.bandwidth) best[variant.key] = variant
        }
        val keep = best.values.map { it.start to it.end }.toHashSet()
        val out = ArrayList<String>(lines.size)
        i = 0
        while (i < lines.size) {
            val trimmed = lines[i].trim()
            if (trimmed.startsWith("#EXT-X-I-FRAME-STREAM-INF", true)) {
                i++
                continue
            }
            val variant = variants.firstOrNull { it.start == i }
            if (variant != null) {
                if ((variant.start to variant.end) in keep) {
                    for (k in variant.start..variant.end) out += lines[k]
                }
                i = variant.end + 1
            } else {
                out += lines[i]
                i++
            }
        }
        return out.joinToString("\n")
    }

    fun resolveUrl(base: String, path: String): String {
        if (path.startsWith("http", ignoreCase = true)) return path
        if (path.startsWith("//")) return "https:$path"
        val schemeHost = SCHEME_HOST.find(base)?.value ?: return path
        val resolved = runCatching { java.net.URI(base).resolve(path).toString() }.getOrNull()
        return resolved?.takeIf { it.startsWith("http") }
            ?: if (path.startsWith("/")) "$schemeHost$path" else "$schemeHost/$path"
    }

    data class Variant(
        val url: String,
        val height: Int,
        val bandwidth: Long,
        val codecs: String? = null,
        val audioGroup: String? = null,
        val subtitlesGroup: String? = null,
        val width: Int = 0,
    )

    data class MediaRendition(
        val type: String,
        val groupId: String,
        val name: String,
        val language: String?,
        val uri: String?,
        val forced: Boolean = false,
        val default: Boolean = false,
    )

    data class MasterPlaylist(
        val variants: List<Variant>,
        val audio: List<MediaRendition>,
        val subtitles: List<MediaRendition>,
    ) {
        val isMultiAudio: Boolean get() = audio.map { it.groupId }.distinct().size > 1 ||
            audio.map { it.language }.filterNotNull().distinct().size > 1
        val hasSubtitles: Boolean get() = subtitles.isNotEmpty()
    }

    fun parseMaster(text: String?, baseUrl: String = ""): MasterPlaylist? {
        if (text.isNullOrBlank()) return null
        val lines = normalizeHls(text).lines()
        val variants = mutableListOf<Variant>()
        val media = mutableListOf<MediaRendition>()

        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            when {
                line.startsWith("#EXT-X-MEDIA:") -> {
                    parseMediaTag(line)?.let { media.add(it) }
                }
                line.startsWith("#EXT-X-STREAM-INF:") -> {
                    val attrs = parseAttrs(line.removePrefix("#EXT-X-STREAM-INF:"))
                    val uri = lines.getOrNull(i + 1)?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("#") }
                    if (uri != null) {
                        val (w, h) = parseResolution(attrs["RESOLUTION"])
                        variants.add(
                            Variant(
                                url = resolveUrl(baseUrl, uri),
                                height = h,
                                bandwidth = attrs["BANDWIDTH"]?.toLongOrNull() ?: 0L,
                                codecs = attrs["CODECS"],
                                audioGroup = attrs["AUDIO"],
                                subtitlesGroup = attrs["SUBTITLES"],
                                width = w,
                            )
                        )
                    }
                    i++
                }
            }
            i++
        }

        return if (variants.isEmpty() && media.isEmpty()) null
        else MasterPlaylist(
            variants = variants,
            audio = media.filter { it.type.equals("AUDIO", ignoreCase = true) },
            subtitles = media.filter { it.type.equals("SUBTITLES", ignoreCase = true) },
        )
    }

    private fun parseMediaTag(attrStr: String): MediaRendition? {
        val attrs = parseAttrs(attrStr)
        val type = attrs["TYPE"] ?: return null
        val groupId = attrs["GROUP-ID"] ?: attrs["GROUP"] ?: return null
        val name = attrs["NAME"] ?: attrs["LANGUAGE"] ?: attrs["LANG"] ?: "Audio"
        return MediaRendition(
            type = type,
            groupId = groupId,
            name = name,
            language = attrs["LANGUAGE"] ?: attrs["LANG"] ?: attrs["LANGUAGE-CODE"],
            uri = attrs["URI"],
            forced = attrs["FORCED"] == "YES",
            default = attrs["DEFAULT"] == "YES" || attrs["AUTOSELECT"] == "YES",
        )
    }

    fun parseAttrs(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        ATTR_RE.findAll(raw).forEach { m ->
            val key = m.groupValues[1]
            val quoted = m.groupValues[2].startsWith("\"")
            out[key] = if (quoted) m.groupValues[3] else m.groupValues[2]
        }
        return out
    }

    data class Representation(
        val id: String,
        val height: Int,
        val bandwidth: Long,
        val codecs: String? = null,
        val width: Int = 0,
    )

    fun parseMpd(text: String?): List<Representation> {
        if (text.isNullOrBlank()) return emptyList()
        val reps = mutableListOf<Representation>()

        MPD_SET_RE.findAll(text).forEach { setMatch ->
            val setAttrs = parseXmlAttrs(setMatch.groupValues[1])
            val setVideo = setAttrs["mimeType"]?.contains("video", ignoreCase = true) == true ||
                setAttrs["contentType"]?.contains("video", ignoreCase = true) == true
            MPD_REP_RE.findAll(setMatch.groupValues[2]).forEach { repMatch ->
                val attrs = parseXmlAttrs(repMatch.groupValues[1])
                val repMime = attrs["mimeType"]
                val isVideo = if (repMime != null) repMime.contains("video", ignoreCase = true) else setVideo
                if (!isVideo) return@forEach
                val height = attrs["height"]?.toIntOrNull() ?: 0
                reps.add(
                    Representation(
                        id = attrs["id"] ?: "",
                        height = height,
                        bandwidth = attrs["bandwidth"]?.toLongOrNull() ?: 0L,
                        codecs = attrs["codecs"],
                        width = attrs["width"]?.toIntOrNull() ?: 0,
                    )
                )
            }
        }
        return reps
    }

    private val AUDIO_CODEC_RE =
        Regex("""(?i)\b(?:mp4a|ac-3|ec-3|ac3|eac3|opus|vorbis|flac|dtsc|dtsh|dtsl|dtsx|mha1|mhm1)\b""")
    private val MPD_LABEL_RE =
        Regex("""<Label\b[^>]*>(.*?)</Label>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))

    fun mpdAudioLanguages(text: String?): List<String> {
        if (text.isNullOrBlank() || !text.contains("<MPD", ignoreCase = true)) return emptyList()
        val out = LinkedHashSet<String>()
        for (setMatch in MPD_SET_RE.findAll(text)) {
            val body = setMatch.groupValues[2]
            val setAttrs = parseXmlAttrs(setMatch.groupValues[1])
            val reps = MPD_REP_RE.findAll(body).map { parseXmlAttrs(it.groupValues[1]) }.toList()
            fun isAudioMime(value: String?) = value.orEmpty().contains("audio", ignoreCase = true)
            val isAudio = isAudioMime(setAttrs["mimeType"]) ||
                isAudioMime(setAttrs["contentType"]) ||
                setAttrs.containsKey("audioSamplingRate") ||
                AUDIO_CODEC_RE.containsMatchIn(setAttrs["codecs"].orEmpty()) ||
                reps.any {
                    isAudioMime(it["mimeType"]) ||
                        it.containsKey("audioSamplingRate") ||
                        AUDIO_CODEC_RE.containsMatchIn(it["codecs"].orEmpty())
                } ||
                body.contains("""contentType="audio"""", ignoreCase = true) ||
                body.contains("AudioChannelConfiguration", ignoreCase = true)
            if (!isAudio) continue

            val declared = LinkedHashSet<String>()
            fun addDeclared(attrs: Map<String, String>) {
                for (key in listOf("lang", "xml:lang")) {
                    val value = attrs[key]?.trim().orEmpty()
                    if (value.isNotBlank() && !isUndeterminedLanguage(value)) declared += value
                }
            }
            addDeclared(setAttrs)
            reps.forEach(::addDeclared)
            val tagged = declared
                .flatMap { LinkNaming.languageNames(it.substringBefore('-').trim()) }
                .distinct()
            if (tagged.isNotEmpty()) {
                out += tagged
                continue
            }

            val readable = mutableListOf<String>()
            setAttrs["name"]?.let { readable += it }
            setAttrs["label"]?.let { readable += it }
            for (rep in reps) {
                rep["name"]?.let { readable += it }
                rep["label"]?.let { readable += it }
            }
            MPD_LABEL_RE.findAll(body).mapTo(readable) { it.groupValues[1].trim() }
            for (name in readable) {
                LinkNaming.languageNames(name).takeIf { it.isNotEmpty() }?.let { out += it }
            }
        }
        return out.toList()
    }

    private fun parseXmlAttrs(raw: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        XML_ATTR_RE.findAll(raw).forEach { m -> out[m.groupValues[1]] = m.groupValues[2] }
        return out
    }

    fun bestHeight(variants: List<Variant>): Int =
        variants.maxOfOrNull { normalizeHeight(it.width, it.height) } ?: 0

    fun parseResolution(raw: String?): Pair<Int, Int> {
        if (raw.isNullOrBlank()) return 0 to 0
        val nums = DIGITS_RE.findAll(raw).mapNotNull { it.value.toIntOrNull() }.toList()
        if (nums.size < 2) return 0 to 0
        return nums[0] to nums[1]
    }

    fun normalizeHeight(width: Int, height: Int): Int {
        if (width <= 0) return height.coerceAtLeast(0)
        val wide = ((width * 9 + 8) / 16).coerceAtLeast(0)
        return max(height, wide)
    }

    fun bestHeightOf(text: String?, url: String): Int {
        if (text.isNullOrBlank()) return 0
        return if (text.contains("<MPD", ignoreCase = true)) {
            parseMpd(text).maxOfOrNull { normalizeHeight(it.width, it.height) } ?: 0
        } else {
            parseMaster(text, url)?.let { bestHeight(it.variants) } ?: 0
        }
    }

    fun qualityLabel(height: Int): String = when {
        height >= 2160 -> "4K"
        height >= 1440 -> "1440p"
        height >= 1080 -> "1080p"
        height >= 720 -> "720p"
        height >= 480 -> "480p"
        height >= 360 -> "360p"
        height > 0 -> "${height}p"
        else -> "Auto"
    }

    fun maxQuality(a: Int, b: Int): Int = if (a <= 0) b else if (b <= 0) a else max(a, b)

    fun resolutionFromUrl(url: String?): Int {
        if (url.isNullOrBlank()) return 0
        return URL_HEIGHT_RE.findAll(url).maxOfOrNull {
            it.groupValues[1].toIntOrNull() ?: 0
        } ?: 0
    }

    private fun declaredLanguageOf(rendition: MediaRendition): String? {
        val lang = rendition.language?.trim().orEmpty()
        if (lang.isNotBlank() && !isUndeterminedLanguage(lang)) {

            LinkNaming.languageNames(lang.substringBefore('-').trim()).firstOrNull()?.let { return it }
        }
        return LinkNaming.languageNames(rendition.name).firstOrNull()
    }

    fun isHindi(rendition: MediaRendition): Boolean = declaredLanguageOf(rendition) == "Hindi"

    fun isEnglish(rendition: MediaRendition): Boolean = declaredLanguageOf(rendition) == "English"

    private val ORIGINAL_TOKEN = Regex("""\b(?:original|orig|org)\b""", RegexOption.IGNORE_CASE)

    fun isOriginal(rendition: MediaRendition): Boolean =
        ORIGINAL_TOKEN.containsMatchIn(rendition.name) ||
            ORIGINAL_TOKEN.containsMatchIn(rendition.language.orEmpty())

    data class DubLanguage(val canonical: String, val codes: Set<String>, val names: Set<String>)

    val INDIAN_DUB_LANGUAGES = listOf(
        DubLanguage("Hindi", setOf("hi", "hin"), setOf("hindi", "हिन्दी", "हिंदी")),
        DubLanguage("Tamil", setOf("ta", "tam"), setOf("tamil", "தமிழ்")),
        DubLanguage("Telugu", setOf("te", "tel"), setOf("telugu", "తెలుగు")),
        DubLanguage("Malayalam", setOf("ml", "mal"), setOf("malayalam", "മലയാളം")),
        DubLanguage("Kannada", setOf("kn", "kan"), setOf("kannada", "ಕನ್ನಡ")),
        DubLanguage("Bengali", setOf("bn", "ben"), setOf("bengali", "bangla", "বাংলা")),
        DubLanguage("Marathi", setOf("mr", "mar"), setOf("marathi", "मराठी")),
        DubLanguage("Punjabi", setOf("pa", "pan"), setOf("punjabi", "ਪੰਜਾਬੀ")),
        DubLanguage("Gujarati", setOf("gu", "guj"), setOf("gujarati", "ગુજરાતી")),
    )

    private val INDIAN_DUB_CANONICAL = INDIAN_DUB_LANGUAGES.mapTo(HashSet()) { it.canonical }

    fun indianLanguageOf(rendition: MediaRendition): String? {
        val canonical = declaredLanguageOf(rendition) ?: return null
        return canonical.takeIf { it in INDIAN_DUB_CANONICAL }
    }

    fun audioLanguageLabel(master: MasterPlaylist): String? {
        if (master.audio.isEmpty()) return null
        fun trackLabel(t: MediaRendition): String? = when {
            isHindi(t) -> "Hindi"
            isEnglish(t) -> "English"
            indianLanguageOf(t) != null -> indianLanguageOf(t)
            isOriginal(t) -> "Original"
            else -> declaredLanguageOf(t)
        }
        val ordered = (master.audio.filter { it.default } + master.audio).distinct()
        val named = ordered.mapNotNull { trackLabel(it) }.filter { it != "Original" }.distinct()
        if (named.size >= 2) return named.joinToString(", ")
        if (named.size == 1) return named.first()
        val defaultTrack = master.audio.firstOrNull { it.default }
        if (defaultTrack != null) return trackLabel(defaultTrack)
        if (master.audio.size == 1) return trackLabel(master.audio.first())
        return if (master.audio.any { isOriginal(it) }) "Original" else null
    }

    fun audioPriority(master: MasterPlaylist): Int {
        if (master.audio.isEmpty()) return 0
        val defaultTrack = master.audio.firstOrNull { it.default }
        if (defaultTrack != null) {
            return when {
                isHindi(defaultTrack) -> 4
                isEnglish(defaultTrack) -> 1
                isOriginal(defaultTrack) -> 2
                else -> 0
            }
        }
        if (master.audio.size == 1) {
            val t = master.audio.first()
            return when {
                isHindi(t) -> 4
                isEnglish(t) -> 1
                isOriginal(t) -> 2
                else -> 0
            }
        }
        val hasHindi = master.audio.any { isHindi(it) }
        val hasEnglish = master.audio.any { isEnglish(it) }
        val hasOriginal = master.audio.any { isOriginal(it) }
        return when {
            hasHindi && hasEnglish -> 3
            hasHindi -> 4
            hasOriginal -> 2
            hasEnglish -> 1
            else -> 0
        }
    }
}
