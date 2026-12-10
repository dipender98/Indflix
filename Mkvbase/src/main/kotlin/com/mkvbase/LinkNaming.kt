package com.mkvbase

internal object Servers {
    const val GDRIVE = "G-Drive"
    const val CLOUD = "HubCloud"
    const val DIRECT = "Direct"
    const val GATE = "Server"

    const val CAP_BOTH = "Streamable+Downloadable"
    const val CAP_DL = "Downloadable"

    fun labelFor(kind: String): String = when (kind) {
        GDRIVE -> "G-Drive (Google Drive)"
        CLOUD -> "HubCloud"
        DIRECT -> "Direct"
        else -> "Server"
    }

    fun kindOf(url: String): String = when {
        url.contains("googleusercontent") -> GDRIVE
        url.contains("hubcloud", true) || url.contains("hubdrive", true) ||
            url.contains("hubcdn", true) -> CLOUD
        url.contains("pixeldrain", true) || url.contains("instadl", true) ||
            url.contains("busycdn", true) || url.contains("workers.dev", true) ||
            Regex("""(?i)\.(m3u8|mkv|mp4)([?#]|$)""").containsMatchIn(url) -> DIRECT
        else -> GATE
    }
}

internal data class RawLink(
    val url: String,
    val kind: String,
    val heading: String,
    val browserOnly: Boolean,
    val season: Int? = null,
    val episode: Int? = null,
    val originalLanguage: String? = null,
)

internal object LinkNaming {

    fun qualityInt(heading: String?): Int {
        if (heading.isNullOrBlank()) return 0
        Regex("""(?i)\b(\d{3,4})p\b""").findAll(heading)
            .mapNotNull { it.groupValues[1].toIntOrNull() }
            .maxOrNull()?.let { return it }
        if (Regex("""(?i)\b4K\b""").containsMatchIn(heading)) return 2160
        return 0
    }

    fun displayName(l: RawLink): String {
        val sb = StringBuilder(Servers.labelFor(l.kind))
        sb.append(" [").append(if (l.browserOnly) Servers.CAP_DL else Servers.CAP_BOTH).append(']')
        when {
            l.season != null && l.episode != null ->
                sb.append(" S").append(l.season.toString().padStart(2, '0'))
                    .append("E").append(l.episode.toString().padStart(2, '0'))
            l.season != null ->
                sb.append(" Season ").append(l.season)
        }
        for (tok in parseTokens(l.heading, l.originalLanguage)) sb.append(' ').append(tok)
        return sb.toString().trim()
    }

    fun parseTokens(heading: String, originalLanguage: String? = null): List<String> {
        if (heading.isBlank()) return emptyList()
        val out = LinkedHashSet<String>(6)

        Regex("""(?i)\b(2160p|1440p|1080p|720p|480p|4K)\b""").find(heading)?.let {
            val q = it.groupValues[1].lowercase()
            out.add(if (q == "4k") "4K" else q)
        }

        out.add("{" + audioBracket(heading, originalLanguage) + "}")

        Regex("""(?i)\b(web[\s-]?dl|webrip|bluray|bdrip|brrip|hdrip|amzn|x264|x265|hevc|avc|aac\d(?:\.\d)?|ddp?\d(?:\.\d)?|atmos|hdr10\+?|dv)\b""")
            .findAll(heading)
            .map { normalizeCodec(it.value) }
            .filter { it.isNotBlank() }
            .distinct()
            .take(2)
            .forEach { out.add(it) }

        Regex("""(\d+(?:\.\d+)?\s*(?:GB|MB))\b""", RegexOption.IGNORE_CASE)
            .find(heading)?.let { out.add(it.groupValues[1].uppercase().replace(Regex("""\s+"""), " ")) }

        if (isPack(heading)) out.add("Complete")

        return out.toList()
    }

    private val LANGUAGE_CODES = mapOf(
        "HIN" to "Hindi", "HINDI" to "Hindi",
        "ENG" to "English", "ENGLISH" to "English",
        "TAM" to "Tamil", "TAMIL" to "Tamil",
        "TEL" to "Telugu", "TELUGU" to "Telugu",
        "MAL" to "Malayalam", "MALAYALAM" to "Malayalam",
        "KAN" to "Kannada", "KANNADA" to "Kannada",
        "BEN" to "Bengali", "BENGALI" to "Bengali",
        "MAR" to "Marathi", "MARATHI" to "Marathi",
        "GUJ" to "Gujarati", "GUJARATI" to "Gujarati",
        "PUN" to "Punjabi", "PUNJABI" to "Punjabi",
        "KOR" to "Korean", "KOREAN" to "Korean",
        "JPN" to "Japanese", "JAPANESE" to "Japanese",
        "CHI" to "Chinese", "CHINESE" to "Chinese",
        "FRE" to "French", "FRENCH" to "French",
        "SPA" to "Spanish", "SPANISH" to "Spanish",
        "GER" to "German", "GERMAN" to "German",
        "ITA" to "Italian", "ITALIAN" to "Italian",
        "RUS" to "Russian", "RUSSIAN" to "Russian",
        "ARA" to "Arabic", "ARABIC" to "Arabic",
        "TUR" to "Turkish", "TURKISH" to "Turkish",
        "THA" to "Thai", "THAI" to "Thai",
    )

    private val LANGUAGE_BY_CODE = mapOf(
        "en" to "English", "hi" to "Hindi", "ta" to "Tamil", "te" to "Telugu",
        "ml" to "Malayalam", "kn" to "Kannada", "bn" to "Bengali", "mr" to "Marathi",
        "gu" to "Gujarati", "pa" to "Punjabi", "ko" to "Korean", "ja" to "Japanese",
        "zh" to "Chinese", "fr" to "French", "es" to "Spanish", "de" to "German",
        "it" to "Italian", "ru" to "Russian", "ar" to "Arabic", "tr" to "Turkish",
        "th" to "Thai",
    )

    fun languageNameForCode(code: String?): String? =
        LANGUAGE_BY_CODE[code?.trim()?.lowercase()]

    /** Declared audio languages from the release label, in declared order. */
    fun audioLanguages(heading: String): List<String> {
        val tokens = heading.uppercase().split(Regex("""[^A-Z0-9]+""")).filter { it.isNotEmpty() }
        val out = ArrayList<String>()
        for (tok in tokens) {
            val name = LANGUAGE_CODES[tok] ?: continue
            if (name !in out) out.add(name)
        }
        return out
    }

    /**
     * Bracket text with at most three names (the title's original language
     * first, then Hindi, then English, then any in declared order). More than
     * three declared languages renders as "Multi"; undetermined stays "Unknown".
     */
    fun audioBracket(heading: String, originalLanguage: String? = null): String {
        val found = audioLanguages(heading)
        if (found.isEmpty()) {
            val upper = heading.uppercase()
            val tokens = upper.split(Regex("""[^A-Z0-9]+""")).toSet()
            return when {
                "MULTI" in tokens -> "Multi"
                "DUAL" in tokens -> "Dual Audio"
                else -> "Unknown"
            }
        }
        if (found.size > 3) return "Multi"
        val ordered = ArrayList<String>(found.size)
        languageNameForCode(originalLanguage)?.let { orig ->
            if (orig in found && orig !in ordered) ordered.add(orig)
        }
        for (preferred in listOf("Hindi", "English")) {
            if (preferred in found && preferred !in ordered) ordered.add(preferred)
        }
        for (name in found) if (name !in ordered) ordered.add(name)
        return ordered.joinToString(" + ")
    }

    private fun normalizeCodec(raw: String): String {
        val v = raw.lowercase().trim().replace(Regex("""[\s-]"""), "")
        return when {
            v == "webdl" -> "WEB-DL"
            v.startsWith("x264") || v == "avc" -> "x264"
            v == "x265" || v == "hevc" -> "x265"
            v.startsWith("blu") || v == "bdrip" || v == "brrip" -> "BluRay"
            v == "hdrip" -> "HDRip"
            v == "webrip" -> "WEBRip"
            v == "amzn" -> "AMZN"
            v.startsWith("dd") || v.startsWith("aac") || v == "atmos" -> "Audio"
            v.startsWith("hdr") -> "HDR"
            v == "dv" -> "DV"
            else -> ""
        }
    }

    fun seasonEpisodeFrom(heading: String): Pair<Int?, Int?> {
        Regex("""(?i)\bS(\d{1,2})[\s.\-_]?E(?:P)?\s?0*(\d{1,3})\b""").find(heading)?.let {
            return it.groupValues[1].toIntOrNull() to it.groupValues[2].toIntOrNull()
        }
        Regex("""\b(\d{1,2})x(\d{2})\b""").find(heading)?.let {
            return it.groupValues[1].toIntOrNull() to it.groupValues[2].toIntOrNull()
        }
        val season = Regex("""(?i)season\s*0*(\d{1,2})""").find(heading)?.groupValues?.get(1)?.toIntOrNull()
        val ep = Regex("""(?i)(?:episode|ep\.?|eps)\s*0*(\d{1,3})""").find(heading)?.groupValues?.get(1)?.toIntOrNull()
        return season to ep
    }

    fun isPack(text: String?): Boolean =
        text != null && Regex("""(?i)\b(batch|pack|zip|complete)\b""").containsMatchIn(text)
}
