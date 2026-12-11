package com.onnode.depthpoc.devicevalidation

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * PHASE 8-D — Device validation capture session lifecycle manager.
 *
 * Guarantees:
 * - Generates globally unique session IDs and isolates frames per session.
 * - Rejects cross-session mixing when ARCore session changes.
 * - Immediately resets capture counters and state on [reset].
 */
class DeviceValidationSession {

    companion object {
        private val sessionCounter = AtomicLong(0L)

        fun generateSessionId(nowMs: Long = System.currentTimeMillis()): String {
            val sdf = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            val ts = sdf.format(Date(nowMs))
            val seq = sessionCounter.incrementAndGet()
            val rnd = UUID.randomUUID().toString().substring(0, 6)
            return "${ts}_${seq}_${rnd}"
        }
    }

    @Volatile
    var sessionId: String = ""
        private set

    @Volatile
    var arCoreSessionId: Long = -1L
        private set

    @Volatile
    var state: ValidationSessionState = ValidationSessionState.IDLE
        private set

    @Volatile
    var capturedFrameCount: Long = 0L
        private set

    @Volatile
    var rejectedFrameCount: Long = 0L
        private set

    @Volatile
    var trackingLostFrameCount: Long = 0L
        private set

    @Volatile
    var lastFrameSequence: Long = 0L
        private set

    @Volatile
    var failureReason: String? = null
        private set

    @Synchronized
    fun prepareSession(arCoreSessionId: Long): String {
        require(arCoreSessionId > 0L) { "arCoreSessionId must be > 0" }
        this.sessionId = generateSessionId()
        this.arCoreSessionId = arCoreSessionId
        this.state = ValidationSessionState.READY_TO_CAPTURE
        this.capturedFrameCount = 0L
        this.rejectedFrameCount = 0L
        this.trackingLostFrameCount = 0L
        this.lastFrameSequence = 0L
        this.failureReason = null
        return this.sessionId
    }

    @Synchronized
    fun startCapture(): Boolean {
        if (state != ValidationSessionState.READY_TO_CAPTURE) return false
        state = ValidationSessionState.CAPTURING
        return true
    }

    @Synchronized
    fun stopCapture(): Boolean {
        if (state != ValidationSessionState.CAPTURING) return false
        state = ValidationSessionState.STOPPING
        return true
    }

    @Synchronized
    fun markCompleted() {
        if (state == ValidationSessionState.STOPPING || state == ValidationSessionState.CAPTURING) {
            state = ValidationSessionState.COMPLETED
        }
    }

    @Synchronized
    fun markFailed(reason: String) {
        failureReason = reason
        state = ValidationSessionState.FAILED
    }

    @Synchronized
    fun reset() {
        sessionId = ""
        arCoreSessionId = -1L
        state = ValidationSessionState.IDLE
        capturedFrameCount = 0L
        rejectedFrameCount = 0L
        trackingLostFrameCount = 0L
        lastFrameSequence = 0L
        failureReason = null
    }

    /**
     * Checks whether [frame] can be accepted into the currently capturing session.
     * Prevents cross-session contamination and captures after stop/reset.
     */
    @Synchronized
    fun acceptFrame(frame: CapturedDeviceFrame): Pair<Boolean, String?> {
        if (state != ValidationSessionState.CAPTURING) {
            rejectedFrameCount++
            return false to "session state is $state (not CAPTURING)"
        }
        return validateAndAcceptLocked(frame)
    }

    /**
     * PHASE 8-D.1.2 — Accepts a frame that was ALREADY accepted into the pipeline queue before
     * Normal Stop transitioned the session to [ValidationSessionState.STOPPING].
     * Never accepts frames when IDLE, READY_TO_CAPTURE, COMPLETED, or FAILED.
     */
    @Synchronized
    internal fun acceptDrainingFrame(frame: CapturedDeviceFrame): Pair<Boolean, String?> {
        if (state != ValidationSessionState.CAPTURING && state != ValidationSessionState.STOPPING) {
            rejectedFrameCount++
            return false to "session state is $state (not CAPTURING/STOPPING)"
        }
        return validateAndAcceptLocked(frame)
    }

    private fun validateAndAcceptLocked(frame: CapturedDeviceFrame): Pair<Boolean, String?> {
        if (frame.validationSessionId != sessionId) {
            rejectedFrameCount++
            return false to "validationSessionId mismatch expected=$sessionId got=${frame.validationSessionId}"
        }
        if (frame.arCoreSessionId != arCoreSessionId) {
            rejectedFrameCount++
            return false to "arCoreSessionId changed expected=$arCoreSessionId got=${frame.arCoreSessionId}"
        }
        if (frame.frameSequence <= lastFrameSequence) {
            rejectedFrameCount++
            return false to "non-increasing frameSequence=${frame.frameSequence} <= $lastFrameSequence"
        }
        if (frame.trackingState != "TRACKING") {
            trackingLostFrameCount++
        }
        lastFrameSequence = frame.frameSequence
        capturedFrameCount++
        return true to null
    }
}
