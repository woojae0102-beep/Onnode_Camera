package com.onnode.depthpoc.measure

import kotlin.math.abs
import kotlin.math.sqrt

data class OrientedBox(
    val axis0: FloatArray,
    val axis1: FloatArray,
    val axis2: FloatArray,
    val extent0M: Float,
    val extent1M: Float,
    val extent2M: Float,
    val center: Point3f,
    val assumedCuboid: Boolean
)

object BoxGeometryEstimator {

    fun estimateObb(points: List<Point3f>, shapeValidated: Boolean = false): OrientedBox? {
        if (points.size < 8) return null
        val c = centroid(points)
        var xx = 0f
        var xy = 0f
        var xz = 0f
        var yy = 0f
        var yz = 0f
        var zz = 0f
        for (p in points) {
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
        val axes = pcaAxes(xx, xy, xz, yy, yz, zz) ?: return null
        val extents = FloatArray(3)
        for (a in 0..2) {
            val proj = FloatArray(points.size)
            for (i in points.indices) {
                val dx = points[i].x - c.x
                val dy = points[i].y - c.y
                val dz = points[i].z - c.z
                val ax = axes[a]
                proj[i] = dx * ax[0] + dy * ax[1] + dz * ax[2]
            }
            extents[a] = robustExtent(proj)
        }
        return OrientedBox(
            axis0 = axes[0],
            axis1 = axes[1],
            axis2 = axes[2],
            extent0M = extents[0],
            extent1M = extents[1],
            extent2M = extents[2],
            center = c,
            assumedCuboid = shapeValidated
        )
    }

    /**
     * Outlier rejection then min/max on inliers.
     * Uses IQR fences (Q1−k·IQR … Q3+k·IQR) so dense face samples keep true edges;
     * fixed 5–95% percentiles systematically shrink boxes.
     */
    fun robustExtent(proj: FloatArray): Float {
        if (proj.isEmpty()) return 0f
        if (proj.size < 8) {
            val s = proj.sorted()
            return (s.last() - s.first()).coerceAtLeast(0f)
        }
        val sorted = proj.sorted()
        val q1 = sorted[sorted.size / 4]
        val q3 = sorted[(sorted.size * 3) / 4]
        val iqr = (q3 - q1).coerceAtLeast(1e-4f)
        val k = MeasurementConfig.extentMadScale // reused as IQR multiplier (~3.5)
        val loFence = q1 - k * iqr
        val hiFence = q3 + k * iqr
        var lo = Float.POSITIVE_INFINITY
        var hi = Float.NEGATIVE_INFINITY
        var any = false
        for (v in proj) {
            if (v in loFence..hiFence) {
                if (v < lo) lo = v
                if (v > hi) hi = v
                any = true
            }
        }
        return if (!any) (sorted.last() - sorted.first()) else (hi - lo).coerceAtLeast(0f)
    }

    fun pcaAxes(
        xx: Float, xy: Float, xz: Float, yy: Float, yz: Float, zz: Float
    ): Array<FloatArray>? {
        fun mul(v: FloatArray): FloatArray = floatArrayOf(
            xx * v[0] + xy * v[1] + xz * v[2],
            xy * v[0] + yy * v[1] + yz * v[2],
            xz * v[0] + yz * v[1] + zz * v[2]
        )
        fun norm(v: FloatArray): FloatArray? {
            val len = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
            if (len < 1e-12f) return null
            return floatArrayOf(v[0] / len, v[1] / len, v[2] / len)
        }
        fun dot(a: FloatArray, b: FloatArray) = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]
        fun sub(a: FloatArray, b: FloatArray) =
            floatArrayOf(a[0] - b[0], a[1] - b[1], a[2] - b[2])
        fun scale(a: FloatArray, s: Float) = floatArrayOf(a[0] * s, a[1] * s, a[2] * s)
        fun cross(a: FloatArray, b: FloatArray) = floatArrayOf(
            a[1] * b[2] - a[2] * b[1],
            a[2] * b[0] - a[0] * b[2],
            a[0] * b[1] - a[1] * b[0]
        )

        var v0 = floatArrayOf(1f, 0.2f, 0.1f)
        repeat(20) { v0 = norm(mul(v0)) ?: return null }
        var v1 = floatArrayOf(0.1f, 1f, 0.2f)
        repeat(20) {
            var w = mul(v1)
            w = sub(w, scale(v0, dot(w, v0)))
            v1 = norm(w) ?: return null
        }
        val v2 = norm(cross(v0, v1)) ?: return null
        v1 = norm(cross(v2, v0)) ?: return null

        data class AE(val eig: Float, val v: FloatArray)
        fun eigOf(v: FloatArray): Float = abs(dot(v, mul(v)))
        return arrayOf(AE(eigOf(v0), v0), AE(eigOf(v1), v1), AE(eigOf(v2), v2))
            .sortedByDescending { it.eig }
            .map { it.v }
            .toTypedArray()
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
}
