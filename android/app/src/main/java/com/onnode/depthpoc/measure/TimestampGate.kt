package com.onnode.depthpoc.measure

import kotlin.math.abs

/**
 * Depth images may lag the current [Frame]. Applying the current pose to an old depth
 * map warps the cloud — reject when skew exceeds [MeasurementConfig.maxDepthPoseSkewNs].
 */
object TimestampGate {
    data class Result(val ok: Boolean, val skewNs: Long, val status: MeasurementStatus?)

    fun check(frameTimestampNs: Long, depthTimestampNs: Long): Result {
        if (depthTimestampNs == 0L || frameTimestampNs == 0L) {
            // If platform omits depth ts, treat as same-frame (cannot prove mismatch).
            return Result(true, 0L, null)
        }
        val skew = abs(frameTimestampNs - depthTimestampNs)
        return if (skew > MeasurementConfig.maxDepthPoseSkewNs) {
            Result(false, skew, MeasurementStatus.DEPTH_TIMESTAMP_MISMATCH)
        } else {
            Result(true, skew, null)
        }
    }
}
