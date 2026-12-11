package com.onnode.depthpoc.multiframe

import com.onnode.depthpoc.measure.PlaneDetector
import com.onnode.depthpoc.measure.PlaneModel
import com.onnode.depthpoc.measure.Point3f
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * PHASE 8-C — World-space Multi-View Plane Fusion.
 *
 * Detects planes per frame (reusing PHASE 6.x [PlaneDetector]) and merges planes observed
 * across multiple viewpoints in the common World Coordinate Frame ONLY when normal cosine
 * and plane offset tolerances are satisfied ([UNCALIBRATED] thresholds in [MultiFrameConfig]).
 *
 * Classifies each plane as [SurfaceLabel.TOP], [SurfaceLabel.FRONT], [SurfaceLabel.SIDE],
 * or [SurfaceLabel.UNKNOWN] using World +Y alignment and mutual orthogonality (not camera facing alone).
 */
class MultiViewPlaneFusion(
    private val config: MultiFrameConfig = MultiFrameConfig()
) {
    private val fusedPlanes = ArrayList<FusedPlane>()

    fun reset() {
        fusedPlanes.clear()
    }

    fun currentPlanes(): List<FusedPlane> = ArrayList(fusedPlanes)

    fun observedSurfaceLabels(): Set<SurfaceLabel> =
        fusedPlanes.map { it.surfaceLabel }.filter { it != SurfaceLabel.UNKNOWN }.toSet()

    /**
     * Detects planes in [frameWorldPoints] and fuses them into [fusedPlanes].
     * Also returns the dominant [SurfaceLabel] of this frame for point provenance tagging.
     */
    fun fuseFramePlanes(
        frameWorldPoints: List<Point3f>,
        frameConfidence: Float = 0.8f
    ): Pair<List<FusedPlane>, SurfaceLabel> {
        val detected = PlaneDetector.detectPlanes(frameWorldPoints).planes
        if (detected.isEmpty()) {
            return currentPlanes() to SurfaceLabel.UNKNOWN
        }

        var dominantLabel = SurfaceLabel.UNKNOWN
        var largestInliers = -1

        for (raw in detected) {
            if (raw.areaEstimateM2 < config.minPlaneAreaM2) continue
            val canon = canonicalize(raw)
            val residual = meanResidual(canon)
            val label = classifySurfaceLabel(canon)
            if (raw.inliers.size > largestInliers) {
                largestInliers = raw.inliers.size
                dominantLabel = label
            }
            mergeOrAdd(canon, residual, label, frameConfidence)
        }

        // Re-evaluate FRONT/SIDE consistency after fusion so orthogonal vertical planes stay distinct
        relabelVerticalPlanes()
        return currentPlanes() to dominantLabel
    }

    /**
     * Re-detects planes directly on the accumulated deduplicated world cloud and merges with
     * running multi-view planes to guarantee cross-frame geometric consistency.
     */
    fun refineFromAccumulatedCloud(accumulatedWorldPoints: List<Point3f>): List<FusedPlane> {
        val detected = PlaneDetector.detectPlanes(accumulatedWorldPoints).planes
        for (raw in detected) {
            if (raw.areaEstimateM2 < config.minPlaneAreaM2) continue
            val canon = canonicalize(raw)
            val residual = meanResidual(canon)
            val label = classifySurfaceLabel(canon)
            mergeOrAdd(canon, residual, label, 0.85f)
        }
        relabelVerticalPlanes()
        return currentPlanes()
    }

    private fun mergeOrAdd(
        canon: PlaneModel,
        residualM: Float,
        label: SurfaceLabel,
        conf: Float
    ) {
        var bestIdx = -1
        var bestDot = -1f
        for (i in fusedPlanes.indices) {
            val ex = fusedPlanes[i]
            val dot = ex.nx * canon.nx + ex.ny * canon.ny + ex.nz * canon.nz
            val absDot = abs(dot)
            if (absDot < config.planeMergeMinNormalCos) continue
            // Align signs before comparing offset d
            val sign = if (dot >= 0f) 1f else -1f
            val offsetDiff = abs(ex.d - sign * canon.d)
            if (offsetDiff <= config.planeMergeMaxOffsetDiffM && absDot > bestDot) {
                bestDot = absDot
                bestIdx = i
            }
        }

        if (bestIdx >= 0) {
            val ex = fusedPlanes[bestIdx]
            val dot = ex.nx * canon.nx + ex.ny * canon.ny + ex.nz * canon.nz
            val sign = if (dot >= 0f) 1f else -1f
            val w1 = ex.inlierCount.toFloat().coerceAtLeast(1f)
            val w2 = canon.inliers.size.toFloat().coerceAtLeast(1f)
            val wSum = w1 + w2
            var nx = (ex.nx * w1 + sign * canon.nx * w2) / wSum
            var ny = (ex.ny * w1 + sign * canon.ny * w2) / wSum
            var nz = (ex.nz * w1 + sign * canon.nz * w2) / wSum
            val len = sqrt(nx * nx + ny * ny + nz * nz).coerceAtLeast(1e-6f)
            nx /= len; ny /= len; nz /= len
            val d = (ex.d * w1 + sign * canon.d * w2) / wSum
            fusedPlanes[bestIdx] = FusedPlane(
                nx = nx,
                ny = ny,
                nz = nz,
                d = d,
                areaEstimateM2 = max(ex.areaEstimateM2, canon.areaEstimateM2),
                inlierCount = ex.inlierCount + canon.inliers.size,
                residualM = (ex.residualM * w1 + residualM * w2) / wSum,
                sourceFrameCount = ex.sourceFrameCount + 1,
                confidence = ((ex.confidence * w1 + conf * w2) / wSum).coerceIn(0f, 1f),
                surfaceLabel = if (ex.surfaceLabel != SurfaceLabel.UNKNOWN) ex.surfaceLabel else label
            )
        } else {
            fusedPlanes.add(
                FusedPlane(
                    nx = canon.nx,
                    ny = canon.ny,
                    nz = canon.nz,
                    d = canon.d,
                    areaEstimateM2 = canon.areaEstimateM2,
                    inlierCount = canon.inliers.size,
                    residualM = residualM,
                    sourceFrameCount = 1,
                    confidence = conf.coerceIn(0f, 1f),
                    surfaceLabel = label
                )
            )
        }
    }

    private fun classifySurfaceLabel(p: PlaneModel): SurfaceLabel {
        if (abs(p.ny) >= config.topPlaneMinNy) return SurfaceLabel.TOP
        if (abs(p.ny) > config.verticalPlaneMaxNy) return SurfaceLabel.UNKNOWN
        val existingFront = fusedPlanes.firstOrNull { it.surfaceLabel == SurfaceLabel.FRONT }
        if (existingFront == null) return SurfaceLabel.FRONT
        val dot = abs(existingFront.nx * p.nx + existingFront.ny * p.ny + existingFront.nz * p.nz)
        return when {
            dot >= config.planeMergeMinNormalCos -> SurfaceLabel.FRONT
            dot <= 0.35f -> SurfaceLabel.SIDE
            else -> SurfaceLabel.UNKNOWN
        }
    }

    private fun relabelVerticalPlanes() {
        val verticals = fusedPlanes.indices.filter { abs(fusedPlanes[it].ny) <= config.verticalPlaneMaxNy }
        if (verticals.isEmpty()) return
        val primaryIdx = verticals.maxByOrNull { fusedPlanes[it].inlierCount } ?: return
        val primary = fusedPlanes[primaryIdx]
        fusedPlanes[primaryIdx] = primary.copy(surfaceLabel = SurfaceLabel.FRONT)
        for (idx in verticals) {
            if (idx == primaryIdx) continue
            val cur = fusedPlanes[idx]
            val dot = abs(primary.nx * cur.nx + primary.ny * cur.ny + primary.nz * cur.nz)
            val newLabel = when {
                dot <= 0.35f -> SurfaceLabel.SIDE
                dot >= config.planeMergeMinNormalCos -> SurfaceLabel.FRONT
                else -> SurfaceLabel.UNKNOWN
            }
            fusedPlanes[idx] = cur.copy(surfaceLabel = newLabel)
        }
    }

    private fun canonicalize(p: PlaneModel): PlaneModel {
        val flip = when {
            abs(p.nx) > 1e-4f -> p.nx < 0f
            abs(p.ny) > 1e-4f -> p.ny < 0f
            else -> p.nz < 0f
        }
        return if (flip) {
            p.copy(nx = -p.nx, ny = -p.ny, nz = -p.nz, d = -p.d)
        } else {
            p
        }
    }

    private fun meanResidual(p: PlaneModel): Float {
        if (p.inliers.isEmpty()) return 0f
        var s = 0f
        for (pt in p.inliers) {
            s += abs(p.nx * pt.x + p.ny * pt.y + p.nz * pt.z + p.d)
        }
        return s / p.inliers.size
    }
}
