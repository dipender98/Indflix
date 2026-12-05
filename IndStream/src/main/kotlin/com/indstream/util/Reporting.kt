package com.indstream.util

import android.util.Log
import com.indstream.catalog.HealthMonitor
import com.indstream.catalog.ServerSpec

internal object Reporting {

    fun failServer(spec: ServerSpec, reason: String, isCleanMiss: Boolean = false) {
        if (isCleanMiss) {
            Log.i("IndStream", "${spec.id}: clean miss - $reason (no breaker trip)")
        } else {
            Log.w("IndStream", "${spec.id}: $reason")
            if (spec.recordHealth) HealthMonitor.recordFailure(spec.id)
        }
    }

    fun okServer(spec: ServerSpec, start: Long, stage: String, streamCount: Int) {
        val ms = System.currentTimeMillis() - start
        Log.d("IndStream", "${spec.id}: OK via $stage, $streamCount streams in ${ms}ms")
        if (spec.recordHealth) HealthMonitor.recordSuccess(spec.id)
    }
}
