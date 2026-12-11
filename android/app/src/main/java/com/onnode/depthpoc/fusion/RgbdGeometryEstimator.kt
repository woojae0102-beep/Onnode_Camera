package com.onnode.depthpoc.fusion

import com.onnode.depthpoc.measure.BoxDimensionCalculator
import com.onnode.depthpoc.measure.BoxDimensions
import com.onnode.depthpoc.measure.BoxGeometryEstimator
import com.onnode.depthpoc.measure.CameraIntrinsicsMm
import com.onnode.depthpoc.measure.DepthPointCloudGenerator
import com.onnode.depthpoc.measure.MeasurementConfidenceEvaluator
import com.onnode.depthpoc.measure.MeasurementConfig
import com.onnode.depthpoc.measure.PlaneDetector
import com.onnode.depthpoc.measure.PlaneModel
import com.onnode.depthpoc.measure.Point3f
import kotlin.math.abs

/**
 * PHASE 8-B / 8-B.1 — 3D Geometry Estimation from RGB-guided Depth samples.
 *
 * Reuses established PHASE 6.x coordinate conventions and geometry primitives:
 * - Unprojection via [DepthPointCloudGenerator.unprojectDepthPixel] (X=(u-cx)*d/fx, Y=(cy-v)*d/fy, Z=-d)
 * - RANSAC multi-plane detection via [PlaneDetector]
 * - PCA / OBB via [BoxGeometryEstimator]
 * - Dimension & CBM via [BoxDimensionCalculator]
 * - Confidence via [MeasurementConfidenceEvaluator]
 *
 * Hardening in PHASE 8-B.1:
 * - Scales unscaled depth intrinsics to actual `(depthWidth, depthHeight)` after aspect check
 *   (fixes no-op scaling bug in PHASE 8-B).
 * - Uses honest single-frame default (`accumulatedFrameCount = 1`) so confidence is NOT inflated
 *   by pretending a single frame is a 5-frame multi-view accumulation.
 * - Classifies observed box faces ([SurfaceObservationType]) and enforces minimum 3-axis physical
 *   extent (`minAxisExtentM`) so flat patches or degenerate 2-plane slivers cannot pass as 3D boxes.
 * - Explicitly distinguishes GEOMETRY_READY, INSUFFICIENT_GEOMETRY, HEIGHT_AXIS_UNRESOLVED,
 *   LOW_CONFIDENCE, INVALID_DEPTH, BACKGROUND_CONTAMINATED.
 */
object RgbdGeometryEstimator {

    const val MIN_AXIS_EXTENT_M: Float = 0.02f // 20 mm physical minimum per box axis
    const val TOP_PLANE_NY_MIN: Float = 0.70f

    data class GeometryResult(
        val ok: Boolean,
        val status: GeometryEstimationStatus,
        val dimensions: BoxDimensions?,
        val confidence: Float,
        val validPointCount: Int,
        val planeCount: Int,
        val topPlaneDetected: Boolean,
        val surfaceObservationType: SurfaceObservationType = SurfaceObservationType.NONE,
        val orthoScore: Float,
        val reason: String?
    )

    fun estimate(
        pixels: List<RgbdDepthSampler.DepthSamplePixel>,
        depthIntrinsics: CameraIntrinsicsMm,
        cameraToWorldMatrix4x4: FloatArray,
        validDepthRatio: Float,
        frameId: Long = 0L,
        depthWidth: Int = depthIntrinsics.imageWidth,
        depthHeight: Int = depthIntrinsics.imageHeight,
        accumulatedFrameCount: Int = 1,
        requireTopPlaneForTwoPlanes: Boolean = false
    ): GeometryResult {
        if (pixels.isEmpty()) {
            return GeometryResult(
                false, GeometryEstimationStatus.INVALID_DEPTH,
                null, 0f, 0, 0, false, SurfaceObservationType.NONE, 0f, "no valid depth pixels"
            )
        }
        if (cameraToWorldMatrix4x4.size < 16 || cameraToWorldMatrix4x4.any { !it.isFinite() }) {
            return GeometryResult(
                false, GeometryEstimationStatus.INSUFFICIENT_GEOMETRY,
                null, 0f, 0, 0, false, SurfaceObservationType.NONE, 0f, "invalid camera pose matrix"
            )
        }

        val scaledK = resolveDepthIntrinsics(depthIntrinsics, depthWidth, depthHeight)
            ?: return GeometryResult(
                false, GeometryEstimationStatus.INVALID_DEPTH,
                null, 0f, 0, 0, false, SurfaceObservationType.NONE, 0f,
                "invalid or mismatched depth intrinsics for ${depthWidth}x${depthHeight}"
            )

        if (!DepthPointCloudGenerator.validateCameraAxisConventions(scaledK)) {
            return GeometryResult(
                false, GeometryEstimationStatus.INVALID_DEPTH,
                null, 0f, 0, 0, false, SurfaceObservationType.NONE, 0f,
                "camera axis convention check failed"
            )
        }

        val worldPoints = ArrayList<Point3f>(pixels.size)
        for (px in pixels) {
            val local = DepthPointCloudGenerator.unprojectDepthPixel(px.u, px.v, px.depthMm, scaledK)
                ?: continue
            worldPoints.add(transformByMatrix4x4(local, cameraToWorldMatrix4x4, frameId))
        }

        if (worldPoints.isEmpty()) {
            return GeometryResult(
                false, GeometryEstimationStatus.INVALID_DEPTH,
                null, 0f, 0, 0, false, SurfaceObservationType.NONE, 0f,
                "unprojection produced 0 valid 3D points"
            )
        }

        return estimateFromWorldPoints(
            worldPoints = worldPoints,
            validDepthRatio = validDepthRatio,
            accumulatedFrameCount = accumulatedFrameCount,
            requireTopPlaneForTwoPlanes = requireTopPlaneForTwoPlanes
        )
    }

    /**
     * Scales [intrinsics] to `(depthWidth, depthHeight)` when not already scaled, refusing
     * silent distortion when aspect ratios diverge beyond [MeasurementConfig.maxIntrinsicsAspectMismatch].
     */
    fun resolveDepthIntrinsics(
        intrinsics: CameraIntrinsicsMm,
        depthWidth: Int,
        depthHeight: Int
    ): CameraIntrinsicsMm? {
        if (depthWidth <= 0 || depthHeight <= 0) return null
        if (intrinsics.fx <= 0f || intrinsics.fy <= 0f ||
            intrinsics.imageWidth <= 0 || intrinsics.imageHeight <= 0
        ) {
            return null
        }
        if (intrinsics.scaledToDepthImage &&
            intrinsics.imageWidth == depthWidth &&
            intrinsics.imageHeight == depthHeight
        ) {
            return intrinsics
        }
        val kAspect = intrinsics.imageWidth.toFloat() / intrinsics.imageHeight.toFloat()
        val dAspect = depthWidth.toFloat() / depthHeight.toFloat()
        val mismatch = abs(kAspect - dAspect) / kAspect
        if (mismatch > MeasurementConfig.maxIntrinsicsAspectMismatch) {
            return null
        }
        val sx = depthWidth.toFloat() / intrinsics.imageWidth.toFloat()
        val sy = depthHeight.toFloat() / intrinsics.imageHeight.toFloat()
        return CameraIntrinsicsMm(
            fx = intrinsics.fx * sx,
            fy = intrinsics.fy * sy,
            cx = intrinsics.cx * sx,
            cy = intrinsics.cy * sy,
            imageWidth = depthWidth,
            imageHeight = depthHeight,
            scaledToDepthImage = true,
            source = intrinsics.source,
            aspectMismatch = mismatch
        )
    }

    /**
     * Direct 3D point cloud entry point (used by single-frame RGB-D, unit tests, and future PHASE 8-C multi-view).
     *
     * Default [accumulatedFrameCount] is `1` (honest single-frame confidence).
     */
    fun estimateFromWorldPoints(
        worldPoints: List<Point3f>,
        validDepthRatio: Float,
        accumulatedFrameCount: Int = 1,
        requireTopPlaneForTwoPlanes: Boolean = false
    ): GeometryResult {
        if (worldPoints.size < MeasurementConfig.minBoxPoints) {
            return GeometryResult(
                false, GeometryEstimationStatus.INSUFFICIENT_GEOMETRY,
                null, 0f, worldPoints.size, 0, false, SurfaceObservationType.NONE, 0f,
                "world points ${worldPoints.size} < ${MeasurementConfig.minBoxPoints}"
            )
        }

        val planeRes = PlaneDetector.detectPlanes(worldPoints)
        val planes = planeRes.planes
        if (planes.isEmpty()) {
            return GeometryResult(
                false, GeometryEstimationStatus.PLANE_DETECTION_FAILED,
                null, 0f, worldPoints.size, 0, false, SurfaceObservationType.NONE, 0f,
                "RANSAC plane detection found 0 planes"
            )
        }

        val topPlaneDetected = planes.any { abs(it.ny) >= TOP_PLANE_NY_MIN }
        val ortho = PlaneDetector.orthogonalityScore(planes)
        val surfaceType = classifySurfaceObservation(planes, ortho)
        val areaOk = planes.size >= MeasurementConfig.minPlanesForReady &&
            planes.take(MeasurementConfig.minPlanesForReady)
                .all { it.areaEstimateM2 >= MeasurementConfig.minPlaneAreaEstimateM2 }

        // Single flat face (or non-orthogonal planes, or tiny patches) cannot establish a 3D box
        if (planes.size < MeasurementConfig.minPlanesForReady ||
            ortho < MeasurementConfig.minOrthoScoreForReady ||
            !areaOk
        ) {
            return GeometryResult(
                false, GeometryEstimationStatus.INSUFFICIENT_GEOMETRY,
                null, 0f, worldPoints.size, planes.size, topPlaneDetected, surfaceType, ortho,
                "3D geometry insufficient ($surfaceType): planes=${planes.size} " +
                    "(need >=${MeasurementConfig.minPlanesForReady}), ortho=${"%.2f".format(ortho)}, areaOk=$areaOk"
            )
        }

        // Optional strict mode: 2 vertical walls without top face may leave height upper bound under-constrained
        if (requireTopPlaneForTwoPlanes &&
            surfaceType == SurfaceObservationType.TWO_VERTICAL_PLANES
        ) {
            return GeometryResult(
                false, GeometryEstimationStatus.INSUFFICIENT_GEOMETRY,
                null, 0f, worldPoints.size, planes.size, false, surfaceType, ortho,
                "two vertical planes observed without top plane — height bound under-constrained"
            )
        }

        val obb = BoxGeometryEstimator.estimateObb(worldPoints, shapeValidated = true)
            ?: return GeometryResult(
                false, GeometryEstimationStatus.OBB_FAILED,
                null, 0f, worldPoints.size, planes.size, topPlaneDetected, surfaceType, ortho,
                "PCA/OBB estimation failed"
            )

        // All 3 OBB axes must have non-degenerate physical extent (>= 20mm)
        if (obb.extent0M < MIN_AXIS_EXTENT_M ||
            obb.extent1M < MIN_AXIS_EXTENT_M ||
            obb.extent2M < MIN_AXIS_EXTENT_M
        ) {
            return GeometryResult(
                false, GeometryEstimationStatus.INSUFFICIENT_GEOMETRY,
                null, 0f, worldPoints.size, planes.size, topPlaneDetected, surfaceType, ortho,
                "degenerate 3D extent (<${(MIN_AXIS_EXTENT_M * 1000).toInt()}mm): " +
                    "${"%.3f".format(obb.extent0M)}x${"%.3f".format(obb.extent1M)}x${"%.3f".format(obb.extent2M)}m"
            )
        }

        val dims = BoxDimensionCalculator.fromObb(obb)
        if (!dims.heightAxisResolved) {
            return GeometryResult(
                false, GeometryEstimationStatus.HEIGHT_AXIS_UNRESOLVED,
                null, 0f, worldPoints.size, planes.size, topPlaneDetected, surfaceType, ortho,
                dims.orientationNote
            )
        }
        if (dims.widthMm <= 0f || dims.lengthMm <= 0f || dims.heightMm <= 0f || dims.cbm <= 0.0) {
            return GeometryResult(
                false, GeometryEstimationStatus.OBB_FAILED,
                null, 0f, worldPoints.size, planes.size, topPlaneDetected, surfaceType, ortho,
                "non-positive dimensions"
            )
        }

        val coverageScore = run {
            val n = planes.size.coerceAtMost(3) / 3f
            val a = planes.map { (it.areaEstimateM2 / 0.075f).coerceIn(0f, 1f) }.average().toFloat()
            (0.5f * n + 0.3f * ortho.coerceIn(0f, 1f) + 0.2f * a).coerceIn(0f, 1f)
        }
        val conf = MeasurementConfidenceEvaluator.evaluate(
            validDepthRatio = validDepthRatio.coerceIn(0f, 1f),
            pointCount = worldPoints.size,
            segmentationQuality = 0.85f,
            planeCount = planes.size,
            orthoScore = ortho,
            frameCount = accumulatedFrameCount.coerceAtLeast(1),
            dimensionCv = 0f,
            heightResolved = true,
            surfaceCoverageScore = coverageScore
        )
        if (conf.score < MeasurementConfig.minConfidenceForReady) {
            return GeometryResult(
                false, GeometryEstimationStatus.LOW_CONFIDENCE,
                null, conf.score, worldPoints.size, planes.size, topPlaneDetected, surfaceType, ortho,
                "confidence ${"%.2f".format(conf.score)} < ${MeasurementConfig.minConfidenceForReady}"
            )
        }

        return GeometryResult(
            ok = true,
            status = GeometryEstimationStatus.GEOMETRY_READY,
            dimensions = dims,
            confidence = conf.score,
            validPointCount = worldPoints.size,
            planeCount = planes.size,
            topPlaneDetected = topPlaneDetected,
            surfaceObservationType = surfaceType,
            orthoScore = ortho,
            reason = null
        )
    }

    fun classifySurfaceObservation(planes: List<PlaneModel>, orthoScore: Float): SurfaceObservationType {
        if (planes.isEmpty()) return SurfaceObservationType.NONE
        if (planes.size == 1) return SurfaceObservationType.SINGLE_PLANE
        if (orthoScore < MeasurementConfig.minOrthoScoreForReady) {
            return SurfaceObservationType.NON_ORTHOGONAL_PLANES
        }
        val hasTop = planes.any { abs(it.ny) >= TOP_PLANE_NY_MIN }
        return when {
            planes.size >= 3 -> SurfaceObservationType.THREE_ORTHOGONAL_PLANES
            hasTop -> SurfaceObservationType.TOP_AND_SIDE_PLANES
            else -> SurfaceObservationType.TWO_VERTICAL_PLANES
        }
    }

    /** Column-major 4x4 matrix multiplication matching ARCore Pose.toMatrix(). */
    fun transformByMatrix4x4(p: Point3f, m: FloatArray, frameId: Long): Point3f {
        val wx = m[0] * p.x + m[4] * p.y + m[8] * p.z + m[12]
        val wy = m[1] * p.x + m[5] * p.y + m[9] * p.z + m[13]
        val wz = m[2] * p.x + m[6] * p.y + m[10] * p.z + m[14]
        return Point3f(wx, wy, wz, depthMm = p.depthMm, frameId = frameId, u = p.u, v = p.v)
    }
}
