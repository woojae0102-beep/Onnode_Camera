package com.onnode.depthpoc.measure

import com.google.ar.core.Frame
import com.google.ar.core.TrackingState
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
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
    val timestampUnverifiableCount: Int = 0,
    val surfaceCoverageNote: String? = null,
    val sessionId: Long = 0L,
    val sessionPhase: MeasurementSessionPhase = MeasurementSessionPhase.IDLE
)

class MeasurementEngine {
    private val accumulator = MultiFrameAccumulator()
    private val recentExtents = CopyOnWriteArrayList<FloatArray>()
    private var frameSeq = 0L
    private var lastIntrinsics: CameraIntrinsicsMm? = null
    private var lastDepthRatio = 0f
    private var lastDepthW = 0
    private var lastDepthH = 0
    private var lastExtentSampleAtAccepted: Int = -1
    private val sessionSeq = AtomicLong(1L)

    @Volatile
    var sessionId: Long = 0L
        private set

    @Volatile
    var sessionPhase: MeasurementSessionPhase = MeasurementSessionPhase.IDLE
        private set

    /** When false, prior cloud must not finalize READY. */
    @Volatile
    var sessionValid: Boolean = false
        private set

    var timestampMismatchCount: Int = 0
        private set
    var timestampUnverifiableCount: Int = 0
        private set

    @Volatile
    var lastStatus: MeasurementStatus = MeasurementStatus.ACCUMULATING
        private set

    /** Last finalized READY outcome for this session (cleared on new session / invalidate). */
    @Volatile
    var lastReadyOutcome: MeasurementOutcome? = null
        private set

    fun reset() {
        startNewSession()
        timestampMismatchCount = 0
        timestampUnverifiableCount = 0
    }

    /** Explicit new measurement session — clears all prior cloud / extents / READY. */
    @Synchronized
    fun startNewSession(): Long {
        accumulator.clear()
        recentExtents.clear()
        frameSeq = 0L
        lastIntrinsics = null
        lastDepthRatio = 0f
        lastDepthW = 0
        lastDepthH = 0
        lastExtentSampleAtAccepted = -1
        lastReadyOutcome = null
        sessionId = sessionSeq.getAndIncrement()
        sessionValid = true
        sessionPhase = MeasurementSessionPhase.COLLECTING
        lastStatus = MeasurementStatus.ACCUMULATING
        return sessionId
    }

    /** Cancel / complete — drop cloud; leave IDLE until next [startNewSession]. */
    @Synchronized
    fun cancelSession() {
        accumulator.clear()
        recentExtents.clear()
        lastExtentSampleAtAccepted = -1
        lastReadyOutcome = null
        sessionValid = false
        sessionPhase = MeasurementSessionPhase.IDLE
        lastStatus = MeasurementStatus.SESSION_INVALID
    }

    @Synchronized
    fun completeSession() {
        sessionPhase = MeasurementSessionPhase.COMPLETED
        sessionValid = false
        accumulator.clear()
        recentExtents.clear()
        lastExtentSampleAtAccepted = -1
        // Keep lastReadyOutcome only if caller already captured it for save; clear to avoid reuse
        lastReadyOutcome = null
        lastStatus = MeasurementStatus.SESSION_INVALID
    }

    /**
     * Tracking lost/paused/stopped: invalidate session and drop cloud so prior points
     * cannot produce a new READY. Next good TRACKING frame auto-starts a new session.
     */
    @Synchronized
    fun onTrackingInvalid(trackingState: String) {
        if (sessionPhase == MeasurementSessionPhase.IDLE && !sessionValid) {
            lastStatus = MeasurementStatus.TRACKING_LOST
            return
        }
        accumulator.clear()
        recentExtents.clear()
        lastExtentSampleAtAccepted = -1
        lastReadyOutcome = null
        sessionValid = false
        sessionPhase = MeasurementSessionPhase.TRACKING_INVALID
        lastStatus = MeasurementStatus.TRACKING_LOST
    }

    fun acceptedFrames(): Int = accumulator.frameCount()

    fun pointCount(): Int = accumulator.mergedPoints().size

    /**
     * Test/harness path: inject world points without ARCore Frame.
     * Starts a session if idle/invalid. Does not bypass timestamp gates of [ingest].
     */
    fun ingestWorldForTest(
        worldPoints: List<Point3f>,
        validRatio: Float = 0.85f,
        depthWidth: Int = 160,
        depthHeight: Int = 120
    ) {
        if (!sessionValid || sessionPhase == MeasurementSessionPhase.IDLE ||
            sessionPhase == MeasurementSessionPhase.TRACKING_INVALID ||
            sessionPhase == MeasurementSessionPhase.COMPLETED
        ) {
            startNewSession()
        }
        lastDepthW = depthWidth
        lastDepthH = depthHeight
        lastDepthRatio = validRatio
        lastIntrinsics = lastIntrinsics ?: CameraIntrinsicsMm(
            500f, 500f, depthWidth / 2f, depthHeight / 2f,
            depthWidth, depthHeight, true
        )
        val id = ++frameSeq
        accumulator.addFrame(id, worldPoints, validRatio)
        sessionPhase = MeasurementSessionPhase.COLLECTING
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
            onTrackingInvalid(trackingState)
            return
        }
        if (!sessionValid || sessionPhase == MeasurementSessionPhase.IDLE ||
            sessionPhase == MeasurementSessionPhase.TRACKING_INVALID ||
            sessionPhase == MeasurementSessionPhase.COMPLETED
        ) {
            startNewSession()
        }
        val skew = TimestampGate.check(frameTimestampNs, depthTimestampNs)
        if (!skew.ok) {
            if (skew.status == MeasurementStatus.TIMESTAMP_UNVERIFIABLE) {
                timestampUnverifiableCount++
                lastStatus = MeasurementStatus.TIMESTAMP_UNVERIFIABLE
            } else {
                timestampMismatchCount++
                lastStatus = MeasurementStatus.DEPTH_TIMESTAMP_MISMATCH
            }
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
                lastExtentSampleAtAccepted = -1
            }
            sessionPhase = MeasurementSessionPhase.COLLECTING
            lastStatus = MeasurementStatus.ACCUMULATING
        } catch (_: Exception) {
            lastStatus = MeasurementStatus.INSUFFICIENT_DEPTH
        }
    }

    fun measure(): MeasurementOutcome {
        val t0 = System.nanoTime()
        val sid = sessionId
        val phase = sessionPhase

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
            coverageNote: String? = null,
            frames: Int = accumulator.frameCount(),
            mergedSize: Int = 0,
            depthRatio: Float = lastDepthRatio
        ): MeasurementOutcome {
            val ready = status == MeasurementStatus.MEASUREMENT_READY
            lastStatus = status
            when {
                ready -> sessionPhase = MeasurementSessionPhase.READY
                status == MeasurementStatus.TRACKING_LOST ||
                    status == MeasurementStatus.SESSION_INVALID -> { /* keep phase */ }
                status == MeasurementStatus.INSUFFICIENT_VIEW_COVERAGE ||
                    status == MeasurementStatus.ACCUMULATING ->
                    sessionPhase = MeasurementSessionPhase.COLLECTING
                sessionPhase == MeasurementSessionPhase.COLLECTING ||
                    sessionPhase == MeasurementSessionPhase.READY ->
                    sessionPhase = MeasurementSessionPhase.FAILED
            }
            val o = MeasurementOutcome(
                status = status,
                dimensions = if (ready) finalDims else null,
                candidateDimensions = if (ready) null else candidate,
                confidence = conf,
                frameCount = frames,
                validFrameCount = accumulator.acceptedFrames,
                pointCloudCount = mergedSize,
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
                timestampUnverifiableCount = timestampUnverifiableCount,
                surfaceCoverageNote = coverageNote,
                sessionId = sid,
                sessionPhase = sessionPhase
            )
            if (ready) lastReadyOutcome = o else if (!ready) {
                // Do not keep stale READY across failed measure of same session after invalidate
            }
            return o
        }

        if (!sessionValid || phase == MeasurementSessionPhase.TRACKING_INVALID ||
            phase == MeasurementSessionPhase.IDLE || phase == MeasurementSessionPhase.COMPLETED
        ) {
            return outcome(
                MeasurementStatus.SESSION_INVALID, "UNKNOWN",
                "Session invalid/idle — prior cloud cleared; start new session",
                frames = 0, mergedSize = 0
            )
        }

        val frames = accumulator.frameCount()
        val merged = accumulator.mergedPoints()
        val depthRatio = accumulator.averageValidRatio().takeIf { it > 0f } ?: lastDepthRatio

        if (frames < MeasurementConfig.minFramesForMeasurement) {
            return outcome(
                MeasurementStatus.INSUFFICIENT_VIEW_COVERAGE, "INSUFFICIENT_VIEW_COVERAGE",
                "Need ≥${MeasurementConfig.minFramesForMeasurement} accumulated frames",
                frames = frames, mergedSize = merged.size, depthRatio = depthRatio
            )
        }
        if (merged.size < MeasurementConfig.minPointsForSegmentation) {
            return outcome(
                MeasurementStatus.INSUFFICIENT_BOX_POINTS, "INSUFFICIENT_BOX_POINTS",
                "Merged cloud too small",
                frames = frames, mergedSize = merged.size, depthRatio = depthRatio
            )
        }

        val seg = BoxTargetSegmenter.segment(merged, lastDepthW, lastDepthH)
        if (seg.status == MeasurementStatus.TARGET_AMBIGUOUS) {
            return outcome(
                MeasurementStatus.TARGET_AMBIGUOUS, "UNKNOWN",
                "Multiple box-sized clusters", boxPts = 0, boxDetected = false,
                frames = frames, mergedSize = merged.size, depthRatio = depthRatio
            )
        }
        if (seg.boxPoints.isEmpty()) {
            return outcome(
                seg.status, seg.status.name, "Segmentation failed", boxPts = 0,
                frames = frames, mergedSize = merged.size, depthRatio = depthRatio
            )
        }

        val planesResult = PlaneDetector.detectPlanes(seg.boxPoints)
        val ortho = PlaneDetector.orthogonalityScore(planesResult.planes)
        val areaOk = planesResult.planes.size >= MeasurementConfig.minPlanesForReady &&
            planesResult.planes.take(MeasurementConfig.minPlanesForReady)
                .all { it.areaEstimateM2 >= MeasurementConfig.minPlaneAreaEstimateM2 }
        val planeOk = planesResult.planes.size >= MeasurementConfig.minPlanesForReady &&
            ortho >= MeasurementConfig.minOrthoScoreForReady &&
            areaOk

        val coverageScore = run {
            val n = planesResult.planes.size.coerceAtMost(3) / 3f
            val a = planesResult.planes.map {
                (it.areaEstimateM2 / 0.075f).coerceIn(0f, 1f)
            }.average().toFloat().takeIf { planesResult.planes.isNotEmpty() } ?: 0f
            (0.5f * n + 0.3f * ortho.coerceIn(0f, 1f) + 0.2f * a).coerceIn(0f, 1f)
        }

        if (!planeOk) {
            return outcome(
                MeasurementStatus.INSUFFICIENT_SURFACE_COVERAGE, "UNKNOWN",
                "Need ≥${MeasurementConfig.minPlanesForReady} planes, ortho≥${MeasurementConfig.minOrthoScoreForReady}, " +
                    "area≥${MeasurementConfig.minPlaneAreaEstimateM2} (got ${planesResult.planes.size}, ortho=$ortho, areaOk=$areaOk)",
                planesResult.planes,
                seg.boxPoints.size,
                boxDetected = true,
                coverageNote = "observed_planes=${planesResult.planes.size}; areaOk=$areaOk",
                frames = frames, mergedSize = merged.size, depthRatio = depthRatio
            )
        }

        // Plane+ortho+area is necessary but not full cuboid proof
        val shapeValidated = planeOk
        val obb = BoxGeometryEstimator.estimateObb(seg.boxPoints, shapeValidated = shapeValidated)
            ?: return outcome(
                MeasurementStatus.PLANE_DETECTION_FAILED, "PLANE_DETECTION_FAILED",
                "OBB failed", planesResult.planes, seg.boxPoints.size, boxDetected = true,
                frames = frames, mergedSize = merged.size, depthRatio = depthRatio
            )

        val dims = BoxDimensionCalculator.fromObb(obb)
        if (!dims.heightAxisResolved) {
            return outcome(
                MeasurementStatus.HEIGHT_AXIS_UNRESOLVED, "UNKNOWN",
                dims.orientationNote, planesResult.planes, seg.boxPoints.size,
                candidate = null, boxDetected = true, assumed = false,
                frames = frames, mergedSize = merged.size, depthRatio = depthRatio
            )
        }
        if (dims.widthMm <= 0f || dims.lengthMm <= 0f || dims.heightMm <= 0f || dims.cbm <= 0.0) {
            return outcome(
                MeasurementStatus.PLANE_DETECTION_FAILED, "UNKNOWN",
                "Non-positive dimension", planesResult.planes, seg.boxPoints.size,
                boxDetected = true, assumed = false,
                frames = frames, mergedSize = merged.size, depthRatio = depthRatio
            )
        }

        // Only sample extents when newly accepted frames arrived (Save must not inflate CV samples)
        val accepted = accumulator.acceptedFrames
        if (accepted != lastExtentSampleAtAccepted) {
            recentExtents.add(floatArrayOf(dims.widthMm, dims.lengthMm, dims.heightMm))
            while (recentExtents.size > 8) recentExtents.removeAt(0)
            lastExtentSampleAtAccepted = accepted
        }
        val variance = dimensionCoefficientOfVariation(recentExtents)
        if (variance != null && variance > MeasurementConfig.maxDimensionCv && recentExtents.size >= 3) {
            val confU = MeasurementConfidenceEvaluator.evaluate(
                depthRatio, merged.size, seg.quality, planesResult.planes.size, ortho,
                frames, variance, true, coverageScore
            )
            return outcome(
                MeasurementStatus.UNSTABLE_DIMENSIONS, "UNKNOWN",
                "Dimension CV=$variance", planesResult.planes, seg.boxPoints.size,
                confU, candidate = dims, variance = variance, boxDetected = true,
                assumed = false,
                frames = frames, mergedSize = merged.size, depthRatio = depthRatio
            )
        }

        val conf = MeasurementConfidenceEvaluator.evaluate(
            depthRatio, merged.size, seg.quality, planesResult.planes.size, ortho,
            frames, variance ?: 0f, true, coverageScore
        )
        if (conf.score < MeasurementConfig.minConfidenceForReady) {
            return outcome(
                MeasurementStatus.LOW_CONFIDENCE, "UNKNOWN",
                "confidence ${conf.score} < ${MeasurementConfig.minConfidenceForReady}",
                planesResult.planes, seg.boxPoints.size, conf, candidate = dims,
                variance = variance, boxDetected = true, assumed = false,
                frames = frames, mergedSize = merged.size, depthRatio = depthRatio
            )
        }

        return outcome(
            MeasurementStatus.MEASUREMENT_READY, "NONE", null,
            planesResult.planes, seg.boxPoints.size, conf,
            finalDims = dims, candidate = dims, variance = variance,
            boxDetected = true, assumed = shapeValidated,
            coverageNote = "planes=${planesResult.planes.size}, ortho=$ortho, coverage=$coverageScore",
            frames = frames, mergedSize = merged.size, depthRatio = depthRatio
        )
    }

    /**
     * Save gate: only persist final dims when outcome is READY for the **current** valid session.
     */
    fun canPersistFinalDimensions(outcome: MeasurementOutcome): Boolean {
        return outcome.status == MeasurementStatus.MEASUREMENT_READY &&
            outcome.dimensions != null &&
            sessionValid &&
            outcome.sessionId == sessionId &&
            sessionPhase != MeasurementSessionPhase.TRACKING_INVALID &&
            sessionPhase != MeasurementSessionPhase.IDLE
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
