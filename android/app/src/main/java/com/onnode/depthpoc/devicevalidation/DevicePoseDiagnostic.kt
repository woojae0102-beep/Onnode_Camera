package com.onnode.depthpoc.devicevalidation

import com.onnode.depthpoc.measure.Point3f
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.sqrt

/**
 * PHASE 8-D — ARCore Pose stability & multi-view drift diagnostic module.
 *
 * Records per-frame translation/rotation deltas and timestamp deltas.
 * Only computes world re-observation drift when physical point correspondence is explicitly confirmed.
 */
class DevicePoseDiagnostic {

    data class PoseSampleRecord(
        val sessionId: Long,
        val frameSequence: Long,
        val frameTimestampNs: Long,
        val trackingState: String,
        val poseValid: Boolean,
        val tx: Float?,
        val ty: Float?,
        val tz: Float?,
        val qx: Float?,
        val qy: Float?,
        val qz: Float?,
        val qw: Float?,
        val translationDeltaM: Float?,
        val rotationDeltaDeg: Float?,
        val timestampDeltaNs: Long?
    )

    data class PoseSummary(
        val sampleCount: Int,
        val validPoseCount: Int,
        val invalidPoseCount: Int,
        val trackingLostCount: Int,
        val maxTranslationDeltaM: Float?,
        val maxRotationDeltaDeg: Float?,
        val totalPathLengthM: Float
    )

    private val records = ArrayList<PoseSampleRecord>()
    private var lastValidPose: CapturedPose? = null
    private var lastSessionId: Long = -1L
    private var lastTimestampNs: Long = 0L

    @Synchronized
    fun reset() {
        records.clear()
        lastValidPose = null
        lastSessionId = -1L
        lastTimestampNs = 0L
    }

    @Synchronized
    fun record(frame: CapturedDeviceFrame): PoseSampleRecord {
        val pose = frame.cameraPose.value
        val valid = frame.cameraPose.isAcquiredAndValid && pose != null && pose.isFinite()
        val ts = frame.frameTimestampNs.value ?: 0L

        var dTrans: Float? = null
        var dRotDeg: Float? = null
        var dTs: Long? = null

        val prev = lastValidPose
        if (valid && prev != null && lastSessionId == frame.arCoreSessionId) {
            val dx = pose!!.tx - prev.tx
            val dy = pose.ty - prev.ty
            val dz = pose.tz - prev.tz
            dTrans = sqrt(dx * dx + dy * dy + dz * dz)
            dRotDeg = quaternionAngleDeg(prev, pose)
            if (ts > 0L && lastTimestampNs > 0L) {
                dTs = ts - lastTimestampNs
            }
        }

        val rec = PoseSampleRecord(
            sessionId = frame.arCoreSessionId,
            frameSequence = frame.frameSequence,
            frameTimestampNs = ts,
            trackingState = frame.trackingState,
            poseValid = valid,
            tx = pose?.tx,
            ty = pose?.ty,
            tz = pose?.tz,
            qx = pose?.qx,
            qy = pose?.qy,
            qz = pose?.qz,
            qw = pose?.qw,
            translationDeltaM = dTrans,
            rotationDeltaDeg = dRotDeg,
            timestampDeltaNs = dTs
        )
        records.add(rec)

        if (valid && frame.trackingState == "TRACKING") {
            lastValidPose = pose
            lastSessionId = frame.arCoreSessionId
            if (ts > 0L) lastTimestampNs = ts
        } else if (frame.trackingState != "TRACKING") {
            lastValidPose = null
        }

        return rec
    }

    @Synchronized
    fun allRecords(): List<PoseSampleRecord> = ArrayList(records)

    @Synchronized
    fun summary(): PoseSummary {
        val validCnt = records.count { it.poseValid }
        val lostCnt = records.count { it.trackingState != "TRACKING" }
        val transDeltas = records.mapNotNull { it.translationDeltaM }
        val rotDeltas = records.mapNotNull { it.rotationDeltaDeg }
        return PoseSummary(
            sampleCount = records.size,
            validPoseCount = validCnt,
            invalidPoseCount = records.size - validCnt,
            trackingLostCount = lostCnt,
            maxTranslationDeltaM = transDeltas.maxOrNull(),
            maxRotationDeltaDeg = rotDeltas.maxOrNull(),
            totalPathLengthM = transDeltas.sum()
        )
    }

    companion object {
        fun quaternionAngleDeg(a: CapturedPose, b: CapturedPose): Float {
            val na = sqrt(a.qx * a.qx + a.qy * a.qy + a.qz * a.qz + a.qw * a.qw).coerceAtLeast(1e-6f)
            val nb = sqrt(b.qx * b.qx + b.qy * b.qy + b.qz * b.qz + b.qw * b.qw).coerceAtLeast(1e-6f)
            val dot = abs(
                (a.qx * b.qx + a.qy * b.qy + a.qz * b.qz + a.qw * b.qw) / (na * nb)
            ).coerceIn(0f, 1f)
            return Math.toDegrees(2.0 * acos(dot.toDouble())).toFloat()
        }

        /**
         * Measures Euclidean world drift between two observations of the same physical point.
         * Refuses to report drift if [physicalCorrespondenceConfirmed] is false.
         */
        fun computeReobservationWorldDriftM(
            firstWorldObservation: Point3f,
            secondWorldObservation: Point3f,
            physicalCorrespondenceConfirmed: Boolean
        ): Float? {
            if (!physicalCorrespondenceConfirmed) return null
            val dx = secondWorldObservation.x - firstWorldObservation.x
            val dy = secondWorldObservation.y - firstWorldObservation.y
            val dz = secondWorldObservation.z - firstWorldObservation.z
            val d = sqrt(dx * dx + dy * dy + dz * dz)
            return if (d.isFinite()) d else null
        }
    }
}
