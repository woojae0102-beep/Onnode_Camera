package com.onnode.depthpoc.measure

import kotlin.math.min

/**
 * Filters DEPTH16 mm grids. Does not invent depth values.
 */
object DepthFilter {

    fun filterGrid(
        width: Int,
        height: Int,
        depthMm: ShortArray,
        minMm: Int = MeasurementConfig.minDepthMm,
        maxMm: Int = MeasurementConfig.maxDepthMm,
        applyMedian3: Boolean = true
    ): DepthGrid {
        require(depthMm.size >= width * height)
        val out = ShortArray(width * height)
        var valid = 0
        for (i in 0 until width * height) {
            val v = depthMm[i].toInt() and 0xFFFF
            out[i] = if (v in (minMm + 1)..maxMm) v.toShort() else 0
            if (out[i].toInt() != 0) valid++
        }
        if (applyMedian3 && width >= 3 && height >= 3) {
            medianFilter3x3InPlace(width, height, out)
            valid = out.count { (it.toInt() and 0xFFFF) > 0 }
        }
        val total = width * height
        return DepthGrid(
            width = width,
            height = height,
            depthMm = out,
            validRatio = if (total > 0) valid.toFloat() / total else 0f,
            validCount = valid
        )
    }

    /** Light 3x3 median; keeps 0 if center invalid to avoid bleeding into empty. */
    fun medianFilter3x3InPlace(width: Int, height: Int, data: ShortArray) {
        val copy = data.copyOf()
        val win = IntArray(9)
        for (y in 1 until height - 1) {
            for (x in 1 until width - 1) {
                val c = copy[y * width + x].toInt() and 0xFFFF
                if (c == 0) {
                    data[y * width + x] = 0
                    continue
                }
                var n = 0
                for (dy in -1..1) {
                    for (dx in -1..1) {
                        val v = copy[(y + dy) * width + (x + dx)].toInt() and 0xFFFF
                        if (v != 0) win[n++] = v
                    }
                }
                if (n == 0) {
                    data[y * width + x] = 0
                } else {
                    win.sort(0, n)
                    data[y * width + x] = win[n / 2].toShort()
                }
            }
        }
    }

    fun percentileTrim(values: FloatArray, low: Float, high: Float): Pair<Float, Float> {
        if (values.isEmpty()) return 0f to 0f
        val sorted = values.sorted()
        val lo = sorted[(low * (sorted.size - 1)).toInt().coerceIn(0, sorted.size - 1)]
        val hi = sorted[(high * (sorted.size - 1)).toInt().coerceIn(0, sorted.size - 1)]
        return lo to hi
    }
}
