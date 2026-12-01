package com.onnode.depthpoc.measure

/**
 * Tunable thresholds for markerless box measurement.
 * Internal geometry: **meters** (ARCore camera-local / world).
 * Depth API input: **millimeters**.
 *
 * Coordinate mapping (PHASE 6.1):
 * - Depth pixels are unprojected with [Camera.textureIntrinsics] scaled to the depth
 *   image size (ARCore depth aligns with GPU/texture aspect; see Depth developer guide).
 * - [Frame.transformCoordinates2d] is NOT used on this path because we unproject depth
 *   pixels directly (not CPU-image pixels). It would be required only if mapping
 *   CPU IMAGE_PIXELS ↔ depth/texture.
 * - Camera-local (ARCore): +X right, +Y up, -Z forward (look direction).
 *   X=(u-cx)*d/fx, Y=(cy-v)*d/fy, Z=-d  with d in meters.
 */
object MeasurementConfig {
    const val ALGORITHM_VERSION = "phase6.5-integrity-v1"

    var minDepthMm: Int = 200
    var maxDepthMm: Int = 4000
    var depthSampleStep: Int = 2
    var maxPointsPerFrame: Int = 4000
    var maxAccumulatedPoints: Int = 20000
    var maxFrames: Int = 40
    var minFramesForMeasurement: Int = 5
    var minPointsForSegmentation: Int = 200
    var minBoxPoints: Int = 120

    /** Depth-band around median camera-forward distance (meters) for candidates. */
    var segmentDepthBandM: Float = 0.40f

    /**
     * Keep points whose depth-pixel (u,v) fall in the central fraction of the depth image
     * (e.g. 0.55 = middle 55% width/height). Used in camera/image space, not world origin.
     */
    var centralCropFraction: Float = 0.55f

    /** Max aspect-ratio relative error between texture intrinsics image and depth grid. */
    var maxIntrinsicsAspectMismatch: Float = 0.08f

    /**
     * Reject depth if |depthTs - frameTs| exceeds this (nanoseconds).
     * ARCore may reuse a recent depth image; small skew is normal.
     * 50ms default — tune from device diagnostics.
     */
    var maxDepthPoseSkewNs: Long = 50_000_000L

    var ransacIterations: Int = 100
    var ransacDistanceThresholdM: Float = 0.02f
    var minPlanePoints: Int = 40
    /** Hard gate: at least this many planes with enough inliers. */
    var minPlanesForReady: Int = 2
    var planeOrthoToleranceDeg: Float = 25f
    /** Minimum orthogonality score between at least one plane pair. */
    var minOrthoScoreForReady: Float = 0.35f

    /**
     * Minimum AABB-proxy area (m²) per plane for READY.
     * Derived from synthetic box faces (~0.30×0.25≈0.075); rejects tiny patches (~<9cm×9cm).
     */
    var minPlaneAreaEstimateM2: Float = 0.008f

    /** MAD/IQR multiplier for robust extent (then min/max on inliers). */
    var extentMadScale: Float = 3.5f

    var maxDimensionCv: Float = 0.12f
    /** Reset multi-frame if new frame centroid drifts more than this (meters). */
    var maxSessionCentroidDriftM: Float = 0.35f
    /** Voxel size for world-point dedup (meters). */
    var voxelSizeM: Float = 0.015f

    var wValidDepthRatio: Float = 0.15f
    var wPointCount: Float = 0.15f
    var wSegmentation: Float = 0.15f
    var wPlanes: Float = 0.15f
    var wOrtho: Float = 0.10f
    var wCoverage: Float = 0.10f
    var wMultiFrame: Float = 0.10f
    var wStability: Float = 0.10f

    var minConfidenceForReady: Float = 0.50f

    fun mmToMeters(mm: Int): Float = mm / 1000f
    fun metersToMm(m: Float): Float = m * 1000f
}
