package com.indstream.resolvers

import com.indstream.RawStream
import com.indstream.VIDY_LANES
import com.indstream.resolveWecollegeSources

object VidyResolver : ProviderResolver {

    override val id = "vidy"
    override val needsEpisodeGuard = true
    override val missIsClean = true
    override val stageLabel = "vidy sources"
    override val missMessage = "vidy returned no streams (soft miss, no breaker trip)"

    override suspend fun resolve(ctx: ResolveContext): List<RawStream> =
        resolveWecollegeSources(
            ctx.spec, ctx.tmdbId, ctx.type, ctx.season, ctx.episode,
            referer = "https://www.vidy.st/",
            lanes = VIDY_LANES,
            laneTimeoutSec = 6,
            logTag = "Vidy",
        )
}
