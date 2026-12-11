package com.onnode.depthpoc.measure

import com.google.ar.core.CameraIntrinsics
import com.google.ar.core.Frame
import com.google.ar.core.Pose
import kotlin.math.abs
import kotlin.math.min

/**
 * Metric point clouds from DEPTH16.
 *
 * ## Coordinate systems (documented)
 * 1. **Depth image pixels** (u,v): origin top-left, u→right, v→down.
 * 2. **ARCore camera-local**: +X right, +Y up, **-Z look direction**.
 *    Unproject (depth d in meters along optical axis magnitude):
 *    `X = (u - cx) * d / fx`
 *    `Y = (cy - v) * d / fy`   // flip v so image-down → camera -Y contribution via (cy-v)
 *    `Z = -d`                  // forward is -Z
 * 3. **World**: `Pose.transformPoint(cameraLocal)`.
 *
 * ## Intrinsics
 * Uses [Camera.getTextureIntrinsics] scaled to depth WxH because ARCore depth is
 * aligned with the GPU/texture aspect (Depth API guide / Raw Depth samples).
 * [Frame.transformCoordinates2d] is for CPU↔texture/view mapping; not required when
 * unprojecting depth pixels with depth-scaled texture intrinsics.
 */
object DepthPointCloudGenerator {

    data class ScaleResult(
        val intrinsics: CameraIntrinsicsMm?,
        val error: MeasurementStatus?
    )

    fun scaleIntrinsicsToDepth(
        intrinsics: CameraIntrinsics,
        depthWidth: Int,
        depthHeight: Int
    ): ScaleResult {
        if (depthWidth <= 0 || depthHeight <= 0) {
            return ScaleResult(null, MeasurementStatus.COORDINATE_MAPPING_FAILED)
        }
        val iw = intrinsics.imageDimensions[0]
        val ih = intrinsics.imageDimensions[1]
        if (iw <= 0 || ih <= 0) {
            return ScaleResult(null, MeasurementStatus.INTRINSICS_UNAVAILABLE)
        }
        val texAspect = iw.toFloat() / ih
        val depthAspect = depthWidth.toFloat() / depthHeight
        val aspectMismatch = abs(texAspect - depthAspect) / texAspect
        if (aspectMismatch > MeasurementConfig.maxIntrinsicsAspectMismatch) {
            // Likely crop / different framing — refuse silent wrong scale
            return ScaleResult(null, MeasurementStatus.COORDINATE_MAPPING_FAILED)
        }
        val sx = depthWidth.toFloat() / iw
        val sy = depthHeight.toFloat() / ih
        val K = CameraIntrinsicsMm(
            fx = intrinsics.focalLength[0] * sx,
            fy = intrinsics.focalLength[1] * sy,
            cx = intrinsics.principalPoint[0] * sx,
            cy = intrinsics.principalPoint[1] * sy,
            imageWidth = depthWidth,
            imageHeight = depthHeight,
            scaledToDepthImage = true,
            source = "textureIntrinsics",
            aspectMismatch = aspectMismatch
        )
        if (K.fx <= 0f || K.fy <= 0f) {
            return ScaleResult(null, MeasurementStatus.INTRINSICS_UNAVAILABLE)
        }
        return ScaleResult(K, null)
    }

    /**
     * ARCore camera-local unprojection. [depthMm] > 0 required.
     */
    fun unprojectDepthPixel(
        u: Int,
        v: Int,
        depthMm: Int,
        K: CameraIntrinsicsMm
    ): Point3f? {
        if (depthMm <= 0) return null
        if (K.fx == 0f || K.fy == 0f) return null
        val d = MeasurementConfig.mmToMeters(depthMm)
        val x = (u - K.cx) * d / K.fx
        val y = (K.cy - v) * d / K.fy
        val z = -d
        return Point3f(x, y, z, depthMm = depthMm, u = u, v = v)
    }

    fun cameraToWorld(local: Point3f, cameraPose: Pose, frameId: Long): Point3f {
        val out = FloatArray(3)
        cameraPose.transformPoint(floatArrayOf(local.x, local.y, local.z), 0, out, 0)
        return Point3f(
            out[0], out[1], out[2],
            depthMm = local.depthMm,
            frameId = frameId,
            u = local.u,
            v = local.v
        )
    }

    fun generateCameraLocal(
        grid: DepthGrid,
        K: CameraIntrinsicsMm,
        frameId: Long = 0L,
        sampleStep: Int = MeasurementConfig.depthSampleStep,
        maxPoints: Int = MeasurementConfig.maxPointsPerFrame
    ): List<Point3f> {
        val step = sampleStep.coerceAtLeast(1)
        val pts = ArrayList<Point3f>(min(maxPoints, grid.validCount / step + 1))
        var y = 0
        while (y < grid.height && pts.size < maxPoints) {
            var x = 0
            while (x < grid.width && pts.size < maxPoints) {
                val mm = grid.depthMm[y * grid.width + x].toInt() and 0xFFFF
                val p = unprojectDepthPixel(x, y, mm, K)
                if (p != null) pts.add(p.copy(frameId = frameId))
                x += step
            }
            y += step
        }
        return pts
    }

    /**
     * Validates optical-axis conventions used by unit tests / diagnostics.
     * Center pixel → near -Z; right of center → +X; above center (smaller v) → +Y.
     */
    fun validateCameraAxisConventions(K: CameraIntrinsicsMm, depthMm: Int = 1000): Boolean {
        val c = unprojectDepthPixel(K.cx.toInt(), K.cy.toInt(), depthMm, K) ?: return false
        val r = unprojectDepthPixel(K.cx.toInt() + 20, K.cy.toInt(), depthMm, K) ?: return false
        val up = unprojectDepthPixel(K.cx.toInt(), K.cy.toInt() - 20, depthMm, K) ?: return false
        if (c.z >= 0f) return false
        if (r.x <= c.x) return false
        if (up.y <= c.y) return false
        return true
    }

    /**
     * Unprojects [grid] with pose/intrinsics from [frame].
     * Caller must ensure [grid] was produced via acquireDepthImage16Bits on **this** [frame]
     * (same Session.update() instance) — this method does not re-verify Frame identity.
     */
    fun generateWorldFromFrame(
        frame: Frame,
        grid: DepthGrid,
        frameId: Long
    ): Triple<List<Point3f>, CameraIntrinsicsMm, MeasurementStatus?>? {
        return try {
            val cam = frame.camera
            val scaled = scaleIntrinsicsToDepth(cam.textureIntrinsics, grid.width, grid.height)
            if (scaled.intrinsics == null) {
                return Triple(emptyList(), CameraIntrinsicsMm(0f, 0f, 0f, 0f, 0, 0, false), scaled.error)
            }
            val K = scaled.intrinsics
            if (!validateCameraAxisConventions(K)) {
                return Triple(emptyList(), K, MeasurementStatus.CAMERA_AXIS_VALIDATION_FAILED)
            }
            val local = generateCameraLocal(grid, K, frameId)
            val pose = cam.pose
            val world = local.map { cameraToWorld(it, pose, frameId) }
            Triple(world, K, null)
        } catch (_: Exception) {
            null
        }
    }
}
