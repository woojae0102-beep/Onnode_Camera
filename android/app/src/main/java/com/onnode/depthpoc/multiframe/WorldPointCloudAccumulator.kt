package com.onnode.depthpoc.multiframe

import com.onnode.depthpoc.measure.Point3f
import java.util.ArrayDeque

/**
 * PHASE 8-C — Session-scoped World Point Cloud Accumulator.
 *
 * Transforms each frame's camera-local point cloud into the common ARCore World Coordinate Frame
 * using [CameraPose4x4.transformPoint] (preserving PHASE 6.x +X right, +Y up, -Z forward rules).
 *
 * Preserves per-point frame provenance (sessionId, frameSequence, timestampNs) and enforces
 * per-frame point caps, frame count caps, and TTL expiration.
 */
class WorldPointCloudAccumulator(
    private val config: MultiFrameConfig = MultiFrameConfig()
) {
    data class FrameContribution(
        val sessionId: Long,
        val frameSequence: Long,
        val frameTimestampNs: Long,
        val points: List<AccumulatedWorldPoint>
    )

    private var activeSessionId: Long = -1L
    private val frames = ArrayDeque<FrameContribution>()
    private var totalRawAcceptedPoints: Int = 0

    fun reset(newSessionId: Long = -1L) {
        activeSessionId = newSessionId
        frames.clear()
        totalRawAcceptedPoints = 0
    }

    fun activeSessionId(): Long = activeSessionId
    fun frameCount(): Int = frames.size
    fun totalRawPointCount(): Int = totalRawAcceptedPoints

    /**
     * Transforms [packet.pointCloud] from camera-local to World space without mutating state
     * (used by [BoxInstanceTracker] prior to committing the frame).
     */
    fun transformFrameToWorld(packet: PerFrameRgbdPacket): List<Point3f> {
        val src = packet.pointCloud
        if (src.isEmpty()) return emptyList()
        val cap = config.maxPointsPerFrame
        val step = if (src.size > cap) (src.size.toFloat() / cap.toFloat()) else 1f
        val outCount = minOf(src.size, cap)
        val out = ArrayList<Point3f>(outCount)
        if (step <= 1f) {
            for (p in src) {
                out.add(packet.cameraPose.transformPoint(p, packet.sourceFrameId))
            }
        } else {
            var idx = 0f
            while (out.size < outCount && idx.toInt() < src.size) {
                out.add(packet.cameraPose.transformPoint(src[idx.toInt()], packet.sourceFrameId))
                idx += step
            }
        }
        return out
    }

    /**
     * Commits an already-validated and box-associated frame into the session accumulator.
     * Enforces [MultiFrameConfig.maxFrames] and [MultiFrameConfig.frameTtlNs].
     */
    fun appendFrame(
        packet: PerFrameRgbdPacket,
        worldPoints: List<Point3f>,
        surfaceLabel: SurfaceLabel = SurfaceLabel.UNKNOWN,
        confidence: Float = packet.rgbDetection?.selectedRectangle?.confidence ?: 0.5f
    ): List<AccumulatedWorldPoint> {
        if (activeSessionId != packet.sessionId) {
            reset(packet.sessionId)
        }
        val wrapped = worldPoints.map { wp ->
            AccumulatedWorldPoint(
                sourceFrameSequence = packet.frameSequence,
                sourceTimestampNs = packet.frameTimestampNs,
                sourceSessionId = packet.sessionId,
                worldPosition = wp,
                observationCount = 1,
                surfaceLabel = surfaceLabel,
                confidence = confidence.coerceIn(0f, 1f)
            )
        }
        frames.addLast(
            FrameContribution(
                sessionId = packet.sessionId,
                frameSequence = packet.frameSequence,
                frameTimestampNs = packet.frameTimestampNs,
                points = wrapped
            )
        )
        totalRawAcceptedPoints += wrapped.size
        evictExpiredAndOverflow(packet.frameTimestampNs)
        return wrapped
    }

    fun evictExpiredAndOverflow(currentTimestampNs: Long): Int {
        var evictedFrames = 0
        while (frames.size > config.maxFrames) {
            val removed = frames.removeFirst()
            totalRawAcceptedPoints = (totalRawAcceptedPoints - removed.points.size).coerceAtLeast(0)
            evictedFrames++
        }
        if (currentTimestampNs > 0L) {
            while (frames.isNotEmpty() &&
                currentTimestampNs - frames.peekFirst()!!.frameTimestampNs > config.frameTtlNs
            ) {
                val removed = frames.removeFirst()
                totalRawAcceptedPoints = (totalRawAcceptedPoints - removed.points.size).coerceAtLeast(0)
                evictedFrames++
            }
        }
        return evictedFrames
    }

    fun allWorldPoints(): List<AccumulatedWorldPoint> {
        val out = ArrayList<AccumulatedWorldPoint>(totalRawAcceptedPoints)
        for (f in frames) out.addAll(f.points)
        return out
    }
}
