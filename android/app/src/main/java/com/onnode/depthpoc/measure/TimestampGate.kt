package com.onnode.depthpoc.measure

import kotlin.math.abs

/**
 * Depth images may lag the current Frame. Applying the current pose to an old depth
 * map warps the cloud — reject skew beyond [MeasurementConfig.maxDepthPoseSkewNs].
 *
 * Timestamp 0 / negative / missing is **UNVERIFIABLE** and rejected (never treated as OK).
 */
object TimestampGate {
    data class Result(val ok: Boolean, val skewNs: Long, val status: MeasurementStatus?)

    fun check(frameTimestampNs: Long, depthTimestampNs: Long): Result {
        if (frameTimestampNs <= 0L || depthTimestampNs <= 0L) {
            return Result(false, 0L, MeasurementStatus.TIMESTAMP_UNVERIFIABLE)
        }
        val skew = abs(frameTimestampNs - depthTimestampNs)
        return if (skew > MeasurementConfig.maxDepthPoseSkewNs) {
            Result(false, skew, MeasurementStatus.DEPTH_TIMESTAMP_MISMATCH)
        } else {
            Result(true, skew, null)
        }
    }
}
