package com.onnode.depthpoc.ar

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

/**
 * Reads ARCore DEPTH16 (unsigned 16-bit millimeters) from an [Image.Plane]-like buffer.
 * Explicit [ByteOrder.nativeOrder] before [ByteBuffer.asShortBuffer].
 */
object Depth16BufferReader {

    data class Result(
        val gridMm: ShortArray,
        val validCount: Int,
        val vizArgb: IntArray?,
        val sample: ShortArray
    )

    /**
     * @param source buffer positioned at plane start; not mutated (duplicate + order).
     * @param rowStride bytes per row including padding
     * @param pixelStride bytes between adjacent pixels (typically 2 for DEPTH16)
     */
    fun readDepth16Mm(
        source: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        buildViz: Boolean = true,
        sampleLimit: Int = 64,
        colorizer: ((Int) -> Int)? = null
    ): Result {
        require(width > 0 && height > 0)
        require(rowStride >= width * pixelStride.coerceAtLeast(1))
        val buf = source.duplicate().order(ByteOrder.nativeOrder())
        val shortView = buf.asShortBuffer()
        val total = width * height
        val grid = ShortArray(total)
        val viz = if (buildViz) IntArray(total) else null
        val sample = ShortArray(min(total, sampleLimit.coerceAtLeast(0)))
        val rowShorts = rowStride / 2
        val pixelShorts = (pixelStride / 2).coerceAtLeast(1)
        val heap = ShortArray(rowShorts)
        var valid = 0
        var sampleIdx = 0
        for (y in 0 until height) {
            shortView.position(y * rowShorts)
            val toRead = min(rowShorts, shortView.remaining())
            if (toRead <= 0) break
            shortView.get(heap, 0, toRead)
            for (x in 0 until width) {
                val mm = heap[x * pixelShorts].toInt() and 0xFFFF
                val idx = y * width + x
                grid[idx] = mm.toShort()
                if (mm > 0) {
                    valid++
                    if (viz != null && colorizer != null) viz[idx] = colorizer(mm)
                    else if (viz != null) viz[idx] = 0xFFFFFFFF.toInt()
                } else if (viz != null) {
                    viz[idx] = 0xFF202020.toInt()
                }
                if (sampleIdx < sample.size) {
                    sample[sampleIdx++] = mm.toShort()
                }
            }
        }
        return Result(grid, valid, viz, sample)
    }
}
