package com.onnode.depthpoc.multiframe

import com.onnode.depthpoc.measure.BoxDimensionCalculator
import com.onnode.depthpoc.measure.BoxDimensions
import com.onnode.depthpoc.measure.BoxGeometryEstimator
import com.onnode.depthpoc.measure.MeasurementConfidenceEvaluator
import com.onnode.depthpoc.measure.MeasurementConfig
import com.onnode.depthpoc.measure.OrientedBox
import com.onnode.depthpoc.measure.PlaneDetector
import com.onnode.depthpoc.measure.PlaneModel
import com.onnode.depthpoc.measure.Point3f
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.max
import kotlin.math.sqrt

/**
 * PHASE 8-C — Multi-Frame Box Geometry Estimator & Dimension Stability Tracker.
 *
 * Reuses PHASE 6.x primitives ([PlaneDetector], [BoxGeometryEstimator], [BoxDimensionCalculator],
 * [MeasurementConfidenceEvaluator]) on voxel-deduplicated, outlier-filtered world clouds, and adds
 * multi-view completeness & stability gates:
 * - Verifies 3-axis outer boundary support (both ends of each OBB axis must have observed voxels;
 *   never fabricates or interpolates occluded outer dimensions).
 * - Checks plane orthogonality, plane area, height axis alignment, and multi-frame CV / delta stability.
 */
class MultiFrameBoxGeometryEstimator(
    private val config: MultiFrameConfig = MultiFrameConfig()
) {
    private val widthHistory = ArrayList<Float>()
    private val lengthHistory = ArrayList<Float>()
    private val heightHistory = ArrayList<Float>()

    data class EstimationOutput(
        val status: CandidateStatus,
        val dimensions: BoxDimensions?,
        val confidence: Float,
        val planeCount: Int,
        val orthoScore: Float,
        val axisBoundarySupported: Boolean,
        val stabilityReport: DimensionStabilityReport,
        val failureReason: String?
    )

    fun reset() {
        widthHistory.clear()
        lengthHistory.clear()
        heightHistory.clear()
    }

    fun estimate(
        filteredWorldPoints: List<Point3f>,
        fusedPlanes: List<FusedPlane>,
        totalFrameCount: Int,
        acceptedFrameCount: Int,
        rejectedFrameCount: Int,
        rawAccumulatedPointCount: Int,
        voxelCount: Int
    ): EstimationOutput {
        fun buildStability(stable: Boolean, planeCnt: Int): DimensionStabilityReport {
            val cv = computeMaxCv(widthHistory, lengthHistory, heightHistory, config.stabilityWindowSize)
            val delta = computeLatestDeltaMm(widthHistory, lengthHistory, heightHistory)
            return DimensionStabilityReport(
                frameCount = totalFrameCount,
                acceptedFrameCount = acceptedFrameCount,
                rejectedFrameCount = rejectedFrameCount,
                accumulatedPointCount = rawAccumulatedPointCount,
                voxelCount = voxelCount,
                planeCount = planeCnt,
                widthEstimateHistoryMm = ArrayList(widthHistory),
                lengthEstimateHistoryMm = ArrayList(lengthHistory),
                heightEstimateHistoryMm = ArrayList(heightHistory),
                dimensionCoefficientOfVariation = cv,
                dimensionDeltaPerFrameMm = delta,
                stable = stable
            )
        }

        if (filteredWorldPoints.size < MeasurementConfig.minBoxPoints) {
            return EstimationOutput(
                status = if (acceptedFrameCount == 0) CandidateStatus.INSUFFICIENT_DATA else CandidateStatus.COLLECTING,
                dimensions = null,
                confidence = 0f,
                planeCount = fusedPlanes.size,
                orthoScore = 0f,
                axisBoundarySupported = false,
                stabilityReport = buildStability(false, fusedPlanes.size),
                failureReason = "filtered world points ${filteredWorldPoints.size} < ${MeasurementConfig.minBoxPoints}"
            )
        }

        // Cross-check planes directly on the accumulated deduplicated world cloud + fused planes
        val cloudPlanes = PlaneDetector.detectPlanes(filteredWorldPoints).planes
        val effectivePlaneCount = max(fusedPlanes.size, cloudPlanes.size)
        val ortho = max(
            orthogonalityFromFused(fusedPlanes),
            PlaneDetector.orthogonalityScore(cloudPlanes)
        )
        val surfaceLabels = fusedPlanes.map { it.surfaceLabel }.filter { it != SurfaceLabel.UNKNOWN }.toSet()

        val validAreas = if (fusedPlanes.isNotEmpty()) {
            fusedPlanes.count { it.areaEstimateM2 >= config.minPlaneAreaM2 }
        } else {
            cloudPlanes.count { it.areaEstimateM2 >= config.minPlaneAreaM2 }
        }

        if (effectivePlaneCount < MeasurementConfig.minPlanesForReady ||
            validAreas < MeasurementConfig.minPlanesForReady ||
            ortho < MeasurementConfig.minOrthoScoreForReady
        ) {
            return EstimationOutput(
                status = CandidateStatus.GEOMETRY_INCOMPLETE,
                dimensions = null,
                confidence = 0.15f,
                planeCount = effectivePlaneCount,
                orthoScore = ortho,
                axisBoundarySupported = false,
                stabilityReport = buildStability(false, effectivePlaneCount),
                failureReason = "incomplete multi-view planes=$effectivePlaneCount validAreas=$validAreas ortho=${"%.2f".format(ortho)}"
            )
        }

        if (config.requireThreeSurfacesForCandidate &&
            !(SurfaceLabel.TOP in surfaceLabels && SurfaceLabel.FRONT in surfaceLabels && SurfaceLabel.SIDE in surfaceLabels)
        ) {
            return EstimationOutput(
                status = CandidateStatus.GEOMETRY_INCOMPLETE,
                dimensions = null,
                confidence = 0.25f,
                planeCount = effectivePlaneCount,
                orthoScore = ortho,
                axisBoundarySupported = false,
                stabilityReport = buildStability(false, effectivePlaneCount),
                failureReason = "missing 3 orthogonal surfaces (observed=$surfaceLabels)"
            )
        }

        // Build plane-aligned OBB when >= 2 orthogonal planes exist (prevents 3-face L-shape PCA diagonal skew);
        // fallback to BoxGeometryEstimator.estimateObb otherwise.
        val obb = estimatePlaneAlignedObb(filteredWorldPoints, fusedPlanes, cloudPlanes)
            ?: BoxGeometryEstimator.estimateObb(filteredWorldPoints, shapeValidated = true)
            ?: return EstimationOutput(
                status = CandidateStatus.GEOMETRY_INCOMPLETE,
                dimensions = null,
                confidence = 0f,
                planeCount = effectivePlaneCount,
                orthoScore = ortho,
                axisBoundarySupported = false,
                stabilityReport = buildStability(false, effectivePlaneCount),
                failureReason = "OBB estimation failed"
            )

        // Verify all 3 axes have physical extent >= minAxisExtentM AND both boundary ends observed
        if (obb.extent0M < config.minAxisExtentM ||
            obb.extent1M < config.minAxisExtentM ||
            obb.extent2M < config.minAxisExtentM
        ) {
            return EstimationOutput(
                status = CandidateStatus.GEOMETRY_INCOMPLETE,
                dimensions = null,
                confidence = 0.2f,
                planeCount = effectivePlaneCount,
                orthoScore = ortho,
                axisBoundarySupported = false,
                stabilityReport = buildStability(false, effectivePlaneCount),
                failureReason = "degenerate 3-axis extent (<${(config.minAxisExtentM * 1000).toInt()}mm)"
            )
        }

        val boundaryOk = checkThreeAxisBoundaryCoverage(filteredWorldPoints, obb)
        if (!boundaryOk) {
            return EstimationOutput(
                status = CandidateStatus.GEOMETRY_INCOMPLETE,
                dimensions = null,
                confidence = 0.25f,
                planeCount = effectivePlaneCount,
                orthoScore = ortho,
                axisBoundarySupported = false,
                stabilityReport = buildStability(false, effectivePlaneCount),
                failureReason = "3-axis outer boundary coverage incomplete — refusing occluded dimension guesswork"
            )
        }

        val dims = BoxDimensionCalculator.fromObb(obb)
        if (!dims.heightAxisResolved ||
            dims.widthMm <= 0f || dims.lengthMm <= 0f || dims.heightMm <= 0f || dims.cbm <= 0.0
        ) {
            return EstimationOutput(
                status = CandidateStatus.GEOMETRY_INCOMPLETE,
                dimensions = null,
                confidence = 0.2f,
                planeCount = effectivePlaneCount,
                orthoScore = ortho,
                axisBoundarySupported = true,
                stabilityReport = buildStability(false, effectivePlaneCount),
                failureReason = dims.orientationNote
            )
        }

        // Record dimension history for multi-frame stability analysis
        widthHistory.add(dims.widthMm)
        lengthHistory.add(dims.lengthMm)
        heightHistory.add(dims.heightMm)

        val cv = computeMaxCv(widthHistory, lengthHistory, heightHistory, config.stabilityWindowSize)
        val delta = computeLatestDeltaMm(widthHistory, lengthHistory, heightHistory)
        val hasEnoughStableFrames = widthHistory.size >= config.minStableFrames
        val stable = hasEnoughStableFrames &&
            cv <= config.maxDimensionCv &&
            delta <= config.maxDimensionDeltaPerFrameMm

        val coverageScore = (surfaceLabels.size.coerceAtMost(3) / 3f * 0.6f + ortho.coerceIn(0f, 1f) * 0.4f)
            .coerceIn(0f, 1f)
        val conf = MeasurementConfidenceEvaluator.evaluate(
            validDepthRatio = 0.85f,
            pointCount = filteredWorldPoints.size,
            segmentationQuality = 0.85f,
            planeCount = effectivePlaneCount,
            orthoScore = ortho,
            frameCount = acceptedFrameCount,
            dimensionCv = cv,
            heightResolved = true,
            surfaceCoverageScore = coverageScore
        )

        val stabilityReport = buildStability(stable, effectivePlaneCount)

        if (!hasEnoughStableFrames) {
            return EstimationOutput(
                status = CandidateStatus.ACCUMULATING,
                dimensions = dims,
                confidence = conf.score,
                planeCount = effectivePlaneCount,
                orthoScore = ortho,
                axisBoundarySupported = true,
                stabilityReport = stabilityReport,
                failureReason = "accumulating stability history (${widthHistory.size}/${config.minStableFrames})"
            )
        }

        if (!stable) {
            return EstimationOutput(
                status = CandidateStatus.GEOMETRY_INCOMPLETE,
                dimensions = dims,
                confidence = conf.score,
                planeCount = effectivePlaneCount,
                orthoScore = ortho,
                axisBoundarySupported = true,
                stabilityReport = stabilityReport,
                failureReason = "dimensions unstable (cv=${"%.3f".format(cv)}, delta=${"%.1f".format(delta)}mm)"
            )
        }

        if (conf.score < MeasurementConfig.minConfidenceForReady) {
            return EstimationOutput(
                status = CandidateStatus.GEOMETRY_INCOMPLETE,
                dimensions = dims,
                confidence = conf.score,
                planeCount = effectivePlaneCount,
                orthoScore = ortho,
                axisBoundarySupported = true,
                stabilityReport = stabilityReport,
                failureReason = "confidence ${"%.2f".format(conf.score)} < ${MeasurementConfig.minConfidenceForReady}"
            )
        }

        return EstimationOutput(
            status = CandidateStatus.GEOMETRY_READY_CANDIDATE,
            dimensions = dims,
            confidence = conf.score,
            planeCount = effectivePlaneCount,
            orthoScore = ortho,
            axisBoundarySupported = true,
            stabilityReport = stabilityReport,
            failureReason = null
        )
    }

    /**
     * Constructs an OBB whose axes are anchored to orthogonal fused plane normals
     * (reusing [BoxGeometryEstimator.robustExtent] for edge-preserving extents).
     *
     * Why this is required for multi-view 3-face box clouds:
     * When only 2 or 3 adjacent faces (front + side + top) are visible, raw PCA covariance
     * eigenvectors rotate diagonally across the asymmetric L/corner mass distribution,
     * inflating estimated W/L toward sqrt(W^2 + L^2). Anchoring axes to the orthogonal
     * plane normals eliminates this systematic bias without altering PHASE 6.x code.
     */
    private fun estimatePlaneAlignedObb(
        points: List<Point3f>,
        fusedPlanes: List<FusedPlane>,
        cloudPlanes: List<PlaneModel>
    ): OrientedBox? {
        if (points.size < 8) return null
        val normals = ArrayList<FloatArray>()
        val sortedFused = fusedPlanes.sortedByDescending { it.inlierCount }
        for (fp in sortedFused) {
            normals.add(floatArrayOf(fp.nx, fp.ny, fp.nz))
        }
        if (normals.size < 2) {
            for (cp in cloudPlanes.sortedByDescending { it.inliers.size }) {
                normals.add(floatArrayOf(cp.nx, cp.ny, cp.nz))
            }
        }
        if (normals.size < 2) return null

        // Pick primary axis (prefer TOP / world +Y aligned plane if present for stable height alignment)
        val n0Raw = normals.firstOrNull { abs(it[1]) >= config.topPlaneMinNy } ?: normals[0]
        val ax0 = normalize3(n0Raw) ?: return null

        // Pick second plane most orthogonal to ax0
        val n1Raw = normals
            .filter { it !== n0Raw }
            .minByOrNull { abs(dot3(ax0, it)) } ?: return null
        if (abs(dot3(ax0, n1Raw)) > 0.45f) return null

        // Gram-Schmidt orthogonalize ax1 against ax0, then ax2 = ax0 x ax1
        val proj01 = dot3(ax0, n1Raw)
        val ax1 = normalize3(
            floatArrayOf(
                n1Raw[0] - proj01 * ax0[0],
                n1Raw[1] - proj01 * ax0[1],
                n1Raw[2] - proj01 * ax0[2]
            )
        ) ?: return null
        val ax2 = normalize3(
            floatArrayOf(
                ax0[1] * ax1[2] - ax0[2] * ax1[1],
                ax0[2] * ax1[0] - ax0[0] * ax1[2],
                ax0[0] * ax1[1] - ax0[1] * ax1[0]
            )
        ) ?: return null

        var sx = 0f; var sy = 0f; var sz = 0f
        for (p in points) { sx += p.x; sy += p.y; sz += p.z }
        val c = Point3f(sx / points.size, sy / points.size, sz / points.size)

        val axes = arrayOf(ax0, ax1, ax2)
        val extents = FloatArray(3)
        for (a in 0..2) {
            val ax = axes[a]
            val proj = FloatArray(points.size)
            for (i in points.indices) {
                proj[i] = (points[i].x - c.x) * ax[0] +
                    (points[i].y - c.y) * ax[1] +
                    (points[i].z - c.z) * ax[2]
            }
            extents[a] = BoxGeometryEstimator.robustExtent(proj)
        }
        return OrientedBox(
            axis0 = ax0,
            axis1 = ax1,
            axis2 = ax2,
            extent0M = extents[0],
            extent1M = extents[1],
            extent2M = extents[2],
            center = c,
            assumedCuboid = true
        )
    }

    private fun dot3(a: FloatArray, b: FloatArray): Float =
        a[0] * b[0] + a[1] * b[1] + a[2] * b[2]

    private fun normalize3(v: FloatArray): FloatArray? {
        val len = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
        if (len < 1e-6f) return null
        return floatArrayOf(v[0] / len, v[1] / len, v[2] / len)
    }

    /**
     * Checks that each of the 3 OBB axes has observed voxel support near BOTH its low and high
     * outer boundary bands (first/last 15% of span), preventing thin/occluded single-side guesses.
     */
    fun checkThreeAxisBoundaryCoverage(points: List<Point3f>, obb: OrientedBox): Boolean {
        val axes = arrayOf(obb.axis0, obb.axis1, obb.axis2)
        val c = obb.center
        for (a in 0..2) {
            val ax = axes[a]
            var lo = Float.POSITIVE_INFINITY
            var hi = Float.NEGATIVE_INFINITY
            val proj = FloatArray(points.size)
            for (i in points.indices) {
                val v = (points[i].x - c.x) * ax[0] +
                    (points[i].y - c.y) * ax[1] +
                    (points[i].z - c.z) * ax[2]
                proj[i] = v
                if (v < lo) lo = v
                if (v > hi) hi = v
            }
            val span = hi - lo
            if (span < config.minAxisExtentM) return false
            val band = span * 0.15f
            var loCount = 0
            var hiCount = 0
            for (v in proj) {
                if (v <= lo + band) loCount++
                if (v >= hi - band) hiCount++
            }
            if (loCount < config.minBoundarySupportPerEnd || hiCount < config.minBoundarySupportPerEnd) {
                return false
            }
        }
        return true
    }

    private fun orthogonalityFromFused(planes: List<FusedPlane>): Float {
        if (planes.size < 2) return 0f
        val tol = MeasurementConfig.planeOrthoToleranceDeg
        var sum = 0f
        var cnt = 0
        for (i in planes.indices) {
            for (j in i + 1 until planes.size) {
                val dot = abs(planes[i].normalDot(planes[j])).coerceIn(0f, 1f)
                val deg = Math.toDegrees(acos(dot.toDouble())).toFloat()
                val err = abs(90f - deg)
                sum += (1f - (err / tol).coerceIn(0f, 1f))
                cnt++
            }
        }
        return if (cnt == 0) 0f else sum / cnt
    }

    private fun computeMaxCv(
        w: List<Float>,
        l: List<Float>,
        h: List<Float>,
        window: Int
    ): Float {
        if (w.size < 2) return 1f
        fun cv(list: List<Float>): Float {
            val sub = if (list.size > window) list.subList(list.size - window, list.size) else list
            val mean = sub.average()
            if (mean <= 1e-4) return 1f
            val variance = sub.sumOf { (it - mean) * (it - mean) } / sub.size
            return (sqrt(variance) / mean).toFloat()
        }
        return max(cv(w), max(cv(l), cv(h)))
    }

    private fun computeLatestDeltaMm(w: List<Float>, l: List<Float>, h: List<Float>): Float {
        if (w.size < 2) return 0f
        val i = w.lastIndex
        val dw = abs(w[i] - w[i - 1])
        val dl = abs(l[i] - l[i - 1])
        val dh = abs(h[i] - h[i - 1])
        return max(dw, max(dl, dh))
    }
}
