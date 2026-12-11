package com.onnode.depthpoc.devicevalidation

import com.onnode.depthpoc.fusion.ArCoreTransformSample
import com.onnode.depthpoc.multiframe.InputVerificationState

/**
 * PHASE 8-D — Galaxy Device Validation Harness, Raw Capture & Alignment Diagnostic models.
 *
 * Safety boundary:
 * - Data captured here is ALWAYS tagged [CaptureVerificationTag.DEVICE_CAPTURED_UNVERIFIED].
 * - It is NEVER promoted to [InputVerificationState.SYNTHETIC_VERIFIED] or
 *   [InputVerificationState.DEVICE_VERIFIED] and NEVER fed into production MeasurementEngine.
 */
enum class CaptureVerificationTag {
    /** Real-device raw capture; alignment & physical dimension accuracy NOT yet verified. */
    DEVICE_CAPTURED_UNVERIFIED
}

enum class ValidationSessionState {
    IDLE,
    READY_TO_CAPTURE,
    CAPTURING,
    STOPPING,
    COMPLETED,
    FAILED
}

enum class ApiFieldStatus {
    ACQUIRED,
    UNAVAILABLE,
    NULL_VALUE,
    INVALID,
    ERROR
}

data class CapturedField<T>(
    val value: T?,
    val status: ApiFieldStatus,
    val errorDetail: String? = null
) {
    val isAcquiredAndValid: Boolean get() = status == ApiFieldStatus.ACQUIRED && value != null

    companion object {
        fun <T> acquired(v: T): CapturedField<T> = CapturedField(v, ApiFieldStatus.ACQUIRED, null)
        fun <T> unavailable(detail: String? = null): CapturedField<T> = CapturedField(null, ApiFieldStatus.UNAVAILABLE, detail)
        fun <T> nullValue(detail: String? = null): CapturedField<T> = CapturedField(null, ApiFieldStatus.NULL_VALUE, detail)
        fun <T> invalid(v: T? = null, detail: String? = null): CapturedField<T> = CapturedField(v, ApiFieldStatus.INVALID, detail)
        fun <T> error(detail: String? = null): CapturedField<T> = CapturedField(null, ApiFieldStatus.ERROR, detail)
    }
}

/**
 * PHASE 8-D.1 — Single raw image plane (Y, U, or V from YUV_420_888) preserving
 * exact Android Image.Plane buffer bounds, strides, and padding metadata.
 */
data class RawImagePlane(
    val planeName: String,
    val width: Int,
    val height: Int,
    val rowStride: Int,
    val pixelStride: Int,
    val bufferPosition: Int,
    val bufferLimit: Int,
    val includesRowPadding: Boolean,
    val rawBytes: ByteArray,
    val bufferRemaining: Int = rawBytes.size,
    val minRequiredBytes: Int = if (width > 0 && height > 0) {
        (height - 1) * rowStride + (width - 1) * pixelStride + 1
    } else {
        0
    }
) {
    val isValidForReconstruction: Boolean
        get() = width > 0 && height > 0 &&
            rowStride > 0 && pixelStride > 0 &&
            (height == 1 || rowStride >= (width - 1) * pixelStride + 1) &&
            rawBytes.isNotEmpty() &&
            rawBytes.size >= minRequiredBytes

    override fun equals(other: Any?): Boolean =
        this === other || (other is RawImagePlane &&
            planeName == other.planeName &&
            width == other.width && height == other.height &&
            rowStride == other.rowStride && pixelStride == other.pixelStride &&
            bufferPosition == other.bufferPosition && bufferLimit == other.bufferLimit &&
            includesRowPadding == other.includesRowPadding &&
            bufferRemaining == other.bufferRemaining &&
            minRequiredBytes == other.minRequiredBytes &&
            rawBytes.contentEquals(other.rawBytes))

    override fun hashCode(): Int = rawBytes.contentHashCode()
}

/**
 * Lossless RGB plane capture (preserves raw YUV_420_888 Y/U/V bytes and stride metadata).
 * If converted to JPEG or another format, [convertedFromYuv] MUST be true and [pixelFormat] updated.
 *
 * Honesty rule (PHASE 8-D.1):
 * [hasFullYuv420Planes] is true ONLY when Y, U, and V raw planes are all present and
 * [convertedFromYuv] is false.
 */
data class RawRgbPlaneData(
    val width: Int,
    val height: Int,
    val rowStride: Int,
    val pixelStride: Int,
    val pixelFormat: String = "YUV_420_888_Y_PLANE",
    val convertedFromYuv: Boolean = false,
    val rawBytes: ByteArray,
    val yPlane: RawImagePlane? = null,
    val uPlane: RawImagePlane? = null,
    val vPlane: RawImagePlane? = null,
    val yIncludesRowPadding: Boolean = false,
    val yBufferPosition: Int = 0,
    val yBufferLimit: Int = rawBytes.size
) {
    val hasFullYuv420Planes: Boolean
        get() = !convertedFromYuv &&
            rawBytes.isNotEmpty() &&
            (yPlane == null || yPlane.isValidForReconstruction) &&
            uPlane != null && uPlane.isValidForReconstruction &&
            vPlane != null && vPlane.isValidForReconstruction

    override fun equals(other: Any?): Boolean =
        this === other || (other is RawRgbPlaneData &&
            width == other.width && height == other.height &&
            rowStride == other.rowStride && pixelStride == other.pixelStride &&
            pixelFormat == other.pixelFormat && convertedFromYuv == other.convertedFromYuv &&
            rawBytes.contentEquals(other.rawBytes) &&
            yPlane == other.yPlane && uPlane == other.uPlane && vPlane == other.vPlane &&
            yIncludesRowPadding == other.yIncludesRowPadding &&
            yBufferPosition == other.yBufferPosition && yBufferLimit == other.yBufferLimit)

    override fun hashCode(): Int = rawBytes.contentHashCode()
}

/**
 * Lossless 16-bit Depth16 raw data (little-endian uint16 millimeters, 2 bytes per pixel).
 * NEVER downsampled to 8-bit when stored as raw capture.
 */
data class RawDepth16Data(
    val width: Int,
    val height: Int,
    val rowStride: Int,
    val pixelStride: Int,
    val pixelFormat: String = "DEPTH16_UINT16_MM_LE",
    val rawLittleEndianBytes: ByteArray,
    val validPixelCount: Int,
    val totalPixelCount: Int
) {
    /** Returns the lossless raw 16-bit unsigned Depth16 word stored at pixel (u, v). */
    fun readRawUint16At(u: Int, v: Int): Int {
        require(u in 0 until width && v in 0 until height) { "depth pixel ($u,$v) out of ${width}x${height}" }
        val off = (v * width + u) * 2
        val lo = rawLittleEndianBytes[off].toInt() and 0xFF
        val hi = rawLittleEndianBytes[off + 1].toInt() and 0xFF
        return (hi shl 8) or lo
    }

    /** Alias kept for PHASE 8-D/8-D.1 compatibility — returns exact lossless 16-bit stored word. */
    fun readDepthMmAt(u: Int, v: Int): Int = readRawUint16At(u, v)

    /** Derived analysis helper: lower 13 bits (ARCore Depth16 depth in millimeters, 0..8191 mm). */
    fun readDepthMm13BitAt(u: Int, v: Int): Int = readRawUint16At(u, v) and 0x1FFF

    /** Derived analysis helper: upper 3 bits (ARCore Depth16 confidence value, 0..7). */
    fun readConfidence3BitAt(u: Int, v: Int): Int = (readRawUint16At(u, v) ushr 13) and 0x07

    override fun equals(other: Any?): Boolean =
        this === other || (other is RawDepth16Data &&
            width == other.width && height == other.height &&
            rowStride == other.rowStride && pixelStride == other.pixelStride &&
            pixelFormat == other.pixelFormat &&
            rawLittleEndianBytes.contentEquals(other.rawLittleEndianBytes))

    override fun hashCode(): Int = rawLittleEndianBytes.contentHashCode()
}

data class CapturedIntrinsics(
    val fx: Float,
    val fy: Float,
    val cx: Float,
    val cy: Float,
    val imageWidth: Int,
    val imageHeight: Int,
    val source: String
) {
    fun isValid(): Boolean =
        fx.isFinite() && fy.isFinite() && cx.isFinite() && cy.isFinite() &&
            fx > 0f && fy > 0f && imageWidth > 0 && imageHeight > 0
}

data class CapturedPose(
    val tx: Float,
    val ty: Float,
    val tz: Float,
    val qx: Float,
    val qy: Float,
    val qz: Float,
    val qw: Float,
    val matrix4x4: FloatArray
) {
    fun isFinite(): Boolean =
        tx.isFinite() && ty.isFinite() && tz.isFinite() &&
            qx.isFinite() && qy.isFinite() && qz.isFinite() && qw.isFinite() &&
            matrix4x4.size >= 16 && matrix4x4.all { it.isFinite() }

    override fun equals(other: Any?): Boolean =
        this === other || (other is CapturedPose &&
            tx == other.tx && ty == other.ty && tz == other.tz &&
            qx == other.qx && qy == other.qy && qz == other.qz && qw == other.qw &&
            matrix4x4.contentEquals(other.matrix4x4))

    override fun hashCode(): Int = matrix4x4.contentHashCode()
}

/**
 * Complete 19-field raw frame capture from ARCore for offline diagnostics.
 * Never fabricates missing API fields — tracks exact [ApiFieldStatus] per field.
 */
data class CapturedDeviceFrame(
    val validationSessionId: String,
    val sourceFrameId: Long,
    val arCoreSessionId: Long,
    val frameSequence: Long,
    val captureTimestampMs: Long,
    val trackingState: String,
    val frameTimestampNs: CapturedField<Long>,
    val rgbTimestampNs: CapturedField<Long>,
    val depthTimestampNs: CapturedField<Long>,
    val rgbImage: CapturedField<RawRgbPlaneData>,
    val depth16Image: CapturedField<RawDepth16Data>,
    val cameraPose: CapturedField<CapturedPose>,
    val cameraIntrinsics: CapturedField<CapturedIntrinsics>,
    val imageIntrinsics: CapturedField<CapturedIntrinsics>,
    val textureIntrinsics: CapturedField<CapturedIntrinsics>,
    val rgbResolution: Pair<Int, Int>?,
    val depthResolution: Pair<Int, Int>?,
    val rgbRowStride: Int?,
    val rgbPixelStride: Int?,
    val depthRowStride: Int?,
    val depthPixelStride: Int?,
    val arCoreTransformSample: ArCoreTransformSample? = null,
    val verificationTag: CaptureVerificationTag = CaptureVerificationTag.DEVICE_CAPTURED_UNVERIFIED
) {
    /**
     * Explicit bridge proof: real-device raw captures MUST map to DEVICE_UNVERIFIED
     * so MultiFrameInputValidator rejects them until real-device calibration is completed.
     */
    fun toMultiFrameVerificationState(): InputVerificationState = InputVerificationState.DEVICE_UNVERIFIED
}

/**
 * User-supplied physical box ground truth (tape-measure values ONLY).
 *
 * Axis convention (identical to BoxDimensionCalculator & PHASE 8-C):
 * - heightMm: vertical dimension aligned with gravity / world +Y.
 * - widthMm <= lengthMm: horizontal base edges in millimeters.
 */
data class GroundTruthBoxRecord(
    val boxId: String,
    val boxType: String,
    val widthMm: Float?,
    val lengthMm: Float?,
    val heightMm: Float?,
    val measurementMethod: String,
    val measuredAt: String,
    val measurementRepeatCount: Int,
    val notes: String? = null,
    val axisConvention: String = "H = world +Y vertical axis; W <= L among horizontal base edges (mm)"
) {
    fun isProvidedAndValid(): Boolean =
        boxId.isNotBlank() &&
            widthMm != null && widthMm > 0f && widthMm.isFinite() &&
            lengthMm != null && lengthMm > 0f && lengthMm.isFinite() &&
            heightMm != null && heightMm > 0f && heightMm.isFinite() &&
            measurementRepeatCount >= 1
}
