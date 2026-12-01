package com.onnode.depthpoc.measure

/** 3D point in meters (camera-local or world). */
data class Point3f(
    val x: Float,
    val y: Float,
    val z: Float,
    val depthMm: Int = 0,
    val frameId: Long = 0L,
    val confidence: Float = 1f,
    /** Depth image pixel column (for central-crop segmentation). */
    val u: Int = -1,
    /** Depth image pixel row. */
    val v: Int = -1
) {
    fun distanceTo(o: Point3f): Float {
        val dx = x - o.x
        val dy = y - o.y
        val dz = z - o.z
        return kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)
    }
}

data class CameraIntrinsicsMm(
    val fx: Float,
    val fy: Float,
    val cx: Float,
    val cy: Float,
    val imageWidth: Int,
    val imageHeight: Int,
    val scaledToDepthImage: Boolean,
    val source: String = "textureIntrinsics",
    val aspectMismatch: Float = 0f
)

data class DepthGrid(
    val width: Int,
    val height: Int,
    val depthMm: ShortArray,
    val validRatio: Float,
    val validCount: Int
)
