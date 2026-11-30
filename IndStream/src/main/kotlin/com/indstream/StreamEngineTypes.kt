package com.indstream

/**
 * Shared stream payload produced by resolvers and consumed by [StreamEngine.emit].
 */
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
    /** The resolver already validated the master and first media segment. */
    val verified: Boolean = false,
    /** Time spent validating this stream before it was offered to the player. */
    val probeMs: Long = 0,
)

/**
 * Soft-miss marker: a provider has no streams for this id, and the failure should
 * not trip the health breaker (handled in [StreamEngine.resolveRealtime]).
 */
class CleanMissException(message: String) : Exception(message)
