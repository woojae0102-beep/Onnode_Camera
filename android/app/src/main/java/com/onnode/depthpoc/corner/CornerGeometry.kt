package com.onnode.depthpoc.corner

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Shared geometry utilities used by both the OpenCV and pure-Kotlin corner detection backends:
 * - Clockwise corner ordering (TL → TR → BR → BL)
 * - Strict geometric & visual candidate evaluation
 * - RGB image space → display view coordinate mapping with rotation & aspect-fill scaling
 */
object CornerOrderNormalizer {

    /**
     * Normalizes 4 corners into consistent clockwise order:
     * index 0 = Top-Left, 1 = Top-Right, 2 = Bottom-Right, 3 = Bottom-Left
     * in image coordinates (+X right, +Y down).
     */
    fun normalize(points: List<Pair<Float, Float>>): List<Pair<Float, Float>> {
        require(points.size == 4) { "Expected 4 corners, got ${points.size}" }
        val cx = points.sumOf { it.first.toDouble() } / 4.0
        val cy = points.sumOf { it.second.toDouble() } / 4.0

        // In screen coordinates (+x right, +y down), increasing atan2(y-cy, x-cx) is clockwise.
        val cw = points.sortedBy { atan2((it.second - cy), (it.first - cx)) }

        // Start from Top-Left (minimum x + y)
        var tlIdx = 0
        var minSum = Float.MAX_VALUE
        for (i in 0 until 4) {
            val s = cw[i].first + cw[i].second
            if (s < minSum) {
                minSum = s
                tlIdx = i
            }
        }
        return List(4) { i -> cw[(tlIdx + i) % 4] }
    }
}

object QuadCandidateEvaluator {

    data class EvalParams(
        val minAreaRatio: Double = 0.03,
        val maxAreaRatio: Double = 0.85,
        val minSideFraction: Float = 0.08f,
        val maxAspectRatio: Float = 4.5f,
        val minOppositeSideRatio: Float = 0.45f,
        val minAngleDeg: Float = 55f,
        val maxAngleDeg: Float = 125f,
        val minEdgeSupport: Float = 0.45f,
        val minStraightness: Float = 0.55f,
        val minAreaFidelity: Float = 0.78f,
        val minConfidence: Float = 0.50f
    )

    data class EvalOutcome(
        val accepted: Boolean,
        val rectangle: DetectedRectangle?,
        val rejectionReason: String?
    )

    fun evaluate(
        rawCorners: List<Pair<Float, Float>>,
        contourPoints: List<Pair<Float, Float>>,
        contourArea: Double,
        edgeMap: BooleanArray,
        luma: ByteArray,
        imageWidth: Int,
        imageHeight: Int,
        scaleToOriginal: Float,
        sourceFrameTimestamp: Long,
        imageTimestampNs: Long,
        origWidth: Int,
        origHeight: Int,
        rotationDegrees: Int,
        params: EvalParams = EvalParams()
    ): EvalOutcome {
        if (rawCorners.size != 4) {
            return EvalOutcome(false, null, "not_4_corners")
        }
        val ordered = CornerOrderNormalizer.normalize(rawCorners)

        // 1. Convexity check (all cross products same sign)
        if (!isConvexQuad(ordered)) {
            return EvalOutcome(false, null, "non_convex_quad")
        }

        // 2. Area ratio check
        val quadArea = polygonArea(ordered)
        val imgArea = imageWidth.toDouble() * imageHeight.toDouble()
        if (imgArea <= 0.0 || quadArea <= 0.0) {
            return EvalOutcome(false, null, "zero_area")
        }
        val areaRatio = quadArea / imgArea
        if (areaRatio < params.minAreaRatio) {
            return EvalOutcome(false, null, "area_too_small(${"%.3f".format(areaRatio)})")
        }
        if (areaRatio > params.maxAreaRatio) {
            return EvalOutcome(false, null, "area_too_large(${"%.3f".format(areaRatio)})")
        }

        // 3. Contour-to-quad area fidelity (rejects circles / curved blobs approximated by 4 pts)
        if (contourArea > 0.0) {
            val fidelity = min(contourArea, quadArea) / max(contourArea, quadArea)
            if (fidelity < params.minAreaFidelity) {
                return EvalOutcome(false, null, "non_rect_shape_fidelity(${"%.2f".format(fidelity)})")
            }
        }

        // 4. Side lengths & distances between corners
        val sides = FloatArray(4) { i ->
            val a = ordered[i]
            val b = ordered[(i + 1) % 4]
            hypot(b.first - a.first, b.second - a.second)
        }
        val minDim = min(imageWidth, imageHeight).toFloat()
        val minSide = sides.minOrNull() ?: 0f
        val maxSide = sides.maxOrNull() ?: 0f
        if (minSide < minDim * params.minSideFraction) {
            return EvalOutcome(false, null, "side_too_short")
        }
        if (minSide <= 1e-3f || (maxSide / minSide) > params.maxAspectRatio) {
            return EvalOutcome(false, null, "aspect_ratio_extreme")
        }
        val oppRatio0 = min(sides[0], sides[2]) / max(sides[0], sides[2]).coerceAtLeast(1e-3f)
        val oppRatio1 = min(sides[1], sides[3]) / max(sides[1], sides[3]).coerceAtLeast(1e-3f)
        if (min(oppRatio0, oppRatio1) < params.minOppositeSideRatio) {
            return EvalOutcome(false, null, "opposite_sides_unbalanced")
        }

        // 5. Interior angles consistency (box face perspective should stay near 90 deg)
        val angles = FloatArray(4) { i ->
            val prev = ordered[(i + 3) % 4]
            val curr = ordered[i]
            val next = ordered[(i + 1) % 4]
            interiorAngleDeg(prev, curr, next)
        }
        for (a in angles) {
            if (a < params.minAngleDeg || a > params.maxAngleDeg) {
                return EvalOutcome(false, null, "angle_out_of_range(${"%.1f".format(a)})")
            }
        }
        val angleDevMean = angles.map { abs(it - 90f) }.average().toFloat()
        val angleScore = (1f - angleDevMean / 45f).coerceIn(0f, 1f)

        // 6. Straightness (contour points proximity to the 4 quad edges)
        val straightness = computeStraightness(contourPoints, ordered, minDim)
        if (straightness < params.minStraightness) {
            return EvalOutcome(false, null, "edges_not_straight(${"%.2f".format(straightness)})")
        }

        // 7. Edge support / continuity along the 4 sides on the Canny edge map
        val edgeSupport = computeEdgeSupport(ordered, edgeMap, imageWidth, imageHeight)
        if (edgeSupport < params.minEdgeSupport) {
            return EvalOutcome(false, null, "weak_edge_support(${"%.2f".format(edgeSupport)})")
        }

        // 8. Visual contrast across boundary (distinguishes real box face vs flat/noisy patch)
        val boundaryContrast = computeBoundaryContrast(ordered, luma, imageWidth, imageHeight)
        if (boundaryContrast < 10f) {
            return EvalOutcome(false, null, "low_boundary_contrast(${"%.1f".format(boundaryContrast)})")
        }
        val contrastScore = (boundaryContrast / 60f).coerceIn(0f, 1f)

        // 9. Image position score (penalize quads hugging all borders like a frame artifact)
        val borderMargin = minDim * 0.02f
        val borderCorners = ordered.count { (x, y) ->
            x < borderMargin || y < borderMargin ||
                x > imageWidth - borderMargin || y > imageHeight - borderMargin
        }
        if (borderCorners >= 4) {
            return EvalOutcome(false, null, "image_border_artifact")
        }
        val posScore = (1f - borderCorners * 0.15f).coerceIn(0.4f, 1f)

        // Area preference: favor substantial box faces over small internal labels/stickers
        val areaScore = ((areaRatio - params.minAreaRatio) / 0.35).toFloat().coerceIn(0.2f, 1f)

        val confidence = (
            0.28f * edgeSupport +
                0.22f * angleScore +
                0.18f * straightness +
                0.14f * contrastScore +
                0.10f * areaScore +
                0.08f * posScore
            ).coerceIn(0f, 1f)

        if (confidence < params.minConfidence) {
            return EvalOutcome(false, null, "low_confidence(${"%.2f".format(confidence)})")
        }

        val perCornerConf = (0.5f * edgeSupport + 0.5f * angleScore).coerceIn(0f, 1f)
        val scaledCorners = ordered.map { (x, y) ->
            DetectedCorner(
                x = (x * scaleToOriginal).coerceIn(0f, (origWidth - 1).coerceAtLeast(0).toFloat()),
                y = (y * scaleToOriginal).coerceIn(0f, (origHeight - 1).coerceAtLeast(0).toFloat()),
                confidence = perCornerConf
            )
        }
        val origArea = quadArea * scaleToOriginal.toDouble() * scaleToOriginal.toDouble()
        val rect = DetectedRectangle(
            corners = scaledCorners,
            confidence = confidence,
            boundingArea = origArea,
            sourceFrameTimestamp = sourceFrameTimestamp,
            imageTimestampNs = imageTimestampNs,
            imageWidth = origWidth,
            imageHeight = origHeight,
            rotationDegrees = rotationDegrees,
            edgeSupportRatio = edgeSupport,
            angleConsistency = angleScore,
            straightnessScore = straightness
        )
        return EvalOutcome(true, rect, null)
    }

    fun isConvexQuad(pts: List<Pair<Float, Float>>): Boolean {
        if (pts.size != 4) return false
        var sign = 0
        for (i in 0 until 4) {
            val a = pts[i]
            val b = pts[(i + 1) % 4]
            val c = pts[(i + 2) % 4]
            val cross = (b.first - a.first) * (c.second - b.second) -
                (b.second - a.second) * (c.first - b.first)
            if (abs(cross) < 1e-4f) return false
            val s = if (cross > 0f) 1 else -1
            if (sign == 0) sign = s else if (sign != s) return false
        }
        return true
    }

    fun polygonArea(pts: List<Pair<Float, Float>>): Double {
        var sum = 0.0
        val n = pts.size
        for (i in 0 until n) {
            val a = pts[i]
            val b = pts[(i + 1) % n]
            sum += a.first.toDouble() * b.second.toDouble() - b.first.toDouble() * a.second.toDouble()
        }
        return abs(sum) * 0.5
    }

    private fun interiorAngleDeg(
        prev: Pair<Float, Float>,
        curr: Pair<Float, Float>,
        next: Pair<Float, Float>
    ): Float {
        val v1x = prev.first - curr.first
        val v1y = prev.second - curr.second
        val v2x = next.first - curr.first
        val v2y = next.second - curr.second
        val denom = (hypot(v1x, v1y) * hypot(v2x, v2y)).coerceAtLeast(1e-6f)
        val cosA = ((v1x * v2x + v1y * v2y) / denom).coerceIn(-1f, 1f)
        return (acos(cosA.toDouble()) * 180.0 / PI).toFloat()
    }

    private fun computeStraightness(
        contour: List<Pair<Float, Float>>,
        quad: List<Pair<Float, Float>>,
        minDim: Float
    ): Float {
        if (contour.isEmpty()) return 0.75f
        var distSum = 0.0
        for (p in contour) {
            var best = Float.MAX_VALUE
            for (i in 0 until 4) {
                val d = pointToSegmentDist(p, quad[i], quad[(i + 1) % 4])
                if (d < best) best = d
            }
            distSum += best
        }
        val meanDist = (distSum / contour.size).toFloat()
        val tol = (minDim * 0.03f).coerceAtLeast(2f)
        return (1f - meanDist / tol).coerceIn(0f, 1f)
    }

    private fun pointToSegmentDist(
        p: Pair<Float, Float>,
        a: Pair<Float, Float>,
        b: Pair<Float, Float>
    ): Float {
        val abx = b.first - a.first
        val aby = b.second - a.second
        val lenSq = abx * abx + aby * aby
        if (lenSq < 1e-6f) return hypot(p.first - a.first, p.second - a.second)
        val t = (((p.first - a.first) * abx + (p.second - a.second) * aby) / lenSq).coerceIn(0f, 1f)
        val projX = a.first + t * abx
        val projY = a.second + t * aby
        return hypot(p.first - projX, p.second - projY)
    }

    private fun computeEdgeSupport(
        quad: List<Pair<Float, Float>>,
        edgeMap: BooleanArray,
        w: Int,
        h: Int
    ): Float {
        var totalSamples = 0
        var hitSamples = 0
        val searchRadius = 2
        for (i in 0 until 4) {
            val a = quad[i]
            val b = quad[(i + 1) % 4]
            val len = hypot(b.first - a.first, b.second - a.second)
            val steps = (len / 3f).toInt().coerceIn(8, 60)
            for (s in 1 until steps) {
                val t = s.toFloat() / steps
                val px = (a.first + t * (b.first - a.first)).toInt()
                val py = (a.second + t * (b.second - a.second)).toInt()
                totalSamples++
                var found = false
                loop@ for (dy in -searchRadius..searchRadius) {
                    val ny = py + dy
                    if (ny < 0 || ny >= h) continue
                    for (dx in -searchRadius..searchRadius) {
                        val nx = px + dx
                        if (nx < 0 || nx >= w) continue
                        if (edgeMap[ny * w + nx]) {
                            found = true
                            break@loop
                        }
                    }
                }
                if (found) hitSamples++
            }
        }
        return if (totalSamples == 0) 0f else hitSamples.toFloat() / totalSamples
    }

    private fun computeBoundaryContrast(
        quad: List<Pair<Float, Float>>,
        luma: ByteArray,
        w: Int,
        h: Int
    ): Float {
        val cx = quad.sumOf { it.first.toDouble() }.toFloat() / 4f
        val cy = quad.sumOf { it.second.toDouble() }.toFloat() / 4f
        var diffSum = 0.0
        var count = 0
        val offset = 4f
        for (i in 0 until 4) {
            val a = quad[i]
            val b = quad[(i + 1) % 4]
            val mx = (a.first + b.first) * 0.5f
            val my = (a.second + b.second) * 0.5f
            val dx = mx - cx
            val dy = my - cy
            val norm = hypot(dx, dy).coerceAtLeast(1e-3f)
            val nx = dx / norm
            val ny = dy / norm
            for (f in floatArrayOf(0.25f, 0.5f, 0.75f)) {
                val px = a.first + f * (b.first - a.first)
                val py = a.second + f * (b.second - a.second)
                val ix = (px - nx * offset).toInt().coerceIn(0, w - 1)
                val iy = (py - ny * offset).toInt().coerceIn(0, h - 1)
                val ox = (px + nx * offset).toInt().coerceIn(0, w - 1)
                val oy = (py + ny * offset).toInt().coerceIn(0, h - 1)
                val inVal = luma[iy * w + ix].toInt() and 0xFF
                val outVal = luma[oy * w + ox].toInt() and 0xFF
                diffSum += abs(inVal - outVal)
                count++
            }
        }
        return if (count == 0) 0f else (diffSum / count).toFloat()
    }
}

/**
 * Maps coordinates in original RGB image space to Android View display space,
 * handling sensor/display rotation (0, 90, 180, 270) and center-crop aspect fill
 * matching ARCore's camera background preview.
 */
object RgbCoordinateMapper {

    fun imageToView(
        imgX: Float,
        imgY: Float,
        imgWidth: Int,
        imgHeight: Int,
        rotationDegrees: Int,
        viewWidth: Int,
        viewHeight: Int
    ): Pair<Float, Float> {
        if (imgWidth <= 0 || imgHeight <= 0 || viewWidth <= 0 || viewHeight <= 0) {
            return 0f to 0f
        }
        val rot = RgbImageAcquisition.normalizeRotation(rotationDegrees)
        val (rx, ry, rw, rh) = when (rot) {
            90 -> Quad(imgHeight - 1f - imgY, imgX, imgHeight.toFloat(), imgWidth.toFloat())
            180 -> Quad(imgWidth - 1f - imgX, imgHeight - 1f - imgY, imgWidth.toFloat(), imgHeight.toFloat())
            270 -> Quad(imgY, imgWidth - 1f - imgX, imgHeight.toFloat(), imgWidth.toFloat())
            else -> Quad(imgX, imgY, imgWidth.toFloat(), imgHeight.toFloat())
        }

        // Center-crop (aspect-fill) scaling consistent with full-screen camera preview
        val scale = max(viewWidth.toFloat() / rw, viewHeight.toFloat() / rh)
        val scaledW = rw * scale
        val scaledH = rh * scale
        val offsetX = (viewWidth - scaledW) * 0.5f
        val offsetY = (viewHeight - scaledH) * 0.5f
        return (rx * scale + offsetX) to (ry * scale + offsetY)
    }

    private data class Quad(val x: Float, val y: Float, val w: Float, val h: Float)
}
