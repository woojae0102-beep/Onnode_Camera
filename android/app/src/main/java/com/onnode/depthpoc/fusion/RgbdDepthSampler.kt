package com.onnode.depthpoc.fusion

import com.onnode.depthpoc.corner.CornerOrderNormalizer
import com.onnode.depthpoc.corner.QuadCandidateEvaluator
import com.onnode.depthpoc.measure.MeasurementConfig
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.sqrt

/**
 * PHASE 8-B / 8-B.1 — Depth sampling inside the RGB-mapped box polygon.
 *
 * Safeguards:
 * - Erodes/shrinks the polygon inward ([SamplingParams.innerShrinkFactor]) to avoid edge bleed.
 * - Filters invalid Depth16 values (0, < minDepthMm, > maxDepthMm); distinguishes total
 *   invalid depth ([DepthSamplingStatus.INVALID_DEPTH]) from insufficient valid pixels.
 * - Compares interior depths against an outer background ring to detect floor/background bleed.
 * - Detects large bimodal depth discontinuities inside the ROI (background/multi-surface mix)
 *   even when the outer ring is partially clipped by image borders.
 * - Applies Median + MAD outlier rejection.
 *
 * All geometric/statistical thresholds are isolated in [SamplingParams] and marked as
 * synthetic defaults pending Galaxy real-device tuning ([DEVICE REQUIRED]).
 */
object RgbdDepthSampler {

    data class DepthSamplePixel(
        val u: Int,
        val v: Int,
        val depthMm: Int
    )

    /**
     * Configurable sampling thresholds.
     * Note: defaults are synthetic heuristic baselines — real-device calibration is REQUIRED.
     */
    data class SamplingParams(
        /** Inward polygon shrink ratio to suppress boundary depth bleed (unverified heuristic default). */
        val innerShrinkFactor: Float = 0.08f,
        /** Outer background ring inner scale relative to box polygon. */
        val outerRingInnerScale: Float = 1.12f,
        /** Outer background ring outer scale relative to box polygon. */
        val outerRingOuterScale: Float = 1.28f,
        /** Minimum valid samples in the outer ring required to invoke ring-vs-interior bleed check. */
        val minOuterRingSamples: Int = 16,
        /** Minimum separation (mm) between outer ring median and foreground p15 to treat ring as background. */
        val backgroundSeparationMm: Float = 250f,
        /** Tolerance (mm) to classify an interior pixel as matching exterior background median. */
        val backgroundMatchToleranceMm: Float = 120f,
        /** Minimum gap (mm) above foreground p15 for a pixel to count as background bleed. */
        val foregroundGapMinMm: Float = 220f,
        /** Maximum allowed fraction of interior pixels matching exterior background. */
        val maxBackgroundBleedRatio: Float = 0.35f,
        /** Minimum empty depth gap (mm) between sorted interior depth clusters to flag bimodal multi-surface mix. */
        val bimodalGapMm: Float = 350f,
        /** Maximum allowed fraction of interior pixels in a disconnected far cluster. */
        val maxBimodalSecondaryRatio: Float = 0.30f,
        /** Floor (mm) on Median+MAD inlier half-width so low-noise flat surfaces do not over-reject. */
        val madThresholdFloorMm: Float = 60f,
        /** MAD sigma multiplier (3.0 * 1.4826 * MAD). */
        val madScaleMultiplier: Float = 3.0f,
        val minValidPixels: Int = 40,
        val minValidRatio: Float = 0.30f,
        val maxOutlierRatio: Float = 0.45f,
        val minDepthMm: Int = MeasurementConfig.minDepthMm,
        val maxDepthMm: Int = MeasurementConfig.maxDepthMm
    )

    data class SamplingResult(
        val ok: Boolean,
        val status: DepthSamplingStatus,
        val inlierPixels: List<DepthSamplePixel>,
        val validPixelCount: Int,
        val invalidPixelCount: Int,
        val validRatio: Float = 0f,
        val outlierCount: Int,
        val outlierRatio: Float,
        val medianDepthMm: Float?,
        val depthStdDevMm: Float?,
        val depthSpanMm: Float? = null,
        val outerRingSampleCount: Int = 0,
        val backgroundBleedRatio: Float = 0f,
        val multiSurfaceDetected: Boolean = false,
        val reason: String?
    )

    fun sampleBoxRegion(
        depthCorners: List<Pair<Float, Float>>,
        depthMmRowMajor: ShortArray?,
        depthWidth: Int,
        depthHeight: Int,
        params: SamplingParams = SamplingParams()
    ): SamplingResult {
        if (depthMmRowMajor == null || depthWidth <= 0 || depthHeight <= 0 ||
            depthMmRowMajor.size < depthWidth * depthHeight
        ) {
            return SamplingResult(
                false, DepthSamplingStatus.DEPTH_UNAVAILABLE, emptyList(),
                0, 0, 0f, 0, 0f, null, null, null, 0, 0f, false, "depth buffer unavailable"
            )
        }
        if (depthCorners.size != 4) {
            return SamplingResult(
                false, DepthSamplingStatus.INVALID_REGION, emptyList(),
                0, 0, 0f, 0, 0f, null, null, null, 0, 0f, false, "need 4 depth corners"
            )
        }
        val ordered = CornerOrderNormalizer.normalize(depthCorners)
        if (!QuadCandidateEvaluator.isConvexQuad(ordered)) {
            return SamplingResult(
                false, DepthSamplingStatus.INVALID_REGION, emptyList(),
                0, 0, 0f, 0, 0f, null, null, null, 0, 0f, false, "non-convex depth ROI"
            )
        }

        val shrink = params.innerShrinkFactor.coerceIn(0f, 0.45f)
        val innerPoly = scalePolygonFromCentroid(ordered, 1f - shrink)
        val outerRingInner = scalePolygonFromCentroid(ordered, params.outerRingInnerScale)
        val outerRingOuter = scalePolygonFromCentroid(ordered, params.outerRingOuterScale)

        val minX = floor(innerPoly.minOf { it.first }).toInt().coerceIn(0, depthWidth - 1)
        val maxX = ceil(innerPoly.maxOf { it.first }).toInt().coerceIn(0, depthWidth - 1)
        val minY = floor(innerPoly.minOf { it.second }).toInt().coerceIn(0, depthHeight - 1)
        val maxY = ceil(innerPoly.maxOf { it.second }).toInt().coerceIn(0, depthHeight - 1)

        val rawValid = ArrayList<DepthSamplePixel>()
        var invalidCount = 0

        for (v in minY..maxY) {
            val row = v * depthWidth
            for (u in minX..maxX) {
                if (!pointInConvexQuad(u.toFloat(), v.toFloat(), innerPoly)) continue
                val mm = depthMmRowMajor[row + u].toInt() and 0xFFFF
                if (mm == 0 || mm < params.minDepthMm || mm > params.maxDepthMm) {
                    invalidCount++
                } else {
                    rawValid.add(DepthSamplePixel(u, v, mm))
                }
            }
        }

        val totalInside = rawValid.size + invalidCount
        if (totalInside == 0) {
            return SamplingResult(
                false, DepthSamplingStatus.INVALID_REGION, emptyList(),
                0, 0, 0f, 0, 0f, null, null, null, 0, 0f, false, "empty depth ROI"
            )
        }

        val validRatio = rawValid.size.toFloat() / totalInside.toFloat()
        if (rawValid.isEmpty()) {
            return SamplingResult(
                false, DepthSamplingStatus.INVALID_DEPTH, emptyList(),
                0, invalidCount, 0f, 0, 0f, null, null, null, 0, 0f, false,
                "all $invalidCount depth pixels inside ROI are invalid (0 or out of range)"
            )
        }
        if (rawValid.size < params.minValidPixels || validRatio < params.minValidRatio) {
            return SamplingResult(
                false, DepthSamplingStatus.INSUFFICIENT_DEPTH_PIXELS, emptyList(),
                rawValid.size, invalidCount, validRatio, 0, 0f, null, null, null, 0, 0f, false,
                "insufficient valid depth pixels (${rawValid.size}, ratio=${"%.2f".format(validRatio)})"
            )
        }

        val sortedAll = rawValid.map { it.depthMm }.sorted()
        val p10 = percentile(sortedAll, 0.10)
        val p15 = percentile(sortedAll, 0.15)
        val p90 = percentile(sortedAll, 0.90)
        val depthSpanMm = (p90 - p10).toFloat()

        // 1. Check exterior ring to detect background/floor bleed inside ROI
        val outerDepths = sampleOuterRingDepths(
            outerRingInner, outerRingOuter, depthMmRowMajor, depthWidth, depthHeight, params
        )
        var bgBleedRatio = 0f
        if (outerDepths.size >= params.minOuterRingSamples) {
            val bgMedian = medianInt(outerDepths)
            if (bgMedian - p15 >= params.backgroundSeparationMm) {
                val bgHits = rawValid.count {
                    abs(it.depthMm - bgMedian) <= params.backgroundMatchToleranceMm &&
                        (it.depthMm - p15) >= params.foregroundGapMinMm
                }
                bgBleedRatio = bgHits.toFloat() / rawValid.size.toFloat()
                if (bgBleedRatio > params.maxBackgroundBleedRatio) {
                    return SamplingResult(
                        false, DepthSamplingStatus.BACKGROUND_CONTAMINATED, emptyList(),
                        rawValid.size, invalidCount, validRatio, bgHits, bgBleedRatio,
                        medianInt(sortedAll), stdDevMm(sortedAll), depthSpanMm,
                        outerDepths.size, bgBleedRatio, true,
                        "background depth bleed inside ROI ratio=${"%.2f".format(bgBleedRatio)}"
                    )
                }
            }
        }

        // 2. Bimodal discontinuity check: detect disconnected far background/secondary surface
        // inside ROI even if outer ring is clipped or unavailable.
        val bimodal = detectBimodalDepthGap(sortedAll, params.bimodalGapMm)
        if (bimodal != null && bimodal.farClusterRatio > params.maxBimodalSecondaryRatio) {
            return SamplingResult(
                false, DepthSamplingStatus.BACKGROUND_CONTAMINATED, emptyList(),
                rawValid.size, invalidCount, validRatio, bimodal.farClusterCount, bimodal.farClusterRatio,
                medianInt(sortedAll), stdDevMm(sortedAll), depthSpanMm,
                outerDepths.size, max(bgBleedRatio, bimodal.farClusterRatio), true,
                "disconnected bimodal depth surface inside ROI (gap=${bimodal.gapMm}mm, farRatio=${"%.2f".format(bimodal.farClusterRatio)})"
            )
        }

        // 3. Median + MAD outlier rejection
        val med = medianInt(sortedAll)
        val absDevs = sortedAll.map { abs(it - med) }.sorted()
        val mad = medianFloat(absDevs)
        val threshold = max(params.madThresholdFloorMm, params.madScaleMultiplier * 1.4826f * mad)

        val inliers = ArrayList<DepthSamplePixel>(rawValid.size)
        var outliers = 0
        for (p in rawValid) {
            if (abs(p.depthMm - med) <= threshold) {
                inliers.add(p)
            } else {
                outliers++
            }
        }

        val outlierRatio = outliers.toFloat() / rawValid.size.toFloat()
        val inlierDepths = inliers.map { it.depthMm }.sorted()
        val finalMedian = if (inlierDepths.isNotEmpty()) medianInt(inlierDepths) else med
        val finalStd = if (inlierDepths.isNotEmpty()) stdDevMm(inlierDepths) else stdDevMm(sortedAll)

        if (outlierRatio > params.maxOutlierRatio) {
            return SamplingResult(
                false, DepthSamplingStatus.HIGH_OUTLIER_RATIO, inliers,
                rawValid.size, invalidCount, validRatio, outliers, outlierRatio,
                finalMedian, finalStd, depthSpanMm, outerDepths.size, bgBleedRatio,
                bimodal != null,
                "outlier ratio ${"%.2f".format(outlierRatio)} > ${params.maxOutlierRatio}"
            )
        }
        if (inliers.size < params.minValidPixels) {
            return SamplingResult(
                false, DepthSamplingStatus.INSUFFICIENT_DEPTH_PIXELS, inliers,
                rawValid.size, invalidCount, validRatio, outliers, outlierRatio,
                finalMedian, finalStd, depthSpanMm, outerDepths.size, bgBleedRatio,
                bimodal != null,
                "inliers after outlier filter (${inliers.size}) < ${params.minValidPixels}"
            )
        }

        return SamplingResult(
            ok = true,
            status = DepthSamplingStatus.SUFFICIENT,
            inlierPixels = inliers,
            validPixelCount = rawValid.size,
            invalidPixelCount = invalidCount,
            validRatio = validRatio,
            outlierCount = outliers,
            outlierRatio = outlierRatio,
            medianDepthMm = finalMedian,
            depthStdDevMm = finalStd,
            depthSpanMm = depthSpanMm,
            outerRingSampleCount = outerDepths.size,
            backgroundBleedRatio = bgBleedRatio,
            multiSurfaceDetected = bimodal != null,
            reason = null
        )
    }

    private data class BimodalGapInfo(
        val gapMm: Int,
        val farClusterCount: Int,
        val farClusterRatio: Float
    )

    /**
     * Finds the largest empty jump in sorted depth values; a continuous 3D box face/corner
     * transitions smoothly without a large empty gap, whereas background bleed leaves a clear gap.
     */
    private fun detectBimodalDepthGap(sorted: List<Int>, minGapMm: Float): BimodalGapInfo? {
        if (sorted.size < 20) return null
        var maxGap = 0
        var splitIdx = -1
        for (i in 0 until sorted.lastIndex) {
            val g = sorted[i + 1] - sorted[i]
            if (g > maxGap) {
                maxGap = g
                splitIdx = i + 1
            }
        }
        if (splitIdx <= 0 || maxGap < minGapMm) return null
        val nearCount = splitIdx
        val farCount = sorted.size - splitIdx
        if (nearCount < 10 || farCount < 10) return null
        return BimodalGapInfo(
            gapMm = maxGap,
            farClusterCount = farCount,
            farClusterRatio = farCount.toFloat() / sorted.size.toFloat()
        )
    }

    private fun sampleOuterRingDepths(
        ringInner: List<Pair<Float, Float>>,
        ringOuter: List<Pair<Float, Float>>,
        depthMm: ShortArray,
        w: Int,
        h: Int,
        params: SamplingParams
    ): List<Int> {
        val minX = floor(ringOuter.minOf { it.first }).toInt().coerceIn(0, w - 1)
        val maxX = ceil(ringOuter.maxOf { it.first }).toInt().coerceIn(0, w - 1)
        val minY = floor(ringOuter.minOf { it.second }).toInt().coerceIn(0, h - 1)
        val maxY = ceil(ringOuter.maxOf { it.second }).toInt().coerceIn(0, h - 1)
        val out = ArrayList<Int>()
        for (v in minY..maxY step 2) {
            val row = v * w
            for (u in minX..maxX step 2) {
                val uf = u.toFloat()
                val vf = v.toFloat()
                if (!pointInConvexQuad(uf, vf, ringOuter)) continue
                if (pointInConvexQuad(uf, vf, ringInner)) continue
                val mm = depthMm[row + u].toInt() and 0xFFFF
                if (mm in params.minDepthMm..params.maxDepthMm) {
                    out.add(mm)
                }
            }
        }
        return out.sorted()
    }

    private fun scalePolygonFromCentroid(
        poly: List<Pair<Float, Float>>,
        factor: Float
    ): List<Pair<Float, Float>> {
        val cx = poly.sumOf { it.first.toDouble() }.toFloat() / poly.size
        val cy = poly.sumOf { it.second.toDouble() }.toFloat() / poly.size
        return poly.map { (x, y) ->
            (cx + (x - cx) * factor) to (cy + (y - cy) * factor)
        }
    }

    private fun pointInConvexQuad(x: Float, y: Float, quad: List<Pair<Float, Float>>): Boolean {
        var pos = 0
        var neg = 0
        for (i in 0 until 4) {
            val a = quad[i]
            val b = quad[(i + 1) % 4]
            val cross = (b.first - a.first) * (y - a.second) - (b.second - a.second) * (x - a.first)
            if (cross > 0f) pos++ else if (cross < 0f) neg++
            if (pos > 0 && neg > 0) return false
        }
        return true
    }

    private fun percentile(sorted: List<Int>, q: Double): Int {
        if (sorted.isEmpty()) return 0
        val idx = (sorted.size * q).toInt().coerceIn(0, sorted.lastIndex)
        return sorted[idx]
    }

    private fun medianInt(sorted: List<Int>): Float {
        if (sorted.isEmpty()) return 0f
        val n = sorted.size
        return if (n % 2 == 1) sorted[n / 2].toFloat() else (sorted[n / 2 - 1] + sorted[n / 2]) * 0.5f
    }

    private fun medianFloat(sorted: List<Float>): Float {
        if (sorted.isEmpty()) return 0f
        val n = sorted.size
        return if (n % 2 == 1) sorted[n / 2] else (sorted[n / 2 - 1] + sorted[n / 2]) * 0.5f
    }

    private fun stdDevMm(values: List<Int>): Float {
        if (values.size < 2) return 0f
        val mean = values.average()
        val v = values.sumOf { (it - mean) * (it - mean) } / values.size
        return sqrt(v).toFloat()
    }
}
