package com.onnode.depthpoc.measure

import kotlin.math.abs
import kotlin.math.sqrt

data class SegmentationResult(
    val boxPoints: List<Point3f>,
    val rejectedAsBackground: Int,
    val quality: Float,
    val status: MeasurementStatus,
    val candidateCount: Int = 0
)

/**
 * Target separation for a **single static box**.
 * Uses depth-image central crop (u,v) + camera-forward depth band + clustering.
 * Does not use world-origin radial distance as the primary gate.
 * Multiple strong candidates → [MeasurementStatus.TARGET_AMBIGUOUS].
 */
object BoxTargetSegmenter {

    fun segment(
        worldPoints: List<Point3f>,
        depthWidth: Int,
        depthHeight: Int
    ): SegmentationResult {
        if (worldPoints.size < MeasurementConfig.minPointsForSegmentation) {
            return SegmentationResult(
                emptyList(), worldPoints.size, 0f,
                MeasurementStatus.INSUFFICIENT_BOX_POINTS
            )
        }

        val cropped = applyCentralCrop(worldPoints, depthWidth, depthHeight)
        if (cropped.size < MeasurementConfig.minBoxPoints) {
            return SegmentationResult(
                emptyList(), worldPoints.size, 0f,
                MeasurementStatus.BOX_NOT_DETECTED
            )
        }

        // Camera-forward distance proxy: |Z| in camera frame is lost after world transform;
        // use distance from camera origin ≈ distance to world points near recent camera —
        // approximate via radial distance in XZ from cloud centroid of crop (session-local).
        val centroid = centroidOf(cropped)
        val dist = cropped.map { it.distanceTo(centroid) }
        val medianDist = median(dist.toFloatArray())
        val band = MeasurementConfig.segmentDepthBandM
        val bandPts = cropped.filterIndexed { i, _ -> abs(dist[i] - medianDist) <= band }
        if (bandPts.size < MeasurementConfig.minBoxPoints) {
            return SegmentationResult(
                emptyList(), worldPoints.size, 0f,
                MeasurementStatus.BOX_NOT_DETECTED
            )
        }

        val clusters = findClusters(bandPts, linkRadius = 0.08f)
            .filter { it.size >= MeasurementConfig.minBoxPoints }
            .sortedByDescending { it.size }

        if (clusters.isEmpty()) {
            return SegmentationResult(
                emptyList(), worldPoints.size, 0f,
                MeasurementStatus.BOX_NOT_DETECTED
            )
        }

        if (clusters.size >= 2) {
            val a = clusters[0].size
            val b = clusters[1].size
            // Ambiguous if second cluster is substantial
            if (b >= MeasurementConfig.minBoxPoints && b.toFloat() / a >= 0.45f) {
                return SegmentationResult(
                    emptyList(), worldPoints.size, 0.2f,
                    MeasurementStatus.TARGET_AMBIGUOUS,
                    candidateCount = clusters.size
                )
            }
        }

        val cluster = clusters[0]
        val ys = cluster.map { it.y }
        val ySpan = (ys.maxOrNull() ?: 0f) - (ys.minOrNull() ?: 0f)
        val xzSpan = run {
            val xs = cluster.map { it.x }
            val zs = cluster.map { it.z }
            maxOf(
                (xs.maxOrNull() ?: 0f) - (xs.minOrNull() ?: 0f),
                (zs.maxOrNull() ?: 0f) - (zs.minOrNull() ?: 0f)
            )
        }
        if (ySpan < 0.05f && xzSpan > 0.6f) {
            return SegmentationResult(
                emptyList(), worldPoints.size, 0.1f,
                MeasurementStatus.BOX_NOT_DETECTED
            )
        }

        // Reject extreme non-box aspect (very thin stick)
        if (ySpan > 0.02f && xzSpan / ySpan > 12f) {
            return SegmentationResult(
                emptyList(), worldPoints.size, 0.15f,
                MeasurementStatus.BOX_NOT_DETECTED
            )
        }

        val quality = (cluster.size.toFloat() / worldPoints.size.coerceAtLeast(1)).coerceIn(0f, 1f)
        return SegmentationResult(
            boxPoints = cluster,
            rejectedAsBackground = worldPoints.size - cluster.size,
            quality = quality,
            status = MeasurementStatus.CANDIDATE_ONLY,
            candidateCount = clusters.size
        )
    }

    private fun applyCentralCrop(
        points: List<Point3f>,
        depthWidth: Int,
        depthHeight: Int
    ): List<Point3f> {
        if (depthWidth <= 0 || depthHeight <= 0) return points
        val frac = MeasurementConfig.centralCropFraction.coerceIn(0.2f, 1f)
        val x0 = ((1f - frac) / 2f) * depthWidth
        val x1 = depthWidth - x0
        val y0 = ((1f - frac) / 2f) * depthHeight
        val y1 = depthHeight - y0
        val withUv = points.filter { it.u >= 0 && it.v >= 0 }
        if (withUv.isEmpty()) return points // fallback if u/v missing
        return withUv.filter { p ->
            p.u.toFloat() in x0..x1 && p.v.toFloat() in y0..y1
        }
    }

    /** Returns clusters sorted by size desc. Uses spatial hash to avoid O(n²) on large sets. */
    fun findClusters(points: List<Point3f>, linkRadius: Float): List<List<Point3f>> {
        if (points.isEmpty()) return emptyList()
        val cell = linkRadius
        val grid = HashMap<Long, ArrayList<Int>>()
        fun key(ix: Int, iy: Int, iz: Int): Long =
            (ix.toLong() and 0x1FFFFF) or ((iy.toLong() and 0x1FFFFF) shl 21) or ((iz.toLong() and 0x1FFFFF) shl 42)

        for (i in points.indices) {
            val p = points[i]
            val ix = kotlin.math.floor(p.x / cell).toInt()
            val iy = kotlin.math.floor(p.y / cell).toInt()
            val iz = kotlin.math.floor(p.z / cell).toInt()
            grid.getOrPut(key(ix, iy, iz)) { ArrayList() }.add(i)
        }

        val used = BooleanArray(points.size)
        val clusters = ArrayList<List<Point3f>>()
        for (i in points.indices) {
            if (used[i]) continue
            val q = ArrayDeque<Int>()
            val members = ArrayList<Int>()
            q.add(i)
            used[i] = true
            while (q.isNotEmpty()) {
                val cur = q.removeFirst()
                members.add(cur)
                val p = points[cur]
                val ix = kotlin.math.floor(p.x / cell).toInt()
                val iy = kotlin.math.floor(p.y / cell).toInt()
                val iz = kotlin.math.floor(p.z / cell).toInt()
                for (dx in -1..1) for (dy in -1..1) for (dz in -1..1) {
                    val bucket = grid[key(ix + dx, iy + dy, iz + dz)] ?: continue
                    for (j in bucket) {
                        if (used[j]) continue
                        if (p.distanceTo(points[j]) <= linkRadius) {
                            used[j] = true
                            q.add(j)
                        }
                    }
                }
            }
            clusters.add(members.map { points[it] })
        }
        return clusters.sortedByDescending { it.size }
    }

    private fun centroidOf(pts: List<Point3f>): Point3f {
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

    private fun median(a: FloatArray): Float {
        if (a.isEmpty()) return 0f
        val s = a.sorted()
        return s[s.size / 2]
    }
}
