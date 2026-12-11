package com.onnode.depthpoc.devicevalidation

import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * PHASE 8-D.1.1 / 8-D.1.2 — Bounded-queue, generation-fenced, Drain-Barrier Capture & Storage Pipeline.
 *
 * Threading, Drain Barrier & Export Consistency guarantees:
 * 1. Strictly separates GL/Camera thread (image buffer copy & immediate Image.close()) from
 *    a SINGLE Storage Worker thread (`phase8d-storage-worker`) that performs Alignment/Pose
 *    diagnostics, disk I/O, JSONL append, and per-frame SHA-256 computation.
 * 2. Uses a strictly BOUNDED [ArrayBlockingQueue] (`maxQueueCapacity`, default 4 frames) so
 *    memory never grows unbounded when frame arrival outpaces disk I/O.
 * 3. Strictly separates **Normal Stop** (`Accept New Frames OFF -> Drain All Accepted Storage Jobs
 *    -> Finalize Manifest -> Finalize Checksums -> Export Allowed`) from **Reset / Invalidation**
 *    (immediately fences & discards invalidated session's pending jobs without contaminating a new session).
 * 4. Isolates each session inside an immutable per-session [SessionContext] so overlapping
 *    Session A finalization and Session B capture NEVER mix files, stats, pose history, or manifests.
 * 5. Never disguises storage write failures as a successful finalization: any frame write error
 *    marks the session `FINALIZED_FAILED` (`exportAllowed = false`).
 * 6. Blocks ZIP Export until Finalization has cleanly succeeded (`FINALIZED_OK` && `exportAllowed`).
 */
class DiagnosticCapturePipeline(
    val maxQueueCapacity: Int = DEFAULT_MAX_QUEUE_CAPACITY,
    val maxCapturedFrames: Long = DEFAULT_MAX_CAPTURED_FRAMES,
    internal val onBeforeFrameWriteHook: ((CapturedDeviceFrame) -> Unit)? = null,
    internal val onAfterFrameWriteHook: ((CapturedDeviceFrame, DeviceCaptureStorage.StorageWriteResult) -> Unit)? = null,
    internal val onBeforeFinalizeHook: ((String) -> Unit)? = null,
    internal val onAfterFinalizeHook: ((String, Boolean) -> Unit)? = null
) {
    companion object {
        const val DEFAULT_MAX_QUEUE_CAPACITY = 4
        const val DEFAULT_MAX_CAPTURED_FRAMES = 300L
        const val WORKER_THREAD_NAME = "phase8d-storage-worker"
        const val CONTROL_THREAD_NAME = "phase8d-control-worker"
    }

    enum class PipelineSessionPhase {
        CAPTURING,
        STOPPING_DRAIN,
        FINALIZING,
        FINALIZED_OK,
        FINALIZED_FAILED,
        INVALIDATED
    }

    data class FrameProcessedEvent(
        val generation: Long,
        val frame: CapturedDeviceFrame,
        val poseRecord: DevicePoseDiagnostic.PoseSampleRecord,
        val alignmentReport: DeviceRgbDepthAlignmentDiagnostic.AlignmentDiagnosticReport,
        val writeResult: DeviceCaptureStorage.StorageWriteResult,
        val workerThreadName: String
    )

    data class PipelineStats(
        val activeGeneration: Long,
        val queueCapacity: Int,
        val queuedTasks: Int,
        val submittedFrames: Long,
        val writtenFrames: Long,
        val droppedQueueFull: Long,
        val droppedStaleOrStopped: Long,
        val droppedMaxFramesReached: Long,
        val droppedInvalidated: Long = 0L,
        val writeFailures: Long = 0L,
        val isShutDown: Boolean
    )

    data class SessionPipelineSnapshot(
        val sessionId: String,
        val generation: Long,
        val phase: PipelineSessionPhase,
        val exportAllowed: Boolean,
        val submittedFrames: Long,
        val writtenFrames: Long,
        val droppedQueueFull: Long,
        val droppedStaleOrStopped: Long,
        val droppedMaxFramesReached: Long,
        val droppedInvalidated: Long,
        val writeFailures: Long,
        val lastWriteError: String?
    )

    private class SessionContext(
        val generation: Long,
        val validationSessionId: String,
        val arCoreSessionId: Long,
        val session: DeviceValidationSession,
        val storage: DeviceCaptureStorage,
        val poseDiag: DevicePoseDiagnostic
    ) {
        @Volatile var phase: PipelineSessionPhase = PipelineSessionPhase.CAPTURING
        @Volatile var exportAllowed: Boolean = false
        var pendingAcceptedTasks: Int = 0
        val drainLatch = CountDownLatch(1)

        val submittedCount = AtomicLong(0L)
        val writtenCount = AtomicLong(0L)
        val droppedQueueFull = AtomicLong(0L)
        val droppedStaleOrStopped = AtomicLong(0L)
        val droppedMaxFrames = AtomicLong(0L)
        val droppedInvalidated = AtomicLong(0L)
        val writeFailureCount = AtomicLong(0L)
        val lastWriteError = AtomicReference<String?>(null)

        fun snapshot(): SessionPipelineSnapshot = SessionPipelineSnapshot(
            sessionId = validationSessionId,
            generation = generation,
            phase = phase,
            exportAllowed = exportAllowed,
            submittedFrames = submittedCount.get(),
            writtenFrames = writtenCount.get(),
            droppedQueueFull = droppedQueueFull.get(),
            droppedStaleOrStopped = droppedStaleOrStopped.get(),
            droppedMaxFramesReached = droppedMaxFrames.get(),
            droppedInvalidated = droppedInvalidated.get(),
            writeFailures = writeFailureCount.get(),
            lastWriteError = lastWriteError.get()
        )
    }

    /** Typed runnable carrying its owning [SessionContext] so Reset removes ONLY that session's queued jobs. */
    private class SessionFrameTask(
        val ctx: SessionContext,
        private val action: () -> Unit
    ) : Runnable {
        override fun run() = action()
    }

    private val pipelineLock = Any()

    private val queue = ArrayBlockingQueue<Runnable>(maxQueueCapacity.coerceAtLeast(1))
    private val workerExecutor = ThreadPoolExecutor(
        1,
        1,
        0L,
        TimeUnit.MILLISECONDS,
        queue,
        ThreadFactory { r ->
            Thread(r, WORKER_THREAD_NAME).apply { isDaemon = true }
        },
        ThreadPoolExecutor.AbortPolicy()
    )

    /** Separate single-thread FIFO control executor for drain+finalize / ground-truth / ZIP export. */
    private val controlExecutor = ThreadPoolExecutor(
        1,
        1,
        0L,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(32),
        ThreadFactory { r ->
            Thread(r, CONTROL_THREAD_NAME).apply { isDaemon = true }
        },
        ThreadPoolExecutor.AbortPolicy()
    )

    private val generationSeq = AtomicLong(0L)
    private val shutDown = AtomicBoolean(false)
    private val postSessionStaleDrops = AtomicLong(0L)
    private val totalInvalidatedDrops = AtomicLong(0L)

    @Volatile private var activeContext: SessionContext? = null
    @Volatile private var lastContext: SessionContext? = null
    private val sessionContexts = ConcurrentHashMap<String, SessionContext>()

    fun currentGeneration(): Long = generationSeq.get()

    fun isExportAllowed(sessionId: String): Boolean {
        val ctx = sessionContexts[sessionId] ?: return false
        return ctx.phase == PipelineSessionPhase.FINALIZED_OK && ctx.exportAllowed && ctx.storage.isFinalized
    }

    fun sessionPhase(sessionId: String): PipelineSessionPhase? = sessionContexts[sessionId]?.phase

    fun sessionStats(sessionId: String): SessionPipelineSnapshot? = sessionContexts[sessionId]?.snapshot()

    fun stats(): PipelineStats {
        val ctx = activeContext ?: lastContext
        return PipelineStats(
            activeGeneration = generationSeq.get(),
            queueCapacity = maxQueueCapacity,
            queuedTasks = queue.size,
            submittedFrames = ctx?.submittedCount?.get() ?: 0L,
            writtenFrames = ctx?.writtenCount?.get() ?: 0L,
            droppedQueueFull = ctx?.droppedQueueFull?.get() ?: 0L,
            droppedStaleOrStopped = (ctx?.droppedStaleOrStopped?.get() ?: 0L) + postSessionStaleDrops.get(),
            droppedMaxFramesReached = ctx?.droppedMaxFrames?.get() ?: 0L,
            droppedInvalidated = totalInvalidatedDrops.get(),
            writeFailures = ctx?.writeFailureCount?.get() ?: 0L,
            isShutDown = shutDown.get()
        )
    }

    /**
     * Binds a newly opened capture session & storage into an isolated [SessionContext] and
     * advances the generation fence.
     *
     * Does NOT disrupt a previously stopped session that is still draining or finalizing in its
     * own [SessionContext]. If a prior session was left still CAPTURING without Stop, it is
     * cleanly invalidated first so only one session captures at a time.
     */
    fun beginSession(
        session: DeviceValidationSession,
        storage: DeviceCaptureStorage,
        poseDiagnostic: DevicePoseDiagnostic
    ): Long = synchronized(pipelineLock) {
        check(!shutDown.get()) { "DiagnosticCapturePipeline already shut down" }
        activeContext?.let { prev ->
            if (prev.phase == PipelineSessionPhase.CAPTURING) {
                invalidateContextLocked(prev, resetSessionObject = false)
            }
        }
        val gen = generationSeq.incrementAndGet()
        val ctx = SessionContext(
            generation = gen,
            validationSessionId = session.sessionId,
            arCoreSessionId = session.arCoreSessionId,
            session = session,
            storage = storage,
            poseDiag = poseDiagnostic
        )
        sessionContexts[session.sessionId] = ctx
        activeContext = ctx
        lastContext = ctx
        postSessionStaleDrops.set(0L)
        gen
    }

    /**
     * Enqueues a deep-copied [CapturedDeviceFrame] (whose Android Images are ALREADY closed on
     * the caller/GL thread) onto the bounded storage worker queue.
     *
     * Every accepted frame is tracked in `ctx.pendingAcceptedTasks` under [pipelineLock] BEFORE
     * returning `true`, guaranteeing [stopAndFinalize] will drain it before running Finalization.
     */
    fun submitFrame(
        frame: CapturedDeviceFrame,
        expectedGeneration: Long = generationSeq.get(),
        onProcessed: ((FrameProcessedEvent) -> Unit)? = null,
        onError: ((String) -> Unit)? = null
    ): Boolean {
        synchronized(pipelineLock) {
            val ctx = activeContext
            if (shutDown.get() || ctx == null || ctx.phase != PipelineSessionPhase.CAPTURING ||
                expectedGeneration != ctx.generation || expectedGeneration != generationSeq.get()
            ) {
                recordPostStopOrStaleDropLocked(frame, expectedGeneration)
                return false
            }
            if (ctx.session.state != ValidationSessionState.CAPTURING ||
                frame.validationSessionId != ctx.validationSessionId ||
                frame.arCoreSessionId != ctx.arCoreSessionId
            ) {
                ctx.droppedStaleOrStopped.incrementAndGet()
                return false
            }
            if (ctx.writeFailureCount.get() > 0L) {
                ctx.droppedStaleOrStopped.incrementAndGet()
                return false
            }
            if (ctx.submittedCount.get() >= maxCapturedFrames) {
                ctx.droppedMaxFrames.incrementAndGet()
                return false
            }

            val task = SessionFrameTask(ctx) {
                executeAcceptedFrameOnStorageWorker(ctx, frame, onProcessed, onError)
            }

            ctx.pendingAcceptedTasks++
            return try {
                workerExecutor.execute(task)
                ctx.submittedCount.incrementAndGet()
                true
            } catch (_: RejectedExecutionException) {
                onAcceptedTaskFinishedLocked(ctx)
                if (shutDown.get() || ctx.phase != PipelineSessionPhase.CAPTURING) {
                    ctx.droppedStaleOrStopped.incrementAndGet()
                } else {
                    ctx.droppedQueueFull.incrementAndGet()
                }
                false
            }
        }
    }

    private fun executeAcceptedFrameOnStorageWorker(
        ctx: SessionContext,
        frame: CapturedDeviceFrame,
        onProcessed: ((FrameProcessedEvent) -> Unit)?,
        onError: ((String) -> Unit)?
    ) {
        try {
            val phaseBefore = synchronized(pipelineLock) { ctx.phase }
            if (phaseBefore == PipelineSessionPhase.INVALIDATED || shutDown.get()) {
                ctx.droppedInvalidated.incrementAndGet()
                totalInvalidatedDrops.incrementAndGet()
                return
            }
            if (phaseBefore != PipelineSessionPhase.CAPTURING && phaseBefore != PipelineSessionPhase.STOPPING_DRAIN) {
                ctx.droppedStaleOrStopped.incrementAndGet()
                return
            }
            if (ctx.writeFailureCount.get() > 0L) {
                // Previous frame in this session failed disk write; do not write subsequent frames.
                ctx.droppedStaleOrStopped.incrementAndGet()
                return
            }

            // Optional deterministic test hook (runs strictly on storage worker thread)
            onBeforeFrameWriteHook?.invoke(frame)

            // Re-check invalidation after hook/pre-work (Reset may have fired before disk write started)
            val phaseAtWrite = synchronized(pipelineLock) { ctx.phase }
            if (phaseAtWrite == PipelineSessionPhase.INVALIDATED || shutDown.get()) {
                ctx.droppedInvalidated.incrementAndGet()
                totalInvalidatedDrops.incrementAndGet()
                return
            }

            // Already-accepted frames are allowed to finish during STOPPING_DRAIN
            val (accepted, rejectReason) = ctx.session.acceptDrainingFrame(frame)
            if (!accepted) {
                ctx.droppedStaleOrStopped.incrementAndGet()
                onError?.invoke(rejectReason ?: "frame rejected")
                return
            }

            val poseRec = ctx.poseDiag.record(frame)
            val alignReport = DeviceRgbDepthAlignmentDiagnostic.analyze(frame)
            val wr = ctx.storage.writeFrame(frame, alignReport)
            onAfterFrameWriteHook?.invoke(frame, wr)

            if (wr.ok) {
                ctx.writtenCount.incrementAndGet()
            } else {
                // No automatic retry (prevents duplicate frame persistence); fail session cleanly
                ctx.writeFailureCount.incrementAndGet()
                val errDetail = "${wr.errorCode}: ${wr.errorMessage}"
                ctx.lastWriteError.compareAndSet(null, errDetail)
                ctx.session.markFailed(wr.errorMessage ?: wr.errorCode)
                onError?.invoke(errDetail)
            }
            onProcessed?.invoke(
                FrameProcessedEvent(
                    generation = ctx.generation,
                    frame = frame,
                    poseRecord = poseRec,
                    alignmentReport = alignReport,
                    writeResult = wr,
                    workerThreadName = Thread.currentThread().name
                )
            )
        } catch (t: Throwable) {
            ctx.writeFailureCount.incrementAndGet()
            val errDetail = "WORKER_EXCEPTION: ${t.message ?: t.javaClass.simpleName}"
            ctx.lastWriteError.compareAndSet(null, errDetail)
            ctx.session.markFailed(errDetail)
            onError?.invoke(errDetail)
        } finally {
            synchronized(pipelineLock) {
                onAcceptedTaskFinishedLocked(ctx)
            }
        }
    }

    /**
     * **Normal Stop** with Drain Barrier:
     *
     * Guaranteed execution order:
     * `Accept New Frames OFF -> Drain All Accepted Storage Jobs -> Finalize Manifest -> Finalize Checksums -> Export Allowed`
     *
     * Returns immediately to the caller (never blocks Main/GL thread); awaiting the drain barrier
     * and running finalization occur strictly on [controlExecutor].
     */
    fun stopAndFinalize(
        deviceModel: String,
        androidVersion: String,
        abi: String,
        openCvVersion: String?,
        groundTruth: GroundTruthBoxRecord?,
        notes: String?,
        onCompleted: (Boolean, DeviceCaptureStorage.StorageWriteResult?) -> Unit
    ): Boolean {
        val ctx: SessionContext = synchronized(pipelineLock) {
            if (shutDown.get()) return false
            val current = activeContext ?: return false
            if (current.phase != PipelineSessionPhase.CAPTURING) return false

            // Transition session state to STOPPING (unless already FAILED by an earlier write error)
            if (current.session.state == ValidationSessionState.CAPTURING) {
                if (!current.session.stopCapture()) return false
            } else if (current.session.state != ValidationSessionState.FAILED) {
                return false
            }

            // 1. Accept New Frames OFF; detach activeContext so a subsequent session can start cleanly
            current.phase = PipelineSessionPhase.STOPPING_DRAIN
            generationSeq.incrementAndGet()
            activeContext = null

            // If zero accepted storage tasks are pending, release the drain barrier immediately
            if (current.pendingAcceptedTasks == 0) {
                current.drainLatch.countDown()
            }
            current
        }

        return try {
            controlExecutor.execute {
                runDrainAndFinalizeOnControlWorker(
                    ctx = ctx,
                    deviceModel = deviceModel,
                    androidVersion = androidVersion,
                    abi = abi,
                    openCvVersion = openCvVersion,
                    groundTruth = groundTruth,
                    notes = notes,
                    onCompleted = onCompleted
                )
            }
            true
        } catch (_: RejectedExecutionException) {
            false
        }
    }

    private fun runDrainAndFinalizeOnControlWorker(
        ctx: SessionContext,
        deviceModel: String,
        androidVersion: String,
        abi: String,
        openCvVersion: String?,
        groundTruth: GroundTruthBoxRecord?,
        notes: String?,
        onCompleted: (Boolean, DeviceCaptureStorage.StorageWriteResult?) -> Unit
    ) {
        // 2. Drain Barrier: wait until EVERY accepted storage job for `ctx` has finished on workerExecutor
        val drainedCleanly = try {
            ctx.drainLatch.await()
            true
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }

        if (!drainedCleanly) {
            synchronized(pipelineLock) {
                ctx.phase = PipelineSessionPhase.FINALIZED_FAILED
                ctx.exportAllowed = false
            }
            ctx.session.markFailed("finalization drain interrupted")
            onCompleted(false, DeviceCaptureStorage.StorageWriteResult(false, "DRAIN_INTERRUPTED", "drain wait interrupted"))
            return
        }

        // Verify session was not invalidated during drain (e.g., Reset or Activity Destroy)
        val proceedToFinalize = synchronized(pipelineLock) {
            if (ctx.phase != PipelineSessionPhase.STOPPING_DRAIN || shutDown.get()) {
                ctx.exportAllowed = false
                false
            } else {
                ctx.phase = PipelineSessionPhase.FINALIZING
                true
            }
        }
        if (!proceedToFinalize) {
            onCompleted(
                false,
                DeviceCaptureStorage.StorageWriteResult(false, "SESSION_INVALIDATED", "session invalidated before finalization")
            )
            return
        }

        onBeforeFinalizeHook?.invoke(ctx.validationSessionId)

        // 3. Never disguise any storage write failure as a successful finalization
        if (ctx.writeFailureCount.get() > 0L || ctx.storage.failedWrites() > 0) {
            val errMsg = ctx.lastWriteError.get()
                ?: ctx.storage.lastWriteErrorMessage()
                ?: "storage frame write failed during session"
            synchronized(pipelineLock) {
                ctx.phase = PipelineSessionPhase.FINALIZED_FAILED
                ctx.exportAllowed = false
            }
            ctx.session.markFailed(errMsg)
            onAfterFinalizeHook?.invoke(ctx.validationSessionId, false)
            onCompleted(false, DeviceCaptureStorage.StorageWriteResult(false, "STORAGE_WRITE_FAILED", errMsg))
            return
        }

        // 4. Snapshot exact post-drain statistics (all accepted frames have completed)
        val fin = ctx.storage.finalizeSession(
            deviceModel = deviceModel,
            androidVersion = androidVersion,
            abi = abi,
            arCoreSessionId = ctx.arCoreSessionId,
            openCvVersion = openCvVersion,
            poseDiagnostic = ctx.poseDiag,
            groundTruth = groundTruth,
            notes = notes,
            droppedQueueFullCount = ctx.droppedQueueFull.get(),
            droppedStaleOrStoppedCount = ctx.droppedStaleOrStopped.get(),
            submittedFrameCount = ctx.submittedCount.get(),
            droppedMaxFramesCount = ctx.droppedMaxFrames.get(),
            droppedInvalidatedCount = ctx.droppedInvalidated.get()
        )

        val finalOk = synchronized(pipelineLock) {
            if (fin.ok && ctx.phase == PipelineSessionPhase.FINALIZING && !shutDown.get()) {
                ctx.phase = PipelineSessionPhase.FINALIZED_OK
                ctx.exportAllowed = true
                ctx.session.markCompleted()
                true
            } else {
                ctx.phase = PipelineSessionPhase.FINALIZED_FAILED
                ctx.exportAllowed = false
                ctx.session.markFailed(fin.errorMessage ?: fin.errorCode)
                false
            }
        }
        onAfterFinalizeHook?.invoke(ctx.validationSessionId, finalOk)
        onCompleted(finalOk, fin)
    }

    /**
     * PHASE 8-D.1.2 — Guarded ZIP Export + Integrity Verification enforcing the Finalization Barrier.
     *
     * Refuses to execute until [sessionId] has reached [PipelineSessionPhase.FINALIZED_OK] with
     * `exportAllowed == true`. Runs on [controlExecutor] so it never blocks UI/GL threads.
     */
    fun exportSession(
        sessionId: String,
        outputDir: File,
        maxZipBytes: Long = DeviceCaptureStorage.DEFAULT_MAX_STORAGE_BYTES,
        nowMs: Long = System.currentTimeMillis(),
        onCompleted: (DeviceCaptureExporter.ExportResult, DeviceCaptureExporter.ZipVerificationResult?) -> Unit
    ): Boolean {
        val ctx = sessionContexts[sessionId]
        val allowedNow = synchronized(pipelineLock) {
            !shutDown.get() &&
                ctx != null &&
                ctx.phase == PipelineSessionPhase.FINALIZED_OK &&
                ctx.exportAllowed &&
                ctx.storage.isFinalized
        }
        if (!allowedNow || ctx == null) {
            val phaseDesc = ctx?.phase?.name ?: "UNKNOWN"
            onCompleted(
                DeviceCaptureExporter.ExportResult(
                    ok = false,
                    zipFile = null,
                    zipSha256 = null,
                    entryCount = 0,
                    totalBytes = 0L,
                    errorCode = "FINALIZATION_NOT_COMPLETE",
                    errorMessage = "export blocked for session $sessionId (phase=$phaseDesc)"
                ),
                null
            )
            return false
        }

        return try {
            controlExecutor.execute {
                val stillAllowed = synchronized(pipelineLock) {
                    !shutDown.get() &&
                        ctx.phase == PipelineSessionPhase.FINALIZED_OK &&
                        ctx.exportAllowed &&
                        ctx.storage.isFinalized
                }
                if (!stillAllowed) {
                    onCompleted(
                        DeviceCaptureExporter.ExportResult(
                            false, null, null, 0, 0L, "FINALIZATION_NOT_COMPLETE",
                            "session $sessionId is no longer in FINALIZED_OK state"
                        ),
                        null
                    )
                    return@execute
                }
                val dir = ctx.storage.sessionDirectory()
                if (dir == null) {
                    onCompleted(
                        DeviceCaptureExporter.ExportResult(
                            false, null, null, 0, 0L, "SESSION_DIR_MISSING", "session directory is null"
                        ),
                        null
                    )
                    return@execute
                }
                val exp = DeviceCaptureExporter.exportSessionToZip(
                    sessionDir = dir,
                    sessionId = sessionId,
                    outputDir = outputDir,
                    maxZipBytes = maxZipBytes,
                    nowMs = nowMs
                )
                val ver = if (exp.ok && exp.zipFile != null) {
                    DeviceCaptureExporter.verifyExportedZip(exp.zipFile, sessionId, exp.zipSha256)
                } else {
                    null
                }
                onCompleted(exp, ver)
            }
            true
        } catch (_: RejectedExecutionException) {
            false
        }
    }

    /** Runs a control operation (e.g. Ground Truth write) off the UI/GL thread. */
    fun runControlTask(task: () -> Unit): Boolean {
        if (shutDown.get()) return false
        return try {
            controlExecutor.execute {
                if (!shutDown.get()) task()
            }
            true
        } catch (_: RejectedExecutionException) {
            false
        }
    }

    /**
     * **Reset / Session Invalidation**:
     * Immediately invalidates the active capturing (or draining) session, discards its queued
     * tasks while tracking exact invalidated drop counts, and clears active bindings so a
     * subsequent session starts completely isolated.
     */
    fun resetAndInvalidate() {
        synchronized(pipelineLock) {
            generationSeq.incrementAndGet()
            activeContext?.let { ctx ->
                invalidateContextLocked(ctx, resetSessionObject = true)
            }
            lastContext?.let { last ->
                if (last !== activeContext && last.phase == PipelineSessionPhase.STOPPING_DRAIN) {
                    invalidateContextLocked(last, resetSessionObject = false)
                }
            }
            activeContext = null
            postSessionStaleDrops.set(0L)
        }
    }

    /**
     * Graceful shutdown for Activity `onDestroy()`:
     * invalidates any active/draining contexts so queued frames do not start, awaits completion
     * of any in-flight single disk write up to [timeoutMs] before forcing shutdown (prevents torn files).
     */
    fun shutdownAndAwait(timeoutMs: Long = 1500L): Boolean {
        synchronized(pipelineLock) {
            if (shutDown.getAndSet(true)) return true
            generationSeq.incrementAndGet()
            activeContext?.let { invalidateContextLocked(it, resetSessionObject = false) }
            sessionContexts.values.forEach { ctx ->
                if (ctx.phase == PipelineSessionPhase.CAPTURING || ctx.phase == PipelineSessionPhase.STOPPING_DRAIN) {
                    invalidateContextLocked(ctx, resetSessionObject = false)
                }
            }
            activeContext = null
        }
        workerExecutor.shutdown()
        controlExecutor.shutdown()
        val wOk = try {
            workerExecutor.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            false
        }
        val cOk = try {
            controlExecutor.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            false
        }
        if (!wOk) workerExecutor.shutdownNow()
        if (!cOk) controlExecutor.shutdownNow()
        return wOk && cOk
    }

    private fun invalidateContextLocked(ctx: SessionContext, resetSessionObject: Boolean) {
        ctx.phase = PipelineSessionPhase.INVALIDATED
        ctx.exportAllowed = false

        // Remove ONLY queued tasks belonging to `ctx` and explicitly account for every discarded frame
        val it = queue.iterator()
        while (it.hasNext()) {
            val r = it.next()
            if (r is SessionFrameTask && r.ctx === ctx) {
                it.remove()
                ctx.droppedInvalidated.incrementAndGet()
                totalInvalidatedDrops.incrementAndGet()
                onAcceptedTaskFinishedLocked(ctx)
            }
        }
        if (ctx.pendingAcceptedTasks <= 0) {
            ctx.drainLatch.countDown()
        }
        if (resetSessionObject) {
            if (ctx.session.state == ValidationSessionState.CAPTURING) {
                ctx.session.stopCapture()
            }
            ctx.session.reset()
            ctx.poseDiag.reset()
        }
    }

    private fun onAcceptedTaskFinishedLocked(ctx: SessionContext) {
        if (ctx.pendingAcceptedTasks > 0) {
            ctx.pendingAcceptedTasks--
        }
        if (ctx.pendingAcceptedTasks == 0 && ctx.phase != PipelineSessionPhase.CAPTURING) {
            ctx.drainLatch.countDown()
        }
    }

    private fun recordPostStopOrStaleDropLocked(frame: CapturedDeviceFrame, expectedGeneration: Long) {
        val last = lastContext
        if (last != null &&
            (last.phase == PipelineSessionPhase.STOPPING_DRAIN || last.phase == PipelineSessionPhase.FINALIZING) &&
            (frame.validationSessionId == last.validationSessionId || expectedGeneration == last.generation)
        ) {
            last.droppedStaleOrStopped.incrementAndGet()
        } else {
            postSessionStaleDrops.incrementAndGet()
        }
    }
}
