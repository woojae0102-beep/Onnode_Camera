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
import com.onnode.depthpoc.multiframe.MultiFrameConfig
import com.onnode.depthpoc.multiframe.MultiFrameInputValidator
import com.onnode.depthpoc.multiframe.MultiFrameRgbdFusionEngine
import com.onnode.depthpoc.multiframe.MultiFrameValidationFailure
import com.onnode.depthpoc.multiframe.MultiFrameWorker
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
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile

/**
 * PHASE 8-D — 24 required unit tests for the Galaxy Device Validation Harness,
 * Raw Capture Storage, ZIP Exporter, Alignment/Pose Diagnostics, and Safety Boundaries.
 */
class DeviceValidationHarnessTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun makeRawDepth(w: Int = 8, h: Int = 6, rowStride: Int = 20, pixelStride: Int = 2): RawDepth16Data {
        val buf = ByteBuffer.allocate(h * rowStride).order(ByteOrder.LITTLE_ENDIAN)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val mm = 1000 + y * 100 + x * 13 // distinct 16-bit values (> 255 to verify lossless 16-bit)
                buf.putShort(y * rowStride + x * pixelStride, mm.toShort())
            }
        }
        return DeviceFrameCapture.extractLosslessDepth16(buf, w, h, rowStride, pixelStride, ByteOrder.LITTLE_ENDIAN)
    }

    private fun makeRawRgb(w: Int = 16, h: Int = 12, rowStride: Int = 32, pixelStride: Int = 1): RawRgbPlaneData {
        val bytes = ByteArray(w * h) { i -> ((i * 7) and 0xFF).toByte() }
        return RawRgbPlaneData(
            width = w, height = h, rowStride = rowStride, pixelStride = pixelStride,
            pixelFormat = "YUV_420_888_Y_PLANE", convertedFromYuv = false, rawBytes = bytes
        )
    }

    private fun makeFrame(
        validationSid: String = "test_sess_1",
        arSid: Long = 10L,
        seq: Long = 1L,
        frameTs: Long = 10_000_000_000L,
        rgbTs: Long = 10_001_000_000L,
        depthTs: Long = 10_004_000_000L,
        tracking: String = "TRACKING",
        rgb: RawRgbPlaneData? = makeRawRgb(),
        depth: RawDepth16Data? = makeRawDepth(),
        pose: CapturedPose? = CapturedPose(
            0.1f, 0.2f, 0.3f, 0f, 0f, 0f, 1f,
            floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0.1f, 0.2f, 0.3f, 1f)
        ),
        kImg: CapturedIntrinsics? = CapturedIntrinsics(500f, 500f, 320f, 240f, 640, 480, "imageIntrinsics"),
        kTex: CapturedIntrinsics? = CapturedIntrinsics(125f, 125f, 80f, 60f, 160, 120, "textureIntrinsics"),
        arSample: ArCoreTransformSample? = ArCoreTransformSample(
            640, 480, 0f to 0f, 1f to 0f, 0f to 1f, 1f to 1f
        ),
        rgbRes: Pair<Int, Int>? = rgb?.let { it.width to it.height },
        depthRes: Pair<Int, Int>? = depth?.let { it.width to it.height }
    ): CapturedDeviceFrame = CapturedDeviceFrame(
        validationSessionId = validationSid,
        sourceFrameId = seq,
        arCoreSessionId = arSid,
        frameSequence = seq,
        captureTimestampMs = 1_700_000_000_000L + seq * 33L,
        trackingState = tracking,
        frameTimestampNs = CapturedField.acquired(frameTs),
        rgbTimestampNs = CapturedField.acquired(rgbTs),
        depthTimestampNs = CapturedField.acquired(depthTs),
        rgbImage = if (rgb != null) CapturedField.acquired(rgb) else CapturedField.unavailable("no rgb"),
        depth16Image = if (depth != null) CapturedField.acquired(depth) else CapturedField.unavailable("no depth"),
        cameraPose = if (pose != null && pose.isFinite()) CapturedField.acquired(pose) else CapturedField.invalid(pose, "bad pose"),
        cameraIntrinsics = if (kImg != null) CapturedField.acquired(kImg) else CapturedField.unavailable(),
        imageIntrinsics = if (kImg != null) CapturedField.acquired(kImg) else CapturedField.unavailable(),
        textureIntrinsics = if (kTex != null) CapturedField.acquired(kTex) else CapturedField.unavailable(),
        rgbResolution = rgbRes,
        depthResolution = depthRes,
        rgbRowStride = rgb?.rowStride,
        rgbPixelStride = rgb?.pixelStride,
        depthRowStride = depth?.rowStride,
        depthPixelStride = depth?.pixelStride,
        arCoreTransformSample = arSample,
        verificationTag = CaptureVerificationTag.DEVICE_CAPTURED_UNVERIFIED
    )

    // 1. Session ID 생성 및 분리
    @Test
    fun t01_sessionId_generationAndIsolation() {
        val s = DeviceValidationSession()
        val id1 = s.prepareSession(arCoreSessionId = 1L)
        assertTrue(s.startCapture())
        val fWrong = makeFrame(validationSid = "other_session", arSid = 1L, seq = 1L)
        assertFalse(s.acceptFrame(fWrong).first)

        val id2 = s.prepareSession(arCoreSessionId = 2L)
        assertNotEquals(id1, id2)
        assertEquals(ValidationSessionState.READY_TO_CAPTURE, s.state)
    }

    // 2. Frame Sequence 보존 및 단조 증가
    @Test
    fun t02_frameSequence_preservedAndMonotonic() {
        val s = DeviceValidationSession()
        val sid = s.prepareSession(10L)
        assertTrue(s.startCapture())
        assertTrue(s.acceptFrame(makeFrame(validationSid = sid, arSid = 10L, seq = 5L)).first)
        assertEquals(5L, s.lastFrameSequence)
        assertFalse(s.acceptFrame(makeFrame(validationSid = sid, arSid = 10L, seq = 5L)).first)
        assertFalse(s.acceptFrame(makeFrame(validationSid = sid, arSid = 10L, seq = 4L)).first)
        assertTrue(s.acceptFrame(makeFrame(validationSid = sid, arSid = 10L, seq = 6L)).first)
    }

    // 3. Timestamp 보존
    @Test
    fun t03_timestamps_preservedInStorageJsonl() {
        val dir = tmp.newFolder("t03")
        val st = DeviceCaptureStorage(dir)
        assertTrue(st.openSession("ts1").ok)
        val f = makeFrame(validationSid = "ts1", frameTs = 111L, rgbTs = 222L, depthTs = 333L)
        assertTrue(st.writeFrame(f).ok)
        val line = File(st.sessionDirectory(), "frames.jsonl").readText()
        assertTrue(line.contains("111"))
        assertTrue(line.contains("222"))
        assertTrue(line.contains("333"))
    }

    // 4. RGB/Depth 해상도 보존
    @Test
    fun t04_resolutions_preserved() {
        val f = makeFrame(rgb = makeRawRgb(64, 48), depth = makeRawDepth(16, 12, rowStride = 32))
        assertEquals(64 to 48, f.rgbResolution)
        assertEquals(16 to 12, f.depthResolution)
    }

    // 5. Row Stride 보존
    @Test
    fun t05_rowStride_preservedForRgbAndDepth() {
        val f = makeFrame(
            rgb = makeRawRgb(16, 12, rowStride = 48, pixelStride = 1),
            depth = makeRawDepth(8, 6, rowStride = 24, pixelStride = 2)
        )
        assertEquals(48, f.rgbRowStride)
        assertEquals(24, f.depthRowStride)
    }

    // 6. Pixel Stride 보존
    @Test
    fun t06_pixelStride_preservedForRgbAndDepth() {
        val f = makeFrame(
            rgb = makeRawRgb(16, 12, rowStride = 32, pixelStride = 2),
            depth = makeRawDepth(8, 6, rowStride = 32, pixelStride = 4)
        )
        assertEquals(2, f.rgbPixelStride)
        assertEquals(4, f.depthPixelStride)
    }

    // 7. Depth16 원본 데이터 무손실 저장 (16-bit > 255mm 값 정확 복원)
    @Test
    fun t07_depth16_lossless16BitStorageAndRoundTrip() {
        val dir = tmp.newFolder("t07")
        val st = DeviceCaptureStorage(dir)
        assertTrue(st.openSession("d16").ok)
        val rawDepth = makeRawDepth(w = 8, h = 6, rowStride = 24, pixelStride = 2)
        val f = makeFrame(validationSid = "d16", seq = 1L, depth = rawDepth)
        assertTrue(st.writeFrame(f).ok)

        val storedFile = File(st.sessionDirectory(), "depth16/frame_000001.depth16.bin")
        assertTrue(storedFile.exists())
        val bytes = storedFile.readBytes()
        assertEquals(8 * 6 * 2, bytes.size)
        assertArrayEquals(rawDepth.rawLittleEndianBytes, bytes)
        // Verify exact 16-bit value at (x=7, y=5): 1000 + 500 + 91 = 1591 mm
        val off = (5 * 8 + 7) * 2
        val mm = (bytes[off].toInt() and 0xFF) or ((bytes[off + 1].toInt() and 0xFF) shl 8)
        assertEquals(1591, mm)
    }

    // 8. RGB 좌표 범위 검증
    @Test
    fun t08_alignmentDiagnostic_validatesRgbCoordinateBounds() {
        val f = makeFrame(rgbRes = 640 to 480, depthRes = 160 to 120)
        val report = DeviceRgbDepthAlignmentDiagnostic.analyze(
            f,
            probePoints = listOf(
                Triple("oob_neg", -5f, 100f),
                Triple("oob_high", 700f, 100f),
                Triple("ok_center", 320f, 240f)
            )
        )
        assertEquals(1, report.validMappingCount)
        assertEquals(2, report.invalidMappingCount)
        assertFalse(report.pointRecords[0].rgbInBounds)
        assertFalse(report.pointRecords[1].rgbInBounds)
        assertTrue(report.pointRecords[2].rgbInBounds)
        assertFalse("similarity alone never marks physicallyVerified", report.physicallyVerified)
    }

    // 9. Depth 좌표 범위 검증
    @Test
    fun t09_alignmentDiagnostic_validatesDepthCoordinateBounds() {
        val shiftedSample = ArCoreTransformSample(
            640, 480,
            texNormTopLeft = 0.5f to 0f,
            texNormTopRight = 1.5f to 0f, // pushes right side out of [0, 1] depth bounds
            texNormBottomLeft = 0.5f to 1f,
            texNormBottomRight = 1.5f to 1f
        )
        val f = makeFrame(rgbRes = 640 to 480, depthRes = 160 to 120, kImg = null, kTex = null, arSample = shiftedSample)
        val report = DeviceRgbDepthAlignmentDiagnostic.analyze(
            f,
            probePoints = listOf(Triple("right_edge", 600f, 240f))
        )
        assertEquals(0, report.validMappingCount)
        assertEquals(1, report.invalidMappingCount)
        assertFalse(report.pointRecords[0].arcoreInBounds)
    }

    // 10. Mapping 실패 처리 (임의 비율 변환 금지)
    @Test
    fun t10_alignmentDiagnostic_failsCleanlyWithoutNaiveRatioFallback() {
        val f = makeFrame(rgbRes = 640 to 480, depthRes = 160 to 120, kImg = null, kTex = null, arSample = null)
        val report = DeviceRgbDepthAlignmentDiagnostic.analyze(f)
        assertEquals(0, report.validMappingCount)
        assertEquals(5, report.invalidMappingCount)
        assertTrue(report.failureReasons.isNotEmpty())
        assertTrue(report.pointRecords.all { it.mappingMethodUsed == "NONE" })
    }

    // 11. Pose 유한성 검증
    @Test
    fun t11_poseDiagnostic_rejectsNonFinitePose() {
        val diag = DevicePoseDiagnostic()
        val nanPose = CapturedPose(Float.NaN, 0f, 0f, 0f, 0f, 0f, 1f, FloatArray(16) { 0f })
        val rec = diag.record(makeFrame(pose = nanPose))
        assertFalse(rec.poseValid)
        assertEquals(1, diag.summary().invalidPoseCount)
    }

    // 12. Pose 변환 데이터 보존 및 프레임 간 Delta 계산 + 미확인 대응점 거부
    @Test
    fun t12_poseDiagnostic_preservesTransformAndDeltas() {
        val diag = DevicePoseDiagnostic()
        val p1 = CapturedPose(0f, 0f, 0f, 0f, 0f, 0f, 1f, floatArrayOf(1f,0f,0f,0f, 0f,1f,0f,0f, 0f,0f,1f,0f, 0f,0f,0f,1f))
        val p2 = CapturedPose(0.3f, 0.4f, 0f, 0f, 0f, 0f, 1f, floatArrayOf(1f,0f,0f,0f, 0f,1f,0f,0f, 0f,0f,1f,0f, 0.3f,0.4f,0f,1f))
        diag.record(makeFrame(seq = 1L, frameTs = 1000L, pose = p1))
        val r2 = diag.record(makeFrame(seq = 2L, frameTs = 2000L, pose = p2))
        assertTrue(r2.poseValid)
        assertEquals(0.5f, r2.translationDeltaM!!, 1e-4f)
        assertEquals(0f, r2.rotationDeltaDeg!!, 1e-3f)
        assertEquals(1000L, r2.timestampDeltaNs)

        // Unconfirmed physical correspondence must return null (not falsely claimed as drift error)
        assertNull(DevicePoseDiagnostic.computeReobservationWorldDriftM(Point3f(0f,0f,0f), Point3f(0.1f,0f,0f), false))
        assertEquals(0.1f, DevicePoseDiagnostic.computeReobservationWorldDriftM(Point3f(0f,0f,0f), Point3f(0.1f,0f,0f), true)!!, 1e-5f)
    }

    // 13. Tracking LOST 캡처 처리
    @Test
    fun t13_trackingLost_countedAndBreaksPoseDeltaChain() {
        val s = DeviceValidationSession()
        val sid = s.prepareSession(10L)
        s.startCapture()
        val diag = DevicePoseDiagnostic()

        val f1 = makeFrame(validationSid = sid, arSid = 10L, seq = 1L, tracking = "TRACKING")
        val f2 = makeFrame(validationSid = sid, arSid = 10L, seq = 2L, tracking = "PAUSED")
        val f3 = makeFrame(validationSid = sid, arSid = 10L, seq = 3L, tracking = "TRACKING")
        assertTrue(s.acceptFrame(f1).first)
        assertTrue(s.acceptFrame(f2).first)
        assertTrue(s.acceptFrame(f3).first)
        assertEquals(1L, s.trackingLostFrameCount)

        diag.record(f1)
        diag.record(f2)
        val r3 = diag.record(f3)
        assertNull("delta across tracking loss must not be computed", r3.translationDeltaM)
        assertEquals(1, diag.summary().trackingLostCount)
    }

    // 14. Session 변경 처리 (ARCore Session 변경 시 캡처 거부)
    @Test
    fun t14_arCoreSessionChange_rejected() {
        val s = DeviceValidationSession()
        val sid = s.prepareSession(arCoreSessionId = 10L)
        s.startCapture()
        val res = s.acceptFrame(makeFrame(validationSid = sid, arSid = 11L, seq = 1L))
        assertFalse(res.first)
        assertEquals(1L, s.rejectedFrameCount)
    }

    // 15. Capture Stop 처리 (중지 후 프레임 거부)
    @Test
    fun t15_captureStop_rejectsFurtherFrames() {
        val s = DeviceValidationSession()
        val sid = s.prepareSession(10L)
        s.startCapture()
        assertTrue(s.acceptFrame(makeFrame(validationSid = sid, arSid = 10L, seq = 1L)).first)
        assertTrue(s.stopCapture())
        assertEquals(ValidationSessionState.STOPPING, s.state)
        assertFalse(s.acceptFrame(makeFrame(validationSid = sid, arSid = 10L, seq = 2L)).first)
        s.markCompleted()
        assertEquals(ValidationSessionState.COMPLETED, s.state)
    }

    // 16. ZIP Export (manifest.json, checksums.sha256, ground_truth.json, rgb, depth16 포함)
    @Test
    fun t16_zipExport_containsRequiredStructureAndRefusesOverwrite() {
        val capRoot = tmp.newFolder("t16_cap")
        val outRoot = tmp.newFolder("t16_out")
        val st = DeviceCaptureStorage(capRoot)
        assertTrue(st.openSession("z1").ok)
        val f = makeFrame(validationSid = "z1", seq = 1L)
        val align = DeviceRgbDepthAlignmentDiagnostic.analyze(f)
        assertTrue(st.writeFrame(f, align).ok)
        val gt = GroundTruthBoxRecord("BOX-01", "MEDIUM", 300f, 400f, 250f, "TAPE_MEASURE", "2026-12-10", 3)
        assertTrue(st.finalizeSession("Galaxy S24", "Android 14", "arm64-v8a", 10L, "4.10.0", groundTruth = gt).ok)

        val fixedNow = 1_700_000_000_000L
        val exp = DeviceCaptureExporter.exportSessionToZip(st.sessionDirectory()!!, "z1", outRoot, nowMs = fixedNow)
        assertTrue("err=${exp.errorMessage}", exp.ok)
        assertNotNull(exp.zipFile)
        assertNotNull(exp.zipSha256)
        assertEquals(64, exp.zipSha256!!.length)

        ZipFile(exp.zipFile!!).use { zf ->
            val names = zf.entries().asSequence().map { it.name }.toSet()
            assertTrue("manifest missing: $names", "session_z1/manifest.json" in names)
            assertTrue("frames.jsonl missing", "session_z1/frames.jsonl" in names)
            assertTrue("checksums missing", "session_z1/checksums.sha256" in names)
            assertTrue("ground_truth missing", "session_z1/ground_truth.json" in names)
            assertTrue("depth16 missing", "session_z1/depth16/frame_000001.depth16.bin" in names)
            assertTrue("rgb missing", "session_z1/rgb/frame_000001.yuv_y.bin" in names)
        }

        // Second export with identical timestamp must NOT overwrite existing ZIP
        val dup = DeviceCaptureExporter.exportSessionToZip(st.sessionDirectory()!!, "z1", outRoot, nowMs = fixedNow)
        assertFalse(dup.ok)
        assertEquals("FILE_EXISTS", dup.errorCode)
    }

    // 17. SHA-256 체크섬 검증 및 변조 탐지
    @Test
    fun t17_sha256_verificationAndTamperDetection() {
        val dir = tmp.newFolder("t17")
        val st = DeviceCaptureStorage(dir)
        assertTrue(st.openSession("sha1").ok)
        assertTrue(st.writeFrame(makeFrame(validationSid = "sha1", seq = 1L)).ok)
        assertTrue(st.finalizeSession("Galaxy", "Android 14", "arm64-v8a", 10L, "4.10.0").ok)

        val (okBefore, errsBefore) = DeviceCaptureStorage.verifyAllChecksums(st.sessionDirectory()!!)
        assertTrue("unexpected errors: $errsBefore", okBefore)

        // Tamper 1 byte in depth16 file -> must detect mismatch
        val depthFile = File(st.sessionDirectory(), "depth16/frame_000001.depth16.bin")
        val b = depthFile.readBytes()
        b[0] = (b[0].toInt() xor 0xFF).toByte()
        depthFile.writeBytes(b)

        val (okAfter, errsAfter) = DeviceCaptureStorage.verifyAllChecksums(st.sessionDirectory()!!)
        assertFalse(okAfter)
        assertTrue(errsAfter.any { it.contains("checksum mismatch") })
    }

    // 18. 저장 실패 처리 (파일을 디렉터리 루트로 전달하여 실패 유도)
    @Test
    fun t18_storageFailure_handledCleanlyWithoutCrash() {
        val blockingFile = tmp.newFile("not_a_dir")
        val st = DeviceCaptureStorage(blockingFile)
        val res = st.openSession("fail1")
        assertFalse(res.ok)
        assertNotEquals("NONE", res.errorCode)
    }

    // 19. 용량 제한 (maxStorageBytes 초과 시 거부)
    @Test
    fun t19_storageCapacityLimit_enforced() {
        val dir = tmp.newFolder("t19")
        val st = DeviceCaptureStorage(dir, maxStorageBytes = 500L) // tiny 500-byte cap
        assertTrue(st.openSession("cap1").ok)
        val res = st.writeFrame(makeFrame(validationSid = "cap1", seq = 1L))
        assertFalse(res.ok)
        assertEquals("STORAGE_LIMIT_EXCEEDED", res.errorCode)
    }

    // 20. DEVICE_CAPTURED_UNVERIFIED 상태 보존
    @Test
    fun t20_deviceCapturedUnverifiedTag_preservedInFrameAndManifest() {
        val dir = tmp.newFolder("t20")
        val st = DeviceCaptureStorage(dir)
        assertTrue(st.openSession("tag1").ok)
        val f = makeFrame(validationSid = "tag1", seq = 1L)
        assertEquals(CaptureVerificationTag.DEVICE_CAPTURED_UNVERIFIED, f.verificationTag)
        assertTrue(st.writeFrame(f).ok)
        assertTrue(st.finalizeSession("Galaxy", "Android 14", "arm64-v8a", 10L, "4.10.0").ok)

        val manifest = File(st.sessionDirectory(), "manifest.json").readText()
        assertTrue(manifest.contains("DEVICE_CAPTURED_UNVERIFIED"))
        assertFalse(manifest.contains("DEVICE_VERIFIED"))
        assertFalse(manifest.contains("SYNTHETIC_VERIFIED"))
    }

    // 21. DEVICE_UNVERIFIED 생산용 Multi-Frame 엔진 입력 차단
    @Test
    fun t21_deviceCapturedFrame_blockedByMultiFrameValidator() {
        val f = makeFrame(validationSid = "blk1", seq = 1L)
        assertEquals(InputVerificationState.DEVICE_UNVERIFIED, f.toMultiFrameVerificationState())

        val rect = DetectedRectangle(
            corners = listOf(DetectedCorner(10f,10f,0.9f), DetectedCorner(100f,10f,0.9f), DetectedCorner(100f,100f,0.9f), DetectedCorner(10f,100f,0.9f)),
            confidence = 0.9f,
            boundingArea = 8100.0,
            sourceFrameTimestamp = 100L,
            imageTimestampNs = 100L,
            imageWidth = 640,
            imageHeight = 480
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
            trackingState = "TRACKING",
            sourceFrameId = 1L,
            inputVerificationState = f.toMultiFrameVerificationState()
        )
        val valRes = MultiFrameInputValidator.validate(pkt, 1L, 0L, 0L)
        assertFalse(valRes.valid)
        assertEquals(MultiFrameValidationFailure.COORDINATE_UNVERIFIED, valRes.failure)
    }

    // 22. 기존 READY 정책 불변 확인 (MeasurementEngine 초기/부족 상태는 절대 READY 불가)
    @Test
    fun t22_existingReadyPolicy_unchanged() {
        val engine = MeasurementEngine()
        engine.startNewSession()
        val out = engine.measure()
        assertNotEquals(MeasurementStatus.MEASUREMENT_READY, out.status)
        assertNull(out.dimensions)
        assertFalse(engine.canPersistFinalDimensions(out))
    }

    // 23. 기존 Reset 및 Stale Worker 회귀 확인
    @Test
    fun t23_existingResetAndStaleWorker_regression() {
        val mfEngine = MultiFrameRgbdFusionEngine(MultiFrameConfig())
        mfEngine.startNewSession(1L)
        val exec = Executors.newSingleThreadExecutor()
        val worker = MultiFrameWorker(mfEngine, exec)
        val latchStart = CountDownLatch(1)
        val latchRelease = CountDownLatch(1)
        val staleCalls = AtomicInteger(0)
        try {
            exec.execute {
                latchStart.countDown()
                latchRelease.await(2, TimeUnit.SECONDS)
            }
            assertTrue(latchStart.await(2, TimeUnit.SECONDS))
            val pkt = PerFrameRgbdPacket(
                sessionId = 1L, frameSequence = 1L,
                frameTimestampNs = 100L, rgbImageTimestampNs = 100L, depthImageTimestampNs = 100L,
                cameraPose = CameraPose4x4.identity(),
                cameraIntrinsics = CameraIntrinsicsMm(500f, 500f, 320f, 240f, 640, 480, false),
                rgbResolution = 640 to 480, depthResolution = 160 to 120,
                pointCloud = listOf(Point3f(0f, 0f, -1f)),
                rgbDetection = null, depthSamplingResult = null,
                coordinateMappingStatus = CoordinateMappingStatus.MAPPED_INTRINSICS_RAY,
                synchronizationStatus = SynchronizationStatus.SYNCHRONIZED_SAME_FRAME,
                trackingState = "TRACKING", sourceFrameId = 1L,
                inputVerificationState = InputVerificationState.SYNTHETIC_VERIFIED
            )
            worker.submit(pkt) { staleCalls.incrementAndGet() }
            worker.reset(newSessionId = 2L)
            latchRelease.countDown()
            Thread.sleep(100)
            assertEquals(0, staleCalls.get())
        } finally {
            worker.shutdown()
        }
    }

    // 24. 기존 MeasurementEngine 세션 무효화 회귀 확인
    @Test
    fun t24_existingMeasurementEngine_sessionInvalidationRegression() {
        val engine = MeasurementEngine()
        val s1 = engine.startNewSession()
        engine.onTrackingInvalid("PAUSED")
        assertFalse(engine.sessionValid)
        val s2 = engine.startNewSession()
        assertTrue(s2 > s1)
        assertTrue(engine.sessionValid)
    }
}
