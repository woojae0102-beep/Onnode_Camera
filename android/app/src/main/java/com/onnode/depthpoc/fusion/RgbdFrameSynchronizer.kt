package com.onnode.depthpoc.fusion

import com.onnode.depthpoc.measure.MeasurementConfig
import kotlin.math.abs

/**
 * PHASE 8-B / 8-B.1 — RGB-D Frame Synchronization verifier.
 *
 * Enforces strict provenance and stale-frame rejection:
 * - RGB, Depth, packet, and active Session IDs must all match (blocks cross-session / post-reset stale data).
 * - Frame sequence must be positive and strictly newer than [lastAcceptedFrameSequence].
 * - RGB and Depth must originate from the same ARCore Frame ([rgbFrameId] == [depthFrameId]).
 * - All timestamps (frame, RGB image, Depth image) must be positive (>0).
 * - RGB-Depth, RGB-Frame, and Depth-Frame skews must each remain within budget.
 * - Stale frames older than [maxFrameAgeNs] relative to [latestFrameTimestampNs] are rejected.
 *
 * Important caveat:
 * Same-Frame acquisition does NOT guarantee identical hardware sensor exposure instants
 * nor spatial pixel alignment (verified separately by [RgbdCoordinateMapper]).
 */
object RgbdFrameSynchronizer {

    const val DEFAULT_MAX_FRAME_AGE_NS: Long = 500_000_000L // 500 ms

    data class SyncResult(
        val synchronized: Boolean,
        val status: SynchronizationStatus,
        val rgbDepthDiffNs: Long,
        val rgbFrameDiffNs: Long,
        val depthFrameDiffNs: Long,
        /** Always true: passing Frame sync proves temporal/provenance consistency, NOT spatial alignment. */
        val temporalSyncOnly: Boolean = true,
        val reason: String?
    )

    fun verify(
        packet: RgbDepthFramePacket,
        activeSessionId: Long? = null,
        lastAcceptedFrameSequence: Long = 0L,
        latestFrameTimestampNs: Long = 0L,
        maxRgbDepthSkewNs: Long = MeasurementConfig.maxDepthPoseSkewNs,
        maxRgbFrameSkewNs: Long = MeasurementConfig.maxDepthPoseSkewNs,
        maxDepthFrameSkewNs: Long = MeasurementConfig.maxDepthPoseSkewNs,
        maxFrameAgeNs: Long = DEFAULT_MAX_FRAME_AGE_NS
    ): SyncResult {
        // 1. Session provenance (including active session guard for Reset / Session change)
        if (packet.sessionId <= 0L ||
            packet.rgbSessionId != packet.sessionId ||
            packet.depthSessionId != packet.sessionId ||
            (activeSessionId != null && (activeSessionId <= 0L || packet.sessionId != activeSessionId))
        ) {
            return SyncResult(
                synchronized = false,
                status = SynchronizationStatus.SESSION_MISMATCH,
                rgbDepthDiffNs = -1L,
                rgbFrameDiffNs = -1L,
                depthFrameDiffNs = -1L,
                reason = "session mismatch active=$activeSessionId pkt=${packet.sessionId} " +
                    "rgb=${packet.rgbSessionId} depth=${packet.depthSessionId}"
            )
        }

        // 2. Frame sequence validity & monotonic progression
        if (packet.frameSequence <= 0L) {
            return SyncResult(
                synchronized = false,
                status = SynchronizationStatus.FRAME_SEQUENCE_INVALID,
                rgbDepthDiffNs = safeDiff(packet.rgbImageTimestampNs, packet.depthImageTimestampNs),
                rgbFrameDiffNs = safeDiff(packet.frameTimestampNs, packet.rgbImageTimestampNs),
                depthFrameDiffNs = safeDiff(packet.frameTimestampNs, packet.depthImageTimestampNs),
                reason = "invalid frameSequence=${packet.frameSequence}"
            )
        }
        if (lastAcceptedFrameSequence > 0L && packet.frameSequence <= lastAcceptedFrameSequence) {
            return SyncResult(
                synchronized = false,
                status = SynchronizationStatus.STALE_FRAME,
                rgbDepthDiffNs = safeDiff(packet.rgbImageTimestampNs, packet.depthImageTimestampNs),
                rgbFrameDiffNs = safeDiff(packet.frameTimestampNs, packet.rgbImageTimestampNs),
                depthFrameDiffNs = safeDiff(packet.frameTimestampNs, packet.depthImageTimestampNs),
                reason = "stale frameSequence=${packet.frameSequence} <= lastAccepted=$lastAcceptedFrameSequence"
            )
        }

        // 3. Same ARCore Frame ID provenance
        if (packet.rgbFrameId <= 0L || packet.depthFrameId <= 0L || packet.rgbFrameId != packet.depthFrameId) {
            return SyncResult(
                synchronized = false,
                status = SynchronizationStatus.FRAME_ID_MISMATCH,
                rgbDepthDiffNs = safeDiff(packet.rgbImageTimestampNs, packet.depthImageTimestampNs),
                rgbFrameDiffNs = safeDiff(packet.frameTimestampNs, packet.rgbImageTimestampNs),
                depthFrameDiffNs = safeDiff(packet.frameTimestampNs, packet.depthImageTimestampNs),
                reason = "frame provenance mismatch rgbFrameId=${packet.rgbFrameId} depthFrameId=${packet.depthFrameId}"
            )
        }

        // 4. Positive timestamps
        if (packet.frameTimestampNs <= 0L ||
            packet.rgbImageTimestampNs <= 0L ||
            packet.depthImageTimestampNs <= 0L
        ) {
            return SyncResult(
                synchronized = false,
                status = SynchronizationStatus.TIMESTAMP_UNVERIFIABLE,
                rgbDepthDiffNs = -1L,
                rgbFrameDiffNs = -1L,
                depthFrameDiffNs = -1L,
                reason = "unverifiable timestamp (<=0): frame=${packet.frameTimestampNs} " +
                    "rgb=${packet.rgbImageTimestampNs} depth=${packet.depthImageTimestampNs}"
            )
        }

        // 5. Reject stale frame relative to latest known session frame timestamp
        if (latestFrameTimestampNs > 0L && latestFrameTimestampNs > packet.frameTimestampNs) {
            val ageNs = latestFrameTimestampNs - packet.frameTimestampNs
            if (ageNs > maxFrameAgeNs) {
                return SyncResult(
                    synchronized = false,
                    status = SynchronizationStatus.STALE_FRAME,
                    rgbDepthDiffNs = abs(packet.rgbImageTimestampNs - packet.depthImageTimestampNs),
                    rgbFrameDiffNs = abs(packet.frameTimestampNs - packet.rgbImageTimestampNs),
                    depthFrameDiffNs = abs(packet.frameTimestampNs - packet.depthImageTimestampNs),
                    reason = "stale frame age ${ageNs}ns > ${maxFrameAgeNs}ns"
                )
            }
        }

        val rgbDepthDiff = abs(packet.rgbImageTimestampNs - packet.depthImageTimestampNs)
        val rgbFrameDiff = abs(packet.frameTimestampNs - packet.rgbImageTimestampNs)
        val depthFrameDiff = abs(packet.frameTimestampNs - packet.depthImageTimestampNs)

        // 6. All three pairwise timestamp skew checks
        if (rgbDepthDiff > maxRgbDepthSkewNs) {
            return SyncResult(
                synchronized = false,
                status = SynchronizationStatus.TIMESTAMP_MISMATCH,
                rgbDepthDiffNs = rgbDepthDiff,
                rgbFrameDiffNs = rgbFrameDiff,
                depthFrameDiffNs = depthFrameDiff,
                reason = "rgb-depth skew ${rgbDepthDiff}ns > ${maxRgbDepthSkewNs}ns"
            )
        }
        if (rgbFrameDiff > maxRgbFrameSkewNs) {
            return SyncResult(
                synchronized = false,
                status = SynchronizationStatus.TIMESTAMP_MISMATCH,
                rgbDepthDiffNs = rgbDepthDiff,
                rgbFrameDiffNs = rgbFrameDiff,
                depthFrameDiffNs = depthFrameDiff,
                reason = "rgb-frame skew ${rgbFrameDiff}ns > ${maxRgbFrameSkewNs}ns"
            )
        }
        if (depthFrameDiff > maxDepthFrameSkewNs) {
            return SyncResult(
                synchronized = false,
                status = SynchronizationStatus.DEPTH_FRAME_SKEW_EXCEEDED,
                rgbDepthDiffNs = rgbDepthDiff,
                rgbFrameDiffNs = rgbFrameDiff,
                depthFrameDiffNs = depthFrameDiff,
                reason = "depth-frame skew ${depthFrameDiff}ns > ${maxDepthFrameSkewNs}ns"
            )
        }

        return SyncResult(
            synchronized = true,
            status = SynchronizationStatus.SYNCHRONIZED_SAME_FRAME,
            rgbDepthDiffNs = rgbDepthDiff,
            rgbFrameDiffNs = rgbFrameDiff,
            depthFrameDiffNs = depthFrameDiff,
            temporalSyncOnly = true,
            reason = null
        )
    }

    private fun safeDiff(a: Long, b: Long): Long =
        if (a > 0L && b > 0L) abs(a - b) else -1L
}
