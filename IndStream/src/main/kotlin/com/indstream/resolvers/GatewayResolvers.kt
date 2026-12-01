package com.indstream.resolvers

import com.indstream.kit.GatewayKit
import com.indstream.RawStream

object MultiMoviesResolver : ProviderResolver {
    override val id = "multimovies"
    override val needsEpisodeGuard = false
    override val missIsClean = true
    override val stageLabel = "embed index"
    override val missMessage = "no streams (soft miss, no breaker trip)"
    override suspend fun resolve(ctx: ResolveContext): List<RawStream> =
        GatewayKit.resolveMultimovies(ctx.spec, ctx.tmdbId, ctx.type, ctx.season, ctx.episode)
}
