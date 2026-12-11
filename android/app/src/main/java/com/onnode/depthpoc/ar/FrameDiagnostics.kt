package com.onnode.depthpoc.ar

import android.util.Log
import java.util.ArrayDeque

/**
 * Ring buffer of per-frame depth/timestamp diagnostics (keeps ≥30 samples).
 */
object FrameDiagnostics {
    private const val TAG = "OnNodeDepthDiag"
    private const val CAPACITY = 48
    private val ring = ArrayDeque<String>(CAPACITY)
    private var frameIndex = 0L

    @Synchronized
    fun record(
        frameTimestampNs: Long,
        depthTimestampNs: Long,
        trackingState: String,
        depthAvailable: Boolean,
        depthWidth: Int,
        depthHeight: Int,
        validRatio: Float,
        depthAccepted: Boolean,
        timestampDecision: String,
        rejectionReason: String?,
        pointCountHint: Int = -1,
        measureStatus: String? = null
    ) {
        val delta = if (frameTimestampNs > 0 && depthTimestampNs > 0) {
            kotlin.math.abs(frameTimestampNs - depthTimestampNs)
        } else 0L
        val line = buildString {
            append("idx=${frameIndex++}")
            append(" frameTimestampNs=$frameTimestampNs")
            append(" depthTimestampNs=$depthTimestampNs")
            append(" timestampDeltaNs=$delta")
            append(" timestampDeltaMs=${delta / 1_000_000.0}")
            append(" trackingState=$trackingState")
            append(" depthAvailable=$depthAvailable")
            append(" depthWidth=$depthWidth")
            append(" depthHeight=$depthHeight")
            append(" validRatio=$validRatio")
            append(" depthAccepted=$depthAccepted")
            append(" timestampDecision=$timestampDecision")
            append(" rejectionReason=${rejectionReason ?: "NONE"}")
            if (pointCountHint >= 0) append(" acceptedFramesHint=$pointCountHint")
            if (measureStatus != null) append(" measureStatus=$measureStatus")
        }
        if (ring.size >= CAPACITY) ring.removeFirst()
        ring.addLast(line)
        Log.i(TAG, line)
    }

    @Synchronized
    fun snapshot(): List<String> = ring.toList()

    @Synchronized
    fun clear() {
        ring.clear()
        frameIndex = 0L
    }
}
