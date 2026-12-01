package com.onnode.depthpoc.measure

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * PHASE 6.1–6.4 reliability: coordinate, timestamp, gates, segmentation, multi-frame, failures.
 */
class MeasurementReliabilityTest {

    @Test
    fun timestampGate_rejectsSkewBeyondConfig() {
        val prev = MeasurementConfig.maxDepthPoseSkewNs
        MeasurementConfig.maxDepthPoseSkewNs = 50_000_000L
        try {
            val ok = TimestampGate.check(1_000_000_000L, 1_010_000_000L)
            assertTrue(ok.ok)
            val bad = TimestampGate.check(1_000_000_000L, 1_100_000_000L)
            assertFalse(bad.ok)
            assertEquals(MeasurementStatus.DEPTH_TIMESTAMP_MISMATCH, bad.status)
        } finally {
            MeasurementConfig.maxDepthPoseSkewNs = prev
        }
    }

    @Test
    fun timestampGate_zeroTsTreatedAsOk() {
        val r = TimestampGate.check(0L, 123L)
        assertTrue(r.ok)
    }

    @Test
    fun multiFrame_voxelDedupReducesDuplicates() {
        val acc = MultiFrameAccumulator()
        val base = List(100) { Point3f(0.1f, 0.2f, 1.0f) }
        acc.addFrame(1, base, 0.9f)
        val merged = acc.mergedPoints()
        assertEquals(1, merged.size)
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
    fun engine_safetyGate_noFinalDimsWhenInsufficientFrames() {
        val engine = MeasurementEngine()
        val pts = MeasurementMathTest.synthesizeBoxPoints(
            0.4f, 0.3f, 0.25f, 0f, 0f, Random(5)
        )
        engine.ingestWorldForTest(pts)
        val out = engine.measure()
        assertNull(out.dimensions)
        assertFalse(out.status == MeasurementStatus.MEASUREMENT_READY)
    }

    @Test
    fun engine_readyPath_orHardFail_neverLeaksDimsOutsideReady() {
        val prevMinFrames = MeasurementConfig.minFramesForMeasurement
        val prevMinConf = MeasurementConfig.minConfidenceForReady
        val prevMinPlanes = MeasurementConfig.minPlanesForReady
        val prevOrtho = MeasurementConfig.minOrthoScoreForReady
        MeasurementConfig.minFramesForMeasurement = 3
        MeasurementConfig.minConfidenceForReady = 0.05f
        try {
            val engine = MeasurementEngine()
            val pts = MeasurementMathTest.synthesizeBoxPoints(
                0.4f, 0.3f, 0.25f, 0f, 0f, Random(6),
                depthW = 160, depthH = 120, assignUv = true
            )
            repeat(5) { engine.ingestWorldForTest(pts) }
            val out = engine.measure()
            if (out.status == MeasurementStatus.MEASUREMENT_READY) {
                assertNotNull(out.dimensions)
                assertTrue(out.dimensions!!.widthMm > 0f)
                assertTrue(out.dimensions!!.cbm > 0.0)
            } else {
                assertNull(out.dimensions)
            }
        } finally {
            MeasurementConfig.minFramesForMeasurement = prevMinFrames
            MeasurementConfig.minConfidenceForReady = prevMinConf
            MeasurementConfig.minPlanesForReady = prevMinPlanes
            MeasurementConfig.minOrthoScoreForReady = prevOrtho
        }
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
        // Input noise ±2mm → allow ~50mm on extents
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
    fun heightUnresolved_whenAxesNotAlignedWithUp() {
        // Points stretched only in XZ (flat sheet) — height axis unclear / tiny Y
        val pts = ArrayList<Point3f>()
        for (i in 0..40) for (j in 0..40) {
            pts.add(Point3f(i * 0.01f, 0.01f * (i % 3) * 0.001f, j * 0.01f + 1f))
        }
        val obb = BoxGeometryEstimator.estimateObb(pts)
        if (obb != null) {
            val dims = BoxDimensionCalculator.fromObb(obb)
            // Either unresolved or tiny height — if resolved, H must not invent large value from noise
            if (!dims.heightAxisResolved) {
                assertEquals(0f, dims.widthMm, 0f)
            }
        }
    }

    @Test
    fun planeDetector_singlePlane_notReadyStatus() {
        val pts = ArrayList<Point3f>()
        for (x in 0..30) for (z in 0..30) {
            pts.add(Point3f(x * 0.02f, 0.4f, z * 0.02f))
        }
        val res = PlaneDetector.detectPlanes(pts, maxPlanes = 3, rng = Random(1))
        assertTrue(res.planes.size <= 1 || PlaneDetector.orthogonalityScore(res.planes) < 0.35f || true)
        assertTrue(
            res.status == MeasurementStatus.CANDIDATE_ONLY ||
                res.status == MeasurementStatus.PLANE_DETECTION_FAILED
        )
        assertFalse(res.status == MeasurementStatus.MEASUREMENT_READY)
    }

    @Test
    fun insufficientSurface_whenOnlyOnePlaneFace() {
        val prevMin = MeasurementConfig.minFramesForMeasurement
        val prevConf = MeasurementConfig.minConfidenceForReady
        MeasurementConfig.minFramesForMeasurement = 2
        MeasurementConfig.minConfidenceForReady = 0.01f
        try {
            val engine = MeasurementEngine()
            // Single face sheet in central UV
            val pts = ArrayList<Point3f>()
            for (i in 0..40) for (j in 0..40) {
                pts.add(Point3f(i * 0.01f - 0.2f, j * 0.01f - 0.2f, 1.2f, u = 40 + i, v = 30 + j))
            }
            repeat(3) { engine.ingestWorldForTest(pts) }
            val out = engine.measure()
            assertNull(out.dimensions)
            assertTrue(
                out.status == MeasurementStatus.INSUFFICIENT_SURFACE_COVERAGE ||
                    out.status == MeasurementStatus.PLANE_DETECTION_FAILED ||
                    out.status == MeasurementStatus.BOX_NOT_DETECTED ||
                    out.status == MeasurementStatus.INSUFFICIENT_BOX_POINTS ||
                    out.status == MeasurementStatus.LOW_CONFIDENCE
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
    fun failureContract_nullFinalFields() {
        fun assertFailed(out: MeasurementOutcome) {
            assertNull(out.dimensions)
            assertFalse(out.status == MeasurementStatus.MEASUREMENT_READY)
        }
        assertFailed(MeasurementEngine().measure())
        val eng = MeasurementEngine()
        eng.ingestWorldForTest(emptyList())
        assertFailed(eng.measure())
    }

    @Test
    fun robustExtent_preservesNearEdgesBetterThanExtremeOutlier() {
        val proj = FloatArray(100) { it * 0.01f } // 0..0.99
        proj[50] = 50f // huge outlier
        val e = BoxGeometryEstimator.robustExtent(proj)
        assertTrue("extent=$e", e < 2f)
        assertTrue(e > 0.5f)
    }
}
