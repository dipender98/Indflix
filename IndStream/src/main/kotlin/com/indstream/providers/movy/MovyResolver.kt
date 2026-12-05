package com.indstream.providers.movy

import com.indstream.shared.RawStream
import com.indstream.util.MOVY_LANES
import com.indstream.util.resolveWecollegeSources

import com.indstream.providers.ProviderResolver
import com.indstream.providers.ResolveContext

object MovyResolver : ProviderResolver {

    override val id = "movy"
    override val needsEpisodeGuard = false
    override val missIsClean = true
    override val stageLabel = "movy api"
    override val missMessage = "movy returned no streams (soft miss, no breaker trip)"

    override suspend fun resolve(ctx: ResolveContext): List<RawStream> =
        resolveWecollegeSources(
            ctx.spec, ctx.tmdbId, ctx.type, ctx.season, ctx.episode,
            referer = "https://www.movy.sx/",
            lanes = MOVY_LANES,
            laneTimeoutSec = 7,
            logTag = "Movy",
        )
}
