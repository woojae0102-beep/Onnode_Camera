package com.onnode.depthpoc.measure

import kotlin.math.abs

/**
 * Depth / Frame timestamp validation.
 *
 * ## Official API (ARCore Java Frame reference)
 * - [Frame.getTimestamp]: nanoseconds when the camera image for this frame was captured.
 * - [Frame.acquireDepthImage16Bits]: "depth Android Image object that **corresponds to the
 *   current frame**" — use with that Frame's pose/intrinsics. Distinct from Raw Depth.
 * - [Frame.acquireRawDepthImage16Bits]: may be a **3D reprojection** of older depth; new vs
 *   reprojected data is detected by comparing [Image.getTimestamp] across raw frames.
 *   **Do not apply Raw Depth reprojection rules to acquireDepthImage16Bits.**
 *
 * ## Policy
 * 1. timestamp ≤ 0 → REJECT [TIMESTAMP_UNVERIFIABLE] (never invent / overwrite timestamps)
 * 2. **[acquiredFromSameFrame] false** → REJECT [REJECT_CROSS_FRAME] **regardless of skew**
 *    (timestamp proximity alone must never authorize combining Depth + Pose from different Frames)
 * 3. same-Frame + skew ≤ [MeasurementConfig.maxDepthPoseSkewNs] → ACCEPT
 * 4. same-Frame + skew larger → ACCEPT_SAME_FRAME_ALIGNED (API correspondence; skew logged)
 *
 * [acquiredFromSameFrame] is a **caller assertion**, not an independent Frame-identity proof.
 * Production ingest sets true only because DepthAcquisition + ingest share one Session.update Frame.
 *
 * Never disables the gate; never substitutes wall-clock or Frame.ts into Depth.ts.
 */
object TimestampGate {
    enum class Decision {
        ACCEPT,
        ACCEPT_SAME_FRAME_ALIGNED,
        REJECT_UNVERIFIABLE,
        REJECT_MISMATCH,
        /** Depth/Pose not asserted as same Frame — blocked even if timestamps are close. */
        REJECT_CROSS_FRAME
    }

    data class Result(
        val ok: Boolean,
        val skewNs: Long,
        val status: MeasurementStatus?,
        val decision: Decision,
        val reason: String?
    )

    /**
     * @param acquiredFromSameFrame caller assertion that depth came from
     *        `frame.acquireDepthImage16Bits()` on the **same** Frame instance that supplies
     *        camera.pose / intrinsics for unprojection. Default **false** (fail-closed).
     */
    fun check(
        frameTimestampNs: Long,
        depthTimestampNs: Long,
        acquiredFromSameFrame: Boolean = false
    ): Result {
        if (frameTimestampNs <= 0L || depthTimestampNs <= 0L) {
            return Result(
                ok = false,
                skewNs = 0L,
                status = MeasurementStatus.TIMESTAMP_UNVERIFIABLE,
                decision = Decision.REJECT_UNVERIFIABLE,
                reason = "frame or depth timestamp ≤0 (ns); not comparable / unverifiable"
            )
        }
        val skew = abs(frameTimestampNs - depthTimestampNs)

        // Principle: never authorize cross-Frame Depth+Pose by skew proximity alone.
        if (!acquiredFromSameFrame) {
            return Result(
                ok = false,
                skewNs = skew,
                status = MeasurementStatus.DEPTH_TIMESTAMP_MISMATCH,
                decision = Decision.REJECT_CROSS_FRAME,
                reason = "acquiredFromSameFrame=false; refuse Depth/Pose combine " +
                    "(skew=${skew}ns is irrelevant without same-Frame provenance)"
            )
        }

        if (skew <= MeasurementConfig.maxDepthPoseSkewNs) {
            return Result(
                ok = true,
                skewNs = skew,
                status = null,
                decision = Decision.ACCEPT,
                reason = null
            )
        }
        return Result(
            ok = true,
            skewNs = skew,
            status = null,
            decision = Decision.ACCEPT_SAME_FRAME_ALIGNED,
            reason = "skew>${MeasurementConfig.maxDepthPoseSkewNs}ns; " +
                "acquireDepthImage16Bits corresponds to acquiring Frame (not Raw Depth reprojection rule)"
        )
    }
}
