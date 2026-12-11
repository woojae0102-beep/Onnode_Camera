package com.onnode.depthpoc.corner

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Single-worker non-blocking executor for RGB corner detection.
 *
 * Guarantees:
 * - Never blocks the GL thread.
 * - Drops new frames while a detection task is running (no queue backlog).
 * - Discards stale results whose [sessionId] or [frameTimestampNs] is older than the latest
 *   accepted state (protects against Session Reset / Tracking LOST / late worker completion).
 */
class CornerDetectionWorker(
    private val detector: (RgbFrameSnapshot) -> CornerDetectionResult = { BoxCornerDetector.detect(it) },
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CornerDetectionWorker").apply { isDaemon = true }
    }
) {
    private val busy = AtomicBoolean(false)
    private val activeSessionId = AtomicLong(0L)
    private val latestPublishedTimestamp = AtomicLong(0L)

    @Volatile
    var latestResult: CornerDetectionResult? = null
        private set

    @Volatile
    var submittedCount: Long = 0L
        private set

    @Volatile
    var droppedBusyCount: Long = 0L
        private set

    @Volatile
    var discardedStaleCount: Long = 0L
        private set

    fun isBusy(): Boolean = busy.get()

    fun setActiveSession(sessionId: Long) {
        val prev = activeSessionId.getAndSet(sessionId)
        if (prev != sessionId) {
            latestPublishedTimestamp.set(0L)
            latestResult = null
        }
    }

    /**
     * Called on Session Reset or Tracking LOST.
     * Immediately clears displayed result and advances session guard so any in-flight
     * worker task cannot overwrite the cleared state.
     */
    fun invalidate(newSessionId: Long) {
        activeSessionId.set(newSessionId)
        latestPublishedTimestamp.set(0L)
        latestResult = null
    }

    /**
     * Submits a snapshot if worker is idle. Returns true if accepted, false if dropped (busy).
     */
    fun submitIfIdle(
        snapshot: RgbFrameSnapshot,
        onResult: (CornerDetectionResult) -> Unit
    ): Boolean {
        if (snapshot.sessionId != activeSessionId.get()) {
            discardedStaleCount++
            return false
        }
        if (!busy.compareAndSet(false, true)) {
            droppedBusyCount++
            return false
        }
        submittedCount++
        try {
            executor.execute {
                try {
                    val result = detector(snapshot)
                    val curSession = activeSessionId.get()
                    val prevTs = latestPublishedTimestamp.get()
                    if (result.sessionId != curSession ||
                        (result.sourceFrameTimestamp > 0L && result.sourceFrameTimestamp < prevTs)
                    ) {
                        discardedStaleCount++
                    } else {
                        if (result.sourceFrameTimestamp > 0L) {
                            latestPublishedTimestamp.set(result.sourceFrameTimestamp)
                        }
                        latestResult = result
                        onResult(result)
                    }
                } catch (_: Throwable) {
                    // Never propagate corner detection failures to Depth/GL pipeline
                } finally {
                    busy.set(false)
                }
            }
            return true
        } catch (_: Throwable) {
            busy.set(false)
            return false
        }
    }

    fun shutdown() {
        executor.shutdownNow()
    }
}
