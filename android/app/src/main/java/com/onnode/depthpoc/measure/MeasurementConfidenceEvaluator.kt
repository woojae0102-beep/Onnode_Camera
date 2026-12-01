package com.onnode.depthpoc.measure

data class ConfidenceBreakdown(
    val score: Float,
    val components: Map<String, Float>,
    val notes: String
)

/**
 * Internal measurement *quality* score — NOT physical accuracy / error rate.
 * [wCoverage] maps to surface-coverage score (not height).
 */
object MeasurementConfidenceEvaluator {

    fun evaluate(
        validDepthRatio: Float,
        pointCount: Int,
        segmentationQuality: Float,
        planeCount: Int,
        orthoScore: Float,
        frameCount: Int,
        dimensionCv: Float,
        heightResolved: Boolean,
        surfaceCoverageScore: Float = orthoScore
    ): ConfidenceBreakdown {
        val cfg = MeasurementConfig
        val cDepth = validDepthRatio.coerceIn(0f, 1f)
        val cPts = (pointCount / 2000f).coerceIn(0f, 1f)
        val cSeg = segmentationQuality.coerceIn(0f, 1f)
        val cPlanes = (planeCount / 3f).coerceIn(0f, 1f)
        val cOrtho = orthoScore.coerceIn(0f, 1f)
        val cFrames = (frameCount / cfg.minFramesForMeasurement.toFloat()).coerceIn(0f, 1f)
        val cStable = (1f - (dimensionCv / cfg.maxDimensionCv).coerceIn(0f, 1f))
        val cCoverage = surfaceCoverageScore.coerceIn(0f, 1f)
        val cHeight = if (heightResolved) 1f else 0.4f

        // Height is diagnostic only here — hard-gated before READY. Do not remap wCoverage→height.
        val weighted = listOf(
            cfg.wValidDepthRatio to cDepth,
            cfg.wPointCount to cPts,
            cfg.wSegmentation to cSeg,
            cfg.wPlanes to cPlanes,
            cfg.wOrtho to cOrtho,
            cfg.wMultiFrame to cFrames,
            cfg.wStability to cStable,
            cfg.wCoverage to cCoverage
        )
        val wSum = weighted.sumOf { it.first.toDouble() }.toFloat().coerceAtLeast(1e-6f)
        val score = weighted.sumOf { (w, v) -> (w * v).toDouble() }.toFloat() / wSum

        return ConfidenceBreakdown(
            score = score.coerceIn(0f, 1f),
            components = mapOf(
                "valid_depth_ratio" to cDepth,
                "point_count" to cPts,
                "segmentation" to cSeg,
                "planes" to cPlanes,
                "orthogonality" to cOrtho,
                "multi_frame" to cFrames,
                "stability" to cStable,
                "surface_coverage" to cCoverage,
                "height_axis" to cHeight
            ),
            notes = "Algorithm quality score only — not mm accuracy. wCoverage=surface coverage."
        )
    }
}
