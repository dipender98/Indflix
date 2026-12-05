package com.indstream

object Config {
    const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/138.0.0.0 Safari/537.36"

    const val MIN_HEIGHT = 720
    const val DOMAIN_TTL_MS = 60 * 60 * 1000L
    const val DOMAIN_RETRY_MS = 60_000L
}
