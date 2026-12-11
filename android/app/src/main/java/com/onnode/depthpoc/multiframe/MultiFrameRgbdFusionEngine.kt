package com.onnode.depthpoc.multiframe

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * PHASE 8-C — Independent Multi-Frame RGB-D Fusion Engine.
 *
 * Pipeline:
 *   PerFrameRgbdPacket
 *     -> MultiFrameInputValidator (rejects DEVICE_UNVERIFIED / bad session / stale / bad pose)
 *     -> WorldPointCloudAccumulator (camera-local -> world)
 *     -> BoxInstanceTracker (5-gate same-object identity check; rejects different boxes)
 *     -> VoxelDeduplicator (surface-aware voxel grid + TTL + maxVoxels cap)
 *     -> MultiFrameOutlierFilter (SOR + plane residual + single-frame edge preservation)
 *     -> MultiViewPlaneFusion (world-frame plane merging & TOP/FRONT/SIDE classification)
 *     -> MultiFrameBoxGeometryEstimator (3-axis boundary coverage + CV/delta stability)
 *     -> MultiFrameMeasurementCandidate (independent candidate; NOT final READY)
 */
class MultiFrameRgbdFusionEngine(
    val config: MultiFrameConfig = MultiFrameConfig()
) {
    private val tracker = BoxInstanceTracker(config)
    private val accumulator = WorldPointCloudAccumulator(config)
    private val deduplicator = VoxelDeduplicator(config)
    private val planeFusion = MultiViewPlaneFusion(config)
    private val geometryEstimator = MultiFrameBoxGeometryEstimator(config)

    private var activeSessionId: Long = 0L
    private var trackingHealthy: Boolean = false
    private var lastAcceptedFrameSequence: Long = 0L
    private var latestObservedTimestampNs: Long = 0L
    private var totalSubmittedFrames: Int = 0
    private var acceptedFrameCount: Int = 0
    private var rejectedFrameCount: Int = 0
    private var staleFrameCount: Long = 0L
    private var droppedFrameCount: Long = 0L
    private var lastCandidate: MultiFrameMeasurementCandidate? = null

    @Synchronized
    fun startNewSession(sessionId: Long) {
        resetInternal(sessionId)
        trackingHealthy = true
    }

    @Synchronized
    fun reset(newSessionId: Long = activeSessionId + 1L) {
        resetInternal(newSessionId)
        trackingHealthy = true
    }

    /**
     * Immediately halts accumulation and discards existing world cloud on Tracking LOST
     * because world coordinate continuity after relocalization is not guaranteed.
     */
    @Synchronized
    fun onTrackingLost(): MultiFrameMeasurementCandidate {
        val sid = activeSessionId
        resetInternal(sid)
        trackingHealthy = false
        val emptyStability = DimensionStabilityReport(
            0, 0, 0, 0, 0, 0, emptyList(), emptyList(), emptyList(), 1f, 0f, false
        )
        val cand = MultiFrameMeasurementCandidate(
            status = CandidateStatus.TRACKING_LOST,
            verificationState = InputVerificationState.DEVICE_UNVERIFIED,
            sessionId = sid,
            frameCount = 0,
            acceptedFrameCount = 0,
            rejectedFrameCount = 0,
            accumulatedPointCount = 0,
            planeCount = 0,
            surfaceCoverage = emptySet(),
            estimatedDimensions = null,
            estimatedCbm = null,
            dimensionStability = emptyStability,
            confidence = 0f,
            failureReason = "tracking lost — accumulated world cloud invalidated",
            lastValidationFailure = MultiFrameValidationFailure.TRACKING_NOT_READY,
            performanceMetrics = buildMetrics(0.0, 0.0, 0.0, 0.0)
        )
        lastCandidate = cand
        return cand
    }

    @Synchronized
    fun currentSessionId(): Long = activeSessionId

    @Synchronized
    fun currentVoxelCount(): Int = deduplicator.size()

    @Synchronized
    fun latestCandidate(): MultiFrameMeasurementCandidate? = lastCandidate

    @Synchronized
    fun recordDroppedFrame() {
        droppedFrameCount++
    }

    @Synchronized
    fun processFrame(packet: PerFrameRgbdPacket): MultiFrameMeasurementCandidate {
        val tTotal0 = System.nanoTime()
        totalSubmittedFrames++

        // 0. If tracking was lost earlier, require an explicit new session or reset before resuming
        if (!trackingHealthy || activeSessionId <= 0L) {
            rejectedFrameCount++
            return buildFailureCandidate(
                status = if (!trackingHealthy && activeSessionId > 0L) CandidateStatus.TRACKING_LOST else CandidateStatus.SESSION_INVALID,
                packet = packet,
                failure = if (!trackingHealthy && activeSessionId > 0L) {
                    MultiFrameValidationFailure.TRACKING_NOT_READY
                } else {
                    MultiFrameValidationFailure.SESSION_MISMATCH
                },
                reason = "engine session inactive or invalidated by tracking loss",
                elapsedTotalMs = (System.nanoTime() - tTotal0) / 1e6
            )
        }

        // 1. Validate frame inputs (blocks DEVICE_UNVERIFIED, bad session, stale, invalid pose, etc.)
        val valRes = MultiFrameInputValidator.validate(
            packet = packet,
            activeSessionId = activeSessionId,
            lastAcceptedFrameSequence = lastAcceptedFrameSequence,
            latestObservedTimestampNs = latestObservedTimestampNs,
            config = config
        )
        if (!valRes.valid) {
            rejectedFrameCount++
            if (valRes.failure == MultiFrameValidationFailure.STALE_FRAME) staleFrameCount++
            val status = when (valRes.failure) {
                MultiFrameValidationFailure.SESSION_MISMATCH -> CandidateStatus.SESSION_INVALID
                MultiFrameValidationFailure.TRACKING_NOT_READY -> {
                    // Tracking lost on incoming packet immediately invalidates prior world cloud
                    resetInternal(activeSessionId)
                    trackingHealthy = false
                    CandidateStatus.TRACKING_LOST
                }
                else -> lastCandidate?.status ?: CandidateStatus.INSUFFICIENT_DATA
            }
            return buildFailureCandidate(
                status = status,
                packet = packet,
                failure = valRes.failure,
                reason = valRes.reason ?: valRes.failure.name,
                elapsedTotalMs = (System.nanoTime() - tTotal0) / 1e6
            )
        }

        // 2. Transform camera-local points to World Coordinate Frame (without mutating accumulator yet)
        val tAcc0 = System.nanoTime()
        val worldPoints = accumulator.transformFrameToWorld(packet)
        if (worldPoints.isEmpty()) {
            rejectedFrameCount++
            return buildFailureCandidate(
                status = CandidateStatus.INSUFFICIENT_DATA,
                packet = packet,
                failure = MultiFrameValidationFailure.INVALID_POINT_CLOUD,
                reason = "world transform yielded 0 points",
                elapsedTotalMs = (System.nanoTime() - tTotal0) / 1e6
            )
        }

        // 3. Same-object association check (refuses to merge different boxes; preserves existing cloud on fail)
        val assoc = tracker.associateAndUpdate(packet, worldPoints)
        if (!assoc.associated) {
            rejectedFrameCount++
            return buildFailureCandidate(
                status = CandidateStatus.ASSOCIATION_FAILED,
                packet = packet,
                failure = MultiFrameValidationFailure.NONE,
                reason = "box association rejected: ${assoc.reason}",
                elapsedTotalMs = (System.nanoTime() - tTotal0) / 1e6
            )
        }

        // 4. Fuse frame planes in World coordinates & tag dominant surface label
        val tPlane0 = System.nanoTime()
        val detConf = packet.rgbDetection?.selectedRectangle?.confidence ?: 0.7f
        val (_, frameSurfaceLabel) = planeFusion.fuseFramePlanes(worldPoints, detConf)
        val planeFrameMs = (System.nanoTime() - tPlane0) / 1e6

        // 5. Commit frame to WorldPointCloudAccumulator & VoxelDeduplicator
        val committedPoints = accumulator.appendFrame(packet, worldPoints, frameSurfaceLabel, detConf)
        deduplicator.insert(committedPoints, packet.frameTimestampNs)
        lastAcceptedFrameSequence = packet.frameSequence
        if (packet.frameTimestampNs > latestObservedTimestampNs) {
            latestObservedTimestampNs = packet.frameTimestampNs
        }
        acceptedFrameCount++
        val accMs = (System.nanoTime() - tAcc0) / 1e6 - planeFrameMs

        // 6. Outlier filtering (preserves valid single-frame box edges)
        val tGeom0 = System.nanoTime()
        val cells = deduplicator.snapshotCells()
        val filterRes = MultiFrameOutlierFilter.filter(cells, planeFusion.currentPlanes(), config)

        // Refine fused planes against deduplicated filtered cloud
        val tPlaneRef0 = System.nanoTime()
        val fusedPlanes = planeFusion.refineFromAccumulatedCloud(filterRes.keptPoints)
        val planeFusionMs = planeFrameMs + (System.nanoTime() - tPlaneRef0) / 1e6

        // 7. Multi-Frame Geometry Estimation + Dimension Stability
        val geomRes = geometryEstimator.estimate(
            filteredWorldPoints = filterRes.keptPoints,
            fusedPlanes = fusedPlanes,
            totalFrameCount = totalSubmittedFrames,
            acceptedFrameCount = acceptedFrameCount,
            rejectedFrameCount = rejectedFrameCount,
            rawAccumulatedPointCount = accumulator.totalRawPointCount(),
            voxelCount = deduplicator.size()
        )
        val geomMs = (System.nanoTime() - tGeom0) / 1e6
        val totalMs = (System.nanoTime() - tTotal0) / 1e6

        val status = if (assoc.initialized && geomRes.status == CandidateStatus.COLLECTING) {
            CandidateStatus.TRACKING_OBJECT
        } else {
            geomRes.status
        }

        val cand = MultiFrameMeasurementCandidate(
            status = status,
            verificationState = packet.inputVerificationState,
            sessionId = activeSessionId,
            frameCount = totalSubmittedFrames,
            acceptedFrameCount = acceptedFrameCount,
            rejectedFrameCount = rejectedFrameCount,
            accumulatedPointCount = filterRes.keptPoints.size,
            planeCount = geomRes.planeCount,
            surfaceCoverage = planeFusion.observedSurfaceLabels(),
            estimatedDimensions = geomRes.dimensions,
            estimatedCbm = geomRes.dimensions?.cbm,
            dimensionStability = geomRes.stabilityReport,
            confidence = geomRes.confidence,
            failureReason = geomRes.failureReason,
            lastValidationFailure = MultiFrameValidationFailure.NONE,
            outlierReport = filterRes.report,
            performanceMetrics = buildMetrics(accMs.coerceAtLeast(0.0), planeFusionMs, geomMs, totalMs)
        )
        lastCandidate = cand
        return cand
    }

    private fun buildFailureCandidate(
        status: CandidateStatus,
        packet: PerFrameRgbdPacket,
        failure: MultiFrameValidationFailure,
        reason: String,
        elapsedTotalMs: Double
    ): MultiFrameMeasurementCandidate {
        val prev = lastCandidate
        val stability = prev?.dimensionStability?.copy(
            frameCount = totalSubmittedFrames,
            acceptedFrameCount = acceptedFrameCount,
            rejectedFrameCount = rejectedFrameCount,
            voxelCount = deduplicator.size()
        ) ?: DimensionStabilityReport(
            totalSubmittedFrames, acceptedFrameCount, rejectedFrameCount,
            accumulator.totalRawPointCount(), deduplicator.size(), planeFusion.currentPlanes().size,
            emptyList(), emptyList(), emptyList(), 1f, 0f, false
        )
        return MultiFrameMeasurementCandidate(
            status = status,
            verificationState = packet.inputVerificationState,
            sessionId = activeSessionId,
            frameCount = totalSubmittedFrames,
            acceptedFrameCount = acceptedFrameCount,
            rejectedFrameCount = rejectedFrameCount,
            accumulatedPointCount = deduplicator.size(),
            planeCount = planeFusion.currentPlanes().size,
            surfaceCoverage = planeFusion.observedSurfaceLabels(),
            estimatedDimensions = if (status == CandidateStatus.TRACKING_LOST || status == CandidateStatus.SESSION_INVALID) {
                null
            } else {
                prev?.estimatedDimensions
            },
            estimatedCbm = if (status == CandidateStatus.TRACKING_LOST || status == CandidateStatus.SESSION_INVALID) {
                null
            } else {
                prev?.estimatedCbm
            },
            dimensionStability = stability,
            confidence = if (status == CandidateStatus.TRACKING_LOST || status == CandidateStatus.SESSION_INVALID) {
                0f
            } else {
                prev?.confidence ?: 0f
            },
            failureReason = reason,
            lastValidationFailure = failure,
            outlierReport = prev?.outlierReport,
            performanceMetrics = buildMetrics(0.0, 0.0, 0.0, elapsedTotalMs)
        )
    }

    private fun buildMetrics(
        accMs: Double,
        planeMs: Double,
        geomMs: Double,
        totalMs: Double
    ): MultiFramePerformanceMetrics {
        val rawMem = accumulator.totalRawPointCount().toLong() * 64L
        val voxelMem = deduplicator.estimatedMemoryUsageBytes()
        return MultiFramePerformanceMetrics(
            accumulationProcessingTimeMs = accMs,
            planeFusionProcessingTimeMs = planeMs,
            geometryEstimationTimeMs = geomMs,
            totalProcessingTimeMs = totalMs,
            currentVoxelCount = deduplicator.size(),
            droppedFrameCount = droppedFrameCount,
            rejectedFrameCount = rejectedFrameCount.toLong(),
            staleFrameCount = staleFrameCount,
            estimatedMemoryUsageBytes = rawMem + voxelMem
        )
    }

    private fun resetInternal(newSessionId: Long) {
        activeSessionId = newSessionId
        tracker.reset(newSessionId)
        accumulator.reset(newSessionId)
        deduplicator.reset()
        planeFusion.reset()
        geometryEstimator.reset()
        lastAcceptedFrameSequence = 0L
        latestObservedTimestampNs = 0L
        totalSubmittedFrames = 0
        acceptedFrameCount = 0
        rejectedFrameCount = 0
        staleFrameCount = 0L
        lastCandidate = null
    }
}

/**
 * Non-blocking bounded-queue worker for [MultiFrameRgbdFusionEngine].
 *
 * Guarantees:
 * - Bounded queue size ([MultiFrameConfig.maxWorkerQueueSize]) — drops excess frames immediately
 *   rather than stalling camera capture.
 * - Single active drain loop — no overlapping concurrent engine invocations.
 * - Generation + sessionId guard — discards stale in-flight results after Reset / Session change / Tracking LOST.
 */
class MultiFrameWorker(
    private val engine: MultiFrameRgbdFusionEngine,
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "MultiFrameRgbdWorker").apply { isDaemon = true }
    }
) {
    private data class QueuedTask(
        val packet: PerFrameRgbdPacket,
        val generation: Long,
        val callback: (MultiFrameMeasurementCandidate) -> Unit
    )

    private val queue = ArrayBlockingQueue<QueuedTask>(engine.config.maxWorkerQueueSize)
    private val draining = AtomicBoolean(false)
    private val generation = AtomicLong(0L)

    @Volatile var droppedQueueCount: Long = 0L
        private set

    @Volatile var discardedStaleWorkerCount: Long = 0L
        private set

    fun pendingCount(): Int = queue.size

    fun reset(newSessionId: Long) {
        generation.incrementAndGet()
        queue.clear()
        engine.reset(newSessionId)
    }

    fun onTrackingLost(): MultiFrameMeasurementCandidate {
        generation.incrementAndGet()
        queue.clear()
        return engine.onTrackingLost()
    }

    /**
     * Enqueues a frame packet if queue capacity permits.
     * Returns false and increments [droppedQueueCount] when queue is full.
     */
    fun submit(
        packet: PerFrameRgbdPacket,
        onCandidate: (MultiFrameMeasurementCandidate) -> Unit
    ): Boolean {
        val gen = generation.get()
        if (packet.sessionId != engine.currentSessionId()) {
            discardedStaleWorkerCount++
            return false
        }
        val accepted = queue.offer(QueuedTask(packet, gen, onCandidate))
        if (!accepted) {
            droppedQueueCount++
            engine.recordDroppedFrame()
            return false
        }
        scheduleDrain()
        return true
    }

    private fun scheduleDrain() {
        if (!draining.compareAndSet(false, true)) return
        try {
            executor.execute {
                try {
                    while (true) {
                        val task = queue.poll() ?: break
                        if (task.generation != generation.get() ||
                            task.packet.sessionId != engine.currentSessionId()
                        ) {
                            discardedStaleWorkerCount++
                            continue
                        }
                        val cand = engine.processFrame(task.packet)
                        if (task.generation != generation.get() ||
                            cand.sessionId != engine.currentSessionId()
                        ) {
                            discardedStaleWorkerCount++
                            continue
                        }
                        task.callback(cand)
                    }
                } finally {
                    draining.set(false)
                    if (queue.isNotEmpty()) scheduleDrain()
                }
            }
        } catch (_: Throwable) {
            draining.set(false)
        }
    }

    fun shutdown() {
        generation.incrementAndGet()
        queue.clear()
        executor.shutdownNow()
    }
}
