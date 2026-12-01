package com.onnode.depthpoc.measure

import kotlin.math.abs

data class BoxDimensions(
    val widthMm: Float,
    val lengthMm: Float,
    val heightMm: Float,
    val cbm: Double,
    val heightAxisResolved: Boolean,
    val orientationNote: String,
    val extentsM: FloatArray
)

object BoxDimensionCalculator {

    private const val UP_ALIGN_MIN = 0.65f

    /**
     * Maps OBB extents to W/L/H.
     * If height cannot be resolved via world +Y, returns null dimensions path via
     * [heightAxisResolved]=false — caller must NOT finalize numbers.
     */
    fun fromObb(obb: OrientedBox): BoxDimensions {
        val axes = arrayOf(obb.axis0, obb.axis1, obb.axis2)
        val extents = floatArrayOf(obb.extent0M, obb.extent1M, obb.extent2M)
        var heightIdx = -1
        var bestAlign = 0f
        for (i in 0..2) {
            val align = abs(axes[i][1])
            if (align > bestAlign) {
                bestAlign = align
                heightIdx = i
            }
        }
        val heightResolved = bestAlign >= UP_ALIGN_MIN && heightIdx >= 0
        if (!heightResolved) {
            return BoxDimensions(
                widthMm = 0f,
                lengthMm = 0f,
                heightMm = 0f,
                cbm = 0.0,
                heightAxisResolved = false,
                orientationNote = "HEIGHT_AXIS_UNRESOLVED: no OBB axis aligned with world +Y (≥$UP_ALIGN_MIN)",
                extentsM = extents
            )
        }
        val hM = extents[heightIdx]
        val other = ArrayList<Float>(2)
        for (i in 0..2) if (i != heightIdx) other.add(extents[i])
        other.sort()
        val wM = other[0]
        val lM = other[1]
        return BoxDimensions(
            widthMm = MeasurementConfig.metersToMm(wM),
            lengthMm = MeasurementConfig.metersToMm(lM),
            heightMm = MeasurementConfig.metersToMm(hM),
            cbm = wM.toDouble() * lM.toDouble() * hM.toDouble(),
            heightAxisResolved = true,
            orientationNote = "H = axis most aligned with world +Y; L >= W among remaining",
            extentsM = extents
        )
    }

    fun cbmFromMm(wMm: Float, lMm: Float, hMm: Float): Double =
        (wMm.toDouble() * lMm.toDouble() * hMm.toDouble()) / 1_000_000_000.0
}
