package com.onnode.depthpoc.multiframe

import com.onnode.depthpoc.measure.Point3f
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt

/**
 * PHASE 8-C — Accumulated World Point Cloud Outlier Filter with single-frame edge preservation.
 *
 * Combines:
 * - Statistical Outlier Removal (k-NN mean neighbor distance vs mean + k*std).
 * - Plane Residual filtering (when fused planes are available).
 *
 * Crucial safeguard:
 * Valid box edges/corners observed in only 1 frame are NEVER blindly deleted solely for having
 * `sourceFrameCount == 1`. A single-frame voxel is preserved whenever it is spatially connected
 * to neighboring box structure (`nearestDist <= config.edgePreserveRadiusM`) or lies within
 * `config.maxPlaneResidualM` of a fused plane.
 */
object MultiFrameOutlierFilter {

    data class FilterResult(
        val keptPoints: List<Point3f>,
        val report: OutlierFilterReport
    )

    fun filter(
        cells: List<VoxelDeduplicator.VoxelCell>,
        fusedPlanes: List<FusedPlane>,
        config: MultiFrameConfig = MultiFrameConfig()
    ): FilterResult {
        if (cells.isEmpty()) {
            return FilterResult(
                emptyList(),
                OutlierFilterReport(0, 0, 0, 0, 0, emptyList())
            )
        }
        val n = cells.size
        if (n <= config.sorKNeighbors + 2) {
            return FilterResult(
                cells.map { it.toPoint3f() },
                OutlierFilterReport(n, n, 0, 0, 0, emptyList())
            )
        }

        // Spatial-hash accelerated k-NN search (cell width = 4 * voxelSizeM)
        val gridStep = (config.voxelSizeM * 4f).coerceAtLeast(0.04f)
        val grid = HashMap<Long, MutableList<Int>>(n)
        fun pack(gx: Int, gy: Int, gz: Int): Long =
            ((gx.toLong() and 0x1FFFFFL) shl 42) or
                ((gy.toLong() and 0x1FFFFFL) shl 21) or
                (gz.toLong() and 0x1FFFFFL)

        val xs = FloatArray(n)
        val ys = FloatArray(n)
        val zs = FloatArray(n)
        val gxs = IntArray(n)
        val gys = IntArray(n)
        val gzs = IntArray(n)
        for (i in 0 until n) {
            val c = cells[i]
            xs[i] = c.cx; ys[i] = c.cy; zs[i] = c.cz
            val gx = kotlin.math.floor(c.cx / gridStep).toInt()
            val gy = kotlin.math.floor(c.cy / gridStep).toInt()
            val gz = kotlin.math.floor(c.cz / gridStep).toInt()
            gxs[i] = gx; gys[i] = gy; gzs[i] = gz
            grid.getOrPut(pack(gx, gy, gz)) { ArrayList(4) }.add(i)
        }

        val k = min(config.sorKNeighbors, n - 1)
        val meanKDist = FloatArray(n)
        val nearestDist = FloatArray(n)

        for (i in 0 until n) {
            val dists = ArrayList<Float>(16)
            for (dx in -1..1) for (dy in -1..1) for (dz in -1..1) {
                val bucket = grid[pack(gxs[i] + dx, gys[i] + dy, gzs[i] + dz)] ?: continue
                for (j in bucket) {
                    if (j == i) continue
                    val ddx = xs[i] - xs[j]
                    val ddy = ys[i] - ys[j]
                    val ddz = zs[i] - zs[j]
                    dists.add(sqrt(ddx * ddx + ddy * ddy + ddz * ddz))
                }
            }
            if (dists.size < k) {
                // Fallback linear scan only for isolated points far from any populated bucket
                dists.clear()
                for (j in 0 until n) {
                    if (j == i) continue
                    val ddx = xs[i] - xs[j]
                    val ddy = ys[i] - ys[j]
                    val ddz = zs[i] - zs[j]
                    dists.add(sqrt(ddx * ddx + ddy * ddy + ddz * ddz))
                }
            }
            dists.sort()
            nearestDist[i] = dists[0]
            var sum = 0f
            for (m in 0 until k) sum += dists[m]
            meanKDist[i] = sum / k
        }

        // Compute robust SOR threshold using median + MAD (less distorted by extreme spikes than mean/std)
        val sortedDists = meanKDist.sorted()
        val med = sortedDists[n / 2]
        val mad = sortedDists.map { abs(it - med) }.sorted()[n / 2]
        val robustStd = (1.4826f * mad).coerceAtLeast(config.voxelSizeM * 0.5f)
        val sorThreshold = med + config.sorStdMultiplier * robustStd

        val kept = ArrayList<Point3f>(n)
        var removedSor = 0
        var removedPlane = 0
        var preservedSingleFrameEdges = 0
        val reasons = ArrayList<String>()

        for (i in 0 until n) {
            val cell = cells[i]
            val p = cell.toPoint3f()
            val planeDist = if (fusedPlanes.isNotEmpty()) {
                fusedPlanes.minOf { pl -> abs(pl.nx * p.x + pl.ny * p.y + pl.nz * p.z + pl.d) }
            } else {
                0f
            }

            val connectedEdge = nearestDist[i] <= config.edgePreserveRadiusM
            val onAnyPlane = fusedPlanes.isEmpty() || planeDist <= config.maxPlaneResidualM

            // Never drop single-frame valid box edge/corner that is spatially connected OR on a valid plane
            if (cell.sourceFrameCount == 1 && (connectedEdge || (fusedPlanes.isNotEmpty() && onAnyPlane))) {
                kept.add(p)
                preservedSingleFrameEdges++
                continue
            }

            if (meanKDist[i] > sorThreshold && !connectedEdge) {
                removedSor++
                continue
            }
            if (fusedPlanes.isNotEmpty() && !onAnyPlane && !connectedEdge) {
                removedPlane++
                continue
            }
            kept.add(p)
        }

        if (removedSor > 0) reasons.add("SOR_ISOLATED=$removedSor (thr=${"%.3f".format(sorThreshold)}m)")
        if (removedPlane > 0) reasons.add("PLANE_RESIDUAL=$removedPlane (thr=${"%.3f".format(config.maxPlaneResidualM)}m)")

        return FilterResult(
            keptPoints = kept,
            report = OutlierFilterReport(
                inputVoxelCount = n,
                outputVoxelCount = kept.size,
                removedSorCount = removedSor,
                removedPlaneResidualCount = removedPlane,
                preservedSingleFrameEdgeCount = preservedSingleFrameEdges,
                reasons = reasons
            )
        )
    }
}
