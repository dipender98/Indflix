package com.indstream.kit

import com.indstream.ManifestKit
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
