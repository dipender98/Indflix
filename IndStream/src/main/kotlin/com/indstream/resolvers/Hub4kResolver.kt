package com.indstream.resolvers

import com.indstream.RawStream
import com.indstream.StreamEngine

object Hub4kResolver : ProviderResolver {

    override val id = "4khdhub"
    override val needsEpisodeGuard = false
    override val missIsClean = true
    override val stageLabel = "hub file links"
    override val missMessage = "hub returned no streams (soft miss, no breaker trip)"

    override suspend fun resolve(ctx: ResolveContext): List<RawStream> =
        StreamEngine.resolveHub4k(ctx.spec, ctx.tmdbId, ctx.type, ctx.season, ctx.episode)
}
