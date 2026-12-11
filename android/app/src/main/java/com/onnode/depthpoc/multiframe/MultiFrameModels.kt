package com.onnode.depthpoc.multiframe

import com.onnode.depthpoc.corner.CornerDetectionResult
import com.onnode.depthpoc.fusion.CoordinateMappingStatus
import com.onnode.depthpoc.fusion.RgbdDepthSampler
import com.onnode.depthpoc.fusion.SynchronizationStatus
import com.onnode.depthpoc.measure.BoxDimensions
import com.onnode.depthpoc.measure.CameraIntrinsicsMm
import com.onnode.depthpoc.measure.Point3f
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * PHASE 8-C — Independent Multi-Frame RGB-D Fusion & World Point Cloud Accumulation models.
 *
 * Safety contract:
 * - Real-device RGB-D alignment is currently [InputVerificationState.DEVICE_UNVERIFIED].
 * - [InputVerificationState.DEVICE_UNVERIFIED] inputs are REJECTED by the accumulator.
 * - [InputVerificationState.SYNTHETIC_VERIFIED] is accepted ONLY for synthetic development/testing
 *   and is ALWAYS carried through into [MultiFrameMeasurementCandidate.verificationState].
 * - [CandidateStatus.GEOMETRY_READY_CANDIDATE] is NOT a final production READY result and does NOT
 *   alter the existing Depth-only MeasurementEngine or MeasurementContract.
 */
enum class InputVerificationState {
    /** Real-device RGB-Depth alignment has NOT been verified on target hardware — rejected. */
    DEVICE_UNVERIFIED,
    /** Synthetic test/simulation input — never to be reported as real-device accuracy. */
    SYNTHETIC_VERIFIED,
    /** Reserved for future hardware-verified alignment after Galaxy validation. */
    DEVICE_VERIFIED
}

enum class MultiFrameValidationFailure {
    NONE,
    SESSION_MISMATCH,
    INVALID_FRAME_SEQUENCE,
    INVALID_TIMESTAMP,
    INVALID_CAMERA_POSE,
    TRACKING_NOT_READY,
    COORDINATE_UNVERIFIED,
    SYNCHRONIZATION_FAILED,
    INVALID_POINT_CLOUD,
    INVALID_BOX_DETECTION,
    STALE_FRAME
}

enum class SurfaceLabel {
    FRONT,
    SIDE,
    TOP,
    UNKNOWN
}

enum class CandidateStatus {
    COLLECTING,
    TRACKING_OBJECT,
    ACCUMULATING,
    GEOMETRY_INCOMPLETE,
    /** Candidate only — NOT final production READY. */
    GEOMETRY_READY_CANDIDATE,
    ASSOCIATION_FAILED,
    TRACKING_LOST,
    SESSION_INVALID,
    INSUFFICIENT_DATA
}

/**
 * Column-major 4x4 camera-to-world pose matrix matching ARCore `Pose.toMatrix()`.
 * Coordinate convention (PHASE 6.x): camera-local +X right, +Y up, -Z forward.
 */
data class CameraPose4x4(
    val matrix: FloatArray
) {
    val tx: Float get() = if (matrix.size >= 16) matrix[12] else Float.NaN
    val ty: Float get() = if (matrix.size >= 16) matrix[13] else Float.NaN
    val tz: Float get() = if (matrix.size >= 16) matrix[14] else Float.NaN

    fun isValid(): Boolean {
        if (matrix.size < 16) return false
        for (i in 0 until 16) if (!matrix[i].isFinite()) return false
        // Bottom row must be [0, 0, 0, 1]
        if (abs(matrix[3]) > 1e-3f || abs(matrix[7]) > 1e-3f ||
            abs(matrix[11]) > 1e-3f || abs(matrix[15] - 1f) > 1e-3f
        ) {
            return false
        }
        // Check orthonormality of upper-left 3x3 rotation block (R^T * R == I, det == +1)
        val c0x = matrix[0]; val c0y = matrix[1]; val c0z = matrix[2]
        val c1x = matrix[4]; val c1y = matrix[5]; val c1z = matrix[6]
        val c2x = matrix[8]; val c2y = matrix[9]; val c2z = matrix[10]
        val n0 = c0x * c0x + c0y * c0y + c0z * c0z
        val n1 = c1x * c1x + c1y * c1y + c1z * c1z
        val n2 = c2x * c2x + c2y * c2y + c2z * c2z
        if (abs(n0 - 1f) > 0.03f || abs(n1 - 1f) > 0.03f || abs(n2 - 1f) > 0.03f) return false
        val d01 = c0x * c1x + c0y * c1y + c0z * c1z
        val d02 = c0x * c2x + c0y * c2y + c0z * c2z
        val d12 = c1x * c2x + c1y * c2y + c1z * c2z
        if (abs(d01) > 0.03f || abs(d02) > 0.03f || abs(d12) > 0.03f) return false
        val det = c0x * (c1y * c2z - c1z * c2y) -
            c1x * (c0y * c2z - c0z * c2y) +
            c2x * (c0y * c1z - c0z * c1y)
        return abs(det - 1f) <= 0.05f
    }

    /** Transforms a camera-local point into world space: p_world = R * p_cam + t. */
    fun transformPoint(local: Point3f, frameId: Long = local.frameId): Point3f {
        val wx = matrix[0] * local.x + matrix[4] * local.y + matrix[8] * local.z + matrix[12]
        val wy = matrix[1] * local.x + matrix[5] * local.y + matrix[9] * local.z + matrix[13]
        val wz = matrix[2] * local.x + matrix[6] * local.y + matrix[10] * local.z + matrix[14]
        return Point3f(wx, wy, wz, depthMm = local.depthMm, frameId = frameId, u = local.u, v = local.v)
    }

    /** Transforms a world point into camera-local space: p_cam = R^T * (p_world - t). */
    fun worldToCamera(world: Point3f): Point3f {
        val dx = world.x - matrix[12]
        val dy = world.y - matrix[13]
        val dz = world.z - matrix[14]
        val cx = matrix[0] * dx + matrix[1] * dy + matrix[2] * dz
        val cy = matrix[4] * dx + matrix[5] * dy + matrix[6] * dz
        val cz = matrix[8] * dx + matrix[9] * dy + matrix[10] * dz
        return Point3f(cx, cy, cz, depthMm = world.depthMm, frameId = world.frameId, u = world.u, v = world.v)
    }

    /** Camera forward unit vector in world space (camera -Z axis). */
    fun forwardWorld(): FloatArray = floatArrayOf(-matrix[8], -matrix[9], -matrix[10])

    override fun equals(other: Any?): Boolean =
        this === other || (other is CameraPose4x4 && matrix.contentEquals(other.matrix))

    override fun hashCode(): Int = matrix.contentHashCode()

    companion object {
        fun identity(): CameraPose4x4 = CameraPose4x4(
            floatArrayOf(
                1f, 0f, 0f, 0f,
                0f, 1f, 0f, 0f,
                0f, 0f, 1f, 0f,
                0f, 0f, 0f, 1f
            )
        )

        /**
         * Builds a valid right-handed camera-to-world pose at [eye] looking at [target]
         * with world-up hint (0, 1, 0), matching ARCore (-Z look, +Y up, +X right).
         */
        fun lookAt(eye: FloatArray, target: FloatArray, upHint: FloatArray = floatArrayOf(0f, 1f, 0f)): CameraPose4x4 {
            // Camera +Z points away from target (eye - target)
            var zx = eye[0] - target[0]
            var zy = eye[1] - target[1]
            var zz = eye[2] - target[2]
            val zLen = sqrt(zx * zx + zy * zy + zz * zz).coerceAtLeast(1e-6f)
            zx /= zLen; zy /= zLen; zz /= zLen

            // Camera +X = normalize(upHint × Z)
            var xx = upHint[1] * zz - upHint[2] * zy
            var xy = upHint[2] * zx - upHint[0] * zz
            var xz = upHint[0] * zy - upHint[1] * zx
            var xLen = sqrt(xx * xx + xy * xy + xz * xz)
            if (xLen < 1e-5f) {
                // Fallback when looking nearly straight down/up
                xx = 1f; xy = 0f; xz = 0f
                val d = xx * zx + xy * zy + xz * zz
                xx -= d * zx; xy -= d * zy; xz -= d * zz
                xLen = sqrt(xx * xx + xy * xy + xz * xz).coerceAtLeast(1e-6f)
            }
            xx /= xLen; xy /= xLen; xz /= xLen

            // Camera +Y = Z × X
            val yx = zy * xz - zz * xy
            val yy = zz * xx - zx * xz
            val yz = zx * xy - zy * xx

            return CameraPose4x4(
                floatArrayOf(
                    xx, xy, xz, 0f,
                    yx, yy, yz, 0f,
                    zx, zy, zz, 0f,
                    eye[0], eye[1], eye[2], 1f
                )
            )
        }
    }
}

/**
 * Per-frame input packet for the independent Multi-Frame RGB-D Fusion Engine.
 * [pointCloud] is in ARCore camera-local coordinates (meters).
 */
data class PerFrameRgbdPacket(
    val sessionId: Long,
    val frameSequence: Long,
    val frameTimestampNs: Long,
    val rgbImageTimestampNs: Long,
    val depthImageTimestampNs: Long,
    val cameraPose: CameraPose4x4,
    val cameraIntrinsics: CameraIntrinsicsMm,
    val rgbResolution: Pair<Int, Int>,
    val depthResolution: Pair<Int, Int>,
    val pointCloud: List<Point3f>,
    val rgbDetection: CornerDetectionResult?,
    val depthSamplingResult: RgbdDepthSampler.SamplingResult?,
    val coordinateMappingStatus: CoordinateMappingStatus,
    val synchronizationStatus: SynchronizationStatus,
    val trackingState: String,
    val sourceFrameId: Long,
    val inputVerificationState: InputVerificationState
)

/**
 * Configurable experimental parameters for PHASE 8-C.
 *
 * IMPORTANT: All thresholds below are INITIAL EXPERIMENTAL DEFAULTS — [UNCALIBRATED]
 * until validated on real Galaxy device recordings.
 */
data class MultiFrameConfig(
    // --- Voxel & Memory Caps [UNCALIBRATED] ---
    val voxelSizeM: Float = 0.012f,                  // 10~15mm experimental range [UNCALIBRATED]
    val maxVoxels: Int = 20_000,
    val maxPointsPerFrame: Int = 2_500,
    val maxFrames: Int = 40,
    val frameTtlNs: Long = 15_000_000_000L,          // 15 seconds [UNCALIBRATED]
    val maxFrameAgeNs: Long = 2_000_000_000L,        // 2 seconds stale input cap [UNCALIBRATED]
    val maxWorkerQueueSize: Int = 4,

    // --- BoxInstanceTracker [UNCALIBRATED] ---
    val maxBboxExpandMarginM: Float = 0.22f,         // World AABB overlap margin for viewpoint shift [UNCALIBRATED]
    val minWorldProximityRatio: Float = 0.20f,       // Min fraction of new points near existing 3D box [UNCALIBRATED]
    val maxPoseJumpM: Float = 0.65f,                 // Max inter-frame camera translation [UNCALIBRATED]
    val maxPoseAngleJumpDeg: Float = 65f,            // Max inter-frame view direction change [UNCALIBRATED]
    val minReprojectionOverlap: Float = 0.15f,       // Min 2D reprojection bbox overlap IoU [UNCALIBRATED]
    val maxDepthConsistencyDiffM: Float = 0.45f,     // Max camera-distance discrepancy to tracked box [UNCALIBRATED]
    val minDetectionConfidence: Float = 0.35f,       // Min RGB quad detection confidence [UNCALIBRATED]

    // --- Outlier Filtering [UNCALIBRATED] ---
    val sorKNeighbors: Int = 6,
    val sorStdMultiplier: Float = 2.5f,
    val maxPlaneResidualM: Float = 0.045f,
    val edgePreserveRadiusM: Float = 0.035f,         // Preserves valid single-frame box edge voxels [UNCALIBRATED]

    // --- Multi-View Plane Fusion [UNCALIBRATED] ---
    val planeMergeMinNormalCos: Float = 0.94f,       // ~20 deg normal tolerance [UNCALIBRATED]
    val planeMergeMaxOffsetDiffM: Float = 0.04f,     // 40 mm offset tolerance [UNCALIBRATED]
    val topPlaneMinNy: Float = 0.70f,
    val verticalPlaneMaxNy: Float = 0.35f,
    val minPlaneAreaM2: Float = 0.008f,

    // --- Geometry & Dimension Stability [UNCALIBRATED] ---
    val minAxisExtentM: Float = 0.03f,               // 30 mm physical minimum per box axis [UNCALIBRATED]
    val minBoundarySupportPerEnd: Int = 4,           // Min voxels near each end of an OBB axis [UNCALIBRATED]
    val minStableFrames: Int = 3,                    // Min frames with geometry estimates [UNCALIBRATED]
    val stabilityWindowSize: Int = 5,
    val maxDimensionCv: Float = 0.10f,               // 10% CV experimental cap [UNCALIBRATED]
    val maxDimensionDeltaPerFrameMm: Float = 35f,    // 35 mm delta cap [UNCALIBRATED]
    val requireThreeSurfacesForCandidate: Boolean = false // If true, requires TOP+FRONT+SIDE [UNCALIBRATED]
) {
    init {
        require(voxelSizeM in 0.005f..0.05f) { "voxelSizeM out of safe range: $voxelSizeM" }
        require(maxVoxels >= 50) { "maxVoxels must be >= 50" }
        require(maxPointsPerFrame >= 10) { "maxPointsPerFrame must be >= 10" }
        require(maxFrames >= 1) { "maxFrames must be >= 1" }
        require(maxWorkerQueueSize >= 1) { "maxWorkerQueueSize must be >= 1" }
    }
}

/**
 * World-space point with full frame provenance preserved.
 */
data class AccumulatedWorldPoint(
    val sourceFrameSequence: Long,
    val sourceTimestampNs: Long,
    val sourceSessionId: Long,
    val worldPosition: Point3f,
    val observationCount: Int = 1,
    val surfaceLabel: SurfaceLabel = SurfaceLabel.UNKNOWN,
    val confidence: Float = 1f
)

data class FusedPlane(
    val nx: Float,
    val ny: Float,
    val nz: Float,
    val d: Float,
    val areaEstimateM2: Float,
    val inlierCount: Int,
    val residualM: Float,
    val sourceFrameCount: Int,
    val confidence: Float,
    val surfaceLabel: SurfaceLabel
) {
    fun normalDot(other: FusedPlane): Float =
        nx * other.nx + ny * other.ny + nz * other.nz
}

data class OutlierFilterReport(
    val inputVoxelCount: Int,
    val outputVoxelCount: Int,
    val removedSorCount: Int,
    val removedPlaneResidualCount: Int,
    val preservedSingleFrameEdgeCount: Int,
    val reasons: List<String>
)

data class DimensionStabilityReport(
    val frameCount: Int,
    val acceptedFrameCount: Int,
    val rejectedFrameCount: Int,
    val accumulatedPointCount: Int,
    val voxelCount: Int,
    val planeCount: Int,
    val widthEstimateHistoryMm: List<Float>,
    val lengthEstimateHistoryMm: List<Float>,
    val heightEstimateHistoryMm: List<Float>,
    val dimensionCoefficientOfVariation: Float,
    val dimensionDeltaPerFrameMm: Float,
    val stable: Boolean
)

data class MultiFramePerformanceMetrics(
    val accumulationProcessingTimeMs: Double,
    val planeFusionProcessingTimeMs: Double,
    val geometryEstimationTimeMs: Double,
    val totalProcessingTimeMs: Double,
    val currentVoxelCount: Int,
    val droppedFrameCount: Long,
    val rejectedFrameCount: Long,
    val staleFrameCount: Long,
    val estimatedMemoryUsageBytes: Long
)

/**
 * Independent Phase 8-C output contract.
 * Does NOT replace or modify existing Depth-only [com.onnode.depthpoc.measure.MeasurementOutcome].
 */
data class MultiFrameMeasurementCandidate(
    val status: CandidateStatus,
    val verificationState: InputVerificationState,
    val sessionId: Long,
    val frameCount: Int,
    val acceptedFrameCount: Int,
    val rejectedFrameCount: Int,
    val accumulatedPointCount: Int,
    val planeCount: Int,
    val surfaceCoverage: Set<SurfaceLabel>,
    val estimatedDimensions: BoxDimensions?,
    val estimatedCbm: Double?,
    val dimensionStability: DimensionStabilityReport,
    val confidence: Float,
    val failureReason: String?,
    val lastValidationFailure: MultiFrameValidationFailure = MultiFrameValidationFailure.NONE,
    val outlierReport: OutlierFilterReport? = null,
    val performanceMetrics: MultiFramePerformanceMetrics? = null
) {
    /** Explicitly false in PHASE 8-C: candidate is NOT production READY until real-device verification. */
    val isProductionReady: Boolean = false
}
