package com.onnode.depthpoc.measure

import com.onnode.depthpoc.ar.Depth16BufferReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * PHASE 6.1–6.5 reliability: session integrity, timestamp, merge, gates, failures.
 */
class MeasurementReliabilityTest {

    @Test
    fun timestampGate_rejectsSkewBeyondConfig() {
        val prev = MeasurementConfig.maxDepthPoseSkewNs
        MeasurementConfig.maxDepthPoseSkewNs = 50_000_000L
        try {
            assertTrue(TimestampGate.check(1_000_000_000L, 1_010_000_000L).ok)
            val bad = TimestampGate.check(1_000_000_000L, 1_100_000_000L)
            assertFalse(bad.ok)
            assertEquals(MeasurementStatus.DEPTH_TIMESTAMP_MISMATCH, bad.status)
        } finally {
            MeasurementConfig.maxDepthPoseSkewNs = prev
        }
    }

    @Test
    fun timestampGate_zeroOrInvalid_rejected() {
        assertFalse(TimestampGate.check(0L, 123L).ok)
        assertEquals(MeasurementStatus.TIMESTAMP_UNVERIFIABLE, TimestampGate.check(0L, 123L).status)
        assertFalse(TimestampGate.check(123L, 0L).ok)
        assertFalse(TimestampGate.check(0L, 0L).ok)
        assertFalse(TimestampGate.check(-1L, 1L).ok)
        assertFalse(TimestampGate.check(1L, -5L).ok)
    }

    @Test
    fun depth16_byteBuffer_nativeOrder_interpretsMm() {
        // 2x2 DEPTH16 little-endian native layout with row padding
        val width = 2
        val height = 2
        val pixelStride = 2
        val rowStride = 8 // 4 shorts padding-capable row
        val values = intArrayOf(1000, 1500, 2500, 0)
        val buf = ByteBuffer.allocate(rowStride * height).order(ByteOrder.nativeOrder())
        for (y in 0 until height) {
            buf.position(y * rowStride)
            for (x in 0 until width) {
                buf.putShort(values[y * width + x].toShort())
            }
        }
        buf.position(0)
        val r = Depth16BufferReader.readDepth16Mm(buf, width, height, rowStride, pixelStride, buildViz = false)
        assertEquals(1000, r.gridMm[0].toInt() and 0xFFFF)
        assertEquals(1500, r.gridMm[1].toInt() and 0xFFFF)
        assertEquals(2500, r.gridMm[2].toInt() and 0xFFFF)
        assertEquals(0, r.gridMm[3].toInt() and 0xFFFF)
        assertEquals(3, r.validCount)
    }

    @Test
    fun multiFrame_voxelDedupReducesDuplicates() {
        val acc = MultiFrameAccumulator()
        val base = List(100) { Point3f(0.1f, 0.2f, 1.0f) }
        acc.addFrame(1, base, 0.9f)
        assertEquals(1, acc.mergedPoints().size)
    }

    @Test
    fun multiFrame_centroidDriftResetsSession() {
        val acc = MultiFrameAccumulator()
        val a = List(50) { i -> Point3f(0.01f * i, 0f, 1f) }
        val b = List(50) { i -> Point3f(5f + 0.01f * i, 0f, 1f) }
        acc.addFrame(1, a, 0.9f)
        assertEquals(1, acc.acceptedFrames)
        acc.addFrame(2, b, 0.9f)
        assertTrue(acc.contaminationResets >= 1)
        assertEquals(1, acc.acceptedFrames)
    }

    @Test
    fun multiFrame_latestFrameUniquePointIncludedUnderCap() {
        val prevMax = MeasurementConfig.maxAccumulatedPoints
        val prevVoxel = MeasurementConfig.voxelSizeM
        MeasurementConfig.maxAccumulatedPoints = 200
        MeasurementConfig.voxelSizeM = 0.05f
        try {
            val acc = MultiFrameAccumulator(maxFrames = 40, maxPoints = 200)
            // Fill many old frames with shared voxels near origin
            repeat(30) { fi ->
                val pts = List(400) { i ->
                    Point3f((i % 10) * 0.05f, (i / 10 % 10) * 0.05f, 1.0f, frameId = fi.toLong())
                }
                acc.addFrame(fi.toLong(), pts, 0.9f)
            }
            val marker = Point3f(9.9f, 9.9f, 9.9f, frameId = 999L)
            acc.addFrame(999L, listOf(marker) + List(50) { Point3f(9.9f + it * 0.06f, 9.9f, 9.9f) }, 0.9f)
            val merged = acc.mergedPoints()
            assertTrue(merged.size <= 200)
            assertTrue(
                "latest marker missing in ${merged.size} pts",
                merged.any { abs(it.x - 9.9f) < 0.03f && abs(it.y - 9.9f) < 0.03f && abs(it.z - 9.9f) < 0.03f }
            )
        } finally {
            MeasurementConfig.maxAccumulatedPoints = prevMax
            MeasurementConfig.voxelSizeM = prevVoxel
        }
    }

    @Test
    fun multiFrame_rejectsNaN() {
        val acc = MultiFrameAccumulator()
        assertFalse(acc.addFrame(1, listOf(Point3f(Float.NaN, 0f, 1f)), 0.9f))
        assertEquals(0, acc.acceptedFrames)
    }

    @Test
    fun segmenter_ambiguousTwoClusters() {
        val boxA = MeasurementMathTest.synthesizeBoxPoints(
            0.4f, 0.3f, 0.25f, 0f, 0f, Random(3), assignUv = true
        ).map { it.copy(x = it.x - 0.8f) }
        val boxB = MeasurementMathTest.synthesizeBoxPoints(
            0.4f, 0.3f, 0.25f, 0f, 0f, Random(4), assignUv = true
        ).map { it.copy(x = it.x + 0.8f) }
        val r = BoxTargetSegmenter.segment(boxA + boxB, 160, 120)
        assertEquals(MeasurementStatus.TARGET_AMBIGUOUS, r.status)
        assertTrue(r.boxPoints.isEmpty())
    }

    @Test
    fun session_trackingLost_clearsCloud_andBlocksReady() {
        val prevMin = MeasurementConfig.minFramesForMeasurement
        val prevConf = MeasurementConfig.minConfidenceForReady
        MeasurementConfig.minFramesForMeasurement = 3
        MeasurementConfig.minConfidenceForReady = 0.05f
        try {
            val engine = MeasurementEngine()
            val pts = MeasurementMathTest.synthesizeBoxPoints(
                0.4f, 0.3f, 0.25f, 0f, 0f, Random(6), assignUv = true
            )
            repeat(5) { engine.ingestWorldForTest(pts) }
            val before = engine.acceptedFrames()
            assertTrue(before >= 3)
            engine.onTrackingInvalid("PAUSED")
            assertEquals(0, engine.acceptedFrames())
            assertEquals(0, engine.pointCount())
            val out = engine.measure()
            assertNull(out.dimensions)
            assertTrue(
                out.status == MeasurementStatus.SESSION_INVALID ||
                    out.status == MeasurementStatus.TRACKING_LOST
            )
            assertFalse(engine.canPersistFinalDimensions(out))
        } finally {
            MeasurementConfig.minFramesForMeasurement = prevMin
            MeasurementConfig.minConfidenceForReady = prevConf
        }
    }

    @Test
    fun session_newSession_clearsPriorPoints() {
        val engine = MeasurementEngine()
        val pts = MeasurementMathTest.synthesizeBoxPoints(
            0.4f, 0.3f, 0.25f, 0f, 0f, Random(8), assignUv = true
        )
        repeat(4) { engine.ingestWorldForTest(pts) }
        assertTrue(engine.acceptedFrames() > 0)
        val id1 = engine.sessionId
        engine.startNewSession()
        assertEquals(0, engine.acceptedFrames())
        assertEquals(0, engine.pointCount())
        assertTrue(engine.sessionId != id1)
        assertNull(engine.lastReadyOutcome)
    }

    @Test
    fun session_cancel_clearsResults() {
        val engine = MeasurementEngine()
        engine.ingestWorldForTest(
            MeasurementMathTest.synthesizeBoxPoints(0.4f, 0.3f, 0.25f, 0f, 0f, Random(9))
        )
        engine.cancelSession()
        assertEquals(0, engine.acceptedFrames())
        val out = engine.measure()
        assertNull(out.dimensions)
        assertEquals(MeasurementStatus.SESSION_INVALID, out.status)
    }

    @Test
    fun session_secondBox_doesNotKeepFirstCloud() {
        val engine = MeasurementEngine()
        val box1 = MeasurementMathTest.synthesizeBoxPoints(
            0.4f, 0.3f, 0.25f, 0f, 0f, Random(10)
        ).map { it.copy(x = it.x - 2f) }
        repeat(3) { engine.ingestWorldForTest(box1) }
        engine.startNewSession()
        val box2 = MeasurementMathTest.synthesizeBoxPoints(
            0.4f, 0.3f, 0.25f, 0f, 0f, Random(11)
        ).map { it.copy(x = it.x + 2f) }
        engine.ingestWorldForTest(box2)
        val merged = MultiFrameAccumulator().let {
            // inspect via measure path point count after one frame of box2 only
            engine.pointCount()
        }
        // Only one frame of box2 after new session
        assertEquals(1, engine.acceptedFrames())
        assertTrue(merged > 0)
    }

    @Test
    fun save_repeat_doesNotIncreaseAcceptedFrames() {
        val engine = MeasurementEngine()
        val pts = MeasurementMathTest.synthesizeBoxPoints(
            0.4f, 0.3f, 0.25f, 0f, 0f, Random(12), assignUv = true
        )
        repeat(5) { engine.ingestWorldForTest(pts) }
        val n0 = engine.acceptedFrames()
        engine.measure()
        engine.measure()
        engine.measure()
        assertEquals(n0, engine.acceptedFrames())
    }

    @Test
    fun engine_readyPath_requiresActualReady_whenGatesSatisfied() {
        val prevMinFrames = MeasurementConfig.minFramesForMeasurement
        val prevMinConf = MeasurementConfig.minConfidenceForReady
        MeasurementConfig.minFramesForMeasurement = 3
        MeasurementConfig.minConfidenceForReady = 0.05f
        try {
            val engine = MeasurementEngine()
            val pts = MeasurementMathTest.synthesizeBoxPoints(
                0.4f, 0.3f, 0.25f, 0f, 0f, Random(6),
                depthW = 160, depthH = 120, assignUv = true
            )
            repeat(5) { engine.ingestWorldForTest(pts) }
            // Vary extents slightly across accepted-frame samples for stability path
            val out = engine.measure()
            assertEquals(
                "expected READY, got ${out.status} reason=${out.failureReason} planes=${out.planeCount}",
                MeasurementStatus.MEASUREMENT_READY,
                out.status
            )
            assertNotNull(out.dimensions)
            assertTrue(out.dimensions!!.widthMm > 0f)
            assertTrue(out.dimensions!!.lengthMm > 0f)
            assertTrue(out.dimensions!!.heightMm > 0f)
            assertTrue(out.dimensions!!.cbm > 0.0)
            assertTrue(engine.canPersistFinalDimensions(out))
        } finally {
            MeasurementConfig.minFramesForMeasurement = prevMinFrames
            MeasurementConfig.minConfidenceForReady = prevMinConf
        }
    }

    @Test
    fun engine_failure_neverLeaksFinalDims() {
        val engine = MeasurementEngine()
        val out = engine.measure()
        assertNull(out.dimensions)
        assertFalse(out.status == MeasurementStatus.MEASUREMENT_READY)
        assertFalse(engine.canPersistFinalDimensions(out))
    }

    @Test
    fun rotationSuite_extentsRecovered_noiseFree() {
        val dims = floatArrayOf(0.40f, 0.30f, 0.25f)
        for (deg in listOf(0.0, 30.0, 45.0, 90.0)) {
            val pts = MeasurementMathTest.synthesizeBoxPoints(
                dims[0], dims[1], dims[2],
                Math.toRadians(deg).toFloat(), 0f, Random(deg.toInt() + 10)
            )
            val obb = BoxGeometryEstimator.estimateObb(pts)!!
            val e = floatArrayOf(obb.extent0M, obb.extent1M, obb.extent2M).sorted()
            assertEquals("yaw=$deg", 0.25f, e[0], 0.04f)
            assertEquals("yaw=$deg", 0.30f, e[1], 0.04f)
            assertEquals("yaw=$deg", 0.40f, e[2], 0.04f)
        }
    }

    @Test
    fun rotationSuite_withNoise_expectsLooserTol() {
        val noise = 0.002f
        val pts = MeasurementMathTest.synthesizeBoxPoints(
            0.40f, 0.30f, 0.25f, Math.toRadians(20.0).toFloat(), noise, Random(99)
        )
        val obb = BoxGeometryEstimator.estimateObb(pts)!!
        val e = floatArrayOf(obb.extent0M, obb.extent1M, obb.extent2M).sorted()
        assertEquals(0.25f, e[0], 0.05f)
        assertEquals(0.30f, e[1], 0.05f)
        assertEquals(0.40f, e[2], 0.05f)
    }

    @Test
    fun planeDetector_singlePlane_notMeasurementReady() {
        val pts = ArrayList<Point3f>()
        for (x in 0..30) for (z in 0..30) {
            pts.add(Point3f(x * 0.02f, 0.4f, z * 0.02f))
        }
        val res = PlaneDetector.detectPlanes(pts, maxPlanes = 3, rng = Random(1))
        assertTrue("expected ≤1 plane, got ${res.planes.size}", res.planes.size <= 1)
        assertEquals(MeasurementStatus.CANDIDATE_ONLY, res.status)
        assertFalse(res.status == MeasurementStatus.MEASUREMENT_READY)
    }

    @Test
    fun engine_singlePlaneSheet_notReady_dimsNull() {
        val prevMin = MeasurementConfig.minFramesForMeasurement
        val prevConf = MeasurementConfig.minConfidenceForReady
        MeasurementConfig.minFramesForMeasurement = 2
        MeasurementConfig.minConfidenceForReady = 0.01f
        try {
            val engine = MeasurementEngine()
            val pts = ArrayList<Point3f>()
            for (i in 0..40) for (j in 0..40) {
                pts.add(Point3f(i * 0.01f - 0.2f, j * 0.01f - 0.2f, 1.2f, u = 40 + i, v = 30 + j))
            }
            repeat(3) { engine.ingestWorldForTest(pts) }
            val out = engine.measure()
            assertNull(out.dimensions)
            assertFalse(out.status == MeasurementStatus.MEASUREMENT_READY)
            assertTrue(
                out.status == MeasurementStatus.INSUFFICIENT_SURFACE_COVERAGE ||
                    out.status == MeasurementStatus.PLANE_DETECTION_FAILED ||
                    out.status == MeasurementStatus.BOX_NOT_DETECTED ||
                    out.status == MeasurementStatus.INSUFFICIENT_BOX_POINTS ||
                    out.status == MeasurementStatus.LOW_CONFIDENCE ||
                    out.status == MeasurementStatus.HEIGHT_AXIS_UNRESOLVED
            )
        } finally {
            MeasurementConfig.minFramesForMeasurement = prevMin
            MeasurementConfig.minConfidenceForReady = prevConf
        }
    }

    @Test
    fun axisPitchRoll_extentsStillRecoverable() {
        fun rotX(p: Point3f, a: Float): Point3f {
            val c = cos(a); val s = sin(a)
            return p.copy(y = p.y * c - p.z * s, z = p.y * s + p.z * c)
        }
        val base = MeasurementMathTest.synthesizeBoxPoints(
            0.4f, 0.3f, 0.25f, 0f, 0f, Random(7), assignUv = false
        )
        val pitched = base.map { rotX(it, Math.toRadians(15.0).toFloat()) }
        val obb = BoxGeometryEstimator.estimateObb(pitched)!!
        val e = floatArrayOf(obb.extent0M, obb.extent1M, obb.extent2M).sorted()
        assertEquals(0.25f, e[0], 0.05f)
        assertEquals(0.30f, e[1], 0.05f)
        assertEquals(0.40f, e[2], 0.05f)
    }

    @Test
    fun confidence_coverageComponent_notAlwaysHeight() {
        val a = MeasurementConfidenceEvaluator.evaluate(
            0.8f, 1000, 0.5f, 2, 0.8f, 5, 0.05f, true, surfaceCoverageScore = 0.2f
        )
        val b = MeasurementConfidenceEvaluator.evaluate(
            0.8f, 1000, 0.5f, 2, 0.8f, 5, 0.05f, true, surfaceCoverageScore = 1.0f
        )
        assertTrue(b.score > a.score)
        assertEquals(0.2f, a.components["surface_coverage"]!!, 1e-4f)
    }

    @Test
    fun robustExtent_preservesNearEdgesBetterThanExtremeOutlier() {
        val proj = FloatArray(100) { it * 0.01f }
        proj[50] = 50f
        val e = BoxGeometryEstimator.robustExtent(proj)
        assertTrue("extent=$e", e < 2f)
        assertTrue(e > 0.5f)
    }
}
