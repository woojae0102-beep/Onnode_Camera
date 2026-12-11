package com.onnode.depthpoc.devicevalidation

import com.onnode.depthpoc.fusion.ArCoreTransformSample
import com.onnode.depthpoc.measure.MeasurementConfig
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

/**
 * PHASE 8-D — Diagnostic-only RGB-to-Depth coordinate alignment analyzer.
 *
 * Compares:
 * 1. ARCore `Frame.transformCoordinates2d(IMAGE_PIXELS -> TEXTURE_NORMALIZED)` scaled to Depth W×H.
 * 2. Pinhole Intrinsics ray projection (`imageIntrinsics` -> `textureIntrinsics`).
 *
 * Strict honesty rules:
 * - Similarity between the two mathematical methods does NOT prove real-world physical alignment.
 * - Physical reference point comparison is recorded separately ([PhysicalReferenceResult]);
 *   when absent, [physicallyVerified] remains false.
 * - Never falls back to naive ratio scaling when intrinsics/transform are unavailable.
 */
object DeviceRgbDepthAlignmentDiagnostic {

    data class PointMappingRecord(
        val label: String,
        val rgbU: Float,
        val rgbV: Float,
        val rgbInBounds: Boolean,
        val arcoreDepthU: Float?,
        val arcoreDepthV: Float?,
        val arcoreInBounds: Boolean,
        val intrinsicsDepthU: Float?,
        val intrinsicsDepthV: Float?,
        val intrinsicsInBounds: Boolean,
        val mappingDifferencePixels: Float?,
        val mappingMethodUsed: String,
        val failureReason: String?
    )

    data class PhysicalReferenceResult(
        val referenceLabel: String,
        val observedRgbU: Float,
        val observedRgbV: Float,
        val expectedDepthU: Float,
        val expectedDepthV: Float,
        val mappedDepthU: Float,
        val mappedDepthV: Float,
        val errorPixels: Float
    )

    data class AlignmentDiagnosticReport(
        val frameSequence: Long,
        val rgbResolution: String,
        val depthResolution: String,
        val pointRecords: List<PointMappingRecord>,
        val xAxisDirectionSame: Boolean?,
        val yAxisDirectionSame: Boolean?,
        val cropOffsetPx: Pair<Float, Float>?,
        val meanDifferencePixels: Float?,
        val maxDifferencePixels: Float?,
        val validMappingCount: Int,
        val invalidMappingCount: Int,
        val physicalReferenceChecks: List<PhysicalReferenceResult>,
        /** True ONLY when real physical reference points have been measured and verified externally. */
        val physicallyVerified: Boolean = false,
        val verificationTag: CaptureVerificationTag = CaptureVerificationTag.DEVICE_CAPTURED_UNVERIFIED,
        val failureReasons: List<String>
    )

    /**
     * Evaluates a set of RGB probe points (defaults to center + 4 quadrant probes when omitted)
     * against both ARCore 2D transform and Pinhole Intrinsics paths.
     */
    fun analyze(
        frame: CapturedDeviceFrame,
        probePoints: List<Triple<String, Float, Float>>? = null,
        physicalReferences: List<PhysicalReferenceResult> = emptyList()
    ): AlignmentDiagnosticReport {
        val rgbRes = frame.rgbResolution
        val depthRes = frame.depthResolution
        val rgbStr = rgbRes?.let { "${it.first}x${it.second}" } ?: "UNAVAILABLE"
        val depthStr = depthRes?.let { "${it.first}x${it.second}" } ?: "UNAVAILABLE"
        val failures = ArrayList<String>()

        if (rgbRes == null || depthRes == null ||
            rgbRes.first <= 0 || rgbRes.second <= 0 ||
            depthRes.first <= 0 || depthRes.second <= 0
        ) {
            failures.add("missing valid rgb or depth resolution")
            return AlignmentDiagnosticReport(
                frameSequence = frame.frameSequence,
                rgbResolution = rgbStr,
                depthResolution = depthStr,
                pointRecords = emptyList(),
                xAxisDirectionSame = null,
                yAxisDirectionSame = null,
                cropOffsetPx = null,
                meanDifferencePixels = null,
                maxDifferencePixels = null,
                validMappingCount = 0,
                invalidMappingCount = probePoints?.size ?: 0,
                physicalReferenceChecks = physicalReferences,
                physicallyVerified = false,
                failureReasons = failures
            )
        }

        val rw = rgbRes.first; val rh = rgbRes.second
        val dw = depthRes.first; val dh = depthRes.second
        val probes = probePoints ?: listOf(
            Triple("center", rw * 0.5f, rh * 0.5f),
            Triple("center_plus_x", rw * 0.75f, rh * 0.5f),
            Triple("center_plus_y", rw * 0.5f, rh * 0.75f),
            Triple("top_left_quad", rw * 0.25f, rh * 0.25f),
            Triple("bottom_right_quad", rw * 0.75f, rh * 0.75f)
        )

        val arSample = frame.arCoreTransformSample
        val kRgb = frame.imageIntrinsics.value?.takeIf { frame.imageIntrinsics.isAcquiredAndValid && it.isValid() }
        val kDepth = frame.textureIntrinsics.value?.takeIf { frame.textureIntrinsics.isAcquiredAndValid && it.isValid() }

        // Check aspect mismatch on intrinsics path (refuse silent ratio scaling)
        val intrinsicsUsable = if (kRgb != null && kDepth != null) {
            val rgbAsp = rw.toFloat() / rh
            val kRgbAsp = kRgb.imageWidth.toFloat() / kRgb.imageHeight
            val depAsp = dw.toFloat() / dh
            val kDepAsp = kDepth.imageWidth.toFloat() / kDepth.imageHeight
            val rgbMis = abs(rgbAsp - kRgbAsp) / kRgbAsp
            val depMis = abs(depAsp - kDepAsp) / kDepAsp
            if (rgbMis > MeasurementConfig.maxIntrinsicsAspectMismatch ||
                depMis > MeasurementConfig.maxIntrinsicsAspectMismatch
            ) {
                failures.add("intrinsics aspect mismatch rgb=${"%.3f".format(rgbMis)} depth=${"%.3f".format(depMis)}")
                false
            } else {
                true
            }
        } else {
            failures.add("missing valid imageIntrinsics or textureIntrinsics")
            false
        }

        if (arSample == null) {
            failures.add("ARCore transformCoordinates2d sample unavailable")
        }

        val records = ArrayList<PointMappingRecord>(probes.size)
        val diffs = ArrayList<Float>()
        var validCount = 0
        var invalidCount = 0

        for ((label, u, v) in probes) {
            val rgbInBounds = u.isFinite() && v.isFinite() && u >= 0f && u <= rw - 1f && v >= 0f && v <= rh - 1f
            if (!rgbInBounds) {
                invalidCount++
                records.add(
                    PointMappingRecord(
                        label, u, v, false, null, null, false, null, null, false, null,
                        "NONE", "rgb point out of bounds (${rw}x${rh})"
                    )
                )
                continue
            }

            val arPt = arSample?.let { evalArCoreSample(it, u, v, dw, dh) }
            val arIn = arPt != null && arPt.first.isFinite() && arPt.second.isFinite() &&
                arPt.first >= 0f && arPt.first <= dw - 1f && arPt.second >= 0f && arPt.second <= dh - 1f

            val intrPt = if (intrinsicsUsable && kRgb != null && kDepth != null) {
                evalIntrinsics(u, v, rw, rh, dw, dh, kRgb, kDepth)
            } else {
                null
            }
            val intrIn = intrPt != null && intrPt.first.isFinite() && intrPt.second.isFinite() &&
                intrPt.first >= 0f && intrPt.first <= dw - 1f && intrPt.second >= 0f && intrPt.second <= dh - 1f

            val diffPx = if (arPt != null && intrPt != null) {
                hypot(arPt.first - intrPt.first, arPt.second - intrPt.second)
            } else {
                null
            }
            if (diffPx != null && diffPx.isFinite()) diffs.add(diffPx)

            val anyValid = arIn || intrIn
            if (anyValid) validCount++ else invalidCount++
            val method = when {
                arPt != null && intrPt != null -> "BOTH(ARCORE_2D+PINHOLE_INTRINSICS)"
                arPt != null -> "ARCORE_2D"
                intrPt != null -> "PINHOLE_INTRINSICS"
                else -> "NONE"
            }
            val reason = when {
                arPt == null && intrPt == null -> "no valid coordinate transform available (refusing naive ratio)"
                !anyValid -> "mapped depth coordinate outside ${dw}x${dh}"
                else -> null
            }

            records.add(
                PointMappingRecord(
                    label = label,
                    rgbU = u,
                    rgbV = v,
                    rgbInBounds = true,
                    arcoreDepthU = arPt?.first,
                    arcoreDepthV = arPt?.second,
                    arcoreInBounds = arIn,
                    intrinsicsDepthU = intrPt?.first,
                    intrinsicsDepthV = intrPt?.second,
                    intrinsicsInBounds = intrIn,
                    mappingDifferencePixels = diffPx,
                    mappingMethodUsed = method,
                    failureReason = reason
                )
            )
        }

        // X/Y axis direction checks (does +u in RGB increase depth u? does +v in RGB increase depth v?)
        val axisCheck = evaluateAxisDirections(arSample, if (intrinsicsUsable) kRgb else null, if (intrinsicsUsable) kDepth else null, rw, rh, dw, dh)
        val cropOffset = arSample?.let {
            (it.texNormTopLeft.first * dw) to (it.texNormTopLeft.second * dh)
        }

        val meanDiff = if (diffs.isNotEmpty()) diffs.average().toFloat() else null
        val maxDiff = diffs.maxOrNull()

        return AlignmentDiagnosticReport(
            frameSequence = frame.frameSequence,
            rgbResolution = rgbStr,
            depthResolution = depthStr,
            pointRecords = records,
            xAxisDirectionSame = axisCheck.first,
            yAxisDirectionSame = axisCheck.second,
            cropOffsetPx = cropOffset,
            meanDifferencePixels = meanDiff,
            maxDifferencePixels = maxDiff,
            validMappingCount = validCount,
            invalidMappingCount = invalidCount,
            physicalReferenceChecks = physicalReferences,
            physicallyVerified = false, // Never auto-verified without external physical ground-truth sign-off
            failureReasons = failures
        )
    }

    private fun evalArCoreSample(
        s: ArCoreTransformSample,
        u: Float,
        v: Float,
        dw: Int,
        dh: Int
    ): Pair<Float, Float>? {
        if (s.imageWidth <= 0 || s.imageHeight <= 0) return null
        val nu = u / s.imageWidth.toFloat()
        val nv = v / s.imageHeight.toFloat()
        val duX = s.texNormTopRight.first - s.texNormTopLeft.first
        val duY = s.texNormTopRight.second - s.texNormTopLeft.second
        val dvX = s.texNormBottomLeft.first - s.texNormTopLeft.first
        val dvY = s.texNormBottomLeft.second - s.texNormTopLeft.second
        val tx = s.texNormTopLeft.first + duX * nu + dvX * nv
        val ty = s.texNormTopLeft.second + duY * nu + dvY * nv
        return (tx * dw) to (ty * dh)
    }

    private fun evalIntrinsics(
        u: Float,
        v: Float,
        rw: Int,
        rh: Int,
        dw: Int,
        dh: Int,
        kRgb: CapturedIntrinsics,
        kDepth: CapturedIntrinsics
    ): Pair<Float, Float> {
        val sxR = rw.toFloat() / kRgb.imageWidth
        val syR = rh.toFloat() / kRgb.imageHeight
        val sxD = dw.toFloat() / kDepth.imageWidth
        val syD = dh.toFloat() / kDepth.imageHeight
        val xn = (u - kRgb.cx * sxR) / (kRgb.fx * sxR)
        val yn = (v - kRgb.cy * syR) / (kRgb.fy * syR)
        return (xn * (kDepth.fx * sxD) + kDepth.cx * sxD) to (yn * (kDepth.fy * syD) + kDepth.cy * syD)
    }

    private fun evaluateAxisDirections(
        arSample: ArCoreTransformSample?,
        kRgb: CapturedIntrinsics?,
        kDepth: CapturedIntrinsics?,
        rw: Int,
        rh: Int,
        dw: Int,
        dh: Int
    ): Pair<Boolean?, Boolean?> {
        val p0 = when {
            arSample != null -> evalArCoreSample(arSample, rw * 0.5f, rh * 0.5f, dw, dh)
            kRgb != null && kDepth != null -> evalIntrinsics(rw * 0.5f, rh * 0.5f, rw, rh, dw, dh, kRgb, kDepth)
            else -> null
        } ?: return null to null
        val px = when {
            arSample != null -> evalArCoreSample(arSample, rw * 0.75f, rh * 0.5f, dw, dh)
            kRgb != null && kDepth != null -> evalIntrinsics(rw * 0.75f, rh * 0.5f, rw, rh, dw, dh, kRgb, kDepth)
            else -> null
        }
        val py = when {
            arSample != null -> evalArCoreSample(arSample, rw * 0.5f, rh * 0.75f, dw, dh)
            kRgb != null && kDepth != null -> evalIntrinsics(rw * 0.5f, rh * 0.75f, rw, rh, dw, dh, kRgb, kDepth)
            else -> null
        }
        val xSame = px?.let { it.first > p0.first }
        val ySame = py?.let { it.second > p0.second }
        return xSame to ySame
    }
}
