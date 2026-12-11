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
    /** Guards session + accumulator snapshot/publish against GL ingest vs worker measure. */
    private val lock = Any()
    private val accumulator = MultiFrameAccumulator()
    private val recentExtents = CopyOnWriteArrayList<FloatArray>()
    private var frameSeq = 0L
    private var lastIntrinsics: CameraIntrinsicsMm? = null
    private var lastDepthRatio = 0f
    private var lastDepthW = 0
    private var lastDepthH = 0
    private var lastExtentSampleAtAccepted: Int = -1
    private val sessionSeq = AtomicLong(1L)

    private data class MeasureSnapshot(
        val sessionId: Long,
        val phase: MeasurementSessionPhase,
        val sessionValid: Boolean,
        val frames: Int,
        val acceptedFrames: Int,
        val merged: List<Point3f>,
        val depthRatio: Float,
        val depthW: Int,
        val depthH: Int,
        val intrinsics: CameraIntrinsicsMm?,
        val extentSampleAtAccepted: Int,
        val extentSamples: List<FloatArray>
    )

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
    var lastTimestampDecision: String = "NONE"
        private set
    @Volatile
    var lastTimestampReason: String? = null
        private set
    @Volatile
    var lastTimestampSkewNs: Long = 0L
        private set
    @Volatile
    var lastIngestPointCount: Int = 0
        private set

    @Volatile
    var lastStatus: MeasurementStatus = MeasurementStatus.ACCUMULATING
        private set

    @Volatile
    var lastLiveOutcome: MeasurementOutcome? = null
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
    fun startNewSession(): Long = synchronized(lock) {
        accumulator.clear()
        recentExtents.clear()
        frameSeq = 0L
        lastIntrinsics = null
        lastDepthRatio = 0f
        lastDepthW = 0
        lastDepthH = 0
        lastExtentSampleAtAccepted = -1
        lastReadyOutcome = null
        lastLiveOutcome = null
        lastTimestampDecision = "NONE"
        lastTimestampReason = null
        lastTimestampSkewNs = 0L
        lastIngestPointCount = 0
        sessionId = sessionSeq.getAndIncrement()
        sessionValid = true
        sessionPhase = MeasurementSessionPhase.COLLECTING
        lastStatus = MeasurementStatus.ACCUMULATING
        sessionId
    }

    /** Cancel / complete — drop cloud; leave IDLE until next [startNewSession]. */
    fun cancelSession() = synchronized(lock) {
        accumulator.clear()
        recentExtents.clear()
        lastExtentSampleAtAccepted = -1
        lastReadyOutcome = null
        lastLiveOutcome = null
        sessionValid = false
        sessionPhase = MeasurementSessionPhase.IDLE
        lastStatus = MeasurementStatus.SESSION_INVALID
    }

    fun completeSession() = synchronized(lock) {
        sessionPhase = MeasurementSessionPhase.COMPLETED
        sessionValid = false
        accumulator.clear()
        recentExtents.clear()
        lastExtentSampleAtAccepted = -1
        lastReadyOutcome = null
        lastLiveOutcome = null
        lastStatus = MeasurementStatus.SESSION_INVALID
    }

    /**
     * Tracking lost/paused/stopped: invalidate session and drop cloud so prior points
     * cannot produce a new READY. Next good TRACKING frame auto-starts a new session.
     */
    fun onTrackingInvalid(trackingState: String) = synchronized(lock) {
        if (sessionPhase == MeasurementSessionPhase.IDLE && !sessionValid) {
            lastStatus = MeasurementStatus.TRACKING_LOST
            return
        }
        accumulator.clear()
        recentExtents.clear()
        lastExtentSampleAtAccepted = -1
        lastReadyOutcome = null
        lastLiveOutcome = null
        sessionValid = false
        sessionPhase = MeasurementSessionPhase.TRACKING_INVALID
        lastStatus = MeasurementStatus.TRACKING_LOST
    }

    fun acceptedFrames(): Int = synchronized(lock) { accumulator.frameCount() }

    fun pointCount(): Int = synchronized(lock) { accumulator.mergedPoints().size }

    /** Current session id (for UI stale-result filtering). */
    fun currentSessionId(): Long = sessionId

    /**
     * Test/harness path: inject world points without ARCore Frame.
     * Starts a session if idle/invalid. Does not bypass timestamp gates of [ingest].
     */
    fun ingestWorldForTest(
        worldPoints: List<Point3f>,
        validRatio: Float = 0.85f,
        depthWidth: Int = 160,
        depthHeight: Int = 120
    ) = synchronized(lock) {
        if (!sessionValid || sessionPhase == MeasurementSessionPhase.IDLE ||
            sessionPhase == MeasurementSessionPhase.TRACKING_INVALID ||
            sessionPhase == MeasurementSessionPhase.COMPLETED
        ) {
            // inline start to avoid nested lock (same monitor reentrant OK on synchronized(lock))
            accumulator.clear()
            recentExtents.clear()
            frameSeq = 0L
            lastIntrinsics = null
            lastExtentSampleAtAccepted = -1
            lastReadyOutcome = null
            lastLiveOutcome = null
            sessionId = sessionSeq.getAndIncrement()
            sessionValid = true
            sessionPhase = MeasurementSessionPhase.COLLECTING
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
        // Heavy filter/unproject outside lock; only session mutations under lock.
        // Provenance contract (PHASE 7-A.2): [frame] MUST be the same Session.update() Frame
        // whose acquireDepthImage16Bits() produced [depthMmRowMajor]. Production path
        // (ArCoreSessionManager → DepthAcquisition.acquire(frame) → handleFrame → ingest)
        // structurally satisfies this; TimestampGate cannot verify Frame identity itself.
        val skew = TimestampGate.check(
            frameTimestampNs = frameTimestampNs,
            depthTimestampNs = depthTimestampNs,
            acquiredFromSameFrame = true
        )
        if (depthWidth <= 0 || depthHeight <= 0 || depthMmRowMajor.isEmpty()) {
            synchronized(lock) {
                lastTimestampDecision = skew.decision.name
                lastTimestampReason = skew.reason
                lastTimestampSkewNs = skew.skewNs
                lastStatus = MeasurementStatus.INSUFFICIENT_DEPTH
            }
            return
        }
        if (!skew.ok) {
            synchronized(lock) {
                lastTimestampDecision = skew.decision.name
                lastTimestampReason = skew.reason
                lastTimestampSkewNs = skew.skewNs
                if (skew.status == MeasurementStatus.TIMESTAMP_UNVERIFIABLE) {
                    timestampUnverifiableCount++
                    lastStatus = MeasurementStatus.TIMESTAMP_UNVERIFIABLE
                } else {
                    timestampMismatchCount++
                    lastStatus = MeasurementStatus.DEPTH_TIMESTAMP_MISMATCH
                }
            }
            return
        }
        val filtered: DepthGrid
        val generated: Triple<List<Point3f>, CameraIntrinsicsMm, MeasurementStatus?>?
        try {
            filtered = DepthFilter.filterGrid(depthWidth, depthHeight, depthMmRowMajor)
            if (filtered.validCount < 30) {
                synchronized(lock) {
                    lastTimestampDecision = skew.decision.name
                    lastTimestampReason = skew.reason
                    lastTimestampSkewNs = skew.skewNs
                    lastDepthRatio = filtered.validRatio
                    lastStatus = MeasurementStatus.INSUFFICIENT_DEPTH
                }
                return
            }
            // Pose/intrinsics from the same Frame that produced depthMmRowMajor (caller contract).
            generated = DepthPointCloudGenerator.generateWorldFromFrame(frame, filtered, 0L)
        } catch (_: Exception) {
            synchronized(lock) { lastStatus = MeasurementStatus.INSUFFICIENT_DEPTH }
            return
        }
        synchronized(lock) {
            lastTimestampDecision = skew.decision.name
            lastTimestampReason = skew.reason
            lastTimestampSkewNs = skew.skewNs
            if (!sessionValid || sessionPhase == MeasurementSessionPhase.IDLE ||
                sessionPhase == MeasurementSessionPhase.TRACKING_INVALID ||
                sessionPhase == MeasurementSessionPhase.COMPLETED
            ) {
                accumulator.clear()
                recentExtents.clear()
                frameSeq = 0L
                lastExtentSampleAtAccepted = -1
                lastReadyOutcome = null
                lastLiveOutcome = null
                sessionId = sessionSeq.getAndIncrement()
                sessionValid = true
                sessionPhase = MeasurementSessionPhase.COLLECTING
            }
            lastDepthRatio = filtered.validRatio
            lastDepthW = depthWidth
            lastDepthH = depthHeight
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
            val id = ++frameSeq
            val tagged = world.map { it.copy(frameId = id) }
            val beforeResets = accumulator.contaminationResets
            accumulator.addFrame(id, tagged, filtered.validRatio)
            lastIngestPointCount = tagged.size
            if (accumulator.contaminationResets > beforeResets) {
                lastStatus = MeasurementStatus.SESSION_CONTAMINATED
                recentExtents.clear()
                lastExtentSampleAtAccepted = -1
            }
            sessionPhase = MeasurementSessionPhase.COLLECTING
            lastStatus = MeasurementStatus.ACCUMULATING
        }
    }

    fun measure(): MeasurementOutcome {
        val t0 = System.nanoTime()
        val snap = synchronized(lock) {
            if (!sessionValid || sessionPhase == MeasurementSessionPhase.TRACKING_INVALID ||
                sessionPhase == MeasurementSessionPhase.IDLE ||
                sessionPhase == MeasurementSessionPhase.COMPLETED
            ) {
                null
            } else {
                MeasureSnapshot(
                    sessionId = sessionId,
                    phase = sessionPhase,
                    sessionValid = sessionValid,
                    frames = accumulator.frameCount(),
                    acceptedFrames = accumulator.acceptedFrames,
                    merged = accumulator.mergedPoints(),
                    depthRatio = accumulator.averageValidRatio().takeIf { it > 0f } ?: lastDepthRatio,
                    depthW = lastDepthW,
                    depthH = lastDepthH,
                    intrinsics = lastIntrinsics,
                    extentSampleAtAccepted = lastExtentSampleAtAccepted,
                    extentSamples = recentExtents.map { it.copyOf() }
                )
            }
        }

        fun publish(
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
            frames: Int,
            mergedSize: Int,
            depthRatio: Float,
            sid: Long,
            updateExtents: Boolean = false,
            extentSample: FloatArray? = null,
            extentAtAccepted: Int = -1
        ): MeasurementOutcome {
            synchronized(lock) {
                val sessionChanged = sid != sessionId
                val readyRequested = status == MeasurementStatus.MEASUREMENT_READY
                // Stale worker: session replaced, or READY after invalidate — never keep dims
                if (sessionChanged || (readyRequested && !sessionValid)) {
                    val stale = MeasurementOutcome(
                        status = MeasurementStatus.SESSION_INVALID,
                        dimensions = null,
                        candidateDimensions = null,
                        confidence = null,
                        frameCount = frames,
                        validFrameCount = 0,
                        pointCloudCount = mergedSize,
                        boxPointCount = boxPts,
                        planeCount = planes.size,
                        boxDetected = false,
                        intrinsics = lastIntrinsics,
                        depthValidRatio = depthRatio,
                        dimensionVariance = null,
                        planeSummaries = emptyList(),
                        alignmentStatus = "STALE_SESSION",
                        processingTimeMs = (System.nanoTime() - t0) / 1e6,
                        errorCode = "UNKNOWN",
                        failureReason = if (sessionChanged) {
                            "Stale measure discarded (session changed during compute)"
                        } else {
                            "READY discarded (session invalidated during compute)"
                        },
                        assumedCuboid = false,
                        timestampMismatchCount = timestampMismatchCount,
                        timestampUnverifiableCount = timestampUnverifiableCount,
                        surfaceCoverageNote = coverageNote,
                        sessionId = sid,
                        sessionPhase = sessionPhase
                    )
                    // Do not overwrite live/ready for a different current session
                    return stale
                }
                lastStatus = status
                when {
                    readyRequested -> sessionPhase = MeasurementSessionPhase.READY
                    status == MeasurementStatus.TRACKING_LOST ||
                        status == MeasurementStatus.SESSION_INVALID -> { }
                    status == MeasurementStatus.INSUFFICIENT_VIEW_COVERAGE ||
                        status == MeasurementStatus.ACCUMULATING ->
                        sessionPhase = MeasurementSessionPhase.COLLECTING
                    sessionPhase == MeasurementSessionPhase.COLLECTING ||
                        sessionPhase == MeasurementSessionPhase.READY ->
                        sessionPhase = MeasurementSessionPhase.FAILED
                }
                if (updateExtents && extentSample != null && extentAtAccepted != lastExtentSampleAtAccepted) {
                    recentExtents.add(extentSample)
                    while (recentExtents.size > 8) recentExtents.removeAt(0)
                    lastExtentSampleAtAccepted = extentAtAccepted
                }
                val o = MeasurementOutcome(
                    status = status,
                    dimensions = if (readyRequested) finalDims else null,
                    candidateDimensions = if (readyRequested) null else candidate,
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
                if (readyRequested) lastReadyOutcome = o
                lastLiveOutcome = o
                return o
            }
        }

        if (snap == null) {
            val invalidSid = synchronized(lock) { sessionId }
            return publish(
                MeasurementStatus.SESSION_INVALID, "UNKNOWN",
                "Session invalid/idle — prior cloud cleared; start new session",
                frames = 0, mergedSize = 0, depthRatio = 0f, sid = invalidSid
            )
        }

        val frames = snap.frames
        val merged = snap.merged
        val depthRatio = snap.depthRatio
        val sid = snap.sessionId

        if (frames < MeasurementConfig.minFramesForMeasurement) {
            return publish(
                MeasurementStatus.INSUFFICIENT_VIEW_COVERAGE, "INSUFFICIENT_VIEW_COVERAGE",
                "Need ≥${MeasurementConfig.minFramesForMeasurement} accumulated frames",
                frames = frames, mergedSize = merged.size, depthRatio = depthRatio, sid = sid
            )
        }
        if (merged.size < MeasurementConfig.minPointsForSegmentation) {
            return publish(
                MeasurementStatus.INSUFFICIENT_BOX_POINTS, "INSUFFICIENT_BOX_POINTS",
                "Merged cloud too small",
                frames = frames, mergedSize = merged.size, depthRatio = depthRatio, sid = sid
            )
        }

        val seg = BoxTargetSegmenter.segment(merged, snap.depthW, snap.depthH)
        if (seg.status == MeasurementStatus.TARGET_AMBIGUOUS) {
            return publish(
                MeasurementStatus.TARGET_AMBIGUOUS, "UNKNOWN",
                "Multiple box-sized clusters", boxPts = 0, boxDetected = false,
                frames = frames, mergedSize = merged.size, depthRatio = depthRatio, sid = sid
            )
        }
        if (seg.boxPoints.isEmpty()) {
            return publish(
                seg.status, seg.status.name, "Segmentation failed", boxPts = 0,
                frames = frames, mergedSize = merged.size, depthRatio = depthRatio, sid = sid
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
            return publish(
                MeasurementStatus.INSUFFICIENT_SURFACE_COVERAGE, "UNKNOWN",
                "Need ≥${MeasurementConfig.minPlanesForReady} planes, ortho≥${MeasurementConfig.minOrthoScoreForReady}, " +
                    "area≥${MeasurementConfig.minPlaneAreaEstimateM2} (got ${planesResult.planes.size}, ortho=$ortho, areaOk=$areaOk)",
                planesResult.planes,
                seg.boxPoints.size,
                boxDetected = true,
                coverageNote = "observed_planes=${planesResult.planes.size}; areaOk=$areaOk",
                frames = frames, mergedSize = merged.size, depthRatio = depthRatio, sid = sid
            )
        }

        // Plane+ortho+area is necessary but not full cuboid proof
        val shapeValidated = planeOk
        val obb = BoxGeometryEstimator.estimateObb(seg.boxPoints, shapeValidated = shapeValidated)
            ?: return publish(
                MeasurementStatus.PLANE_DETECTION_FAILED, "PLANE_DETECTION_FAILED",
                "OBB failed", planesResult.planes, seg.boxPoints.size, boxDetected = true,
                frames = frames, mergedSize = merged.size, depthRatio = depthRatio, sid = sid
            )

        val dims = BoxDimensionCalculator.fromObb(obb)
        if (!dims.heightAxisResolved) {
            return publish(
                MeasurementStatus.HEIGHT_AXIS_UNRESOLVED, "UNKNOWN",
                dims.orientationNote, planesResult.planes, seg.boxPoints.size,
                candidate = null, boxDetected = true, assumed = false,
                frames = frames, mergedSize = merged.size, depthRatio = depthRatio, sid = sid
            )
        }
        if (dims.widthMm <= 0f || dims.lengthMm <= 0f || dims.heightMm <= 0f || dims.cbm <= 0.0) {
            return publish(
                MeasurementStatus.PLANE_DETECTION_FAILED, "UNKNOWN",
                "Non-positive dimension", planesResult.planes, seg.boxPoints.size,
                boxDetected = true, assumed = false,
                frames = frames, mergedSize = merged.size, depthRatio = depthRatio, sid = sid
            )
        }

        // Sample extents only when newly accepted frames arrived (via publish under lock).
        val accepted = snap.acceptedFrames
        val extentSample = floatArrayOf(dims.widthMm, dims.lengthMm, dims.heightMm)
        val shouldUpdateExtents = accepted != snap.extentSampleAtAccepted
        val extentsForCv = if (shouldUpdateExtents) {
            snap.extentSamples + listOf(extentSample)
        } else {
            snap.extentSamples
        }
        val variance = dimensionCoefficientOfVariation(extentsForCv)
        if (variance != null && variance > MeasurementConfig.maxDimensionCv && extentsForCv.size >= 3) {
            val confU = MeasurementConfidenceEvaluator.evaluate(
                depthRatio, merged.size, seg.quality, planesResult.planes.size, ortho,
                frames, variance, true, coverageScore
            )
            return publish(
                MeasurementStatus.UNSTABLE_DIMENSIONS, "UNKNOWN",
                "Dimension CV=$variance", planesResult.planes, seg.boxPoints.size,
                confU, candidate = dims, variance = variance, boxDetected = true,
                assumed = false,
                frames = frames, mergedSize = merged.size, depthRatio = depthRatio, sid = sid,
                updateExtents = shouldUpdateExtents, extentSample = extentSample,
                extentAtAccepted = accepted
            )
        }

        val conf = MeasurementConfidenceEvaluator.evaluate(
            depthRatio, merged.size, seg.quality, planesResult.planes.size, ortho,
            frames, variance ?: 0f, true, coverageScore
        )
        if (conf.score < MeasurementConfig.minConfidenceForReady) {
            return publish(
                MeasurementStatus.LOW_CONFIDENCE, "UNKNOWN",
                "confidence ${conf.score} < ${MeasurementConfig.minConfidenceForReady}",
                planesResult.planes, seg.boxPoints.size, conf, candidate = dims,
                variance = variance, boxDetected = true, assumed = false,
                frames = frames, mergedSize = merged.size, depthRatio = depthRatio, sid = sid,
                updateExtents = shouldUpdateExtents, extentSample = extentSample,
                extentAtAccepted = accepted
            )
        }

        return publish(
            MeasurementStatus.MEASUREMENT_READY, "NONE", null,
            planesResult.planes, seg.boxPoints.size, conf,
            finalDims = dims, candidate = dims, variance = variance,
            boxDetected = true, assumed = shapeValidated,
            coverageNote = "planes=${planesResult.planes.size}, ortho=$ortho, coverage=$coverageScore",
            frames = frames, mergedSize = merged.size, depthRatio = depthRatio, sid = sid,
            updateExtents = shouldUpdateExtents, extentSample = extentSample,
            extentAtAccepted = accepted
        )
    }

    /**
     * Save gate: only persist final dims when outcome is READY for the **current** valid session.
     */
    fun canPersistFinalDimensions(outcome: MeasurementOutcome): Boolean = synchronized(lock) {
        outcome.status == MeasurementStatus.MEASUREMENT_READY &&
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
