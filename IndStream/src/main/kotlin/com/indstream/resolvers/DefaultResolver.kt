package com.indstream.resolvers

import com.indstream.RawStream
import com.indstream.StreamEngine

/**
 * Generic fallback resolver: JSON API path, then embed fetch + unwrap + direct harvest,
 * extractor registry, JS harvest and video tag. Used when no specific resolver is registered.
 */
object DefaultResolver : ProviderResolver {

    override val id = "__default__"
    override val needsEpisodeGuard = false
    override val missIsClean = false
    override val stageLabel = "direct harvest"
    override val missMessage = "no harvestable stream across full pipeline"

    override suspend fun resolve(ctx: ResolveContext): List<RawStream> =
        StreamEngine.resolveDefaultFallback(ctx.spec, ctx.embedUrl, ctx.referer, System.currentTimeMillis())
}
