package com.onnode.depthpoc.devicevalidation

import com.google.gson.GsonBuilder
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlin.math.abs

/**
 * PHASE 8-D — Lossless raw device capture storage with SHA-256 manifest & capacity limits.
 *
 * Session directory structure:
 *   session_<sessionId>/
 *     manifest.json
 *     frames.jsonl
 *     rgb/frame_<seq>.yuv_y.bin
 *     depth16/frame_<seq>.depth16.bin
 *     diagnostics/alignment_<seq>.json
 *     diagnostics/pose_summary.json
 *     diagnostics/timestamp_summary.json
 *     ground_truth.json
 *     checksums.sha256
 *
 * Guarantees:
 * - Lossless 16-bit Depth16 bytes (NEVER downsampled to 8-bit).
 * - Preserves raw RGB bytes + stride + conversion flag.
 * - Enforces [maxStorageBytes] cap and catches I/O failures without crashing.
 * - Tags every session with `DEVICE_CAPTURED_UNVERIFIED`.
 */
class DeviceCaptureStorage(
    private val rootDir: File,
    val maxStorageBytes: Long = DEFAULT_MAX_STORAGE_BYTES
) {
    companion object {
        const val DEFAULT_MAX_STORAGE_BYTES: Long = 200L * 1024L * 1024L // 200 MB default cap

        fun sha256Hex(bytes: ByteArray): String {
            val md = MessageDigest.getInstance("SHA-256")
            return md.digest(bytes).joinToString("") { "%02x".format(it) }
        }

        fun sha256Hex(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(8192)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }

        /** Verifies every entry in `checksums.sha256` against actual files inside [sessionDir]. */
        fun verifyAllChecksums(sessionDir: File): Pair<Boolean, List<String>> {
            val checksumFile = File(sessionDir, "checksums.sha256")
            if (!checksumFile.exists()) return false to listOf("checksums.sha256 missing")
            val mismatches = ArrayList<String>()
            checksumFile.readLines().filter { it.isNotBlank() }.forEach { line ->
                val parts = line.trim().split(Regex("\\s+"), limit = 2)
                if (parts.size != 2) {
                    mismatches.add("malformed line: $line")
                    return@forEach
                }
                val expected = parts[0].lowercase()
                val relPath = parts[1].trim()
                val target = File(sessionDir, relPath)
                if (!target.exists()) {
                    mismatches.add("missing file: $relPath")
                } else {
                    val actual = sha256Hex(target)
                    if (actual != expected) {
                        mismatches.add("checksum mismatch for $relPath: expected=$expected actual=$actual")
                    }
                }
            }
            return mismatches.isEmpty() to mismatches
        }
    }

    data class StorageWriteResult(
        val ok: Boolean,
        val errorCode: String,
        val errorMessage: String?,
        val bytesWritten: Long = 0L,
        val fileSha256: String? = null
    )

    private val gson = GsonBuilder().serializeNulls().setPrettyPrinting().create()
    private val compactGson = GsonBuilder().serializeNulls().create()

    private var currentSessionDir: File? = null
    private var currentSessionId: String? = null
    private var writtenBytes: Long = 0L
    private var storedFrameCount: Int = 0
    private var failedWriteCount: Int = 0
    private var lastWriteError: String? = null
    @Volatile var isFinalized: Boolean = false
        private set
    private val rgbDepthSkewsNs = ArrayList<Long>()
    private val frameRgbSkewsNs = ArrayList<Long>()
    private val frameDepthSkewsNs = ArrayList<Long>()

    fun sessionDirectory(): File? = currentSessionDir
    fun totalBytesWritten(): Long = writtenBytes
    fun storedFrames(): Int = storedFrameCount
    fun failedWrites(): Int = failedWriteCount
    fun lastWriteErrorMessage(): String? = lastWriteError

    @Synchronized
    fun openSession(sessionId: String): StorageWriteResult {
        if (sessionId.isBlank()) {
            return StorageWriteResult(false, "INVALID_SESSION_ID", "sessionId is blank")
        }
        return try {
            val dir = File(rootDir, "session_$sessionId")
            if (dir.exists()) {
                return StorageWriteResult(false, "SESSION_EXISTS", "refusing to overwrite existing session dir: ${dir.name}")
            }
            val rgbDir = File(dir, "rgb")
            val depthDir = File(dir, "depth16")
            val diagDir = File(dir, "diagnostics")
            if (!rgbDir.mkdirs() || !depthDir.mkdirs() || !diagDir.mkdirs()) {
                return StorageWriteResult(false, "IO_MKDIR_FAILED", "could not create session directories in ${rootDir.absolutePath}")
            }
            currentSessionDir = dir
            currentSessionId = sessionId
            writtenBytes = 0L
            storedFrameCount = 0
            failedWriteCount = 0
            lastWriteError = null
            isFinalized = false
            rgbDepthSkewsNs.clear()
            frameRgbSkewsNs.clear()
            frameDepthSkewsNs.clear()
            StorageWriteResult(true, "NONE", null, 0L, null)
        } catch (e: Exception) {
            StorageWriteResult(false, "IO_ERROR", e.message ?: e.javaClass.simpleName)
        }
    }

    @Synchronized
    fun writeFrame(
        frame: CapturedDeviceFrame,
        alignmentReport: DeviceRgbDepthAlignmentDiagnostic.AlignmentDiagnosticReport? = null
    ): StorageWriteResult {
        val dir = currentSessionDir
            ?: return StorageWriteResult(false, "SESSION_NOT_OPEN", "call openSession() first")
        if (isFinalized) {
            return StorageWriteResult(false, "SESSION_ALREADY_FINALIZED", "cannot write frame after session finalization")
        }
        val createdFiles = ArrayList<File>()
        var deltaBytes = 0L
        return try {
            val seqStr = "%06d".format(frame.frameSequence)
            val rgbData = frame.rgbImage.value
            val depthData = frame.depth16Image.value

            val rgbBytesTotal = if (rgbData != null && frame.rgbImage.isAcquiredAndValid) {
                rgbData.rawBytes.size.toLong() +
                    (rgbData.uPlane?.rawBytes?.size?.toLong() ?: 0L) +
                    (rgbData.vPlane?.rawBytes?.size?.toLong() ?: 0L)
            } else {
                0L
            }
            val estimatedBytes = rgbBytesTotal +
                (depthData?.rawLittleEndianBytes?.size ?: 0).toLong() + 4096L
            if (writtenBytes + estimatedBytes > maxStorageBytes) {
                val msg = "storage cap exceeded (${writtenBytes + estimatedBytes} > $maxStorageBytes bytes)"
                failedWriteCount++
                lastWriteError = "STORAGE_LIMIT_EXCEEDED: $msg"
                return StorageWriteResult(
                    false,
                    "STORAGE_LIMIT_EXCEEDED",
                    msg
                )
            }

            var rgbRelPath: String? = null
            var rgbSha: String? = null
            var rgbYMeta: Map<String, Any?>? = null
            var rgbUMeta: Map<String, Any?>? = null
            var rgbVMeta: Map<String, Any?>? = null
            val fullYuvPreserved = rgbData != null && frame.rgbImage.isAcquiredAndValid && rgbData.hasFullYuv420Planes

            if (rgbData != null && frame.rgbImage.isAcquiredAndValid) {
                if (fullYuvPreserved) {
                    // PHASE 8-D.1: Full YUV_420_888 lossless 3-plane storage (Y, U, V)
                    val yRel = "rgb/frame_${seqStr}_y.bin"
                    val uRel = "rgb/frame_${seqStr}_u.bin"
                    val vRel = "rgb/frame_${seqStr}_v.bin"

                    val yFile = File(dir, yRel)
                    createdFiles.add(yFile)
                    yFile.writeBytes(rgbData.rawBytes)
                    deltaBytes += yFile.length()
                    val ySha = sha256Hex(rgbData.rawBytes)

                    val uPlane = rgbData.uPlane!!
                    val uFile = File(dir, uRel)
                    createdFiles.add(uFile)
                    uFile.writeBytes(uPlane.rawBytes)
                    deltaBytes += uFile.length()
                    val uSha = sha256Hex(uPlane.rawBytes)

                    val vPlane = rgbData.vPlane!!
                    val vFile = File(dir, vRel)
                    createdFiles.add(vFile)
                    vFile.writeBytes(vPlane.rawBytes)
                    deltaBytes += vFile.length()
                    val vSha = sha256Hex(vPlane.rawBytes)

                    rgbRelPath = yRel
                    rgbSha = ySha

                    val yP = rgbData.yPlane
                    rgbYMeta = mapOf(
                        "file" to yRel,
                        "size_bytes" to yFile.length(),
                        "sha256" to ySha,
                        "width" to (yP?.width ?: rgbData.width),
                        "height" to (yP?.height ?: rgbData.height),
                        "row_stride" to (yP?.rowStride ?: rgbData.rowStride),
                        "pixel_stride" to (yP?.pixelStride ?: rgbData.pixelStride),
                        "buffer_position" to (yP?.bufferPosition ?: rgbData.yBufferPosition),
                        "buffer_limit" to (yP?.bufferLimit ?: rgbData.yBufferLimit),
                        "buffer_remaining" to (yP?.bufferRemaining ?: rgbData.rawBytes.size),
                        "min_required_bytes" to (yP?.minRequiredBytes ?: 0),
                        "includes_row_padding" to (yP?.includesRowPadding ?: rgbData.yIncludesRowPadding)
                    )
                    rgbUMeta = mapOf(
                        "file" to uRel,
                        "size_bytes" to uFile.length(),
                        "sha256" to uSha,
                        "width" to uPlane.width,
                        "height" to uPlane.height,
                        "row_stride" to uPlane.rowStride,
                        "pixel_stride" to uPlane.pixelStride,
                        "buffer_position" to uPlane.bufferPosition,
                        "buffer_limit" to uPlane.bufferLimit,
                        "buffer_remaining" to uPlane.bufferRemaining,
                        "min_required_bytes" to uPlane.minRequiredBytes,
                        "includes_row_padding" to uPlane.includesRowPadding
                    )
                    rgbVMeta = mapOf(
                        "file" to vRel,
                        "size_bytes" to vFile.length(),
                        "sha256" to vSha,
                        "width" to vPlane.width,
                        "height" to vPlane.height,
                        "row_stride" to vPlane.rowStride,
                        "pixel_stride" to vPlane.pixelStride,
                        "buffer_position" to vPlane.bufferPosition,
                        "buffer_limit" to vPlane.bufferLimit,
                        "buffer_remaining" to vPlane.bufferRemaining,
                        "min_required_bytes" to vPlane.minRequiredBytes,
                        "includes_row_padding" to vPlane.includesRowPadding
                    )
                } else {
                    // Legacy PHASE 8-D Y-plane compatibility (explicitly marks full_yuv_preserved = false)
                    rgbRelPath = "rgb/frame_${seqStr}.yuv_y.bin"
                    val rgbFile = File(dir, rgbRelPath)
                    createdFiles.add(rgbFile)
                    rgbFile.writeBytes(rgbData.rawBytes)
                    deltaBytes += rgbFile.length()
                    rgbSha = sha256Hex(rgbData.rawBytes)
                    rgbYMeta = mapOf(
                        "file" to rgbRelPath,
                        "size_bytes" to rgbFile.length(),
                        "sha256" to rgbSha,
                        "width" to rgbData.width,
                        "height" to rgbData.height,
                        "row_stride" to rgbData.rowStride,
                        "pixel_stride" to rgbData.pixelStride,
                        "buffer_position" to rgbData.yBufferPosition,
                        "buffer_limit" to rgbData.yBufferLimit,
                        "includes_row_padding" to rgbData.yIncludesRowPadding
                    )
                }
            }

            var depthRelPath: String? = null
            var depthSha: String? = null
            if (depthData != null && frame.depth16Image.isAcquiredAndValid) {
                depthRelPath = "depth16/frame_${seqStr}.depth16.bin"
                val depthFile = File(dir, depthRelPath)
                createdFiles.add(depthFile)
                depthFile.writeBytes(depthData.rawLittleEndianBytes)
                deltaBytes += depthFile.length()
                depthSha = sha256Hex(depthData.rawLittleEndianBytes)
            }

            var alignRelPath: String? = null
            if (alignmentReport != null) {
                alignRelPath = "diagnostics/alignment_${seqStr}.json"
                val alignFile = File(dir, alignRelPath)
                createdFiles.add(alignFile)
                val alignJson = gson.toJson(alignmentReport)
                alignFile.writeText(alignJson)
                deltaBytes += alignFile.length()
            }

            // Record timestamp skews
            val fTs = frame.frameTimestampNs.value
            val rTs = frame.rgbTimestampNs.value
            val dTs = frame.depthTimestampNs.value
            val rgbDepthSkew = if (rTs != null && dTs != null && rTs > 0 && dTs > 0) abs(rTs - dTs) else null
            val frameRgbSkew = if (fTs != null && rTs != null && fTs > 0 && rTs > 0) abs(fTs - rTs) else null
            val frameDepthSkew = if (fTs != null && dTs != null && fTs > 0 && dTs > 0) abs(fTs - dTs) else null

            val frameEntry = mapOf(
                "verification_tag" to frame.verificationTag.name,
                "validation_session_id" to frame.validationSessionId,
                "source_frame_id" to frame.sourceFrameId,
                "arcore_session_id" to frame.arCoreSessionId,
                "frame_sequence" to frame.frameSequence,
                "capture_timestamp_ms" to frame.captureTimestampMs,
                "tracking_state" to frame.trackingState,
                "frame_timestamp_ns" to frame.frameTimestampNs,
                "rgb_timestamp_ns" to frame.rgbTimestampNs,
                "depth_timestamp_ns" to frame.depthTimestampNs,
                "rgb_depth_skew_ns" to rgbDepthSkew,
                "frame_rgb_skew_ns" to frameRgbSkew,
                "frame_depth_skew_ns" to frameDepthSkew,
                "camera_pose" to frame.cameraPose,
                "camera_intrinsics" to frame.cameraIntrinsics,
                "image_intrinsics" to frame.imageIntrinsics,
                "texture_intrinsics" to frame.textureIntrinsics,
                "rgb_resolution" to frame.rgbResolution?.let { "${it.first}x${it.second}" },
                "depth_resolution" to frame.depthResolution?.let { "${it.first}x${it.second}" },
                "rgb_row_stride" to frame.rgbRowStride,
                "rgb_pixel_stride" to frame.rgbPixelStride,
                "rgb_pixel_format" to rgbData?.pixelFormat,
                "rgb_converted_from_yuv" to rgbData?.convertedFromYuv,
                "rgb_full_yuv_preserved" to fullYuvPreserved,
                "rgb_file" to rgbRelPath,
                "rgb_sha256" to rgbSha,
                "rgb_planes" to mapOf(
                    "y" to rgbYMeta,
                    "u" to rgbUMeta,
                    "v" to rgbVMeta
                ),
                "depth_row_stride" to frame.depthRowStride,
                "depth_pixel_stride" to frame.depthPixelStride,
                "depth_pixel_format" to depthData?.pixelFormat,
                "depth_valid_pixel_count" to depthData?.validPixelCount,
                "depth_total_pixel_count" to depthData?.totalPixelCount,
                "depth_file" to depthRelPath,
                "depth_sha256" to depthSha,
                "alignment_diagnostic_file" to alignRelPath,
                "arcore_transform_sample" to frame.arCoreTransformSample
            )

            val jsonl = File(dir, "frames.jsonl")
            val line = compactGson.toJson(frameEntry) + "\n"
            jsonl.appendText(line)
            val lineBytes = line.toByteArray(Charsets.UTF_8).size.toLong()
            writtenBytes += deltaBytes + lineBytes
            if (rgbDepthSkew != null) rgbDepthSkewsNs.add(rgbDepthSkew)
            if (frameRgbSkew != null) frameRgbSkewsNs.add(frameRgbSkew)
            if (frameDepthSkew != null) frameDepthSkewsNs.add(frameDepthSkew)
            storedFrameCount++

            StorageWriteResult(true, "NONE", null, deltaBytes + lineBytes, depthSha ?: rgbSha)
        } catch (e: IOException) {
            // Roll back any partial files so failed frames are NEVER treated as valid raw data
            createdFiles.forEach { f -> try { if (f.exists()) f.delete() } catch (_: Exception) {} }
            failedWriteCount++
            lastWriteError = "IO_WRITE_FAILED: ${e.message ?: "IOException"}"
            StorageWriteResult(false, "IO_WRITE_FAILED", e.message ?: "IOException")
        } catch (e: Exception) {
            createdFiles.forEach { f -> try { if (f.exists()) f.delete() } catch (_: Exception) {} }
            failedWriteCount++
            lastWriteError = "WRITE_ERROR: ${e.message ?: e.javaClass.simpleName}"
            StorageWriteResult(false, "WRITE_ERROR", e.message ?: e.javaClass.simpleName)
        }
    }

    @Synchronized
    fun finalizeSession(
        deviceModel: String,
        androidVersion: String,
        abi: String,
        arCoreSessionId: Long,
        openCvVersion: String?,
        poseDiagnostic: DevicePoseDiagnostic? = null,
        groundTruth: GroundTruthBoxRecord? = null,
        notes: String? = null,
        droppedQueueFullCount: Long = 0L,
        droppedStaleOrStoppedCount: Long = 0L,
        submittedFrameCount: Long = storedFrameCount.toLong(),
        droppedMaxFramesCount: Long = 0L,
        droppedInvalidatedCount: Long = 0L
    ): StorageWriteResult {
        val dir = currentSessionDir
            ?: return StorageWriteResult(false, "SESSION_NOT_OPEN", "no active session")
        val sid = currentSessionId ?: "unknown"
        if (failedWriteCount > 0) {
            return StorageWriteResult(
                false,
                "PRIOR_STORAGE_WRITE_FAILED",
                "refusing to finalize session with $failedWriteCount failed frame write(s): ${lastWriteError ?: "unknown"}"
            )
        }
        return try {
            // 1. Pose summary
            val poseSummaryFile = File(dir, "diagnostics/pose_summary.json")
            val poseData = mapOf(
                "summary" to poseDiagnostic?.summary(),
                "records" to (poseDiagnostic?.allRecords() ?: emptyList())
            )
            poseSummaryFile.writeText(gson.toJson(poseData))

            // 2. Timestamp & drop summary
            val tsSummaryFile = File(dir, "diagnostics/timestamp_summary.json")
            val tsData = mapOf(
                "frame_count" to storedFrameCount,
                "submitted_frame_count" to submittedFrameCount,
                "dropped_queue_full_count" to droppedQueueFullCount,
                "dropped_stale_or_stopped_count" to droppedStaleOrStoppedCount,
                "dropped_max_frames_count" to droppedMaxFramesCount,
                "dropped_invalidated_count" to droppedInvalidatedCount,
                "rgb_depth_skew_ns_max" to rgbDepthSkewsNs.maxOrNull(),
                "rgb_depth_skew_ns_mean" to if (rgbDepthSkewsNs.isNotEmpty()) rgbDepthSkewsNs.average() else null,
                "frame_rgb_skew_ns_max" to frameRgbSkewsNs.maxOrNull(),
                "frame_depth_skew_ns_max" to frameDepthSkewsNs.maxOrNull()
            )
            tsSummaryFile.writeText(gson.toJson(tsData))

            // 3. Ground truth (NEVER fabricated; marks NOT_PROVIDED if null/invalid)
            val gtFile = File(dir, "ground_truth.json")
            val gtPayload = if (groundTruth != null && groundTruth.isProvidedAndValid()) {
                mapOf(
                    "status" to "USER_PROVIDED",
                    "ground_truth" to groundTruth
                )
            } else {
                mapOf(
                    "status" to "NOT_PROVIDED",
                    "ground_truth" to null,
                    "note" to "No user tape-measure ground truth entered; do not perform accuracy comparison."
                )
            }
            gtFile.writeText(gson.toJson(gtPayload))

            // 4. Manifest
            val manifestFile = File(dir, "manifest.json")
            val manifest = mapOf(
                "schema_version" to "phase8d1.2-v1",
                "validation_session_id" to sid,
                "verification_tag" to CaptureVerificationTag.DEVICE_CAPTURED_UNVERIFIED.name,
                "device_model" to deviceModel,
                "android_version" to androidVersion,
                "abi" to abi,
                "arcore_session_id" to arCoreSessionId,
                "opencv_version" to openCvVersion,
                "submitted_frame_count" to submittedFrameCount,
                "stored_frame_count" to storedFrameCount,
                "dropped_queue_full_count" to droppedQueueFullCount,
                "dropped_stale_or_stopped_count" to droppedStaleOrStoppedCount,
                "dropped_max_frames_count" to droppedMaxFramesCount,
                "dropped_invalidated_count" to droppedInvalidatedCount,
                "storage_cap_bytes" to maxStorageBytes,
                "notes" to (notes ?: "Raw device capture only; NOT verified for production READY measurement.")
            )
            manifestFile.writeText(gson.toJson(manifest))

            // 5. Atomically generate checksums.sha256 for EVERY file in session directory (excluding checksums.sha256 & *.tmp)
            val checksumFile = writeChecksumsFile(dir)
            isFinalized = true

            StorageWriteResult(true, "NONE", null, dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }, sha256Hex(checksumFile))
        } catch (e: IOException) {
            isFinalized = false
            StorageWriteResult(false, "IO_FINALIZE_FAILED", e.message ?: "IOException")
        } catch (e: Exception) {
            isFinalized = false
            StorageWriteResult(false, "FINALIZE_ERROR", e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * PHASE 8-D.1 — Persists user-entered Ground Truth into `ground_truth.json` for an active or
     * finalized session and refreshes `checksums.sha256` if already finalized.
     */
    @Synchronized
    fun writeGroundTruth(groundTruth: GroundTruthBoxRecord): StorageWriteResult {
        val dir = currentSessionDir
            ?: return StorageWriteResult(false, "SESSION_NOT_OPEN", "no active session")
        if (!groundTruth.isProvidedAndValid()) {
            return StorageWriteResult(false, "INVALID_GROUND_TRUTH", "ground truth values are invalid")
        }
        return try {
            val gtFile = File(dir, "ground_truth.json")
            val gtPayload = mapOf(
                "status" to "USER_PROVIDED",
                "ground_truth" to groundTruth
            )
            gtFile.writeText(gson.toJson(gtPayload))
            if (isFinalized || File(dir, "checksums.sha256").exists()) {
                writeChecksumsFile(dir)
            }
            StorageWriteResult(true, "NONE", null, gtFile.length(), sha256Hex(gtFile))
        } catch (e: Exception) {
            StorageWriteResult(false, "GT_WRITE_ERROR", e.message ?: e.javaClass.simpleName)
        }
    }

    private fun writeChecksumsFile(dir: File): File {
        val checksumFile = File(dir, "checksums.sha256")
        val tmpFile = File(dir, "checksums.sha256.tmp")
        val allFiles = dir.walkTopDown()
            .filter { it.isFile && it.name != "checksums.sha256" && !it.name.endsWith(".tmp") }
            .sortedBy { it.relativeTo(dir).invariantSeparatorsPath }
            .toList()
        val lines = allFiles.map { f ->
            val rel = f.relativeTo(dir).invariantSeparatorsPath
            "${sha256Hex(f)}  $rel"
        }
        tmpFile.writeText(lines.joinToString("\n") + "\n")
        if (checksumFile.exists()) checksumFile.delete()
        if (!tmpFile.renameTo(checksumFile)) {
            checksumFile.writeText(tmpFile.readText())
            tmpFile.delete()
        }
        return checksumFile
    }
}
