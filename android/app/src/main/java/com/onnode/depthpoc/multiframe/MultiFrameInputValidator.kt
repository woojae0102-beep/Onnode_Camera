package com.onnode.depthpoc.multiframe

import com.onnode.depthpoc.corner.CornerDetectionStatus
import com.onnode.depthpoc.fusion.CoordinateMappingStatus
import com.onnode.depthpoc.fusion.SynchronizationStatus

/**
 * PHASE 8-C — Strict frame-level input gate before BoxInstanceTracker & WorldPointCloudAccumulator.
 *
 * Rejects any frame that fails session provenance, monotonic sequence, timestamp validity,
 * pose validity, tracking readiness, coordinate verification (blocks DEVICE_UNVERIFIED),
 * synchronization, box detection, or point cloud validity.
 */
object MultiFrameInputValidator {

    data class ValidationResult(
        val valid: Boolean,
        val failure: MultiFrameValidationFailure,
        val reason: String?
    )

    fun validate(
        packet: PerFrameRgbdPacket,
        activeSessionId: Long,
        lastAcceptedFrameSequence: Long,
        latestObservedTimestampNs: Long,
        config: MultiFrameConfig = MultiFrameConfig()
    ): ValidationResult {
        // 1. Session ID
        if (activeSessionId <= 0L || packet.sessionId <= 0L || packet.sessionId != activeSessionId) {
            return ValidationResult(
                false, MultiFrameValidationFailure.SESSION_MISMATCH,
                "session mismatch active=$activeSessionId packet=${packet.sessionId}"
            )
        }

        // 2. Tracking state
        if (packet.trackingState != "TRACKING") {
            return ValidationResult(
                false, MultiFrameValidationFailure.TRACKING_NOT_READY,
                "tracking state=${packet.trackingState} (need TRACKING)"
            )
        }

        // 3. Coordinate verification gate — NEVER accept DEVICE_UNVERIFIED into multi-frame accumulation
        if (packet.inputVerificationState == InputVerificationState.DEVICE_UNVERIFIED) {
            return ValidationResult(
                false, MultiFrameValidationFailure.COORDINATE_UNVERIFIED,
                "input verification state is DEVICE_UNVERIFIED — refusing accumulation"
            )
        }
        val mappingOk = packet.coordinateMappingStatus == CoordinateMappingStatus.MAPPED_ARCORE_2D_TRANSFORM ||
            packet.coordinateMappingStatus == CoordinateMappingStatus.MAPPED_INTRINSICS_RAY
        if (!mappingOk) {
            return ValidationResult(
                false, MultiFrameValidationFailure.COORDINATE_UNVERIFIED,
                "coordinate mapping status not mapped: ${packet.coordinateMappingStatus}"
            )
        }

        // 4. Frame synchronization
        if (packet.synchronizationStatus != SynchronizationStatus.SYNCHRONIZED_SAME_FRAME) {
            return ValidationResult(
                false, MultiFrameValidationFailure.SYNCHRONIZATION_FAILED,
                "synchronization status=${packet.synchronizationStatus}"
            )
        }

        // 5. Frame sequence & staleness
        if (packet.frameSequence <= 0L) {
            return ValidationResult(
                false, MultiFrameValidationFailure.INVALID_FRAME_SEQUENCE,
                "non-positive frameSequence=${packet.frameSequence}"
            )
        }
        if (lastAcceptedFrameSequence > 0L && packet.frameSequence <= lastAcceptedFrameSequence) {
            return ValidationResult(
                false, MultiFrameValidationFailure.STALE_FRAME,
                "stale frameSequence=${packet.frameSequence} <= lastAccepted=$lastAcceptedFrameSequence"
            )
        }

        // 6. Timestamps
        if (packet.frameTimestampNs <= 0L ||
            packet.rgbImageTimestampNs <= 0L ||
            packet.depthImageTimestampNs <= 0L
        ) {
            return ValidationResult(
                false, MultiFrameValidationFailure.INVALID_TIMESTAMP,
                "non-positive timestamp frame=${packet.frameTimestampNs} rgb=${packet.rgbImageTimestampNs} depth=${packet.depthImageTimestampNs}"
            )
        }
        if (latestObservedTimestampNs > 0L && latestObservedTimestampNs > packet.frameTimestampNs) {
            val age = latestObservedTimestampNs - packet.frameTimestampNs
            if (age > config.maxFrameAgeNs) {
                return ValidationResult(
                    false, MultiFrameValidationFailure.STALE_FRAME,
                    "stale frame timestamp age=${age}ns > ${config.maxFrameAgeNs}ns"
                )
            }
        }

        // 7. Camera pose
        if (!packet.cameraPose.isValid()) {
            return ValidationResult(
                false, MultiFrameValidationFailure.INVALID_CAMERA_POSE,
                "camera pose matrix invalid or non-orthonormal"
            )
        }

        // 8. RGB box detection
        val det = packet.rgbDetection
        val rect = det?.selectedRectangle
        if (det == null ||
            det.detectionStatus != CornerDetectionStatus.DETECTED ||
            rect == null ||
            rect.corners.size != 4 ||
            rect.confidence < config.minDetectionConfidence ||
            det.sessionId != activeSessionId
        ) {
            return ValidationResult(
                false, MultiFrameValidationFailure.INVALID_BOX_DETECTION,
                "invalid RGB box detection status=${det?.detectionStatus} conf=${rect?.confidence}"
            )
        }

        // 9. Point cloud & depth sampling validity
        if (packet.pointCloud.isEmpty() ||
            packet.pointCloud.any { !it.x.isFinite() || !it.y.isFinite() || !it.z.isFinite() }
        ) {
            return ValidationResult(
                false, MultiFrameValidationFailure.INVALID_POINT_CLOUD,
                "empty or non-finite camera-local point cloud"
            )
        }
        val depthRes = packet.depthSamplingResult
        if (depthRes != null && !depthRes.ok) {
            return ValidationResult(
                false, MultiFrameValidationFailure.INVALID_POINT_CLOUD,
                "depth sampling not sufficient: ${depthRes.status}"
            )
        }

        return ValidationResult(true, MultiFrameValidationFailure.NONE, null)
    }
}
