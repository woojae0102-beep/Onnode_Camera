package com.onnode.depthpoc.measure

import com.google.ar.core.Frame
import com.google.ar.core.TrackingState
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.sqrt

data class MeasurementOutcome(
    val status: MeasurementStatus,
    /** Final dims — non-null ONLY when status == MEASUREMENT_READY. */
    val dimensions: BoxDimensions?,
    /** Diagnostic candidate (never treat as final). */
    val candidateDimensions: BoxDimensions?,
    val confidence: ConfidenceBreakdown?,
    val frameCount: Int,
    val validFrameCount: Int,
    val pointCloudCount: Int,
    val boxPointCount: Int,
    val planeCount: Int,
    val boxDetected: Boolean,
    val intrinsics: CameraIntrinsicsMm?,
    val depthValidRatio: Float,
    val dimensionVariance: Float?,
    val planeSummaries: List<Map<String, Any?>>,
    val alignmentStatus: String,
    val processingTimeMs: Double,
    val errorCode: String,
    val failureReason: String?,
    val algorithmVersion: String = MeasurementConfig.ALGORITHM_VERSION,
    val assumedCuboid: Boolean = false,
    val timestampMismatchCount: Int = 0,
    val surfaceCoverageNote: String? = null
)

class MeasurementEngine {
    private val accumulator = MultiFrameAccumulator()
    private val recentExtents = CopyOnWriteArrayList<FloatArray>()
    private var frameSeq = 0L
    private var lastIntrinsics: CameraIntrinsicsMm? = null
    private var lastDepthRatio = 0f
    private var lastDepthW = 0
    private var lastDepthH = 0
    var timestampMismatchCount: Int = 0
        private set

    @Volatile
    var lastStatus: MeasurementStatus = MeasurementStatus.ACCUMULATING
        private set

    fun reset() {
        accumulator.clear()
        recentExtents.clear()
        frameSeq = 0L
        lastIntrinsics = null
        lastDepthRatio = 0f
        lastDepthW = 0
        lastDepthH = 0
        timestampMismatchCount = 0
        lastStatus = MeasurementStatus.ACCUMULATING
    }

    fun acceptedFrames(): Int = accumulator.frameCount()

    /**
     * Test/harness path: inject world points without ARCore Frame.
     * Does not bypass timestamp/tracking gates used by [ingest].
     */
    fun ingestWorldForTest(
        worldPoints: List<Point3f>,
        validRatio: Float = 0.85f,
        depthWidth: Int = 160,
        depthHeight: Int = 120
    ) {
        lastDepthW = depthWidth
        lastDepthH = depthHeight
        lastDepthRatio = validRatio
        lastIntrinsics = lastIntrinsics ?: CameraIntrinsicsMm(
            500f, 500f, depthWidth / 2f, depthHeight / 2f,
            depthWidth, depthHeight, true
        )
        val id = ++frameSeq
        accumulator.addFrame(id, worldPoints, validRatio)
        lastStatus = MeasurementStatus.ACCUMULATING
    }

    fun ingest(
        frame: Frame,
        depthWidth: Int,
        depthHeight: Int,
        depthMmRowMajor: ShortArray,
        trackingState: String,
        frameTimestampNs: Long,
        depthTimestampNs: Long
    ) {
        if (trackingState != TrackingState.TRACKING.name) {
            lastStatus = MeasurementStatus.TRACKING_LOST
            return
        }
        val skew = TimestampGate.check(frameTimestampNs, depthTimestampNs)
        if (!skew.ok) {
            timestampMismatchCount++
            lastStatus = MeasurementStatus.DEPTH_TIMESTAMP_MISMATCH
            return
        }
        if (depthWidth <= 0 || depthHeight <= 0 || depthMmRowMajor.isEmpty()) {
            lastStatus = MeasurementStatus.INSUFFICIENT_DEPTH
            return
        }
        try {
            val filtered = DepthFilter.filterGrid(depthWidth, depthHeight, depthMmRowMajor)
            lastDepthRatio = filtered.validRatio
            lastDepthW = depthWidth
            lastDepthH = depthHeight
            if (filtered.validCount < 30) {
                lastStatus = MeasurementStatus.INSUFFICIENT_DEPTH
                return
            }
            val id = ++frameSeq
            val generated = DepthPointCloudGenerator.generateWorldFromFrame(frame, filtered, id)
            if (generated == null) {
                lastStatus = MeasurementStatus.COORDINATE_MAPPING_FAILED
                return
            }
            val (world, K, err) = generated
            lastIntrinsics = K
            if (err != null) {
                lastStatus = err
                return
            }
            if (world.isEmpty()) {
                lastStatus = MeasurementStatus.INSUFFICIENT_DEPTH
                return
            }
            val beforeResets = accumulator.contaminationResets
            accumulator.addFrame(id, world, filtered.validRatio)
            if (accumulator.contaminationResets > beforeResets) {
                lastStatus = MeasurementStatus.SESSION_CONTAMINATED
                recentExtents.clear()
                // session restarted with this frame; continue accumulating
            }
            lastStatus = if (accumulator.frameCount() < MeasurementConfig.minFramesForMeasurement) {
                MeasurementStatus.ACCUMULATING
            } else {
                MeasurementStatus.ACCUMULATING // never READY until measure() hard gates
            }
        } catch (_: Exception) {
            lastStatus = MeasurementStatus.INSUFFICIENT_DEPTH
        }
    }

    fun measure(): MeasurementOutcome {
        val t0 = System.nanoTime()
        val frames = accumulator.frameCount()
        val merged = accumulator.mergedPoints()
        val depthRatio = accumulator.averageValidRatio().takeIf { it > 0f } ?: lastDepthRatio

        fun outcome(
            status: MeasurementStatus,
            err: String,
            reason: String?,
            planes: List<PlaneModel> = emptyList(),
            boxPts: Int = 0,
            conf: ConfidenceBreakdown? = null,
            finalDims: BoxDimensions? = null,
            candidate: BoxDimensions? = null,
            variance: Float? = null,
            boxDetected: Boolean = false,
            assumed: Boolean = false,
            coverageNote: String? = null
        ): MeasurementOutcome {
            val ready = status == MeasurementStatus.MEASUREMENT_READY
            lastStatus = status
            return MeasurementOutcome(
                status = status,
                dimensions = if (ready) finalDims else null,
                candidateDimensions = candidate ?: finalDims?.takeIf { !ready },
                confidence = conf,
                frameCount = frames,
                validFrameCount = accumulator.acceptedFrames,
                pointCloudCount = merged.size,
                boxPointCount = boxPts,
                planeCount = planes.size,
                boxDetected = boxDetected,
                intrinsics = lastIntrinsics,
                depthValidRatio = depthRatio,
                dimensionVariance = variance,
                planeSummaries = planes.map { planeToMap(it) },
                alignmentStatus = if (frames > 1) "ACCUMULATED_WORLD" else "SINGLE_OR_EMPTY",
                processingTimeMs = (System.nanoTime() - t0) / 1e6,
                errorCode = err,
                failureReason = reason,
                assumedCuboid = assumed,
                timestampMismatchCount = timestampMismatchCount,
                surfaceCoverageNote = coverageNote
            )
        }

        if (frames < MeasurementConfig.minFramesForMeasurement) {
            return outcome(
                MeasurementStatus.INSUFFICIENT_VIEW_COVERAGE, "INSUFFICIENT_VIEW_COVERAGE",
                "Need ≥${MeasurementConfig.minFramesForMeasurement} accumulated frames"
            )
        }
        if (merged.size < MeasurementConfig.minPointsForSegmentation) {
            return outcome(
                MeasurementStatus.INSUFFICIENT_BOX_POINTS, "INSUFFICIENT_BOX_POINTS",
                "Merged cloud too small"
            )
        }

        val seg = BoxTargetSegmenter.segment(merged, lastDepthW, lastDepthH)
        if (seg.status == MeasurementStatus.TARGET_AMBIGUOUS) {
            return outcome(
                MeasurementStatus.TARGET_AMBIGUOUS, "UNKNOWN",
                "Multiple box-sized clusters", boxPts = 0, boxDetected = false
            )
        }
        if (seg.boxPoints.isEmpty()) {
            return outcome(seg.status, seg.status.name, "Segmentation failed", boxPts = 0)
        }

        val planesResult = PlaneDetector.detectPlanes(seg.boxPoints)
        val ortho = PlaneDetector.orthogonalityScore(planesResult.planes)
        val planeOk = planesResult.planes.size >= MeasurementConfig.minPlanesForReady &&
            ortho >= MeasurementConfig.minOrthoScoreForReady

        if (!planeOk) {
            return outcome(
                MeasurementStatus.INSUFFICIENT_SURFACE_COVERAGE, "UNKNOWN",
                "Need ≥${MeasurementConfig.minPlanesForReady} planes with ortho≥${MeasurementConfig.minOrthoScoreForReady} (got ${planesResult.planes.size}, ortho=$ortho)",
                planesResult.planes,
                seg.boxPoints.size,
                boxDetected = true,
                coverageNote = "observed_planes=${planesResult.planes.size}"
            )
        }

        val shapeOk = planeOk && ortho >= MeasurementConfig.minOrthoScoreForReady
        val obb = BoxGeometryEstimator.estimateObb(seg.boxPoints, shapeValidated = shapeOk)
            ?: return outcome(
                MeasurementStatus.PLANE_DETECTION_FAILED, "PLANE_DETECTION_FAILED",
                "OBB failed", planesResult.planes, seg.boxPoints.size, boxDetected = true
            )

        val dims = BoxDimensionCalculator.fromObb(obb)
        if (!dims.heightAxisResolved) {
            return outcome(
                MeasurementStatus.HEIGHT_AXIS_UNRESOLVED, "UNKNOWN",
                dims.orientationNote, planesResult.planes, seg.boxPoints.size,
                candidate = null, boxDetected = true, assumed = obb.assumedCuboid
            )
        }

        recentExtents.add(floatArrayOf(dims.widthMm, dims.lengthMm, dims.heightMm))
        while (recentExtents.size > 8) recentExtents.removeAt(0)
        val variance = dimensionCoefficientOfVariation(recentExtents)
        if (variance != null && variance > MeasurementConfig.maxDimensionCv && recentExtents.size >= 3) {
            val confU = MeasurementConfidenceEvaluator.evaluate(
                depthRatio, merged.size, seg.quality, planesResult.planes.size, ortho,
                frames, variance, true
            )
            return outcome(
                MeasurementStatus.UNSTABLE_DIMENSIONS, "UNKNOWN",
                "Dimension CV=$variance", planesResult.planes, seg.boxPoints.size,
                confU, candidate = dims, variance = variance, boxDetected = true,
                assumed = obb.assumedCuboid
            )
        }

        val conf = MeasurementConfidenceEvaluator.evaluate(
            depthRatio, merged.size, seg.quality, planesResult.planes.size, ortho,
            frames, variance ?: 0f, true
        )
        if (conf.score < MeasurementConfig.minConfidenceForReady) {
            return outcome(
                MeasurementStatus.LOW_CONFIDENCE, "UNKNOWN",
                "confidence ${conf.score} < ${MeasurementConfig.minConfidenceForReady}",
                planesResult.planes, seg.boxPoints.size, conf, candidate = dims,
                variance = variance, boxDetected = true, assumed = obb.assumedCuboid
            )
        }

        // All hard gates passed
        return outcome(
            MeasurementStatus.MEASUREMENT_READY, "NONE", null,
            planesResult.planes, seg.boxPoints.size, conf,
            finalDims = dims, candidate = dims, variance = variance,
            boxDetected = true, assumed = obb.assumedCuboid,
            coverageNote = "planes=${planesResult.planes.size}, ortho=$ortho"
        )
    }

    private fun planeToMap(p: PlaneModel): Map<String, Any?> = mapOf(
        "nx" to p.nx, "ny" to p.ny, "nz" to p.nz, "d" to p.d,
        "inlier_count" to p.inliers.size,
        "area_estimate_m2" to p.areaEstimateM2
    )

    private fun dimensionCoefficientOfVariation(samples: List<FloatArray>): Float? {
        if (samples.size < 2) return null
        fun cv(idx: Int): Float {
            val vals = samples.map { it[idx] }
            val mean = vals.average().toFloat()
            if (mean < 1e-3f) return 0f
            val varSum = vals.sumOf { ((it - mean) * (it - mean)).toDouble() }.toFloat()
            return sqrt(varSum / vals.size) / mean
        }
        return maxOf(cv(0), cv(1), cv(2))
    }
}
