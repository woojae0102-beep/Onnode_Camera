package com.onnode.depthpoc.fusion

import com.onnode.depthpoc.corner.CornerDetectionStatus
import com.onnode.depthpoc.measure.BoxDimensionCalculator
import com.onnode.depthpoc.measure.BoxDimensions
import com.onnode.depthpoc.measure.CameraIntrinsicsMm
import kotlin.math.abs

/**
 * PHASE 8-B / 8-B.1 — Independent RGB-D geometry fusion models & diagnostics.
 *
 * Enforces strict READY data-integrity invariants:
 * - When [RgbdFusionResult.ready] is false:
 *   [RgbdFusionResult.estimatedDimensions] MUST be null and [RgbdFusionResult.lwhComputed] MUST be false.
 * - When [RgbdFusionResult.ready] is true:
 *   [RgbdFusionResult.estimatedDimensions] MUST be non-null with positive W/L/H,
 *   consistent CBM, and [RgbdFusionResult.lwhComputed] MUST be true.
 */
enum class MeasurementMethod {
    DEPTH_ONLY,
    RGBD_FUSED,
    DEPTH_FALLBACK
}

enum class SynchronizationStatus {
    SYNCHRONIZED_SAME_FRAME,
    TIMESTAMP_MISMATCH,
    DEPTH_FRAME_SKEW_EXCEEDED,
    FRAME_ID_MISMATCH,
    FRAME_SEQUENCE_INVALID,
    STALE_FRAME,
    SESSION_MISMATCH,
    TIMESTAMP_UNVERIFIABLE,
    NOT_SYNCHRONIZED
}

enum class CoordinateMappingStatus {
    MAPPED_INTRINSICS_RAY,
    MAPPED_ARCORE_2D_TRANSFORM,
    DEVICE_UNVERIFIED,
    INTRINSICS_MISSING,
    ASPECT_MISMATCH,
    INVALID_TRANSFORM,
    NONLINEAR_TRANSFORM_RESIDUAL,
    OUT_OF_BOUNDS,
    INVALID_CORNERS
}

enum class MappingVerificationState {
    /** Real-device pixel alignment error has NOT been measured on target hardware yet. */
    DEVICE_UNVERIFIED,
    /** Only validated against synthetic camera geometry in unit tests. */
    SYNTHETIC_ONLY
}

enum class DepthSamplingStatus {
    SUFFICIENT,
    INVALID_DEPTH,
    INSUFFICIENT_DEPTH_PIXELS,
    HIGH_OUTLIER_RATIO,
    BACKGROUND_CONTAMINATED,
    MULTI_SURFACE_AMBIGUOUS,
    INVALID_REGION,
    DEPTH_UNAVAILABLE
}

enum class GeometryEstimationStatus {
    GEOMETRY_READY,
    INSUFFICIENT_GEOMETRY,
    PLANE_DETECTION_FAILED,
    OBB_FAILED,
    HEIGHT_AXIS_UNRESOLVED,
    LOW_CONFIDENCE,
    INVALID_DEPTH,
    BACKGROUND_CONTAMINATED
}

enum class SurfaceObservationType {
    NONE,
    SINGLE_PLANE,
    TWO_VERTICAL_PLANES,
    TOP_AND_SIDE_PLANES,
    THREE_ORTHOGONAL_PLANES,
    NON_ORTHOGONAL_PLANES
}

/**
 * Optional normalized crop/rotation context if RGB coordinates underwent pre-crop or rotation.
 */
data class RgbImageTransformMeta(
    val rotationDegrees: Int = 0,
    val cropLeft: Float = 0f,
    val cropTop: Float = 0f,
    val scaleX: Float = 1f,
    val scaleY: Float = 1f
)

/**
 * Snapshot of ARCore `Frame.transformCoordinates2d(IMAGE_PIXELS -> TEXTURE_NORMALIZED)`
 * sampled on the GL thread for the 4 corners of the CPU camera image:
 * (0,0), (W,0), (0,H), (W,H).
 *
 * Allows off-thread RGB-D workers to evaluate the ARCore 2D mapping without holding a
 * live ARCore Frame reference and to verify affine linearity via the 4th-corner residual.
 */
data class ArCoreTransformSample(
    val imageWidth: Int,
    val imageHeight: Int,
    val texNormTopLeft: Pair<Float, Float>,
    val texNormTopRight: Pair<Float, Float>,
    val texNormBottomLeft: Pair<Float, Float>,
    val texNormBottomRight: Pair<Float, Float>
)

/**
 * Diagnostic comparison between ARCore 2D Transform mapping and Pinhole Intrinsics Ray mapping.
 */
data class CoordinateMappingComparison(
    val rgbCornerCoordinates: List<Pair<Float, Float>>,
    val arcoreMappedCoordinates: List<Pair<Float, Float>>?,
    val intrinsicsMappedCoordinates: List<Pair<Float, Float>>?,
    val mappingDifferencePixels: Float?,
    val maxMappingDifferencePixels: Float?,
    val verificationState: MappingVerificationState = MappingVerificationState.DEVICE_UNVERIFIED,
    val arcoreLinearityResidualPx: Float? = null,
    val mappingFailureReason: String? = null
)

/**
 * Complete synchronized input packet for RGB-D fusion.
 * Captures provenance (frameId, sessionId, timestamps) separately for RGB and Depth
 * so [RgbdFrameSynchronizer] can reject mismatched, stale, or unverified frames.
 */
data class RgbDepthFramePacket(
    val sessionId: Long,
    val rgbSessionId: Long,
    val depthSessionId: Long,
    val frameSequence: Long,
    val frameTimestampNs: Long,
    val rgbImageTimestampNs: Long,
    val depthImageTimestampNs: Long,
    val rgbFrameId: Long,
    val depthFrameId: Long,
    val rgbWidth: Int,
    val rgbHeight: Int,
    val depthWidth: Int,
    val depthHeight: Int,
    val depthMmRowMajor: ShortArray?,
    val rgbIntrinsics: CameraIntrinsicsMm?,
    val depthIntrinsics: CameraIntrinsicsMm?,
    /** 4x4 column-major camera-to-world pose matrix (identity if omitted in synthetic tests). */
    val cameraToWorldMatrix4x4: FloatArray = floatArrayOf(
        1f, 0f, 0f, 0f,
        0f, 1f, 0f, 0f,
        0f, 0f, 1f, 0f,
        0f, 0f, 0f, 1f
    ),
    val rgbTransform: RgbImageTransformMeta = RgbImageTransformMeta(),
    /** Optional pre-transformed Depth-space corners from ARCore Frame.transformCoordinates2d. */
    val arCoreMappedDepthCorners: List<Pair<Float, Float>>? = null,
    /** Optional 4-corner ARCore IMAGE_PIXELS -> TEXTURE_NORMALIZED sample captured on GL thread. */
    val arCoreTransformSample: ArCoreTransformSample? = null
)

data class RgbdDiagnostics(
    val sessionId: Long = 0L,
    val rgbFrameId: Long = 0L,
    val depthFrameId: Long = 0L,
    val rgbFrameTimestamp: Long,
    val depthFrameTimestamp: Long,
    val frameTimestamp: Long,
    val timestampDifferenceNs: Long,
    val depthFrameSkewNs: Long = -1L,
    val frameSequence: Long,
    val rgbResolution: String,
    val depthResolution: String,
    val cameraIntrinsics: CameraIntrinsicsMm?,
    val mappingStatus: CoordinateMappingStatus,
    val mappingComparison: CoordinateMappingComparison? = null,
    val validDepthPixelCount: Int,
    val invalidDepthPixelCount: Int,
    val outlierRatio: Float,
    val medianDepthMm: Float?,
    val depthStdDevMm: Float?,
    val depthSpanMm: Float? = null,
    val outerRingSampleCount: Int = 0,
    val backgroundBleedRatio: Float = 0f,
    val geometryStatus: GeometryEstimationStatus,
    val surfaceObservationType: SurfaceObservationType = SurfaceObservationType.NONE,
    val fusionProcessingTimeMs: Double,
    val confidence: Float,
    val failureReason: String?
)

data class RgbdFusionResult(
    val measurementMethod: MeasurementMethod,
    val rgbDetectionStatus: CornerDetectionStatus,
    val depthSamplingStatus: DepthSamplingStatus,
    val synchronizationStatus: SynchronizationStatus,
    val geometryStatus: GeometryEstimationStatus,
    val confidence: Float,
    val validPointCount: Int,
    val outlierRatio: Float,
    /** Non-null ONLY when [ready] is true. */
    val estimatedDimensions: BoxDimensions?,
    val ready: Boolean,
    val lwhComputed: Boolean,
    val planeCount: Int,
    val topPlaneDetected: Boolean,
    val depthFallbackUsed: Boolean,
    val depthFallbackInvoked: Boolean = depthFallbackUsed,
    val failureReason: String?,
    val diagnostics: RgbdDiagnostics
) {
    init {
        if (!ready) {
            require(estimatedDimensions == null) { "Non-READY result must have null estimatedDimensions" }
            require(!lwhComputed) { "Non-READY result must have lwhComputed=false" }
        } else {
            require(estimatedDimensions != null) { "READY result must have non-null estimatedDimensions" }
            require(lwhComputed) { "READY result must have lwhComputed=true" }
            val d = estimatedDimensions
            require(d.widthMm > 0f && d.lengthMm > 0f && d.heightMm > 0f) {
                "READY dimensions must be positive: W=${d.widthMm} L=${d.lengthMm} H=${d.heightMm}"
            }
            require(d.cbm > 0.0) { "READY CBM must be positive: ${d.cbm}" }
            val expectedCbm = BoxDimensionCalculator.cbmFromMm(d.widthMm, d.lengthMm, d.heightMm)
            require(abs(d.cbm - expectedCbm) <= 1e-5) {
                "READY CBM mismatch: actual=${d.cbm} expected=$expectedCbm"
            }
        }
    }

    fun toMetadataMap(): Map<String, Any?> {
        val cmp = diagnostics.mappingComparison
        val cbmConsistent = estimatedDimensions?.let { d ->
            abs(d.cbm - BoxDimensionCalculator.cbmFromMm(d.widthMm, d.lengthMm, d.heightMm)) <= 1e-5
        }
        return mapOf(
            "measurement_method" to measurementMethod.name,
            "session_id" to diagnostics.sessionId,
            "rgb_frame_id" to diagnostics.rgbFrameId,
            "depth_frame_id" to diagnostics.depthFrameId,
            "rgb_detection_status" to rgbDetectionStatus.name,
            "depth_sampling_status" to depthSamplingStatus.name,
            "synchronization_status" to synchronizationStatus.name,
            "geometry_status" to geometryStatus.name,
            "surface_observation_type" to diagnostics.surfaceObservationType.name,
            "mapping_status" to diagnostics.mappingStatus.name,
            "mapping_verification_state" to (cmp?.verificationState?.name ?: MappingVerificationState.DEVICE_UNVERIFIED.name),
            "mapping_difference_pixels" to cmp?.mappingDifferencePixels,
            "max_mapping_difference_pixels" to cmp?.maxMappingDifferencePixels,
            "arcore_linearity_residual_px" to cmp?.arcoreLinearityResidualPx,
            "mapping_failure_reason" to cmp?.mappingFailureReason,
            "confidence" to confidence,
            "valid_point_count" to validPointCount,
            "outlier_ratio" to outlierRatio,
            "plane_count" to planeCount,
            "top_plane_detected" to topPlaneDetected,
            "depth_fallback_used" to depthFallbackUsed,
            "depth_fallback_invoked" to depthFallbackInvoked,
            "ready" to ready,
            "lwh_computed" to lwhComputed,
            "cbm_consistent" to cbmConsistent,
            "failure_reason" to failureReason,
            "rgb_frame_timestamp" to diagnostics.rgbFrameTimestamp,
            "depth_frame_timestamp" to diagnostics.depthFrameTimestamp,
            "frame_timestamp" to diagnostics.frameTimestamp,
            "timestamp_difference_ns" to diagnostics.timestampDifferenceNs,
            "depth_frame_skew_ns" to diagnostics.depthFrameSkewNs,
            "frame_sequence" to diagnostics.frameSequence,
            "rgb_resolution" to diagnostics.rgbResolution,
            "depth_resolution" to diagnostics.depthResolution,
            "valid_depth_pixel_count" to diagnostics.validDepthPixelCount,
            "invalid_depth_pixel_count" to diagnostics.invalidDepthPixelCount,
            "median_depth_mm" to diagnostics.medianDepthMm,
            "depth_stddev_mm" to diagnostics.depthStdDevMm,
            "depth_span_mm" to diagnostics.depthSpanMm,
            "outer_ring_sample_count" to diagnostics.outerRingSampleCount,
            "background_bleed_ratio" to diagnostics.backgroundBleedRatio,
            "fusion_processing_time_ms" to diagnostics.fusionProcessingTimeMs
        )
    }
}
