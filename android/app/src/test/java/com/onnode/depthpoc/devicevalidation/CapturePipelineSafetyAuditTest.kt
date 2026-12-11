package com.onnode.depthpoc.devicevalidation

import com.onnode.depthpoc.corner.CornerDetectionResult
import com.onnode.depthpoc.corner.CornerDetectionStatus
import com.onnode.depthpoc.corner.DetectedCorner
import com.onnode.depthpoc.corner.DetectedRectangle
import com.onnode.depthpoc.fusion.ArCoreTransformSample
import com.onnode.depthpoc.fusion.CoordinateMappingStatus
import com.onnode.depthpoc.fusion.SynchronizationStatus
import com.onnode.depthpoc.measure.CameraIntrinsicsMm
import com.onnode.depthpoc.measure.MeasurementEngine
import com.onnode.depthpoc.measure.MeasurementStatus
import com.onnode.depthpoc.measure.Point3f
import com.onnode.depthpoc.multiframe.CameraPose4x4
import com.onnode.depthpoc.multiframe.InputVerificationState
import com.onnode.depthpoc.multiframe.MultiFrameInputValidator
import com.onnode.depthpoc.multiframe.MultiFrameValidationFailure
import com.onnode.depthpoc.multiframe.PerFrameRgbdPacket
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * PHASE 8-D.1.1 — 20 Capture Pipeline, Threading, Bounded Queue, Memory, YUV/Depth16 Integrity,
 * Lifecycle, OpenCV Self-Test, and ZIP Inner/Outer Checksum Safety Audit Tests.
 */
class CapturePipelineSafetyAuditTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun makeFullYuvRgb(w: Int = 16, h: Int = 12): RawRgbPlaneData {
        val yBuf = ByteBuffer.allocate(h * 20 + 8).apply {
            position(4)
            limit(4 + (h - 1) * 20 + w) // exact last-row valid span, no trailing padding
            for (i in position() until limit()) put(i, ((i * 7 + 3) and 0xFF).toByte())
        }
        val cw = (w + 1) / 2
        val ch = (h + 1) / 2
        val uBuf = ByteBuffer.allocate(ch * 18 + 6).apply {
            position(2)
            limit(2 + (ch - 1) * 18 + (cw - 1) * 2 + 1) // pixelStride=2 last-row exact span
            for (i in position() until limit()) put(i, ((i * 5 + 41) and 0xFF).toByte())
        }
        val vBuf = ByteBuffer.allocate(ch * 18 + 6).apply {
            position(3)
            limit(3 + (ch - 1) * 18 + (cw - 1) * 2 + 1)
            for (i in position() until limit()) put(i, ((i * 11 + 97) and 0xFF).toByte())
        }
        val yP = DeviceFrameCapture.extractRawPlane(yBuf, "Y", w, h, 20, 1)
        val uP = DeviceFrameCapture.extractRawPlane(uBuf, "U", cw, ch, 18, 2)
        val vP = DeviceFrameCapture.extractRawPlane(vBuf, "V", cw, ch, 18, 2)
        return RawRgbPlaneData(
            width = w, height = h, rowStride = 20, pixelStride = 1,
            pixelFormat = "YUV_420_888_FULL_YUV", convertedFromYuv = false,
            rawBytes = yP.rawBytes, yPlane = yP, uPlane = uP, vPlane = vP,
            yIncludesRowPadding = yP.includesRowPadding,
            yBufferPosition = yP.bufferPosition, yBufferLimit = yP.bufferLimit
        )
    }

    private fun makeRawDepth(w: Int = 8, h: Int = 6, basePos: Int = 6): RawDepth16Data {
        val rowStride = 20
        val pixelStride = 2
        val buf = ByteBuffer.allocate(basePos + h * rowStride + 4).order(ByteOrder.LITTLE_ENDIAN)
        buf.position(basePos)
        buf.limit(basePos + (h - 1) * rowStride + (w - 1) * pixelStride + 2)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val depthMm13 = 800 + y * 50 + x * 11 // 13-bit depth (0..8191)
                val conf3 = (x + y) and 0x07          // 3-bit confidence (0..7)
                val word = (conf3 shl 13) or depthMm13
                buf.putShort(basePos + y * rowStride + x * pixelStride, word.toShort())
            }
        }
        return DeviceFrameCapture.extractLosslessDepth16(buf, w, h, rowStride, pixelStride, ByteOrder.LITTLE_ENDIAN)
    }

    private fun makeFrame(
        sid: String,
        arSid: Long = 1001L,
        seq: Long = 1L,
        rgb: RawRgbPlaneData = makeFullYuvRgb(),
        depth: RawDepth16Data = makeRawDepth()
    ): CapturedDeviceFrame = CapturedDeviceFrame(
        validationSessionId = sid,
        sourceFrameId = seq,
        arCoreSessionId = arSid,
        frameSequence = seq,
        captureTimestampMs = 1_700_000_000_000L + seq,
        trackingState = "TRACKING",
        frameTimestampNs = CapturedField.acquired(10_000_000_000L + seq * 33_000_000L),
        rgbTimestampNs = CapturedField.acquired(10_001_000_000L + seq * 33_000_000L),
        depthTimestampNs = CapturedField.acquired(10_002_000_000L + seq * 33_000_000L),
        rgbImage = CapturedField.acquired(rgb),
        depth16Image = CapturedField.acquired(depth),
        cameraPose = CapturedField.acquired(
            CapturedPose(0.1f, 0.2f, 0.3f, 0f, 0f, 0f, 1f, floatArrayOf(
                1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0.1f, 0.2f, 0.3f, 1f
            ))
        ),
        cameraIntrinsics = CapturedField.acquired(CapturedIntrinsics(500f, 500f, 320f, 240f, 640, 480, "camera")),
        imageIntrinsics = CapturedField.acquired(CapturedIntrinsics(500f, 500f, 320f, 240f, 640, 480, "image")),
        textureIntrinsics = CapturedField.acquired(CapturedIntrinsics(125f, 125f, 80f, 60f, 160, 120, "texture")),
        rgbResolution = rgb.width to rgb.height,
        depthResolution = depth.width to depth.height,
        rgbRowStride = rgb.rowStride,
        rgbPixelStride = rgb.pixelStride,
        depthRowStride = depth.rowStride,
        depthPixelStride = depth.pixelStride,
        arCoreTransformSample = ArCoreTransformSample(640, 480, 0f to 0f, 1f to 0f, 0f to 1f, 1f to 1f),
        verificationTag = CaptureVerificationTag.DEVICE_CAPTURED_UNVERIFIED
    )

    // 1. GL Thread와 Storage Worker 스레드 엄격 분리 검증
    @Test
    fun t01_glThreadAndStorageWorker_strictlySeparated() {
        val pipeline = DiagnosticCapturePipeline()
        val session = DeviceValidationSession()
        val sid = session.prepareSession(1001L)
        session.startCapture()
        val st = DeviceCaptureStorage(tmp.newFolder("t01"))
        assertTrue(st.openSession(sid).ok)
        val gen = pipeline.beginSession(session, st, DevicePoseDiagnostic())

        val callerThread = Thread.currentThread().name
        val workerThreadRef = AtomicReference<String>("")
        val latch = CountDownLatch(1)
        try {
            assertTrue(
                pipeline.submitFrame(makeFrame(sid, 1001L, 1L), gen, onProcessed = { ev ->
                    workerThreadRef.set(ev.workerThreadName)
                    latch.countDown()
                })
            )
            assertTrue(latch.await(2, TimeUnit.SECONDS))
            assertNotEquals(callerThread, workerThreadRef.get())
            assertEquals(DiagnosticCapturePipeline.WORKER_THREAD_NAME, workerThreadRef.get())
        } finally {
            pipeline.shutdownAndAwait()
        }
    }

    // 2. Image.close() 전 원본 복사 완료 및 호출자 Buffer position/limit 무변경 검증
    @Test
    fun t02_imageBufferDeepCopiedBeforeClose_andCallerPositionUnchanged() {
        val srcY = ByteBuffer.allocate(300).apply {
            position(10)
            limit(10 + 11 * 20 + 16)
            for (i in position() until limit()) put(i, ((i * 9) and 0xFF).toByte())
        }
        val origPos = srcY.position()
        val origLim = srcY.limit()
        val planeY = DeviceFrameCapture.extractRawPlane(srcY, "Y", 16, 12, 20, 1)
        val expectedCopy = planeY.rawBytes.copyOf()

        // Caller buffer position & limit must be completely untouched
        assertEquals(origPos, srcY.position())
        assertEquals(origLim, srcY.limit())

        // Mutating / invalidating source buffer (simulating Image.close() buffer reuse) MUST NOT alter extracted bytes
        for (i in 0 until srcY.limit()) srcY.put(i, 0xFF.toByte())
        assertArrayEquals(expectedCopy, planeY.rawBytes)
    }

    // 3. Image.close() 후 원본 Buffer 무효화 상태에서도 Storage Worker가 안전하게 저장
    @Test
    fun t03_afterImageClose_storageWorkerNeverReferencesOriginalByteBuffer() {
        val rawBuf = ByteBuffer.allocate(8 * 6 * 2 + 10).order(ByteOrder.LITTLE_ENDIAN)
        rawBuf.position(4)
        rawBuf.limit(4 + 8 * 6 * 2)
        for (i in 0 until 48) rawBuf.putShort(4 + i * 2, (1500 + i * 7).toShort())

        val depthCopied = DeviceFrameCapture.extractLosslessDepth16(rawBuf, 8, 6, 16, 2, ByteOrder.LITTLE_ENDIAN)
        // Simulate Image.close() wiping underlying native buffer memory BEFORE worker writes to disk
        for (i in 0 until rawBuf.limit()) rawBuf.put(i, 0.toByte())

        val pipeline = DiagnosticCapturePipeline()
        val session = DeviceValidationSession()
        val sid = session.prepareSession(1001L)
        session.startCapture()
        val st = DeviceCaptureStorage(tmp.newFolder("t03"))
        assertTrue(st.openSession(sid).ok)
        val gen = pipeline.beginSession(session, st, DevicePoseDiagnostic())
        val latch = CountDownLatch(1)
        try {
            assertTrue(pipeline.submitFrame(makeFrame(sid, 1001L, 1L, depth = depthCopied), gen, onProcessed = { latch.countDown() }))
            assertTrue(latch.await(2, TimeUnit.SECONDS))
            val saved = File(st.sessionDirectory(), "depth16/frame_000001.depth16.bin").readBytes()
            assertArrayEquals(depthCopied.rawLittleEndianBytes, saved)
        } finally {
            pipeline.shutdownAndAwait()
        }
    }

    // 4. Queue 최대 크기 유지 검증
    @Test
    fun t04_boundedQueue_enforcesMaxCapacity() {
        val pipeline = DiagnosticCapturePipeline(maxQueueCapacity = 2)
        val session = DeviceValidationSession()
        val sid = session.prepareSession(1001L)
        session.startCapture()
        val st = DeviceCaptureStorage(tmp.newFolder("t04"))
        assertTrue(st.openSession(sid).ok)
        val gen = pipeline.beginSession(session, st, DevicePoseDiagnostic())

        val blockWorker = CountDownLatch(1)
        val workerEntered = CountDownLatch(1)
        try {
            // Occupy single worker thread via onProcessed callback latch
            assertTrue(
                pipeline.submitFrame(makeFrame(sid, 1001L, 1L), gen, onProcessed = {
                    workerEntered.countDown()
                    blockWorker.await(3, TimeUnit.SECONDS)
                })
            )
            assertTrue(workerEntered.await(2, TimeUnit.SECONDS))

            // Fill bounded queue (capacity = 2)
            assertTrue(pipeline.submitFrame(makeFrame(sid, 1001L, 2L), gen))
            assertTrue(pipeline.submitFrame(makeFrame(sid, 1001L, 3L), gen))
            assertEquals(2, pipeline.stats().queuedTasks)

            // 4th frame MUST be rejected (queue full)
            assertFalse(pipeline.submitFrame(makeFrame(sid, 1001L, 4L), gen))
            assertEquals(1L, pipeline.stats().droppedQueueFull)
            assertTrue(pipeline.stats().queuedTasks <= 2)
        } finally {
            blockWorker.countDown()
            pipeline.shutdownAndAwait()
        }
    }

    // 5. Queue Full 시 프레임 드롭이 manifest.json 및 timestamp_summary.json에 숨기지 않고 기록됨
    @Test
    fun t05_queueFull_recordsExplicitFrameDropsInManifestAndTimestampSummary() {
        val pipeline = DiagnosticCapturePipeline(maxQueueCapacity = 1)
        val session = DeviceValidationSession()
        val sid = session.prepareSession(1001L)
        session.startCapture()
        val st = DeviceCaptureStorage(tmp.newFolder("t05"))
        assertTrue(st.openSession(sid).ok)
        val gen = pipeline.beginSession(session, st, DevicePoseDiagnostic())

        val block = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val finLatch = CountDownLatch(1)
        try {
            assertTrue(pipeline.submitFrame(makeFrame(sid, 1001L, 1L), gen, onProcessed = {
                entered.countDown()
                block.await(3, TimeUnit.SECONDS)
            }))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(pipeline.submitFrame(makeFrame(sid, 1001L, 2L), gen))  // fills queue(1)
            assertFalse(pipeline.submitFrame(makeFrame(sid, 1001L, 3L), gen)) // drop #1
            assertFalse(pipeline.submitFrame(makeFrame(sid, 1001L, 4L), gen)) // drop #2
            block.countDown()

            assertTrue(
                pipeline.stopAndFinalize("Galaxy", "Android 14", "arm64-v8a", "4.10.0", null, "drop test") { ok, _ ->
                    if (ok) finLatch.countDown()
                }
            )
            assertTrue(finLatch.await(3, TimeUnit.SECONDS))
            val manifest = File(st.sessionDirectory(), "manifest.json").readText()
            val tsSummary = File(st.sessionDirectory(), "diagnostics/timestamp_summary.json").readText()
            assertTrue("manifest missing drop count: $manifest", manifest.contains(""""dropped_queue_full_count": 2"""))
            assertTrue("tsSummary missing drop count: $tsSummary", tsSummary.contains(""""dropped_queue_full_count": 2"""))
        } finally {
            block.countDown()
            pipeline.shutdownAndAwait()
        }
    }

    // 6. Capture Stop 후 저장 즉시 차단
    @Test
    fun t06_captureStop_blocksAllSubsequentFramePersistence() {
        val pipeline = DiagnosticCapturePipeline()
        val session = DeviceValidationSession()
        val sid = session.prepareSession(1001L)
        session.startCapture()
        val st = DeviceCaptureStorage(tmp.newFolder("t06"))
        assertTrue(st.openSession(sid).ok)
        val gen = pipeline.beginSession(session, st, DevicePoseDiagnostic())

        val f1Done = CountDownLatch(1)
        val stopDone = CountDownLatch(1)
        try {
            assertTrue(pipeline.submitFrame(makeFrame(sid, 1001L, 1L), gen, onProcessed = { f1Done.countDown() }))
            assertTrue(f1Done.await(2, TimeUnit.SECONDS))
            assertTrue(pipeline.stopAndFinalize("Galaxy", "Android 14", "arm64-v8a", "4.10.0", null, null) { _, _ -> stopDone.countDown() })
            // Immediately after stop, new frames MUST be rejected
            assertFalse(pipeline.submitFrame(makeFrame(sid, 1001L, 2L), gen))
            assertTrue(stopDone.await(2, TimeUnit.SECONDS))
            assertEquals(1, st.storedFrames())
            assertTrue(pipeline.stats().droppedStaleOrStopped >= 1L)
        } finally {
            pipeline.shutdownAndAwait()
        }
    }

    // 7. Stale Worker 차단 (Generation Token Fence)
    @Test
    fun t07_staleWorker_fencedOffByGenerationToken() {
        val pipeline = DiagnosticCapturePipeline()
        val s1 = DeviceValidationSession()
        val sid1 = s1.prepareSession(1001L)
        s1.startCapture()
        val st1 = DeviceCaptureStorage(tmp.newFolder("t07_1"))
        assertTrue(st1.openSession(sid1).ok)
        val gen1 = pipeline.beginSession(s1, st1, DevicePoseDiagnostic())

        // Reset and open a completely new session (gen2)
        pipeline.resetAndInvalidate()
        val s2 = DeviceValidationSession()
        val sid2 = s2.prepareSession(2002L)
        s2.startCapture()
        val st2 = DeviceCaptureStorage(tmp.newFolder("t07_2"))
        assertTrue(st2.openSession(sid2).ok)
        val gen2 = pipeline.beginSession(s2, st2, DevicePoseDiagnostic())

        try {
            assertTrue(gen2 > gen1)
            // Submitting with stale generation MUST be rejected and NEVER touch st2
            assertFalse(pipeline.submitFrame(makeFrame(sid2, 2002L, 1L), expectedGeneration = gen1))
            assertEquals(0, st2.storedFrames())

            val okLatch = CountDownLatch(1)
            assertTrue(pipeline.submitFrame(makeFrame(sid2, 2002L, 1L), expectedGeneration = gen2, onProcessed = { okLatch.countDown() }))
            assertTrue(okLatch.await(2, TimeUnit.SECONDS))
            assertEquals(1, st2.storedFrames())
        } finally {
            pipeline.shutdownAndAwait()
        }
    }

    // 8. Session 변경 시 교차 세션 작업 무효화
    @Test
    fun t08_sessionChange_invalidatesCrossSessionFrames() {
        val pipeline = DiagnosticCapturePipeline()
        val session = DeviceValidationSession()
        val sid = session.prepareSession(1001L)
        session.startCapture()
        val st = DeviceCaptureStorage(tmp.newFolder("t08"))
        assertTrue(st.openSession(sid).ok)
        val gen = pipeline.beginSession(session, st, DevicePoseDiagnostic())

        try {
            assertFalse(pipeline.submitFrame(makeFrame(sid, arSid = 9999L, seq = 1L), gen))
            assertFalse(pipeline.submitFrame(makeFrame("wrong_sid", arSid = 1001L, seq = 2L), gen))
            assertEquals(0, st.storedFrames())
            assertEquals(2L, pipeline.stats().droppedStaleOrStopped)
        } finally {
            pipeline.shutdownAndAwait()
        }
    }

    // 9. Y/U/V 원본 바이트 복원 (pixelStride=1, pixelStride=2, rowStride>width, position>0, limit<capacity, 마지막 행 부분 노출)
    @Test
    fun t09_yuvPlanes_nonZeroPositionSmallerLimitAndLastRowPartialBounds_exactRestore() {
        val rgb = makeFullYuvRgb(16, 12)
        assertTrue(rgb.hasFullYuv420Planes)
        assertTrue(rgb.yPlane!!.isValidForReconstruction)
        assertTrue(rgb.uPlane!!.isValidForReconstruction)
        assertTrue(rgb.vPlane!!.isValidForReconstruction)
        assertEquals(4, rgb.yPlane!!.bufferPosition)
        assertEquals(2, rgb.uPlane!!.bufferPosition)
        assertEquals(3, rgb.vPlane!!.bufferPosition)

        val st = DeviceCaptureStorage(tmp.newFolder("t09"))
        assertTrue(st.openSession("yuv9").ok)
        assertTrue(st.writeFrame(makeFrame("yuv9", 1001L, 1L, rgb = rgb)).ok)

        assertArrayEquals(rgb.yPlane!!.rawBytes, File(st.sessionDirectory(), "rgb/frame_000001_y.bin").readBytes())
        assertArrayEquals(rgb.uPlane!!.rawBytes, File(st.sessionDirectory(), "rgb/frame_000001_u.bin").readBytes())
        assertArrayEquals(rgb.vPlane!!.rawBytes, File(st.sessionDirectory(), "rgb/frame_000001_v.bin").readBytes())
    }

    // 10. 비정상 Stride / 빈 버퍼 / 잘린 버퍼 / U 또는 V 누락 거부 검증
    @Test
    fun t10_abnormalStrideEmptyBufferAndTruncatedBuffer_rejectedCleanly() {
        // Empty buffer
        val emptyBuf = ByteBuffer.allocate(0)
        assertThrowsIllegalArgument { DeviceFrameCapture.extractRawPlane(emptyBuf, "Y", 16, 12, 16, 1) }

        // Abnormal rowStride < lastRowValidSpan (pixelStride=2, w=8 -> lastRowSpan=15, rowStride=10 invalid)
        val okSized = ByteBuffer.allocate(200)
        assertThrowsIllegalArgument { DeviceFrameCapture.extractRawPlane(okSized, "U", 8, 6, 10, 2) }

        // Truncated buffer (remaining < minRequired)
        val truncBuf = ByteBuffer.allocate(50)
        assertThrowsIllegalArgument { DeviceFrameCapture.extractRawPlane(truncBuf, "Y", 16, 12, 16, 1) }

        // Missing V plane must NEVER claim hasFullYuv420Planes
        val full = makeFullYuvRgb()
        val missingV = full.copy(vPlane = null)
        assertFalse(missingV.hasFullYuv420Planes)
    }

    // 11. Depth16 Little-Endian 무손실 + non-zero position + 13-bit 깊이 / 3-bit 신뢰도 분리 + 비정상 stride 거부
    @Test
    fun t11_depth16_nonZeroBufferPositionLittleEndianAndConfidenceBitSeparation() {
        val depth = makeRawDepth(w = 8, h = 6, basePos = 6)
        assertEquals(8 * 6 * 2, depth.rawLittleEndianBytes.size)
        for (y in 0 until 6) {
            for (x in 0 until 8) {
                val expectedDepth13 = 800 + y * 50 + x * 11
                val expectedConf3 = (x + y) and 0x07
                val expectedRaw = (expectedConf3 shl 13) or expectedDepth13
                assertEquals(expectedRaw, depth.readRawUint16At(x, y))
                assertEquals(expectedDepth13, depth.readDepthMm13BitAt(x, y))
                assertEquals(expectedConf3, depth.readConfidence3BitAt(x, y))
            }
        }
        // Abnormal rowStride & truncated buffer must throw
        assertThrowsIllegalArgument {
            DeviceFrameCapture.extractLosslessDepth16(ByteBuffer.allocate(200), 8, 6, 12, 2)
        }
        assertThrowsIllegalArgument {
            DeviceFrameCapture.extractLosslessDepth16(ByteBuffer.allocate(20), 8, 6, 16, 2)
        }
    }

    // 12. 저장 실패 시 부분 파일 롤백 및 재시도 중복 없음 검증
    @Test
    fun t12_storageWriteFailure_rollsBackPartialFilesWithoutRetryDuplication() {
        val st = DeviceCaptureStorage(tmp.newFolder("t12"))
        assertTrue(st.openSession("rb1").ok)
        val dir = st.sessionDirectory()!!
        // Sabotage `frames.jsonl` as a directory so appendText throws IOException AFTER rgb/depth files are written
        assertTrue(File(dir, "frames.jsonl").mkdirs())

        val wr = st.writeFrame(makeFrame("rb1", 1001L, 1L))
        assertFalse(wr.ok)
        assertEquals(0, st.storedFrames())
        // All partial files created before the failure MUST be rolled back
        assertFalse(File(dir, "rgb/frame_000001_y.bin").exists())
        assertFalse(File(dir, "rgb/frame_000001_u.bin").exists())
        assertFalse(File(dir, "rgb/frame_000001_v.bin").exists())
        assertFalse(File(dir, "depth16/frame_000001.depth16.bin").exists())
    }

    // 13. SHA-256 불일치 검출 (외부 ZIP SHA-256 vs 내부 파일 SHA-256 분리 검증)
    @Test
    fun t13_sha256Mismatch_detectedForOuterZipAndInnerFiles() {
        val st = DeviceCaptureStorage(tmp.newFolder("t13_s"))
        assertTrue(st.openSession("sha13").ok)
        assertTrue(st.writeFrame(makeFrame("sha13", 1001L, 1L)).ok)
        assertTrue(st.finalizeSession("Galaxy", "Android 14", "arm64-v8a", 1001L, "4.10.0").ok)

        val outDir = tmp.newFolder("t13_out")
        val exp = DeviceCaptureExporter.exportSessionToZip(st.sessionDirectory()!!, "sha13", outDir)
        assertTrue(exp.ok)

        // Outer ZIP SHA mismatch
        val outerBad = DeviceCaptureExporter.verifyExportedZip(exp.zipFile!!, "sha13", "f".repeat(64))
        assertFalse(outerBad.ok)

        // Tamper inner file on disk WITHOUT updating checksums.sha256, then zip -> inner verifier MUST catch it
        File(st.sessionDirectory(), "rgb/frame_000001_y.bin").appendBytes(byteArrayOf(0x01))
        val expTampered = DeviceCaptureExporter.exportSessionToZip(st.sessionDirectory()!!, "sha13", outDir, nowMs = System.currentTimeMillis() + 5000L)
        assertTrue(expTampered.ok)
        val innerBad = DeviceCaptureExporter.verifyExportedZip(expTampered.zipFile!!, "sha13", expTampered.zipSha256)
        assertFalse("Inner SHA mismatch must fail verification", innerBad.ok)
        assertTrue(innerBad.innerChecksumMismatches.any { it.contains("rgb/frame_000001_y.bin") })
    }

    // 14. ZIP 내부 파일 전수 무결성 검증 및 누락/중복 검출
    @Test
    fun t14_zipInnerIntegrity_verifiesAllChecksumsAndDetectsMissingOrDuplicateEntries() {
        val st = DeviceCaptureStorage(tmp.newFolder("t14_s"))
        assertTrue(st.openSession("zip14").ok)
        assertTrue(st.writeFrame(makeFrame("zip14", 1001L, 1L)).ok)
        assertTrue(st.finalizeSession("Galaxy", "Android 14", "arm64-v8a", 1001L, "4.10.0").ok)

        val outDir = tmp.newFolder("t14_out")
        val exp = DeviceCaptureExporter.exportSessionToZip(st.sessionDirectory()!!, "zip14", outDir)
        assertTrue(exp.ok)
        val okVerify = DeviceCaptureExporter.verifyExportedZip(exp.zipFile!!, "zip14", exp.zipSha256)
        assertTrue("Expected full ZIP verification pass: ${okVerify.errorMessage}", okVerify.ok)
        assertTrue("Expected >= 7 verified inner files, got ${okVerify.verifiedInnerFileCount}", okVerify.verifiedInnerFileCount >= 7)
        assertTrue(okVerify.innerChecksumMismatches.isEmpty())
        assertTrue(okVerify.duplicateEntries.isEmpty())

        // Missing file referenced by checksums.sha256
        val missingZip = File(outDir, "missing_inner.zip")
        ZipOutputStream(FileOutputStream(missingZip)).use { zos ->
            zos.putNextEntry(ZipEntry("session_m1/manifest.json")); zos.write("{}".toByteArray()); zos.closeEntry()
            zos.putNextEntry(ZipEntry("session_m1/ground_truth.json")); zos.write("{}".toByteArray()); zos.closeEntry()
            zos.putNextEntry(ZipEntry("session_m1/checksums.sha256"))
            zos.write("${"a".repeat(64)}  rgb/frame_000001_y.bin\n".toByteArray())
            zos.closeEntry()
        }
        val mVerify = DeviceCaptureExporter.verifyExportedZip(missingZip, "m1")
        assertFalse(mVerify.ok)
        assertTrue(mVerify.innerChecksumMismatches.any { it.contains("missing inner file") })
    }

    // 15. Activity 종료 시 Graceful Worker Shutdown (진행 중 단일 쓰기 완료 후 정리 + 신규 차단)
    @Test
    fun t15_activityDestroy_gracefulShutdownAwaitsInFlightAndBlocksNewWork() {
        val pipeline = DiagnosticCapturePipeline()
        val session = DeviceValidationSession()
        val sid = session.prepareSession(1001L)
        session.startCapture()
        val st = DeviceCaptureStorage(tmp.newFolder("t15"))
        assertTrue(st.openSession(sid).ok)
        val gen = pipeline.beginSession(session, st, DevicePoseDiagnostic())

        val done = CountDownLatch(1)
        assertTrue(pipeline.submitFrame(makeFrame(sid, 1001L, 1L), gen, onProcessed = { done.countDown() }))
        assertTrue(done.await(2, TimeUnit.SECONDS))

        assertTrue(pipeline.shutdownAndAwait(2000L))
        assertTrue(pipeline.stats().isShutDown)
        assertFalse(pipeline.submitFrame(makeFrame(sid, 1001L, 2L), gen))
        assertFalse(pipeline.runControlTask { })
    }

    // 16. OpenCV Self-Test 정직한 예외 표기 및 예외 발생 시 리소스 해제 패턴 검증
    @Test
    fun t16_openCvSelfTest_honestExceptionWordingAndResourceCleanupOnException() {
        val released = AtomicInteger(0)
        val failingOps = object : OpenCvSelfTestOperations {
            override fun initLocal() = true to null
            override fun coreVersion() = "4.10.0"
            override fun runMatCreateAndRelease(): Boolean {
                try {
                    throw RuntimeException("simulated JNI mat failure")
                } finally {
                    released.incrementAndGet()
                }
            }
            override fun runGaussianBlur() = true
            override fun runCanny() = true
            override fun runFindContours() = 2
            override fun runApproxPolyDp() = true
            override fun runRepeatedIterations(count: Int) = count
            override fun runFourCornerDetection() = true to "ok"
        }
        val rep = DeviceOpenCvSelfTest.run(ops = failingOps)
        assertEquals(SelfTestStatus.FAIL, rep.overallStatus)
        assertEquals(1, released.get())
        val step12 = rep.steps.first { it.stepIndex == 12 }
        assertTrue(step12.name.contains("In-Process Runtime Exception Check"))
        assertNotNull(rep.exceptionMessage)
    }

    // 17. 최대 캡처 프레임 수 상한(maxCapturedFrames) 강제 검증
    @Test
    fun t17_maxCapturedFramesCap_enforcedCleanly() {
        val pipeline = DiagnosticCapturePipeline(maxQueueCapacity = 4, maxCapturedFrames = 2L)
        val session = DeviceValidationSession()
        val sid = session.prepareSession(1001L)
        session.startCapture()
        val st = DeviceCaptureStorage(tmp.newFolder("t17"))
        assertTrue(st.openSession(sid).ok)
        val gen = pipeline.beginSession(session, st, DevicePoseDiagnostic())

        try {
            val l1 = CountDownLatch(1)
            assertTrue(pipeline.submitFrame(makeFrame(sid, 1001L, 1L), gen, onProcessed = { l1.countDown() }))
            assertTrue(l1.await(2, TimeUnit.SECONDS))

            val l2 = CountDownLatch(1)
            assertTrue(pipeline.submitFrame(makeFrame(sid, 1001L, 2L), gen, onProcessed = { l2.countDown() }))
            assertTrue(l2.await(2, TimeUnit.SECONDS))

            // 3rd frame exceeds maxCapturedFrames=2
            assertFalse(pipeline.submitFrame(makeFrame(sid, 1001L, 3L), gen))
            assertEquals(1L, pipeline.stats().droppedMaxFramesReached)
            assertEquals(2, st.storedFrames())
        } finally {
            pipeline.shutdownAndAwait()
        }
    }

    // 18. 기존 DEVICE_UNVERIFIED 차단 정책 불변 확인
    @Test
    fun t18_deviceUnverified_blockingPolicyMaintained() {
        val f = makeFrame("blk18")
        assertEquals(InputVerificationState.DEVICE_UNVERIFIED, f.toMultiFrameVerificationState())
        val rect = DetectedRectangle(
            corners = listOf(
                DetectedCorner(10f, 10f, 0.9f), DetectedCorner(100f, 10f, 0.9f),
                DetectedCorner(100f, 100f, 0.9f), DetectedCorner(10f, 100f, 0.9f)
            ),
            confidence = 0.9f, boundingArea = 8100.0,
            sourceFrameTimestamp = 100L, imageTimestampNs = 100L, imageWidth = 640, imageHeight = 480
        )
        val pkt = PerFrameRgbdPacket(
            sessionId = 1L, frameSequence = 1L,
            frameTimestampNs = 100L, rgbImageTimestampNs = 100L, depthImageTimestampNs = 100L,
            cameraPose = CameraPose4x4.identity(),
            cameraIntrinsics = CameraIntrinsicsMm(500f, 500f, 320f, 240f, 640, 480, false),
            rgbResolution = 640 to 480, depthResolution = 160 to 120,
            pointCloud = listOf(Point3f(0f, 0f, -1f)),
            rgbDetection = CornerDetectionResult(CornerDetectionStatus.DETECTED, listOf(rect), rect, null, 2.0, "OPENCV", 1L),
            depthSamplingResult = null,
            coordinateMappingStatus = CoordinateMappingStatus.MAPPED_INTRINSICS_RAY,
            synchronizationStatus = SynchronizationStatus.SYNCHRONIZED_SAME_FRAME,
            trackingState = "TRACKING", sourceFrameId = 1L,
            inputVerificationState = f.toMultiFrameVerificationState()
        )
        val res = MultiFrameInputValidator.validate(pkt, 1L, 0L, 0L)
        assertFalse(res.valid)
        assertEquals(MultiFrameValidationFailure.COORDINATE_UNVERIFIED, res.failure)
    }

    // 19. 기존 READY 정책 회귀 확인
    @Test
    fun t19_existingReadyPolicy_regression() {
        val engine = MeasurementEngine()
        engine.startNewSession()
        val out = engine.measure()
        assertNotEquals(MeasurementStatus.MEASUREMENT_READY, out.status)
        assertNull(out.dimensions)
        assertFalse(engine.canPersistFinalDimensions(out))
    }

    // 20. 저장 용량 상한 초과 시 세션 안전 중단 및 부분 파일 미잔존
    @Test
    fun t20_storageLimitExceeded_marksSessionFailedWithNoPartialFiles() {
        val pipeline = DiagnosticCapturePipeline()
        val session = DeviceValidationSession()
        val sid = session.prepareSession(1001L)
        session.startCapture()
        val st = DeviceCaptureStorage(tmp.newFolder("t20"), maxStorageBytes = 1024L)
        assertTrue(st.openSession(sid).ok)
        val gen = pipeline.beginSession(session, st, DevicePoseDiagnostic())

        val errLatch = CountDownLatch(1)
        val errMsg = AtomicReference<String>("")
        try {
            assertTrue(
                pipeline.submitFrame(makeFrame(sid, 1001L, 1L), gen, onError = { e ->
                    errMsg.set(e)
                    errLatch.countDown()
                })
            )
            assertTrue(errLatch.await(2, TimeUnit.SECONDS))
            assertTrue(errMsg.get().contains("STORAGE_LIMIT_EXCEEDED"))
            assertEquals(ValidationSessionState.FAILED, session.state)
            assertEquals(0, st.storedFrames())
            assertFalse(File(st.sessionDirectory(), "rgb/frame_000001_y.bin").exists())
        } finally {
            pipeline.shutdownAndAwait()
        }
    }

    private fun assertThrowsIllegalArgument(block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected IllegalArgumentException but none was thrown")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }
}
