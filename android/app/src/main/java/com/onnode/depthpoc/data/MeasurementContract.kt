package com.onnode.depthpoc.data

/**
 * Mirrors shared/measurement_contract.json — common dual-platform result.
 * Android confidence is kept as platform_native; never remapped to iOS scale.
 * PHASE 6 adds optional box measurement fields (null when not computed).
 */
data class MeasurementResult(
    val test_id: String,
    val platform: String = "ANDROID",
    val manufacturer: String?,
    val device_model: String,
    val os_version: String,
    val sdk_version: String?,
    val depth_provider: String,
    val depth_mode: String?,
    val depth_supported: Boolean,
    val depth_available: Boolean,
    val depth_width: Int?,
    val depth_height: Int?,
    val timestamp: String,
    val tracking_state: String,
    val camera_pose: CameraPoseDto?,
    val camera_intrinsics: CameraIntrinsicsDto?,
    val valid_pixel_ratio: Float?,
    val confidence_metadata: ConfidenceMetadataDto?,
    val frame_acquisition_success_count: Int,
    val frame_acquisition_failure_count: Int,
    val processing_time_ms: Double?,
    val error_code: String,
    val test_condition: TestConditionDto,
    val platform_capability_flags: Map<String, Any?>? = null,
    /**
     * true only when algorithm produced a dimension estimate.
     * Does NOT mean OnNode Package final dimensions or physical accuracy guarantee.
     */
    val lwh_computed: Boolean = false,
    // --- PHASE 6 optional measurement fields ---
    val algorithm_version: String? = null,
    val measurement_status: String? = null,
    val box_detected: Boolean? = null,
    val frame_count: Int? = null,
    val valid_frame_count: Int? = null,
    val point_cloud_count: Int? = null,
    val plane_count: Int? = null,
    val box_orientation: String? = null,
    val width_mm: Float? = null,
    val length_mm: Float? = null,
    val height_mm: Float? = null,
    val cbm: Double? = null,
    /** Diagnostic only — never treat as final package dimensions. */
    val candidate_width_mm: Float? = null,
    val candidate_length_mm: Float? = null,
    val candidate_height_mm: Float? = null,
    val failure_reason: String? = null,
    val timestamp_mismatch_count: Int? = null,
    val timestamp_unverifiable_count: Int? = null,
    val measurement_session_id: Long? = null,
    val measurement_session_phase: String? = null,
    val confidence_score: Float? = null,
    val depth_valid_ratio: Float? = null,
    val plane_detection_results: List<Map<String, Any?>>? = null,
    val multi_frame_alignment_status: String? = null,
    val dimension_variance: Float? = null,
    val arcore_available: Boolean? = null,
    val assumed_cuboid: Boolean? = null,
    /** PHASE 8-B optional RGB-D fusion diagnostics (null when Depth-only). */
    val rgbd_fusion_metadata: Map<String, Any?>? = null
)

data class CameraPoseDto(
    val tx: Float,
    val ty: Float,
    val tz: Float,
    val qx: Float,
    val qy: Float,
    val qz: Float,
    val qw: Float,
    val matrix_4x4: List<Float>
)

data class CameraIntrinsicsDto(
    val fx: Float,
    val fy: Float,
    val cx: Float,
    val cy: Float,
    val image_width: Int,
    val image_height: Int
)

data class ConfidenceMetadataDto(
    val platform_native: Map<String, Any?>,
    val notes: String
)

data class TestConditionDto(
    val scenario: String,
    val distance_m: Double? = null,
    val surface: String? = null,
    val lighting: String? = null,
    val marker_attached: Boolean = false,
    val notes: String? = null
)
