package com.indstream.shared

import com.indstream.util.SubtitleKit

data class RawStream(
    val serverId: String,
    val serverName: String,
    val url: String,
    val isM3u8: Boolean,
    val referer: String? = null,
    val qualityHint: Int = 0,
    val audioPriority: Int = 0,
    val audioLabel: String = "",
    val sizeLabel: String = "",
    val mediaLabel: String = "",
    val inlineManifest: String? = null,
    val extraHeaders: Map<String, String> = emptyMap(),
    val isDash: Boolean = false,
    val subtitles: List<SubtitleKit.Track> = emptyList(),
    val obfuscationKey: String? = null,
    val requiresBridge: Boolean = false,

    val verified: Boolean = false,

    val probeMs: Long = 0,

    // Provider-declared probing hints; the engine only reads them.
    val strictLiveness: Boolean = false,
    val verifyHlsContent: Boolean = false,
    val refreshesCache: Boolean = false,
)

class CleanMissException(message: String) : Exception(message)
