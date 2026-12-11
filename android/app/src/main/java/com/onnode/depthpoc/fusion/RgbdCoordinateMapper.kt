package com.onnode.depthpoc.fusion

import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import com.onnode.depthpoc.corner.DetectedCorner
import com.onnode.depthpoc.corner.QuadCandidateEvaluator
import com.onnode.depthpoc.corner.RgbImageAcquisition
import com.onnode.depthpoc.measure.MeasurementConfig
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

/**
 * PHASE 8-B / 8-B.1 — RGB-to-Depth coordinate mapping with dual-path comparison diagnostics.
 *
 * Does NOT assume RGB pixels == Depth pixels and does NOT blindly apply naive width/height ratio.
 *
 * Two independent mapping paths:
 * 1. **ARCore `Frame.transformCoordinates2d(IMAGE_PIXELS -> TEXTURE_NORMALIZED)`** scaled to Depth W×H:
 *    - Either pre-mapped corners (`arCoreMappedDepthCorners`) or an affine sample captured on the GL
 *      thread (`arCoreTransformSample`) with 4th-corner linearity residual validation.
 *    - Assumption note: `TEXTURE_NORMALIZED` represents GPU camera texture coordinates [0,1]x[0,1];
 *      scaling by (depthW, depthH) assumes ARCore Depth16 shares the GPU texture FOV/origin without
 *      additional undocumented crop or Y-flip. Real-device validation is REQUIRED.
 * 2. **Pinhole Intrinsics Ray Projection** (`Camera.imageIntrinsics` -> normalized ray ->
 *    Depth-scaled `Camera.textureIntrinsics`):
 *    - Preserves pinhole ray `(xn, yn, -1)` under shared optical center and negligible distortion
 *      differential. Real-device validation is REQUIRED.
 *
 * When both paths are available, both are evaluated and their pixel discrepancy
 * (`mappingDifferencePixels`, `maxMappingDifferencePixels`) is recorded in [CoordinateMappingComparison].
 * Until real-device alignment is measured, verification remains [MappingVerificationState.DEVICE_UNVERIFIED].
 */
object RgbdCoordinateMapper {

    const val DEFAULT_BOUNDARY_MARGIN_PX: Float = 2f
    const val MAX_AFFINE_LINEARITY_RESIDUAL_PX: Float = 1.5f
    const val MIN_MAPPED_QUAD_AREA_PX2: Float = 4f

    data class MappingResult(
        val ok: Boolean,
        val status: CoordinateMappingStatus,
        val depthCorners: List<Pair<Float, Float>>,
        val comparison: CoordinateMappingComparison,
        val boundaryClamped: Boolean = false,
        val reason: String?
    )

    /**
     * Live ARCore helper (GL thread): captures the 4-corner mapping from CPU `IMAGE_PIXELS`
     * to `TEXTURE_NORMALIZED` so off-thread workers can apply and verify ARCore 2D transform
     * without retaining a live [Frame].
     */
    fun captureArCoreTransformSample(
        frame: Frame,
        rgbWidth: Int,
        rgbHeight: Int
    ): ArCoreTransformSample? {
        if (rgbWidth <= 0 || rgbHeight <= 0) return null
        return try {
            val w = rgbWidth.toFloat()
            val h = rgbHeight.toFloat()
            val src = floatArrayOf(
                0f, 0f,
                w, 0f,
                0f, h,
                w, h
            )
            val dst = FloatArray(8)
            frame.transformCoordinates2d(
                Coordinates2d.IMAGE_PIXELS,
                src,
                Coordinates2d.TEXTURE_NORMALIZED,
                dst
            )
            if (dst.any { !it.isFinite() }) return null
            ArCoreTransformSample(
                imageWidth = rgbWidth,
                imageHeight = rgbHeight,
                texNormTopLeft = dst[0] to dst[1],
                texNormTopRight = dst[2] to dst[3],
                texNormBottomLeft = dst[4] to dst[5],
                texNormBottomRight = dst[6] to dst[7]
            )
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Live ARCore helper: directly transforms 4 RGB CPU image pixels (`IMAGE_PIXELS`) into
     * Depth16 grid coordinates via `Frame.transformCoordinates2d`.
     */
    fun mapCornersViaArCoreFrame(
        frame: Frame,
        rgbCorners: List<DetectedCorner>,
        depthWidth: Int,
        depthHeight: Int
    ): List<Pair<Float, Float>>? {
        if (rgbCorners.size != 4 || depthWidth <= 0 || depthHeight <= 0) return null
        return try {
            val src = FloatArray(8)
            for (i in 0 until 4) {
                src[i * 2] = rgbCorners[i].x
                src[i * 2 + 1] = rgbCorners[i].y
            }
            val dst = FloatArray(8)
            frame.transformCoordinates2d(
                Coordinates2d.IMAGE_PIXELS,
                src,
                Coordinates2d.TEXTURE_NORMALIZED,
                dst
            )
            if (dst.any { !it.isFinite() }) return null
            List(4) { i ->
                (dst[i * 2] * depthWidth) to (dst[i * 2 + 1] * depthHeight)
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Maps RGB corners through the captured GL-thread [ArCoreTransformSample] and verifies
     * affine linearity using the 4th image corner.
     */
    fun mapCornersViaTransformSample(
        sample: ArCoreTransformSample,
        rawRgbCorners: List<Pair<Float, Float>>,
        depthWidth: Int,
        depthHeight: Int
    ): Pair<List<Pair<Float, Float>>?, Float?> {
        if (sample.imageWidth <= 0 || sample.imageHeight <= 0 ||
            depthWidth <= 0 || depthHeight <= 0 || rawRgbCorners.size != 4
        ) {
            return null to null
        }
        val tl = sample.texNormTopLeft
        val tr = sample.texNormTopRight
        val bl = sample.texNormBottomLeft
        val br = sample.texNormBottomRight
        val duX = tr.first - tl.first
        val duY = tr.second - tl.second
        val dvX = bl.first - tl.first
        val dvY = bl.second - tl.second

        // Linearity check against 4th corner (W, H) in Depth pixel units
        val predBrX = tl.first + duX + dvX
        val predBrY = tl.second + duY + dvY
        val residualPx = hypot(
            (predBrX - br.first) * depthWidth,
            (predBrY - br.second) * depthHeight
        )
        if (!residualPx.isFinite() || residualPx > MAX_AFFINE_LINEARITY_RESIDUAL_PX) {
            return null to residualPx
        }

        val invW = 1f / sample.imageWidth.toFloat()
        val invH = 1f / sample.imageHeight.toFloat()
        val mapped = rawRgbCorners.map { (uRaw, vRaw) ->
            val nu = uRaw * invW
            val nv = vRaw * invH
            val tx = tl.first + duX * nu + dvX * nv
            val ty = tl.second + duY * nu + dvY * nv
            (tx * depthWidth) to (ty * depthHeight)
        }
        return mapped to residualPx
    }

    fun mapRgbCornersToDepth(
        rgbCorners: List<DetectedCorner>,
        packet: RgbDepthFramePacket,
        verificationState: MappingVerificationState = MappingVerificationState.DEVICE_UNVERIFIED,
        requireDeviceVerification: Boolean = false
    ): MappingResult {
        val rawInputPairs = rgbCorners.map { it.x to it.y }

        fun fail(
            status: CoordinateMappingStatus,
            reason: String,
            arcoreCoords: List<Pair<Float, Float>>? = null,
            intrCoords: List<Pair<Float, Float>>? = null,
            diffAvg: Float? = null,
            diffMax: Float? = null,
            linearityRes: Float? = null
        ): MappingResult {
            return MappingResult(
                ok = false,
                status = status,
                depthCorners = emptyList(),
                comparison = CoordinateMappingComparison(
                    rgbCornerCoordinates = rawInputPairs,
                    arcoreMappedCoordinates = arcoreCoords,
                    intrinsicsMappedCoordinates = intrCoords,
                    mappingDifferencePixels = diffAvg,
                    maxMappingDifferencePixels = diffMax,
                    verificationState = verificationState,
                    arcoreLinearityResidualPx = linearityRes,
                    mappingFailureReason = reason
                ),
                reason = reason
            )
        }

        if (rgbCorners.size != 4) {
            return fail(CoordinateMappingStatus.INVALID_CORNERS, "need 4 corners")
        }
        if (rgbCorners.any { !it.x.isFinite() || !it.y.isFinite() }) {
            return fail(CoordinateMappingStatus.INVALID_CORNERS, "non-finite rgb corners")
        }
        if (packet.rgbWidth <= 0 || packet.rgbHeight <= 0 ||
            packet.depthWidth <= 0 || packet.depthHeight <= 0
        ) {
            return fail(CoordinateMappingStatus.INVALID_CORNERS, "invalid image size")
        }

        // Validate and undo any RGB rotation/crop/scale transform first
        val t = packet.rgbTransform
        if (!isValidRgbTransform(t)) {
            return fail(
                CoordinateMappingStatus.INVALID_TRANSFORM,
                "invalid rgbTransform: scale=(${t.scaleX},${t.scaleY}) crop=(${t.cropLeft},${t.cropTop})"
            )
        }
        val rawRgbCorners = rgbCorners.map { c ->
            undoRgbTransform(c.x, c.y, packet.rgbWidth, packet.rgbHeight, t)
        }

        // Evaluate Path A: ARCore 2D Transform (pre-mapped OR affine sample)
        var arcoreLinearityResidual: Float? = null
        var arcoreFailureReason: String? = null
        val arcoreCoords: List<Pair<Float, Float>>? = when {
            packet.arCoreMappedDepthCorners != null && packet.arCoreMappedDepthCorners.size == 4 ->
                packet.arCoreMappedDepthCorners
            packet.arCoreTransformSample != null -> {
                val (pts, res) = mapCornersViaTransformSample(
                    packet.arCoreTransformSample, rawRgbCorners, packet.depthWidth, packet.depthHeight
                )
                arcoreLinearityResidual = res
                if (pts == null) {
                    arcoreFailureReason = "arcore transform non-linear residual=${res}px"
                }
                pts
            }
            else -> null
        }

        // Evaluate Path B: Pinhole Intrinsics Ray Projection
        val intrEval = evaluateIntrinsicsPath(rawRgbCorners, packet)

        // Compare both paths if both produced coordinates
        val (diffAvg, diffMax) = if (arcoreCoords != null && intrEval.coords != null) {
            computeCornerDifferencePx(arcoreCoords, intrEval.coords)
        } else {
            null to null
        }

        // Enforce strict device-verification gate when requested by caller
        if (requireDeviceVerification && verificationState == MappingVerificationState.DEVICE_UNVERIFIED) {
            return fail(
                CoordinateMappingStatus.DEVICE_UNVERIFIED,
                "coordinate mapping alignment is DEVICE_UNVERIFIED on target hardware",
                arcoreCoords = arcoreCoords,
                intrCoords = intrEval.coords,
                diffAvg = diffAvg,
                diffMax = diffMax,
                linearityRes = arcoreLinearityResidual
            )
        }

        // Select primary mapped coordinates (ARCore 2D preferred when valid; otherwise Pinhole Intrinsics)
        val (chosenCoords, chosenStatus) = when {
            arcoreCoords != null -> arcoreCoords to CoordinateMappingStatus.MAPPED_ARCORE_2D_TRANSFORM
            intrEval.coords != null -> intrEval.coords to CoordinateMappingStatus.MAPPED_INTRINSICS_RAY
            arcoreFailureReason != null -> return fail(
                CoordinateMappingStatus.NONLINEAR_TRANSFORM_RESIDUAL,
                arcoreFailureReason,
                arcoreCoords = null,
                intrCoords = null,
                linearityRes = arcoreLinearityResidual
            )
            else -> return fail(
                intrEval.failStatus ?: CoordinateMappingStatus.INTRINSICS_MISSING,
                intrEval.failReason ?: "no valid coordinate mapping path available",
                arcoreCoords = null,
                intrCoords = null,
                linearityRes = arcoreLinearityResidual
            )
        }

        val validated = validateDepthCorners(
            corners = chosenCoords,
            depthW = packet.depthWidth,
            depthH = packet.depthHeight,
            okStatus = chosenStatus,
            comparison = CoordinateMappingComparison(
                rgbCornerCoordinates = rawInputPairs,
                arcoreMappedCoordinates = arcoreCoords,
                intrinsicsMappedCoordinates = intrEval.coords,
                mappingDifferencePixels = diffAvg,
                maxMappingDifferencePixels = diffMax,
                verificationState = verificationState,
                arcoreLinearityResidualPx = arcoreLinearityResidual,
                mappingFailureReason = null
            )
        )
        return validated
    }

    private data class IntrinsicsEval(
        val coords: List<Pair<Float, Float>>?,
        val failStatus: CoordinateMappingStatus?,
        val failReason: String?
    )

    private fun evaluateIntrinsicsPath(
        rawRgbCorners: List<Pair<Float, Float>>,
        packet: RgbDepthFramePacket
    ): IntrinsicsEval {
        val kRgb = packet.rgbIntrinsics
        val kDepth = packet.depthIntrinsics
        if (kRgb == null || kDepth == null ||
            !kRgb.fx.isFinite() || !kRgb.fy.isFinite() || !kRgb.cx.isFinite() || !kRgb.cy.isFinite() ||
            !kDepth.fx.isFinite() || !kDepth.fy.isFinite() || !kDepth.cx.isFinite() || !kDepth.cy.isFinite() ||
            kRgb.fx <= 0f || kRgb.fy <= 0f || kDepth.fx <= 0f || kDepth.fy <= 0f ||
            kRgb.imageWidth <= 0 || kRgb.imageHeight <= 0 ||
            kDepth.imageWidth <= 0 || kDepth.imageHeight <= 0
        ) {
            return IntrinsicsEval(
                null,
                CoordinateMappingStatus.INTRINSICS_MISSING,
                "missing valid rgb/depth camera intrinsics — refusing naive ratio mapping"
            )
        }

        // Principal point sanity check (must lie inside sensor image bounds)
        if (kRgb.cx <= 0f || kRgb.cx >= kRgb.imageWidth || kRgb.cy <= 0f || kRgb.cy >= kRgb.imageHeight ||
            kDepth.cx <= 0f || kDepth.cx >= kDepth.imageWidth || kDepth.cy <= 0f || kDepth.cy >= kDepth.imageHeight
        ) {
            return IntrinsicsEval(
                null,
                CoordinateMappingStatus.INTRINSICS_MISSING,
                "principal point out of intrinsics image bounds"
            )
        }

        // Aspect ratio consistency check
        val rgbAspect = packet.rgbWidth.toFloat() / packet.rgbHeight.toFloat()
        val kRgbAspect = kRgb.imageWidth.toFloat() / kRgb.imageHeight.toFloat()
        if (abs(rgbAspect - kRgbAspect) / kRgbAspect > MeasurementConfig.maxIntrinsicsAspectMismatch) {
            return IntrinsicsEval(
                null,
                CoordinateMappingStatus.ASPECT_MISMATCH,
                "rgb intrinsics aspect mismatch (${"%.3f".format(rgbAspect)} vs ${"%.3f".format(kRgbAspect)})"
            )
        }
        val depthAspect = packet.depthWidth.toFloat() / packet.depthHeight.toFloat()
        val kDepthAspect = kDepth.imageWidth.toFloat() / kDepth.imageHeight.toFloat()
        if (abs(depthAspect - kDepthAspect) / kDepthAspect > MeasurementConfig.maxIntrinsicsAspectMismatch) {
            return IntrinsicsEval(
                null,
                CoordinateMappingStatus.ASPECT_MISMATCH,
                "depth intrinsics aspect mismatch (${"%.3f".format(depthAspect)} vs ${"%.3f".format(kDepthAspect)})"
            )
        }

        // Scale intrinsics cleanly to actual image sizes
        val sxRgb = packet.rgbWidth.toFloat() / kRgb.imageWidth.toFloat()
        val syRgb = packet.rgbHeight.toFloat() / kRgb.imageHeight.toFloat()
        val fxR = kRgb.fx * sxRgb
        val fyR = kRgb.fy * syRgb
        val cxR = kRgb.cx * sxRgb
        val cyR = kRgb.cy * syRgb

        val sxD = packet.depthWidth.toFloat() / kDepth.imageWidth.toFloat()
        val syD = packet.depthHeight.toFloat() / kDepth.imageHeight.toFloat()
        val fxD = kDepth.fx * sxD
        val fyD = kDepth.fy * syD
        val cxD = kDepth.cx * sxD
        val cyD = kDepth.cy * syD

        val mapped = rawRgbCorners.map { (uRaw, vRaw) ->
            // Normalized pinhole ray direction (X/d, -Y/d) with shared optical center:
            // X/d = (u - cx) / fx,  Y/d = (cy - v) / fy  =>  reprojection preserves ray identically.
            val xn = (uRaw - cxR) / fxR
            val yn = (vRaw - cyR) / fyR
            val uD = xn * fxD + cxD
            val vD = yn * fyD + cyD
            uD to vD
        }
        return IntrinsicsEval(mapped, null, null)
    }

    fun isValidRgbTransform(t: RgbImageTransformMeta): Boolean {
        return t.scaleX.isFinite() && t.scaleY.isFinite() &&
            t.scaleX > 0f && t.scaleY > 0f &&
            t.cropLeft.isFinite() && t.cropTop.isFinite() &&
            t.cropLeft >= 0f && t.cropTop >= 0f
    }

    /**
     * Converts coordinates from rotated/cropped RGB view space back to raw sensor RGB image pixels.
     */
    fun undoRgbTransform(
        x: Float,
        y: Float,
        rawW: Int,
        rawH: Int,
        transform: RgbImageTransformMeta
    ): Pair<Float, Float> {
        val ux = (x / transform.scaleX) + transform.cropLeft
        val uy = (y / transform.scaleY) + transform.cropTop
        return when (RgbImageAcquisition.normalizeRotation(transform.rotationDegrees)) {
            90 -> uy to (rawH - 1f - ux)
            180 -> (rawW - 1f - ux) to (rawH - 1f - uy)
            270 -> (rawW - 1f - uy) to ux
            else -> ux to uy
        }
    }

    fun computeCornerDifferencePx(
        a: List<Pair<Float, Float>>,
        b: List<Pair<Float, Float>>
    ): Pair<Float, Float> {
        if (a.size != b.size || a.isEmpty()) return Float.NaN to Float.NaN
        var sum = 0f
        var maxD = 0f
        for (i in a.indices) {
            val d = hypot(a[i].first - b[i].first, a[i].second - b[i].second)
            sum += d
            maxD = max(maxD, d)
        }
        return (sum / a.size) to maxD
    }

    private fun validateDepthCorners(
        corners: List<Pair<Float, Float>>,
        depthW: Int,
        depthH: Int,
        okStatus: CoordinateMappingStatus,
        comparison: CoordinateMappingComparison
    ): MappingResult {
        if (corners.any { !it.first.isFinite() || !it.second.isFinite() }) {
            val reason = "non-finite depth corners"
            return MappingResult(
                false, CoordinateMappingStatus.INVALID_CORNERS, emptyList(),
                comparison.copy(mappingFailureReason = reason), false, reason
            )
        }
        val margin = DEFAULT_BOUNDARY_MARGIN_PX
        val outOfBounds = corners.any { (u, v) ->
            u < -margin || v < -margin || u > depthW - 1 + margin || v > depthH - 1 + margin
        }
        if (outOfBounds) {
            val reason = "mapped corners fall outside depth grid ${depthW}x${depthH}"
            return MappingResult(
                false, CoordinateMappingStatus.OUT_OF_BOUNDS, corners,
                comparison.copy(mappingFailureReason = reason), false, reason
            )
        }
        var clampedAny = false
        val clamped = corners.map { (u, v) ->
            val cu = u.coerceIn(0f, (depthW - 1).toFloat())
            val cv = v.coerceIn(0f, (depthH - 1).toFloat())
            if (cu != u || cv != v) clampedAny = true
            cu to cv
        }
        if (QuadCandidateEvaluator.polygonArea(clamped) < MIN_MAPPED_QUAD_AREA_PX2) {
            val reason = "mapped depth quad collapsed after clamping (area < ${MIN_MAPPED_QUAD_AREA_PX2}px²)"
            return MappingResult(
                false, CoordinateMappingStatus.OUT_OF_BOUNDS, clamped,
                comparison.copy(mappingFailureReason = reason), clampedAny, reason
            )
        }
        return MappingResult(true, okStatus, clamped, comparison, clampedAny, null)
    }
}
