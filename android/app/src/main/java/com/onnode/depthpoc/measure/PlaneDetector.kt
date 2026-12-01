package com.onnode.depthpoc.measure

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.random.Random

data class PlaneModel(
    val nx: Float,
    val ny: Float,
    val nz: Float,
    val d: Float, // nx*x+ny*y+nz*z+d=0 with unit normal
    val inliers: List<Point3f>,
    val areaEstimateM2: Float
) {
    fun normalDot(other: PlaneModel): Float =
        nx * other.nx + ny * other.ny + nz * other.nz
}

data class PlaneDetectionResult(
    val planes: List<PlaneModel>,
    val status: MeasurementStatus
)

/**
 * RANSAC plane fitting on world points. No external geometry library.
 */
object PlaneDetector {

    fun detectPlanes(
        points: List<Point3f>,
        maxPlanes: Int = 3,
        rng: Random = Random(42)
    ): PlaneDetectionResult {
        if (points.size < MeasurementConfig.minPlanePoints) {
            return PlaneDetectionResult(emptyList(), MeasurementStatus.PLANE_DETECTION_FAILED)
        }
        val remaining = points.toMutableList()
        val planes = ArrayList<PlaneModel>()
        repeat(maxPlanes) {
            if (remaining.size < MeasurementConfig.minPlanePoints) return@repeat
            val plane = ransacPlane(remaining, rng) ?: return@repeat
            if (plane.inliers.size < MeasurementConfig.minPlanePoints) return@repeat
            planes.add(plane)
            val inlierSet = plane.inliers.toHashSet()
            remaining.removeAll { p -> inlierSet.any { it === p || samePoint(it, p) } }
            // fallback remove by distance to plane
            remaining.removeAll { distanceToPlane(it, plane) <= MeasurementConfig.ransacDistanceThresholdM }
        }
        return if (planes.isEmpty()) {
            PlaneDetectionResult(emptyList(), MeasurementStatus.PLANE_DETECTION_FAILED)
        } else {
            PlaneDetectionResult(planes, MeasurementStatus.CANDIDATE_ONLY)
        }
    }

    fun orthogonalityScore(planes: List<PlaneModel>): Float {
        if (planes.size < 2) return 0f
        var score = 0f
        var n = 0
        val tol = MeasurementConfig.planeOrthoToleranceDeg
        for (i in planes.indices) {
            for (j in i + 1 until planes.size) {
                val dot = abs(planes[i].normalDot(planes[j])).coerceIn(0f, 1f)
                val deg = Math.toDegrees(acos(dot.toDouble())).toFloat()
                // orthogonal ~ 90°
                val err = abs(90f - deg)
                score += (1f - (err / tol).coerceIn(0f, 1f))
                n++
            }
        }
        return if (n == 0) 0f else score / n
    }

    private fun samePoint(a: Point3f, b: Point3f): Boolean =
        abs(a.x - b.x) < 1e-5f && abs(a.y - b.y) < 1e-5f && abs(a.z - b.z) < 1e-5f

    private fun ransacPlane(points: List<Point3f>, rng: Random): PlaneModel? {
        var best: PlaneModel? = null
        val thr = MeasurementConfig.ransacDistanceThresholdM
        val iters = MeasurementConfig.ransacIterations
        if (points.size < 3) return null
        repeat(iters) {
            val i0 = rng.nextInt(points.size)
            var i1 = rng.nextInt(points.size)
            var i2 = rng.nextInt(points.size)
            if (i0 == i1 || i0 == i2 || i1 == i2) return@repeat
            val p0 = points[i0]
            val p1 = points[i1]
            val p2 = points[i2]
            val planeEq = planeFromPoints(p0, p1, p2) ?: return@repeat
            val (nx, ny, nz, d) = planeEq
            val inliers = points.filter { distancePoint(nx, ny, nz, d, it) <= thr }
            if (inliers.size >= MeasurementConfig.minPlanePoints) {
                val refined = refinePlane(inliers) ?: PlaneModel(nx, ny, nz, d, inliers, estimateArea(inliers))
                if (best == null || refined.inliers.size > best!!.inliers.size) {
                    best = refined
                }
            }
        }
        return best
    }

    private fun planeFromPoints(p0: Point3f, p1: Point3f, p2: Point3f): FloatArray? {
        val ux = p1.x - p0.x
        val uy = p1.y - p0.y
        val uz = p1.z - p0.z
        val vx = p2.x - p0.x
        val vy = p2.y - p0.y
        val vz = p2.z - p0.z
        var nx = uy * vz - uz * vy
        var ny = uz * vx - ux * vz
        var nz = ux * vy - uy * vx
        val len = sqrt(nx * nx + ny * ny + nz * nz)
        if (len < 1e-8f) return null
        nx /= len
        ny /= len
        nz /= len
        val d = -(nx * p0.x + ny * p0.y + nz * p0.z)
        return floatArrayOf(nx, ny, nz, d)
    }

    private fun distancePoint(nx: Float, ny: Float, nz: Float, d: Float, p: Point3f): Float =
        abs(nx * p.x + ny * p.y + nz * p.z + d)

    private fun distanceToPlane(p: Point3f, plane: PlaneModel): Float =
        distancePoint(plane.nx, plane.ny, plane.nz, plane.d, p)

    private fun refinePlane(inliers: List<Point3f>): PlaneModel? {
        if (inliers.size < 3) return null
        // PCA normal = smallest eigenvector of covariance
        val c = centroid(inliers)
        var xx = 0f
        var xy = 0f
        var xz = 0f
        var yy = 0f
        var yz = 0f
        var zz = 0f
        for (p in inliers) {
            val dx = p.x - c.x
            val dy = p.y - c.y
            val dz = p.z - c.z
            xx += dx * dx
            xy += dx * dy
            xz += dx * dz
            yy += dy * dy
            yz += dy * dz
            zz += dz * dz
        }
        val n = powerIterationNormal(xx, xy, xz, yy, yz, zz) ?: return null
        val d = -(n[0] * c.x + n[1] * c.y + n[2] * c.z)
        return PlaneModel(n[0], n[1], n[2], d, inliers, estimateArea(inliers))
    }

    /** Approximate smallest eigenvector via inverse-ish power on covariance (few iters). */
    private fun powerIterationNormal(
        xx: Float, xy: Float, xz: Float, yy: Float, yz: Float, zz: Float
    ): FloatArray? {
        // Use cross of two dominant directions from random + covariance multiply for largest, then smallest residual.
        var v = floatArrayOf(1f, 0.3f, 0.7f)
        repeat(12) {
            val x = xx * v[0] + xy * v[1] + xz * v[2]
            val y = xy * v[0] + yy * v[1] + yz * v[2]
            val z = xz * v[0] + yz * v[1] + zz * v[2]
            val len = sqrt(x * x + y * y + z * z)
            if (len < 1e-12f) return null
            v[0] = x / len
            v[1] = y / len
            v[2] = z / len
        }
        // v is approx largest eigenvector; find another and cross for normal of plane (smallest)
        var w = floatArrayOf(0.2f, 1f, 0.4f)
        // Gram-Schmidt against v
        val dot = w[0] * v[0] + w[1] * v[1] + w[2] * v[2]
        w[0] -= dot * v[0]
        w[1] -= dot * v[1]
        w[2] -= dot * v[2]
        var lenW = sqrt(w[0] * w[0] + w[1] * w[1] + w[2] * w[2])
        if (lenW < 1e-6f) {
            w = floatArrayOf(v[1], -v[0], 0f)
            lenW = sqrt(w[0] * w[0] + w[1] * w[1] + w[2] * w[2])
        }
        w[0] /= lenW
        w[1] /= lenW
        w[2] /= lenW
        repeat(8) {
            val x = xx * w[0] + xy * w[1] + xz * w[2]
            val y = xy * w[0] + yy * w[1] + yz * w[2]
            val z = xz * w[0] + yz * w[1] + zz * w[2]
            // project out v
            val d2 = x * v[0] + y * v[1] + z * v[2]
            var nx = x - d2 * v[0]
            var ny = y - d2 * v[1]
            var nz = z - d2 * v[2]
            val len = sqrt(nx * nx + ny * ny + nz * nz)
            if (len < 1e-12f) return null
            w[0] = nx / len
            w[1] = ny / len
            w[2] = nz / len
        }
        // normal = v × w
        var nx = v[1] * w[2] - v[2] * w[1]
        var ny = v[2] * w[0] - v[0] * w[2]
        var nz = v[0] * w[1] - v[1] * w[0]
        val len = sqrt(nx * nx + ny * ny + nz * nz)
        if (len < 1e-8f) return null
        return floatArrayOf(nx / len, ny / len, nz / len)
    }

    private fun centroid(pts: List<Point3f>): Point3f {
        var sx = 0f
        var sy = 0f
        var sz = 0f
        for (p in pts) {
            sx += p.x
            sy += p.y
            sz += p.z
        }
        val n = pts.size.toFloat()
        return Point3f(sx / n, sy / n, sz / n)
    }

    private fun estimateArea(inliers: List<Point3f>): Float {
        if (inliers.size < 2) return 0f
        val xs = inliers.map { it.x }
        val ys = inliers.map { it.y }
        val zs = inliers.map { it.z }
        val dx = (xs.maxOrNull()!! - xs.minOrNull()!!)
        val dy = (ys.maxOrNull()!! - ys.minOrNull()!!)
        val dz = (zs.maxOrNull()!! - zs.minOrNull()!!)
        // rough AABB face area proxy
        val a = sortedArrayOf(dx, dy, dz)
        return max(1e-6f, a[1] * a[2])
    }

    private fun sortedArrayOf(a: Float, b: Float, c: Float): FloatArray {
        val arr = floatArrayOf(a, b, c)
        arr.sort()
        return arr
    }
}
