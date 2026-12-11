package com.onnode.depthpoc.corner

import android.media.Image
import com.google.ar.core.Frame
import com.google.ar.core.exceptions.NotYetAvailableException
import com.google.ar.core.exceptions.ResourceExhaustedException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * Acquires CPU-accessible RGB camera image (YUV_420_888 Y-plane luma) from an ARCore [Frame].
 *
 * Design guarantees:
 * - Uses the existing ARCore [Frame] — does NOT open a second camera session.
 * - Copies Y-plane bytes quickly and **always closes** [Image] in `finally`.
 * - Records acquire/copy timings, frame sequence, and raw `abs(frameTimestampNs - imageTimestampNs)`.
 * - Never throws out to caller; failures are returned as [AcquireOutcome] so Depth measurement
 *   is completely unaffected.
 */
object RgbImageAcquisition {

    private val sequenceGen = AtomicLong(0L)

    data class AcquireOutcome(
        val snapshot: RgbFrameSnapshot?,
        val errorCode: String,
        val errorMessage: String?,
        val frameSequence: Long = 0L,
        val frameTimestampNs: Long = 0L,
        val imageTimestampNs: Long = 0L,
        val timestampDiffNs: Long = -1L,
        val acquireDurationMs: Double = 0.0,
        val copyDurationMs: Double = 0.0,
        val resourceExhausted: Boolean = false
    )

    /** Testable abstraction over an acquirable closeable camera image. */
    interface CloseableLumaImage : AutoCloseable {
        val width: Int
        val height: Int
        val timestampNs: Long
        val rowStride: Int
        val pixelStride: Int
        val buffer: ByteBuffer
    }

    fun acquire(
        frame: Frame,
        rotationDegrees: Int,
        sessionId: Long
    ): AcquireOutcome {
        val seq = sequenceGen.incrementAndGet()
        val t0 = System.nanoTime()
        val frameTs = try {
            frame.timestamp
        } catch (_: Exception) {
            0L
        }
        var image: Image? = null
        return try {
            image = frame.acquireCameraImage()
            val tAcquired = System.nanoTime()
            val plane = image.planes[0]
            val w = image.width
            val h = image.height
            val imgTs = image.timestamp
            val diffNs = if (frameTs > 0L && imgTs > 0L) abs(frameTs - imgTs) else -1L
            if (w <= 0 || h <= 0) {
                return AcquireOutcome(
                    snapshot = null,
                    errorCode = "INVALID_DIMENSIONS",
                    errorMessage = "width=$w height=$h",
                    frameSequence = seq,
                    frameTimestampNs = frameTs,
                    imageTimestampNs = imgTs,
                    timestampDiffNs = diffNs,
                    acquireDurationMs = (tAcquired - t0) / 1e6
                )
            }
            val luma = extractLuma(
                source = plane.buffer,
                width = w,
                height = h,
                rowStride = plane.rowStride,
                pixelStride = plane.pixelStride
            )
            val tCopied = System.nanoTime()
            val snap = RgbFrameSnapshot(
                luma = luma,
                width = w,
                height = h,
                rotationDegrees = normalizeRotation(rotationDegrees),
                frameTimestampNs = frameTs,
                imageTimestampNs = imgTs,
                sessionId = sessionId
            )
            AcquireOutcome(
                snapshot = snap,
                errorCode = "NONE",
                errorMessage = null,
                frameSequence = seq,
                frameTimestampNs = frameTs,
                imageTimestampNs = imgTs,
                timestampDiffNs = diffNs,
                acquireDurationMs = (tAcquired - t0) / 1e6,
                copyDurationMs = (tCopied - tAcquired) / 1e6
            )
        } catch (e: NotYetAvailableException) {
            AcquireOutcome(
                snapshot = null,
                errorCode = "NOT_YET_AVAILABLE",
                errorMessage = e.message ?: "Camera image not yet available",
                frameSequence = seq,
                frameTimestampNs = frameTs,
                acquireDurationMs = (System.nanoTime() - t0) / 1e6
            )
        } catch (e: ResourceExhaustedException) {
            AcquireOutcome(
                snapshot = null,
                errorCode = "RESOURCE_EXHAUSTED",
                errorMessage = e.message ?: "Too many unclosed camera images",
                frameSequence = seq,
                frameTimestampNs = frameTs,
                acquireDurationMs = (System.nanoTime() - t0) / 1e6,
                resourceExhausted = true
            )
        } catch (e: Exception) {
            AcquireOutcome(
                snapshot = null,
                errorCode = "ACQUIRE_ERROR",
                errorMessage = e.message ?: e.javaClass.simpleName,
                frameSequence = seq,
                frameTimestampNs = frameTs,
                acquireDurationMs = (System.nanoTime() - t0) / 1e6
            )
        } finally {
            try {
                image?.close()
            } catch (_: Exception) {
                // Swallow close failure; never disturb GL/Depth pipeline
            }
        }
    }

    /**
     * Same lifecycle logic using [CloseableLumaImage] so unit tests can verify
     * guaranteed `close()` on both normal and exception paths.
     */
    fun acquireFromCloseable(
        frameTimestampNs: Long,
        rotationDegrees: Int,
        sessionId: Long,
        supplier: () -> CloseableLumaImage
    ): AcquireOutcome {
        val seq = sequenceGen.incrementAndGet()
        val t0 = System.nanoTime()
        var img: CloseableLumaImage? = null
        return try {
            img = supplier()
            val tAcquired = System.nanoTime()
            val w = img.width
            val h = img.height
            val imgTs = img.timestampNs
            val diffNs = if (frameTimestampNs > 0L && imgTs > 0L) abs(frameTimestampNs - imgTs) else -1L
            if (w <= 0 || h <= 0) {
                return AcquireOutcome(
                    snapshot = null,
                    errorCode = "INVALID_DIMENSIONS",
                    errorMessage = "width=$w height=$h",
                    frameSequence = seq,
                    frameTimestampNs = frameTimestampNs,
                    imageTimestampNs = imgTs,
                    timestampDiffNs = diffNs,
                    acquireDurationMs = (tAcquired - t0) / 1e6
                )
            }
            val luma = extractLuma(
                source = img.buffer,
                width = w,
                height = h,
                rowStride = img.rowStride,
                pixelStride = img.pixelStride
            )
            val tCopied = System.nanoTime()
            val snap = RgbFrameSnapshot(
                luma = luma,
                width = w,
                height = h,
                rotationDegrees = normalizeRotation(rotationDegrees),
                frameTimestampNs = frameTimestampNs,
                imageTimestampNs = imgTs,
                sessionId = sessionId
            )
            AcquireOutcome(
                snapshot = snap,
                errorCode = "NONE",
                errorMessage = null,
                frameSequence = seq,
                frameTimestampNs = frameTimestampNs,
                imageTimestampNs = imgTs,
                timestampDiffNs = diffNs,
                acquireDurationMs = (tAcquired - t0) / 1e6,
                copyDurationMs = (tCopied - tAcquired) / 1e6
            )
        } catch (e: Exception) {
            AcquireOutcome(
                snapshot = null,
                errorCode = "ACQUIRE_ERROR",
                errorMessage = e.message ?: e.javaClass.simpleName,
                frameSequence = seq,
                frameTimestampNs = frameTimestampNs,
                acquireDurationMs = (System.nanoTime() - t0) / 1e6
            )
        } finally {
            try {
                img?.close()
            } catch (_: Exception) {
                // Safe close
            }
        }
    }

    /**
     * Copies row-major 8-bit luma plane respecting [rowStride] and [pixelStride].
     */
    fun extractLuma(
        source: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int
    ): ByteArray {
        require(width > 0 && height > 0) { "Invalid luma dimensions: ${width}x${height}" }
        require(pixelStride >= 1) { "Invalid pixelStride: $pixelStride" }
        val dup = source.duplicate()
        val out = ByteArray(width * height)
        if (pixelStride == 1 && rowStride == width) {
            dup.position(0)
            dup.get(out, 0, out.size)
            return out
        }
        val rowBuf = if (pixelStride == 1) ByteArray(width) else null
        for (y in 0 until height) {
            val rowStart = y * rowStride
            if (pixelStride == 1 && rowBuf != null) {
                dup.position(rowStart)
                dup.get(rowBuf, 0, width)
                System.arraycopy(rowBuf, 0, out, y * width, width)
            } else {
                val dstRow = y * width
                for (x in 0 until width) {
                    out[dstRow + x] = dup.get(rowStart + x * pixelStride)
                }
            }
        }
        return out
    }

    fun normalizeRotation(deg: Int): Int {
        val m = ((deg % 360) + 360) % 360
        return when {
            m < 45 || m >= 315 -> 0
            m < 135 -> 90
            m < 225 -> 180
            else -> 270
        }
    }
}
