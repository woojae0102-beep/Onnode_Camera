package com.onnode.depthpoc.ui

import com.onnode.depthpoc.ar.CapabilityFlag
import com.onnode.depthpoc.ar.CapabilityReport
import com.onnode.depthpoc.measure.MeasurementOutcome
import com.onnode.depthpoc.measure.MeasurementStatus

/**
 * Maps engine / ARCore states to plain-language Korean for end users.
 * Does not alter MeasurementStatus — display only.
 */
object UserStatusMapper {

    fun fromCapability(report: CapabilityReport?): String? {
        if (report == null) return "카메라를 준비하고 있습니다"
        return when {
            CapabilityFlag.ARCORE_UNSUPPORTED in report.flags ->
                "이 기기는 ARCore를 지원하지 않습니다"
            CapabilityFlag.ARCORE_INSTALL_REQUIRED in report.flags ->
                "Google Play Services for AR 설치가 필요합니다"
            CapabilityFlag.DEPTH_UNSUPPORTED in report.flags ->
                "이 기기는 Depth API를 지원하지 않습니다"
            else -> null
        }
    }

    fun fromCameraPermissionDenied(): String =
        "카메라 권한이 필요합니다. 설정에서 허용해 주세요"

    fun fromSessionError(message: String): String =
        "카메라 연결에 문제가 있습니다: $message"

    /**
     * Prefer live outcome status when current; otherwise engine lastStatus + tracking.
     */
    fun userGuide(
        trackingState: String?,
        depthAvailable: Boolean,
        engineStatus: MeasurementStatus,
        live: MeasurementOutcome?,
        liveIsCurrentSession: Boolean,
        capabilityBlocker: String?
    ): String {
        if (capabilityBlocker != null) return capabilityBlocker
        when (trackingState) {
            null, "" -> return "카메라를 준비하고 있습니다"
            "PAUSED", "STOPPED" -> return "카메라를 천천히 움직여 다시 인식해주세요"
        }
        if (trackingState != "TRACKING") {
            return "주변 공간을 인식하고 있습니다"
        }
        if (!depthAvailable) {
            return "공간 깊이 정보를 수집하고 있습니다"
        }

        val status = if (liveIsCurrentSession && live != null) live.status else engineStatus
        return forMeasurementStatus(status)
    }

    fun forMeasurementStatus(status: MeasurementStatus): String = when (status) {
        MeasurementStatus.MEASUREMENT_READY -> "측정이 완료되었습니다"
        MeasurementStatus.ACCUMULATING,
        MeasurementStatus.INSUFFICIENT_VIEW_COVERAGE ->
            "박스의 여러 면을 천천히 비춰주세요"
        MeasurementStatus.INSUFFICIENT_DEPTH ->
            "박스와 주변을 조금 더 비춰주세요"
        MeasurementStatus.TRACKING_LOST,
        MeasurementStatus.SESSION_INVALID ->
            "카메라를 천천히 움직여 다시 인식해주세요"
        MeasurementStatus.TARGET_AMBIGUOUS ->
            "측정할 박스 하나만 화면에 담아주세요"
        MeasurementStatus.INSUFFICIENT_SURFACE_COVERAGE,
        MeasurementStatus.PLANE_DETECTION_FAILED,
        MeasurementStatus.HEIGHT_AXIS_UNRESOLVED,
        MeasurementStatus.INSUFFICIENT_BOX_POINTS,
        MeasurementStatus.BOX_NOT_DETECTED ->
            "박스의 다른 면도 비춰주세요"
        MeasurementStatus.UNSTABLE_DIMENSIONS,
        MeasurementStatus.LOW_CONFIDENCE,
        MeasurementStatus.SESSION_CONTAMINATED ->
            "다시 측정해주세요"
        MeasurementStatus.DEPTH_TIMESTAMP_MISMATCH,
        MeasurementStatus.TIMESTAMP_UNVERIFIABLE,
        MeasurementStatus.INTRINSICS_UNAVAILABLE,
        MeasurementStatus.COORDINATE_MAPPING_FAILED,
        MeasurementStatus.CAMERA_AXIS_VALIDATION_FAILED ->
            "측정 데이터를 확인하지 못했습니다. 다시 측정해주세요"
        MeasurementStatus.CANDIDATE_ONLY ->
            "박스 치수를 계산하고 있습니다"
    }

    fun progressHint(acceptedFrames: Int, minFrames: Int, pointHint: Int): String {
        return "누적 프레임 $acceptedFrames / 최소 $minFrames · 최근 포인트 ~$pointHint"
    }
}
