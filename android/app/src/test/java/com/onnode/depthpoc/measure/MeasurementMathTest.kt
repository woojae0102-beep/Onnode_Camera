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

class MeasurementMathTest {

    @Test
    fun depthFilter_zerosAndOutOfRange() {
        val w = 4
        val h = 4
        val raw = ShortArray(w * h) { 0 }
        raw[0] = 500
        raw[1] = 50
        raw[2] = 9000
        raw[3] = 1200
        val g = DepthFilter.filterGrid(w, h, raw, minMm = 200, maxMm = 4000, applyMedian3 = false)
        assertEquals(0, g.depthMm[1].toInt())
        assertEquals(0, g.depthMm[2].toInt())
        assertTrue(g.depthMm[0].toInt() > 0)
        assertTrue(g.validCount >= 2)
    }

    @Test
    fun unproject_arcore_camera_local_z_negative_forward() {
        val K = CameraIntrinsicsMm(500f, 500f, 80f, 60f, 160, 120, true)
        val p = DepthPointCloudGenerator.unprojectDepthPixel(80, 60, 1000, K)!!
        assertEquals(0f, p.x, 1e-4f)
        assertEquals(0f, p.y, 1e-4f)
        assertEquals(-1f, p.z, 1e-4f)
    }

    @Test
    fun camera_axis_conventions_center_right_up() {
        val K = CameraIntrinsicsMm(500f, 500f, 80f, 60f, 160, 120, true)
        assertTrue(DepthPointCloudGenerator.validateCameraAxisConventions(K))
        val c = DepthPointCloudGenerator.unprojectDepthPixel(80, 60, 1000, K)!!
        val r = DepthPointCloudGenerator.unprojectDepthPixel(100, 60, 1000, K)!!
        val up = DepthPointCloudGenerator.unprojectDepthPixel(80, 40, 1000, K)!!
        assertTrue(c.z < 0f)
        assertTrue(r.x > c.x)
        assertTrue(up.y > c.y)
    }

    @Test
    fun cbm_from_mm() {
        val cbm = BoxDimensionCalculator.cbmFromMm(400f, 300f, 250f)
        assertEquals(0.03, cbm, 1e-9)
    }

    @Test
    fun obb_axis_aligned_box_400_300_250_noise_free() {
        val pts = synthesizeBoxPoints(
            widthM = 0.40f, lengthM = 0.30f, heightM = 0.25f,
            yawRad = 0f, noise = 0f, rng = Random(1)
        )
        val obb = BoxGeometryEstimator.estimateObb(pts, shapeValidated = true)
        assertNotNull(obb)
        val dims = BoxDimensionCalculator.fromObb(obb!!)
        assertTrue(dims.heightAxisResolved)
        // Noise-free synthetic: tighter than phone field tolerance
        assertTrue("W=${dims.widthMm}", abs(dims.widthMm - 300f) < 25f || abs(dims.widthMm - 400f) < 25f)
        assertTrue("L=${dims.lengthMm}", abs(dims.lengthMm - 300f) < 25f || abs(dims.lengthMm - 400f) < 25f)
        assertTrue("H=${dims.heightMm}", abs(dims.heightMm - 250f) < 30f)
        assertEquals(0.03, dims.cbm, 0.006)
    }

    @Test
    fun obb_rotated_30deg_still_recovers_extents() {
        val pts = synthesizeBoxPoints(
            widthM = 0.40f, lengthM = 0.30f, heightM = 0.25f,
            yawRad = Math.toRadians(30.0).toFloat(),
            noise = 0.002f, rng = Random(2)
        )
        val obb = BoxGeometryEstimator.estimateObb(pts)!!
        val extents = floatArrayOf(obb.extent0M, obb.extent1M, obb.extent2M).sorted()
        assertEquals(0.25f, extents[0], 0.05f)
        assertEquals(0.30f, extents[1], 0.05f)
        assertEquals(0.40f, extents[2], 0.05f)
    }

    @Test
    fun segmenter_rejects_empty() {
        val r = BoxTargetSegmenter.segment(emptyList(), 160, 120)
        assertEquals(MeasurementStatus.INSUFFICIENT_BOX_POINTS, r.status)
        assertTrue(r.boxPoints.isEmpty())
    }

    @Test
    fun ransac_finds_plane_on_flat_sheet() {
        val pts = ArrayList<Point3f>()
        for (x in 0..20) for (z in 0..20) {
            pts.add(Point3f(x * 0.02f, 0.5f, z * 0.02f))
        }
        val res = PlaneDetector.detectPlanes(pts, maxPlanes = 1, rng = Random(0))
        assertTrue(res.planes.isNotEmpty())
        assertTrue(abs(res.planes[0].ny) > 0.8f)
        assertEquals(MeasurementStatus.CANDIDATE_ONLY, res.status)
    }

    @Test
    fun empty_session_not_inventing_dims() {
        val engine = MeasurementEngine()
        val out = engine.measure()
        assertNull(out.dimensions)
        assertFalse(out.boxDetected)
        assertTrue(
            out.status == MeasurementStatus.SESSION_INVALID ||
                out.status == MeasurementStatus.INSUFFICIENT_VIEW_COVERAGE ||
                out.status == MeasurementStatus.INSUFFICIENT_BOX_POINTS
        )
    }

    /** Axis-aligned then yaw-rotated box surface samples (meters). */
    companion object {
        fun synthesizeBoxPoints(
            widthM: Float,
            lengthM: Float,
            heightM: Float,
            yawRad: Float,
            noise: Float,
            rng: Random,
            depthW: Int = 160,
            depthH: Int = 120,
            assignUv: Boolean = true
        ): List<Point3f> {
            val pts = ArrayList<Point3f>()
            val hw = widthM / 2f
            val hl = lengthM / 2f
            val hh = heightM / 2f
            var idx = 0
            fun add(x: Float, y: Float, z: Float) {
                val xr = x * cos(yawRad) - z * sin(yawRad)
                val zr = x * sin(yawRad) + z * cos(yawRad)
                val nx = if (noise > 0) (rng.nextFloat() - 0.5f) * 2f * noise else 0f
                val ny = if (noise > 0) (rng.nextFloat() - 0.5f) * 2f * noise else 0f
                val nz = if (noise > 0) (rng.nextFloat() - 0.5f) * 2f * noise else 0f
                val u = if (assignUv) (depthW / 4 + (idx % (depthW / 2))) else -1
                val v = if (assignUv) (depthH / 4 + ((idx / 10) % (depthH / 2))) else -1
                idx++
                pts.add(Point3f(xr + nx, y + ny, zr + nz + 1.2f, u = u, v = v))
            }
            // Closed box: all 6 faces — noise-free OBB math needs full surface coverage.
            for (i in 0..20) for (j in 0..20) {
                val u = i / 20f
                val vv = j / 20f
                add(-hw + widthM * u, -hh + heightM * vv, hl)   // +Z
                add(-hw + widthM * u, -hh + heightM * vv, -hl)  // -Z
                add(hw, -hh + heightM * vv, -hl + lengthM * u)  // +X
                add(-hw, -hh + heightM * vv, -hl + lengthM * u) // -X
                add(-hw + widthM * u, hh, -hl + lengthM * vv)   // +Y
                add(-hw + widthM * u, -hh, -hl + lengthM * vv)  // -Y
            }
            return pts
        }

        /** Three visible faces only — models partial observation (not for strict OBB math). */
        fun synthesizePartialBoxPoints(
            widthM: Float,
            lengthM: Float,
            heightM: Float,
            yawRad: Float,
            rng: Random,
            depthW: Int = 160,
            depthH: Int = 120
        ): List<Point3f> {
            val full = synthesizeBoxPoints(
                widthM, lengthM, heightM, yawRad, 0f, rng, depthW, depthH, true
            )
            // Keep roughly half by taking first 3 face blocks (~half of 6-face set)
            return full.take(full.size / 2)
        }
    }
}
