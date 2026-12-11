package com.onnode.depthpoc.ar

import android.media.Image
import com.google.ar.core.Camera
import com.google.ar.core.Frame
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.NotYetAvailableException

/**
 * Acquires ARCore depth images. Always closes Image to avoid frame starvation.
 *
 * Depth units: millimeter (uint16) per ARCore Depth API docs for
 * Frame.acquireDepthImage16Bits(). Invalid / unknown depth often appears as 0.
 *
 * Provenance: [acquire] uses a single [Frame] for tracking/pose snapshot, Depth16,
 * and frame/depth timestamps. Callers must pass that same Frame into measurement
 * unprojection (see MeasurementEngine.ingest + DepthPointCloudGenerator).
 *
 * Depth acquisition success ≠ cargo L/W/H measurement.
 */
object DepthAcquisition {

    data class AcquisitionResult(
        val stats: DepthFrameStats,
        /** ARGB8888 visualization buffer sized width*height, or null */
        val vizArgb: IntArray?,
        val depthMmSample: ShortArray?,
        /**
         * Row-major DEPTH16 mm grid (width*height), stride already resolved.
         * Null when depth unavailable. Used by measurement engine; not a full raw Image.
         */
        val depthMmGrid: ShortArray? = null
    )

    fun acquire(frame: Frame, includeDiagnostics: Boolean = true): AcquisitionResult {
        val t0 = System.nanoTime()
        val camera = frame.camera
        val tracking = camera.trackingState
        val pose = poseOf(camera)

        if (tracking != TrackingState.TRACKING) {
            return AcquisitionResult(
                stats = DepthFrameStats(
                    width = 0,
                    height = 0,
                    pixelFormat = "N/A",
                    rowStride = 0,
                    pixelStride = 0,
                    timestampNs = 0L,
                    trackingState = tracking.name,
                    validPixelRatio = 0f,
                    processingTimeMs = (System.nanoTime() - t0) / 1e6,
                    cameraPose = pose,
                    depthAvailable = false,
                    errorCode = if (tracking == TrackingState.PAUSED) "TRACKING_LOST" else "TRACKING_LOST",
                    frameTimestampNs = frame.timestamp,
                    depthTimestampNs = 0L
                ),
                vizArgb = null,
                depthMmSample = null
            )
        }

        var depthImage: Image? = null
        var rawDepthTried = false
        var confidenceTried = false

        try {
            depthImage = frame.acquireDepthImage16Bits()
            val plane = depthImage.planes[0]
            val width = depthImage.width
            val height = depthImage.height
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            // DEPTH16 mm: native byte order + rowStride/pixelStride aware
            val parsed = Depth16BufferReader.readDepth16Mm(
                source = plane.buffer,
                width = width,
                height = height,
                rowStride = rowStride,
                pixelStride = pixelStride,
                buildViz = true,
                sampleLimit = 64,
                colorizer = { mm -> depthToColor(mm) }
            )
            val total = width * height
            val valid = parsed.validCount
            val viz = parsed.vizArgb
            val grid = parsed.gridMm
            val sample = parsed.sample

            if (includeDiagnostics) {
                rawDepthTried = tryAcquireRaw(frame)
                confidenceTried = tryAcquireConfidence(frame)
            }

            val ratio = if (total > 0) valid.toFloat() / total else 0f
            // Preserve raw depth timestamp (0 if missing) — do not substitute frame.timestamp
            val depthTs = depthImage.timestamp
            return AcquisitionResult(
                stats = DepthFrameStats(
                    width = width,
                    height = height,
                    pixelFormat = "DEPTH16_MM",
                    rowStride = rowStride,
                    pixelStride = pixelStride,
                    timestampNs = depthTs,
                    trackingState = tracking.name,
                    validPixelRatio = ratio,
                    processingTimeMs = (System.nanoTime() - t0) / 1e6,
                    cameraPose = pose,
                    depthAvailable = true,
                    errorCode = "NONE",
                    rawDepthTried = rawDepthTried,
                    confidenceTried = confidenceTried,
                    frameTimestampNs = frame.timestamp,
                    depthTimestampNs = depthTs
                ),
                vizArgb = viz,
                depthMmSample = sample,
                depthMmGrid = grid
            )
        } catch (e: NotYetAvailableException) {
            return AcquisitionResult(
                stats = DepthFrameStats(
                    width = 0,
                    height = 0,
                    pixelFormat = "N/A",
                    rowStride = 0,
                    pixelStride = 0,
                    timestampNs = 0L,
                    trackingState = tracking.name,
                    validPixelRatio = 0f,
                    processingTimeMs = (System.nanoTime() - t0) / 1e6,
                    cameraPose = pose,
                    depthAvailable = false,
                    errorCode = "DEPTH_DATA_UNAVAILABLE",
                    frameTimestampNs = frame.timestamp,
                    depthTimestampNs = 0L
                ),
                vizArgb = null,
                depthMmSample = null
            )
        } catch (e: Exception) {
            return AcquisitionResult(
                stats = DepthFrameStats(
                    width = 0,
                    height = 0,
                    pixelFormat = "N/A",
                    rowStride = 0,
                    pixelStride = 0,
                    timestampNs = 0L,
                    trackingState = tracking.name,
                    validPixelRatio = 0f,
                    processingTimeMs = (System.nanoTime() - t0) / 1e6,
                    cameraPose = pose,
                    depthAvailable = false,
                    errorCode = "SESSION_ERROR",
                    frameTimestampNs = frame.timestamp,
                    depthTimestampNs = 0L
                ),
                vizArgb = null,
                depthMmSample = null
            )
        } finally {
            depthImage?.close()
        }
    }

    private fun tryAcquireRaw(frame: Frame): Boolean {
        return try {
            frame.acquireRawDepthImage16Bits().use { true }
        } catch (_: NotYetAvailableException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun tryAcquireConfidence(frame: Frame): Boolean {
        return try {
            frame.acquireRawDepthConfidenceImage().use { true }
        } catch (_: NotYetAvailableException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    /** Near → cool, far → warm; invalid handled by caller. mm typically 0..5000+ */
    private fun depthToColor(mm: Int): Int {
        val clamped = mm.coerceIn(200, 4000)
        val t = (clamped - 200).toFloat() / (4000 - 200)
        val r = (t * 255).toInt()
        val g = ((1f - kotlin.math.abs(t - 0.5f) * 2f) * 200).toInt()
        val b = ((1f - t) * 255).toInt()
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun poseOf(camera: Camera): CameraPoseSnapshot {
        val pose = camera.pose
        val m = FloatArray(16)
        pose.toMatrix(m, 0)
        return CameraPoseSnapshot(
            tx = pose.tx(),
            ty = pose.ty(),
            tz = pose.tz(),
            qx = pose.qx(),
            qy = pose.qy(),
            qz = pose.qz(),
            qw = pose.qw(),
            matrix4x4 = m
        )
    }
}
