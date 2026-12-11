package com.onnode.depthpoc.corner

import kotlin.math.abs

/**
 * PHASE 8-A / 8-A.1 — Independent RGB 2D box-face corner detection data models.
 * Completely decoupled from MeasurementEngine / Depth Dimension Engine.
 *
 * Coordinates are stored in **original RGB image pixel space** (origin top-left).
 * Display rotation / scaling is applied separately by [RgbCoordinateMapper].
 */
enum class CornerBackend {
    OPENCV,
    PURE_KOTLIN,
    UNAVAILABLE
}

data class CornerDetectionTimings(
    val preprocessMs: Double = 0.0,
    val cannyMs: Double = 0.0,
    val contourMs: Double = 0.0,
    val totalMs: Double = 0.0
)

data class DetectedCorner(
    val x: Float,
    val y: Float,
    val confidence: Float
)

data class DetectedRectangle(
    /** Normalized clockwise order: [0]=TL, [1]=TR, [2]=BR, [3]=BL in RGB image space. */
    val corners: List<DetectedCorner>,
    val confidence: Float,
    val boundingArea: Double,
    val sourceFrameTimestamp: Long,
    val imageTimestampNs: Long,
    val imageWidth: Int,
    val imageHeight: Int,
    val rotationDegrees: Int = 0,
    val edgeSupportRatio: Float = 0f,
    val angleConsistency: Float = 0f,
    val straightnessScore: Float = 0f
)

enum class CornerDetectionStatus {
    DETECTED,
    NO_CANDIDATE,
    LOW_CONTRAST,
    REJECTED_GEOMETRY,
    IMAGE_UNAVAILABLE,
    ERROR
}

data class CornerDetectionResult(
    val detectionStatus: CornerDetectionStatus,
    val detectedRectangles: List<DetectedRectangle>,
    val selectedRectangle: DetectedRectangle?,
    val rejectionReason: String?,
    val processingTimeMs: Double,
    val backendUsed: String = CornerBackend.UNAVAILABLE.name,
    val sessionId: Long = 0L,
    val sourceFrameTimestamp: Long = 0L,
    val imageTimestampNs: Long = 0L,
    val imageWidth: Int = 0,
    val imageHeight: Int = 0,
    val rotationDegrees: Int = 0,
    val timings: CornerDetectionTimings = CornerDetectionTimings(),
    val timestampDiffNs: Long = if (sourceFrameTimestamp > 0L && imageTimestampNs > 0L) {
        abs(sourceFrameTimestamp - imageTimestampNs)
    } else {
        -1L
    }
)

/**
 * Lightweight immutable copy of the camera image luma (Y plane from YUV_420_888)
 * created on the GL thread so the ARCore [android.media.Image] can be closed immediately.
 */
data class RgbFrameSnapshot(
    val luma: ByteArray,
    val width: Int,
    val height: Int,
    val rotationDegrees: Int,
    val frameTimestampNs: Long,
    val imageTimestampNs: Long,
    val sessionId: Long
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RgbFrameSnapshot) return false
        return width == other.width &&
            height == other.height &&
            rotationDegrees == other.rotationDegrees &&
            frameTimestampNs == other.frameTimestampNs &&
            imageTimestampNs == other.imageTimestampNs &&
            sessionId == other.sessionId &&
            luma.contentEquals(other.luma)
    }

    override fun hashCode(): Int {
        var result = luma.contentHashCode()
        result = 31 * result + width
        result = 31 * result + height
        result = 31 * result + rotationDegrees
        result = 31 * result + frameTimestampNs.hashCode()
        result = 31 * result + imageTimestampNs.hashCode()
        result = 31 * result + sessionId.hashCode()
        return result
    }
}
