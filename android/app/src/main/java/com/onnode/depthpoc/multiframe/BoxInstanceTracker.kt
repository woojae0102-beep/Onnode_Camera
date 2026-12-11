package com.onnode.depthpoc.multiframe

import com.onnode.depthpoc.corner.DetectedCorner
import com.onnode.depthpoc.measure.CameraIntrinsicsMm
import com.onnode.depthpoc.measure.Point3f
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * PHASE 8-C — Same-box identity tracker across multi-view frames.
 *
 * Refuses to merge point clouds from different objects.
 * Because moving the camera from the front face to the side or top face shifts the centroid
 * of newly visible points, identity is NOT judged by naive centroid-to-first-centroid distance alone.
 *
 * Combines 5 checks (thresholds in [MultiFrameConfig], all [UNCALIBRATED]):
 * A. World Position Consistency: new world points overlap/adjoin the tracked 3D World AABB envelope.
 * B. Camera Pose Continuity: inter-frame camera translation & viewing angle remain continuous.
 * C. RGB Detection Consistency: valid confidence + 2D quad stability under tiny camera motion.
 * D. Reprojection Overlap: tracked 3D World AABB corners reprojected onto the current RGB frame
 *    must overlap the current RGB detected quadrilateral.
 * E. Depth Consistency: median camera-distance of new points matches expected camera-distance to
 *    the tracked 3D World box envelope.
 */
class BoxInstanceTracker(
    private val config: MultiFrameConfig = MultiFrameConfig()
) {
    data class AssociationResult(
        val associated: Boolean,
        val initialized: Boolean,
        val worldProximityRatio: Float,
        val reprojectionOverlap: Float,
        val depthDiffM: Float,
        val poseTranslationM: Float,
        val poseAngleDeg: Float,
        val reason: String?
    )

    private var activeSessionId: Long = -1L
    private var hasTrack: Boolean = false
    private var minX = Float.POSITIVE_INFINITY
    private var maxX = Float.NEGATIVE_INFINITY
    private var minY = Float.POSITIVE_INFINITY
    private var maxY = Float.NEGATIVE_INFINITY
    private var minZ = Float.POSITIVE_INFINITY
    private var maxZ = Float.NEGATIVE_INFINITY
    private var lastPose: CameraPose4x4? = null
    private var lastQuad: List<DetectedCorner>? = null
    private var trackedFrameCount: Int = 0

    fun reset(sessionId: Long = -1L) {
        activeSessionId = sessionId
        hasTrack = false
        minX = Float.POSITIVE_INFINITY; maxX = Float.NEGATIVE_INFINITY
        minY = Float.POSITIVE_INFINITY; maxY = Float.NEGATIVE_INFINITY
        minZ = Float.POSITIVE_INFINITY; maxZ = Float.NEGATIVE_INFINITY
        lastPose = null
        lastQuad = null
        trackedFrameCount = 0
    }

    fun isTracking(): Boolean = hasTrack
    fun trackedFrames(): Int = trackedFrameCount

    /**
     * Evaluates whether [worldPoints] from [packet] belong to the currently tracked 3D box.
     * On failure, does NOT mutate tracked bounds (preserves existing object state).
     */
    fun associateAndUpdate(
        packet: PerFrameRgbdPacket,
        worldPoints: List<Point3f>
    ): AssociationResult {
        if (worldPoints.isEmpty()) {
            return AssociationResult(false, false, 0f, 0f, Float.NaN, 0f, 0f, "empty world points")
        }
        val quad = packet.rgbDetection?.selectedRectangle?.corners
        if (quad == null || quad.size != 4) {
            return AssociationResult(false, false, 0f, 0f, Float.NaN, 0f, 0f, "missing RGB quad")
        }

        // First frame in session initializes the tracked 3D box envelope
        if (!hasTrack || activeSessionId != packet.sessionId) {
            activeSessionId = packet.sessionId
            hasTrack = true
            expandEnvelope(worldPoints)
            lastPose = packet.cameraPose
            lastQuad = quad
            trackedFrameCount = 1
            return AssociationResult(
                associated = true,
                initialized = true,
                worldProximityRatio = 1f,
                reprojectionOverlap = 1f,
                depthDiffM = 0f,
                poseTranslationM = 0f,
                poseAngleDeg = 0f,
                reason = null
            )
        }

        // B. Camera Pose Continuity
        val prevPose = lastPose!!
        val poseDeltaM = poseDistance(prevPose, packet.cameraPose)
        val poseAngleDeg = poseForwardAngleDeg(prevPose, packet.cameraPose)
        if (poseDeltaM > config.maxPoseJumpM || poseAngleDeg > config.maxPoseAngleJumpDeg) {
            return AssociationResult(
                false, false, 0f, 0f, Float.NaN, poseDeltaM, poseAngleDeg,
                "camera pose discontinuity: dPos=${"%.2f".format(poseDeltaM)}m dAng=${"%.1f".format(poseAngleDeg)}deg"
            )
        }

        // A. World Position Consistency (viewpoint-shift tolerant via 3D AABB envelope + margin)
        val margin = config.maxBboxExpandMarginM
        val nearCount = worldPoints.count { p ->
            p.x >= minX - margin && p.x <= maxX + margin &&
                p.y >= minY - margin && p.y <= maxY + margin &&
                p.z >= minZ - margin && p.z <= maxZ + margin
        }
        val proximityRatio = nearCount.toFloat() / worldPoints.size.toFloat()
        if (proximityRatio < config.minWorldProximityRatio) {
            return AssociationResult(
                false, false, proximityRatio, 0f, Float.NaN, poseDeltaM, poseAngleDeg,
                "world position mismatch: proximityRatio=${"%.2f".format(proximityRatio)} < ${config.minWorldProximityRatio}"
            )
        }

        // C. RGB Detection Consistency under minimal camera motion
        val prevQuad = lastQuad
        if (prevQuad != null && poseDeltaM < 0.03f && poseAngleDeg < 3f) {
            val quadIou = bboxIoU(quadBounds(prevQuad), quadBounds(quad))
            if (quadIou < 0.25f) {
                return AssociationResult(
                    false, false, proximityRatio, quadIou, Float.NaN, poseDeltaM, poseAngleDeg,
                    "stationary-camera RGB quad jump: iou=${"%.2f".format(quadIou)}"
                )
            }
        }

        // D. 3D-to-2D Reprojection Overlap (projects existing 3D box envelope into current RGB frame)
        val reprojOverlap = computeReprojectionOverlap(
            pose = packet.cameraPose,
            rgbIntrinsics = packet.cameraIntrinsics,
            rgbWidth = packet.rgbResolution.first,
            rgbHeight = packet.rgbResolution.second,
            currentQuad = quad
        )
        if (reprojOverlap < config.minReprojectionOverlap) {
            return AssociationResult(
                false, false, proximityRatio, reprojOverlap, Float.NaN, poseDeltaM, poseAngleDeg,
                "reprojection overlap too low: ${"%.2f".format(reprojOverlap)} < ${config.minReprojectionOverlap}"
            )
        }

        // E. Depth Consistency (median camera distance of new points vs tracked 3D box center)
        val boxCenterWorld = Point3f(
            (minX + maxX) * 0.5f,
            (minY + maxY) * 0.5f,
            (minZ + maxZ) * 0.5f
        )
        val expectedCam = packet.cameraPose.worldToCamera(boxCenterWorld)
        val expectedDepthM = -expectedCam.z
        val observedDepths = packet.pointCloud.map { -it.z }.filter { it > 0f }.sorted()
        val observedMedianDepthM = if (observedDepths.isNotEmpty()) {
            observedDepths[observedDepths.size / 2]
        } else {
            expectedDepthM
        }
        val depthDiffM = abs(observedMedianDepthM - expectedDepthM)
        if (!expectedDepthM.isFinite() || expectedDepthM <= 0f || depthDiffM > config.maxDepthConsistencyDiffM) {
            return AssociationResult(
                false, false, proximityRatio, reprojOverlap, depthDiffM, poseDeltaM, poseAngleDeg,
                "depth consistency mismatch: diff=${"%.2f".format(depthDiffM)}m > ${config.maxDepthConsistencyDiffM}m"
            )
        }

        // All 5 association checks passed — expand tracked 3D box envelope safely
        expandEnvelope(worldPoints)
        lastPose = packet.cameraPose
        lastQuad = quad
        trackedFrameCount++

        return AssociationResult(
            associated = true,
            initialized = false,
            worldProximityRatio = proximityRatio,
            reprojectionOverlap = reprojOverlap,
            depthDiffM = depthDiffM,
            poseTranslationM = poseDeltaM,
            poseAngleDeg = poseAngleDeg,
            reason = null
        )
    }

    private fun expandEnvelope(points: List<Point3f>) {
        // Use trimmed 5%..95% bounds per frame so single spike outliers cannot inflate the tracked AABB
        if (points.size < 10) {
            for (p in points) {
                minX = min(minX, p.x); maxX = max(maxX, p.x)
                minY = min(minY, p.y); maxY = max(maxY, p.y)
                minZ = min(minZ, p.z); maxZ = max(maxZ, p.z)
            }
            return
        }
        val xs = points.map { it.x }.sorted()
        val ys = points.map { it.y }.sorted()
        val zs = points.map { it.z }.sorted()
        val lo = (points.size * 0.03).toInt().coerceIn(0, points.lastIndex)
        val hi = (points.size * 0.97).toInt().coerceIn(0, points.lastIndex)
        minX = min(minX, xs[lo]); maxX = max(maxX, xs[hi])
        minY = min(minY, ys[lo]); maxY = max(maxY, ys[hi])
        minZ = min(minZ, zs[lo]); maxZ = max(maxZ, zs[hi])
    }

    private fun computeReprojectionOverlap(
        pose: CameraPose4x4,
        rgbIntrinsics: CameraIntrinsicsMm,
        rgbWidth: Int,
        rgbHeight: Int,
        currentQuad: List<DetectedCorner>
    ): Float {
        if (rgbIntrinsics.fx <= 0f || rgbIntrinsics.fy <= 0f || rgbWidth <= 0 || rgbHeight <= 0) {
            return 0f
        }
        val sx = if (rgbIntrinsics.imageWidth > 0) rgbWidth.toFloat() / rgbIntrinsics.imageWidth else 1f
        val sy = if (rgbIntrinsics.imageHeight > 0) rgbHeight.toFloat() / rgbIntrinsics.imageHeight else 1f
        val fx = rgbIntrinsics.fx * sx
        val fy = rgbIntrinsics.fy * sy
        val cx = rgbIntrinsics.cx * sx
        val cy = rgbIntrinsics.cy * sy

        // Inflate thin single-face envelope along unexpanded axes by half-margin so adjacent face
        // reprojection (e.g., front-only -> side-only around shared corner) still overlaps in 2D,
        // while distant objects remain completely disjoint (overlap == 0).
        val pad3d = config.maxBboxExpandMarginM * 0.5f
        val x0 = if (maxX - minX < pad3d) minX - pad3d else minX
        val x1 = if (maxX - minX < pad3d) maxX + pad3d else maxX
        val y0 = if (maxY - minY < pad3d) minY - pad3d else minY
        val y1 = if (maxY - minY < pad3d) maxY + pad3d else maxY
        val z0 = if (maxZ - minZ < pad3d) minZ - pad3d else minZ
        val z1 = if (maxZ - minZ < pad3d) maxZ + pad3d else maxZ

        val corners3d = listOf(
            Point3f(x0, y0, z0), Point3f(x1, y0, z0),
            Point3f(x0, y1, z0), Point3f(x1, y1, z0),
            Point3f(x0, y0, z1), Point3f(x1, y0, z1),
            Point3f(x0, y1, z1), Point3f(x1, y1, z1)
        )
        var rMinX = Float.POSITIVE_INFINITY; var rMaxX = Float.NEGATIVE_INFINITY
        var rMinY = Float.POSITIVE_INFINITY; var rMaxY = Float.NEGATIVE_INFINITY
        var validProj = 0
        for (c in corners3d) {
            val cam = pose.worldToCamera(c)
            val d = -cam.z
            if (d <= 0.05f) continue
            val u = (cam.x * fx / d) + cx
            val v = cy - (cam.y * fy / d)
            if (u.isFinite() && v.isFinite()) {
                rMinX = min(rMinX, u); rMaxX = max(rMaxX, u)
                rMinY = min(rMinY, v); rMaxY = max(rMaxY, v)
                validProj++
            }
        }
        if (validProj < 2) return 0f

        // Pad projected bbox slightly (5% of image) to tolerate newly revealed side/top face expansion
        val padX = rgbWidth * 0.05f
        val padY = rgbHeight * 0.05f
        val projBox = Rect2f(
            (rMinX - padX).coerceIn(0f, rgbWidth.toFloat()),
            (rMinY - padY).coerceIn(0f, rgbHeight.toFloat()),
            (rMaxX + padX).coerceIn(0f, rgbWidth.toFloat()),
            (rMaxY + padY).coerceIn(0f, rgbHeight.toFloat())
        )
        val detBox = quadBounds(currentQuad)
        return bboxIoU(projBox, detBox)
    }

    private data class Rect2f(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        fun area(): Float = max(0f, right - left) * max(0f, bottom - top)
    }

    private fun quadBounds(quad: List<DetectedCorner>): Rect2f = Rect2f(
        left = quad.minOf { it.x },
        top = quad.minOf { it.y },
        right = quad.maxOf { it.x },
        bottom = quad.maxOf { it.y }
    )

    private fun bboxIoU(a: Rect2f, b: Rect2f): Float {
        val ix1 = max(a.left, b.left)
        val iy1 = max(a.top, b.top)
        val ix2 = min(a.right, b.right)
        val iy2 = min(a.bottom, b.bottom)
        val inter = max(0f, ix2 - ix1) * max(0f, iy2 - iy1)
        val union = a.area() + b.area() - inter
        return if (union <= 1e-5f) 0f else (inter / union).coerceIn(0f, 1f)
    }

    private fun poseDistance(a: CameraPose4x4, b: CameraPose4x4): Float {
        val dx = a.tx - b.tx
        val dy = a.ty - b.ty
        val dz = a.tz - b.tz
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    private fun poseForwardAngleDeg(a: CameraPose4x4, b: CameraPose4x4): Float {
        val fa = a.forwardWorld()
        val fb = b.forwardWorld()
        val dot = (fa[0] * fb[0] + fa[1] * fb[1] + fa[2] * fb[2]).coerceIn(-1f, 1f)
        return Math.toDegrees(acos(dot.toDouble())).toFloat()
    }
}
