package com.indstream.kit

import android.util.Log
import com.indstream.ManifestKit
import com.indstream.SubtitleKit
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.withTimeoutOrNull

private fun manifestAudioTag(master: ManifestKit.MasterPlaylist?): String =
    master?.let {
        ManifestKit.audioLanguageLabel(it).orEmpty()
            .ifBlank { if (it.isMultiAudio) "Multi" else "" }
    }.orEmpty()

/** Declared audio languages from either manifest format; blank when nothing is declared. */
internal fun manifestAudioLabel(text: String?): String {
    if (text.isNullOrBlank()) return ""
    if (text.contains("<MPD", ignoreCase = true)) {
        return ManifestKit.mpdAudioLanguages(text).distinct().joinToString(", ")
    }
    return manifestAudioTag(ManifestKit.parseMaster(text, ""))
}

fun passesQualityFloor(isAdaptive: Boolean, height: Int): Boolean {
    if (height <= 0) return true
    return height >= 720
}

    private val HEIGHT_HINT = Regex("""(\d{3,4})[pP]""")

internal suspend fun probeAudioHeight(url: String, referer: String?): Pair<String, Int> {
    val isAdaptive = url.contains(".m3u8", ignoreCase = true) || url.contains(".mpd", ignoreCase = true)
    if (!isAdaptive) return "" to 0
    val text = withTimeoutOrNull(3000L) {
        catching { app.get(url, timeout = 3, headers = mapOf("Referer" to (referer ?: ""))).text }.getOrNull()
    } ?: return "" to 0
    val height = ManifestKit.bestHeightOf(text, url)
    val master = ManifestKit.parseMaster(text, url)
    val tracks = SubtitleKit.fromMaster(master, url)
    if (tracks.isNotEmpty()) FastStartCache.putSubtitles(url, tracks)
    FastStartCache.markSubtitlesProbed(url)
    val label = manifestAudioLabel(text)
    val langs = master?.audio?.map { r -> "lang=${r.language ?: "none"} name=${r.name}" }.orEmpty()
    Log.d("IndStream", "probeAudioHeight url=${url.take(80)} label=$label height=$height renditions=$langs")
    return label to height
}

internal fun probeAudioInlineHeight(manifestText: String?): Pair<String, Int> {
    if (manifestText.isNullOrBlank()) return "" to 0
    return manifestAudioLabel(manifestText) to ManifestKit.bestHeightOf(manifestText, "")
}

internal fun heightHintOf(text: String): Int {
    HEIGHT_HINT.find(text)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
    return when {
        text.contains("4k", true) || text.contains("2160", true) -> 2160
        text.contains("1440", true) -> 1440
        else -> 0
    }
}
