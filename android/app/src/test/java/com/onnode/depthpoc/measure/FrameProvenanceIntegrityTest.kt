package com.onnode.depthpoc.measure

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * PHASE 7-A.2 — Frame provenance integrity.
 *
 * Production path (code review, not device):
 *   Session.update() → Frame F
 *   → DepthAcquisition.acquire(F) → acquireDepthImage16Bits on F
 *   → onFrame(result, F) → ingest(F, depthGrid from F, timestamps from F)
 *   → generateWorldFromFrame(F, …) → pose/intrinsics from F.camera
 *
 * acquiredFromSameFrame in production ingest is a **caller structural assertion** (hardcoded true),
 * not an independent Frame-identity check. Cross-frame must be rejected by TimestampGate.
 */
class FrameProvenanceIntegrityTest {

    @Test
    fun sameFrame_depthPoseIntrinsics_gateAcceptsNormalSkew() {
        val prev = MeasurementConfig.maxDepthPoseSkewNs
        MeasurementConfig.maxDepthPoseSkewNs = 50_000_000L
        try {
            val r = TimestampGate.check(
                frameTimestampNs = 5_000_000_000L,
                depthTimestampNs = 5_010_000_000L,
                acquiredFromSameFrame = true
            )
            assertTrue(r.ok)
            assertEquals(TimestampGate.Decision.ACCEPT, r.decision)
        } finally {
            MeasurementConfig.maxDepthPoseSkewNs = prev
        }
    }

    @Test
    fun sameFrame_skewOver50ms_acceptSameFrameAligned() {
        val prev = MeasurementConfig.maxDepthPoseSkewNs
        MeasurementConfig.maxDepthPoseSkewNs = 50_000_000L
        try {
            val r = TimestampGate.check(
                5_000_000_000L, 5_200_000_000L, acquiredFromSameFrame = true
            )
            assertTrue(r.ok)
            assertEquals(TimestampGate.Decision.ACCEPT_SAME_FRAME_ALIGNED, r.decision)
        } finally {
            MeasurementConfig.maxDepthPoseSkewNs = prev
        }
    }

    @Test
    fun differentFrame_skewWithin50ms_mustReject() {
        val prev = MeasurementConfig.maxDepthPoseSkewNs
        MeasurementConfig.maxDepthPoseSkewNs = 50_000_000L
        try {
            val r = TimestampGate.check(
                5_000_000_000L, 5_020_000_000L, acquiredFromSameFrame = false
            )
            assertFalse("cross-frame must not pass on skew alone", r.ok)
            assertEquals(TimestampGate.Decision.REJECT_CROSS_FRAME, r.decision)
        } finally {
            MeasurementConfig.maxDepthPoseSkewNs = prev
        }
    }

    @Test
    fun differentFrame_skewOver50ms_mustReject() {
        val prev = MeasurementConfig.maxDepthPoseSkewNs
        MeasurementConfig.maxDepthPoseSkewNs = 50_000_000L
        try {
            val r = TimestampGate.check(
                5_000_000_000L, 5_200_000_000L, acquiredFromSameFrame = false
            )
            assertFalse(r.ok)
            assertEquals(TimestampGate.Decision.REJECT_CROSS_FRAME, r.decision)
        } finally {
            MeasurementConfig.maxDepthPoseSkewNs = prev
        }
    }

    @Test
    fun provenanceUnverifiable_treatedAsCrossFrameReject() {
        // Unknown provenance == acquiredFromSameFrame false (default)
        val r = TimestampGate.check(1_000_000_000L, 1_000_000_000L)
        assertFalse(r.ok)
        assertEquals(TimestampGate.Decision.REJECT_CROSS_FRAME, r.decision)
    }

    @Test
    fun previousDepthNextPose_simulatedByCrossFrameFlag_rejected() {
        // Models: depth timestamps from Frame N, pose Frame N+1 — caller must not assert same
        val depthFromN = 1_000_000_000L
        val poseFrameNPlus1 = 1_033_000_000L // ~33ms later, within old 50ms window
        val r = TimestampGate.check(
            frameTimestampNs = poseFrameNPlus1,
            depthTimestampNs = depthFromN,
            acquiredFromSameFrame = false
        )
        assertFalse(r.ok)
        assertEquals(TimestampGate.Decision.REJECT_CROSS_FRAME, r.decision)
    }

    @Test
    fun timestampZero_unverifiable() {
        val r = TimestampGate.check(0L, 1_000_000_000L, acquiredFromSameFrame = true)
        assertFalse(r.ok)
        assertEquals(TimestampGate.Decision.REJECT_UNVERIFIABLE, r.decision)
    }

    @Test
    fun timestampUnitError_sameFrame_aligned_logsHugeSkew() {
        val prev = MeasurementConfig.maxDepthPoseSkewNs
        MeasurementConfig.maxDepthPoseSkewNs = 50_000_000L
        try {
            val r = TimestampGate.check(
                1_700_000_000_000_000_000L,
                1_700_000_000_000L,
                acquiredFromSameFrame = true
            )
            assertTrue(r.ok)
            assertEquals(TimestampGate.Decision.ACCEPT_SAME_FRAME_ALIGNED, r.decision)
            assertTrue(r.skewNs > MeasurementConfig.maxDepthPoseSkewNs)
        } finally {
            MeasurementConfig.maxDepthPoseSkewNs = prev
        }
    }

    @Test
    fun sessionChange_clearsPriorCloud_blocksStaleReady() {
        val prevMin = MeasurementConfig.minFramesForMeasurement
        val prevConf = MeasurementConfig.minConfidenceForReady
        MeasurementConfig.minFramesForMeasurement = 3
        MeasurementConfig.minConfidenceForReady = 0.05f
        try {
            val engine = MeasurementEngine()
            val pts = MeasurementMathTest.synthesizeBoxPoints(
                0.4f, 0.3f, 0.25f, 0f, 0f, Random(42), assignUv = true
            )
            repeat(5) { engine.ingestWorldForTest(pts) }
            val first = engine.measure()
            val sid = first.sessionId
            engine.startNewSession()
            assertTrue(engine.sessionId != sid)
            assertEquals(0, engine.acceptedFrames())
            assertNull(engine.lastReadyOutcome)
            assertFalse(engine.canPersistFinalDimensions(first))
            val after = engine.measure()
            assertNull(after.dimensions)
            assertFalse(after.status == MeasurementStatus.MEASUREMENT_READY)
            // New session is valid but empty → coverage/points gate, not prior READY
            assertTrue(
                after.status == MeasurementStatus.INSUFFICIENT_VIEW_COVERAGE ||
                    after.status == MeasurementStatus.INSUFFICIENT_BOX_POINTS ||
                    after.status == MeasurementStatus.SESSION_INVALID
            )
            assertEquals(engine.sessionId, after.sessionId)
            assertTrue(after.sessionId != sid)
        } finally {
            MeasurementConfig.minFramesForMeasurement = prevMin
            MeasurementConfig.minConfidenceForReady = prevConf
        }
    }

    @Test
    fun crossFrame_neverAccepted_evenWithIdenticalTimestamps() {
        // Identical timestamps still require same-Frame assertion
        val r = TimestampGate.check(
            9_000_000_000L, 9_000_000_000L, acquiredFromSameFrame = false
        )
        assertFalse(r.ok)
        assertEquals(TimestampGate.Decision.REJECT_CROSS_FRAME, r.decision)
    }
}
