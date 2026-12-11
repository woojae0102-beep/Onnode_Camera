package com.onnode.depthpoc.devicevalidation

import android.media.Image
import com.google.ar.core.CameraIntrinsics
import com.google.ar.core.Frame
import com.google.ar.core.exceptions.NotYetAvailableException
import com.google.ar.core.exceptions.ResourceExhaustedException
import com.onnode.depthpoc.corner.RgbImageAcquisition
import com.onnode.depthpoc.fusion.RgbdCoordinateMapper
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * PHASE 8-D — Raw ARCore frame capture for real-device diagnostics.
 *
 * Acquires up to 19 raw API fields per Frame without fabricating missing values.
 * - Always closes Android [Image] objects in `finally`.
 * - Preserves lossless 16-bit Depth16 values (uint16 little-endian mm) and stride metadata.
 * - Tags every captured frame as [CaptureVerificationTag.DEVICE_CAPTURED_UNVERIFIED].
 */
object DeviceFrameCapture {

    fun captureFromArCoreFrame(
        frame: Frame,
        validationSessionId: String,
        arCoreSessionId: Long,
        frameSequence: Long,
        sourceFrameId: Long = frameSequence
    ): CapturedDeviceFrame {
        val captureMs = System.currentTimeMillis()
        val cam = frame.camera
        val trackingState = try {
            cam.trackingState.name
        } catch (_: Exception) {
            "UNKNOWN"
        }

        val frameTs = try {
            val t = frame.timestamp
            if (t > 0L) CapturedField.acquired(t) else CapturedField.invalid(t, "frame.timestamp <= 0")
        } catch (e: Exception) {
            CapturedField.error(e.message)
        }

        // Pose
        val poseField = try {
            val p = cam.pose
            val m = FloatArray(16)
            p.toMatrix(m, 0)
            val cp = CapturedPose(p.tx(), p.ty(), p.tz(), p.qx(), p.qy(), p.qz(), p.qw(), m)
            if (cp.isFinite()) CapturedField.acquired(cp) else CapturedField.invalid(cp, "non-finite pose")
        } catch (e: Exception) {
            CapturedField.error(e.message)
        }

        // Intrinsics (ARCore exposes imageIntrinsics & textureIntrinsics; cameraIntrinsics reflects imageIntrinsics)
        val imageIntr = captureIntrinsics("imageIntrinsics") { cam.imageIntrinsics }
        val textureIntr = captureIntrinsics("textureIntrinsics") { cam.textureIntrinsics }
        val cameraIntr = if (imageIntr.isAcquiredAndValid) {
            CapturedField.acquired(imageIntr.value!!.copy(source = "cameraIntrinsics(imageIntrinsics)"))
        } else {
            CapturedField.unavailable("imageIntrinsics unavailable")
        }

        // RGB CPU Image (PHASE 8-D.1: lossless YUV_420_888 Y, U, V planes with exact buffer bounds & strides)
        var rgbField: CapturedField<RawRgbPlaneData>
        var rgbTsField: CapturedField<Long>
        var rgbImg: Image? = null
        try {
            rgbImg = frame.acquireCameraImage()
            val planes = rgbImg.planes
            val plane0 = planes[0]
            val w = rgbImg.width
            val h = rgbImg.height
            val yPlane = extractRawPlane(
                source = plane0.buffer,
                planeName = "Y",
                planeWidth = w,
                planeHeight = h,
                rowStride = plane0.rowStride,
                pixelStride = plane0.pixelStride
            )
            val chromaW = (w + 1) / 2
            val chromaH = (h + 1) / 2
            val uPlane = if (planes.size >= 2) {
                val p1 = planes[1]
                extractRawPlane(
                    source = p1.buffer,
                    planeName = "U",
                    planeWidth = chromaW,
                    planeHeight = chromaH,
                    rowStride = p1.rowStride,
                    pixelStride = p1.pixelStride
                )
            } else {
                null
            }
            val vPlane = if (planes.size >= 3) {
                val p2 = planes[2]
                extractRawPlane(
                    source = p2.buffer,
                    planeName = "V",
                    planeWidth = chromaW,
                    planeHeight = chromaH,
                    rowStride = p2.rowStride,
                    pixelStride = p2.pixelStride
                )
            } else {
                null
            }
            val fullYuv = yPlane.isValidForReconstruction &&
                uPlane != null && uPlane.isValidForReconstruction &&
                vPlane != null && vPlane.isValidForReconstruction
            val ts = rgbImg.timestamp
            rgbTsField = if (ts > 0L) CapturedField.acquired(ts) else CapturedField.invalid(ts, "rgb timestamp <= 0")
            rgbField = CapturedField.acquired(
                RawRgbPlaneData(
                    width = w,
                    height = h,
                    rowStride = plane0.rowStride,
                    pixelStride = plane0.pixelStride,
                    pixelFormat = if (fullYuv) "YUV_420_888_FULL_YUV" else "YUV_420_888_Y_PLANE",
                    convertedFromYuv = false,
                    rawBytes = yPlane.rawBytes,
                    yPlane = yPlane,
                    uPlane = uPlane,
                    vPlane = vPlane,
                    yIncludesRowPadding = yPlane.includesRowPadding,
                    yBufferPosition = yPlane.bufferPosition,
                    yBufferLimit = yPlane.bufferLimit
                )
            )
        } catch (e: NotYetAvailableException) {
            rgbField = CapturedField.unavailable("NotYetAvailable: ${e.message}")
            rgbTsField = CapturedField.unavailable("rgb image not yet available")
        } catch (e: ResourceExhaustedException) {
            rgbField = CapturedField.error("ResourceExhausted: ${e.message}")
            rgbTsField = CapturedField.error("ResourceExhausted")
        } catch (e: Exception) {
            rgbField = CapturedField.error("${e.javaClass.simpleName}: ${e.message}")
            rgbTsField = CapturedField.error(e.message)
        } finally {
            try { rgbImg?.close() } catch (_: Exception) {}
        }

        // Depth16 Image (lossless 16-bit uint16 mm little-endian bytes)
        var depthField: CapturedField<RawDepth16Data>
        var depthTsField: CapturedField<Long>
        var depthImg: Image? = null
        try {
            depthImg = frame.acquireDepthImage16Bits()
            val plane0 = depthImg.planes[0]
            val w = depthImg.width
            val h = depthImg.height
            val rawDepth = extractLosslessDepth16(
                plane0.buffer, w, h, plane0.rowStride, plane0.pixelStride
            )
            val ts = depthImg.timestamp
            depthTsField = if (ts > 0L) CapturedField.acquired(ts) else CapturedField.invalid(ts, "depth timestamp <= 0")
            depthField = CapturedField.acquired(rawDepth)
        } catch (e: NotYetAvailableException) {
            depthField = CapturedField.unavailable("NotYetAvailable: ${e.message}")
            depthTsField = CapturedField.unavailable("depth image not yet available")
        } catch (e: Exception) {
            depthField = CapturedField.error("${e.javaClass.simpleName}: ${e.message}")
            depthTsField = CapturedField.error(e.message)
        } finally {
            try { depthImg?.close() } catch (_: Exception) {}
        }

        // Capture ARCore 2D transform 4-corner sample while Frame is live (for offline alignment diagnostics)
        val rgbVal = rgbField.value
        val arSample = if (rgbVal != null && rgbVal.width > 0 && rgbVal.height > 0) {
            RgbdCoordinateMapper.captureArCoreTransformSample(frame, rgbVal.width, rgbVal.height)
        } else {
            null
        }

        val depthVal = depthField.value
        return CapturedDeviceFrame(
            validationSessionId = validationSessionId,
            sourceFrameId = sourceFrameId,
            arCoreSessionId = arCoreSessionId,
            frameSequence = frameSequence,
            captureTimestampMs = captureMs,
            trackingState = trackingState,
            frameTimestampNs = frameTs,
            rgbTimestampNs = rgbTsField,
            depthTimestampNs = depthTsField,
            rgbImage = rgbField,
            depth16Image = depthField,
            cameraPose = poseField,
            cameraIntrinsics = cameraIntr,
            imageIntrinsics = imageIntr,
            textureIntrinsics = textureIntr,
            rgbResolution = rgbVal?.let { it.width to it.height },
            depthResolution = depthVal?.let { it.width to it.height },
            rgbRowStride = rgbVal?.rowStride,
            rgbPixelStride = rgbVal?.pixelStride,
            depthRowStride = depthVal?.rowStride,
            depthPixelStride = depthVal?.pixelStride,
            arCoreTransformSample = arSample,
            verificationTag = CaptureVerificationTag.DEVICE_CAPTURED_UNVERIFIED
        )
    }

    /**
     * PHASE 8-D.1 / 8-D.1.1 — Extracts a raw Y/U/V [ByteBuffer] region `[position, limit)` losslessly
     * without modifying the caller's buffer position, strictly validating strides, remaining bytes,
     * and Android YUV_420_888 last-row minimum required byte bounds.
     */
    fun extractRawPlane(
        source: ByteBuffer,
        planeName: String,
        planeWidth: Int,
        planeHeight: Int,
        rowStride: Int,
        pixelStride: Int
    ): RawImagePlane {
        require(planeWidth > 0 && planeHeight > 0) { "invalid plane $planeName size ${planeWidth}x${planeHeight}" }
        require(rowStride > 0 && pixelStride > 0) { "invalid plane $planeName stride row=$rowStride pixel=$pixelStride" }
        val lastRowValidSpan = (planeWidth - 1) * pixelStride + 1
        require(planeHeight == 1 || rowStride >= lastRowValidSpan) {
            "abnormal plane $planeName rowStride=$rowStride < lastRowSpan=$lastRowValidSpan (w=$planeWidth pixelStride=$pixelStride)"
        }
        val dup = source.duplicate()
        val pos = dup.position()
        val lim = dup.limit()
        val remaining = (lim - pos).coerceAtLeast(0)
        val minRequired = (planeHeight - 1) * rowStride + lastRowValidSpan
        require(remaining > 0) { "empty plane $planeName buffer (pos=$pos lim=$lim)" }
        require(remaining >= minRequired) {
            "truncated plane $planeName buffer remaining=$remaining < minRequired=$minRequired (w=$planeWidth h=$planeHeight rowStride=$rowStride pixelStride=$pixelStride)"
        }
        val out = ByteArray(remaining)
        dup.get(out)
        val compactSize = planeWidth * planeHeight
        val includesPadding = (rowStride > planeWidth * pixelStride) ||
            (pixelStride > 1) ||
            (remaining > compactSize)
        return RawImagePlane(
            planeName = planeName,
            width = planeWidth,
            height = planeHeight,
            rowStride = rowStride,
            pixelStride = pixelStride,
            bufferPosition = pos,
            bufferLimit = lim,
            includesRowPadding = includesPadding,
            rawBytes = out,
            bufferRemaining = remaining,
            minRequiredBytes = minRequired
        )
    }

    /**
     * PHASE 8-D / 8-D.1.1 — Extracts lossless 16-bit Depth16 words (raw uint16 little-endian,
     * preserving BOTH lower 13-bit millimeter depth AND upper 3-bit confidence bits untouched)
     * respecting caller [ByteBuffer.position], [ByteBuffer.limit], [rowStride], and [pixelStride].
     */
    fun extractLosslessDepth16(
        source: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        sourceByteOrder: ByteOrder = ByteOrder.nativeOrder()
    ): RawDepth16Data {
        require(width > 0 && height > 0) { "invalid depth size ${width}x${height}" }
        require(pixelStride >= 2) { "invalid depth16 pixelStride=$pixelStride" }
        val minRowSpan = (width - 1) * pixelStride + 2
        require(height == 1 || rowStride >= minRowSpan) {
            "abnormal depth16 rowStride=$rowStride < minRowSpan=$minRowSpan (w=$width pixelStride=$pixelStride)"
        }
        val dup = source.duplicate().order(sourceByteOrder)
        val basePos = dup.position()
        val lim = dup.limit()
        val requiredEnd = basePos + (height - 1) * rowStride + minRowSpan
        require(lim >= requiredEnd) {
            "truncated depth16 buffer pos=$basePos lim=$lim requiredEnd=$requiredEnd (w=$width h=$height rowStride=$rowStride pixelStride=$pixelStride)"
        }
        val out = ByteArray(width * height * 2)
        var validCount = 0
        var outOff = 0
        for (y in 0 until height) {
            val rowOff = basePos + y * rowStride
            for (x in 0 until width) {
                val rawWord = dup.getShort(rowOff + x * pixelStride).toInt() and 0xFFFF
                if ((rawWord and 0x1FFF) > 0) validCount++
                out[outOff++] = (rawWord and 0xFF).toByte()
                out[outOff++] = ((rawWord ushr 8) and 0xFF).toByte()
            }
        }
        return RawDepth16Data(
            width = width,
            height = height,
            rowStride = rowStride,
            pixelStride = pixelStride,
            pixelFormat = "DEPTH16_UINT16_MM_LE",
            rawLittleEndianBytes = out,
            validPixelCount = validCount,
            totalPixelCount = width * height
        )
    }

    private fun captureIntrinsics(
        source: String,
        supplier: () -> CameraIntrinsics?
    ): CapturedField<CapturedIntrinsics> {
        return try {
            val intr = supplier() ?: return CapturedField.nullValue("$source returned null")
            val ci = CapturedIntrinsics(
                fx = intr.focalLength[0],
                fy = intr.focalLength[1],
                cx = intr.principalPoint[0],
                cy = intr.principalPoint[1],
                imageWidth = intr.imageDimensions[0],
                imageHeight = intr.imageDimensions[1],
                source = source
            )
            if (ci.isValid()) CapturedField.acquired(ci) else CapturedField.invalid(ci, "non-positive or non-finite intrinsics")
        } catch (e: Exception) {
            CapturedField.error("${e.javaClass.simpleName}: ${e.message}")
        }
    }
}
