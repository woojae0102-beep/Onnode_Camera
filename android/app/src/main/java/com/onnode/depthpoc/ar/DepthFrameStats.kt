package com.onnode.depthpoc.ar

data class CameraPoseSnapshot(
    val tx: Float,
    val ty: Float,
    val tz: Float,
    val qx: Float,
    val qy: Float,
    val qz: Float,
    val qw: Float,
    val matrix4x4: FloatArray
)

data class DepthFrameStats(
    val width: Int,
    val height: Int,
    val pixelFormat: String,
    val rowStride: Int,
    val pixelStride: Int,
    /**
     * Depth image timestamp (ns). May be 0 when unavailable — do **not** silently
     * substitute Frame.timestamp for integrity checks.
     */
    val timestampNs: Long,
    val trackingState: String,
    val validPixelRatio: Float,
    val processingTimeMs: Double,
    val cameraPose: CameraPoseSnapshot?,
    val depthAvailable: Boolean,
    val errorCode: String,
    val rawDepthTried: Boolean = false,
    val confidenceTried: Boolean = false,
    /** ARCore Frame.timestamp (ns). */
    val frameTimestampNs: Long = 0L,
    /** Raw depth Image.timestamp (ns); 0 if missing. Alias of [timestampNs] when depth acquired. */
    val depthTimestampNs: Long = timestampNs
)
