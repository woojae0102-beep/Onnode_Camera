package com.onnode.depthpoc.devicevalidation

import android.content.Context
import android.content.Intent
import android.net.Uri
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
 * PHASE 8-D.1 — 26 required unit & isolation tests covering Standalone Debug Launcher Manifest,
 * Release isolation, Independent ARCore Session lifecycle, OpenCV Self-Test, Full YUV_420_888
 * (Y/U/V) raw plane preservation, Ground Truth input validation, ZIP integrity + Sharesheet URI
 * permissions, and existing production READY / DEVICE_UNVERIFIED / Reset regressions.
 */
class StandaloneGalaxyValidationTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // --- Helpers ---

    private fun resolveAppDir(): File {
        val candidates = listOf(
            File("src/debug/AndroidManifest.xml"),
            File("app/src/debug/AndroidManifest.xml"),
            File("android/app/src/debug/AndroidManifest.xml")
        )
        val found = candidates.firstOrNull { it.exists() }
            ?: error("Could not locate src/debug/AndroidManifest.xml from cwd=${File(".").absolutePath}")
        return found.absoluteFile.parentFile!!.parentFile!!.parentFile!! // .../app
    }

    private class FakeArCoreBridge(
        var cameraPermGranted: Boolean = true,
        var availability: ArAvailabilityProbe = ArAvailabilityProbe.SUPPORTED_INSTALLED,
        var installResult: Pair<ArInstallProbe, String?> = ArInstallProbe.INSTALLED to null,
        var createResult: DiagnosticSessionCreateResult = DiagnosticSessionCreateResult(true, true, 5001L),
        var resumeError: String? = null
    ) : DiagnosticArCoreBridge {
        var createCalls = 0
        var resumeCalls = 0
        var pauseCalls = 0
        var closeCalls = 0
        var active = false

        override fun hasCameraPermission(): Boolean = cameraPermGranted
        override fun checkArCoreAvailability(): ArAvailabilityProbe = availability
        override fun requestArCoreInstall(userRequested: Boolean): Pair<ArInstallProbe, String?> = installResult
        override fun createAndConfigureSession(): DiagnosticSessionCreateResult {
            createCalls++
            if (createResult.ok) active = true
            return createResult
        }
        override fun resumeSession(): String? {
            resumeCalls++
            return resumeError
        }
        override fun pauseSession() {
            pauseCalls++
        }
        override fun closeSession() {
            closeCalls++
            active = false
        }
        override fun hasActiveSession(): Boolean = active
    }

    private fun makeFullYuvRgb(
        w: Int = 16,
        h: Int = 12,
        yRowStride: Int = w + 4,
        yPixelStride: Int = 1,
        uRowStride: Int = ((w + 1) / 2) * 2 + 2,
        uPixelStride: Int = 2,
        vRowStride: Int = ((w + 1) / 2) * 2 + 2,
        vPixelStride: Int = 2
    ): RawRgbPlaneData {
        val yBuf = ByteBuffer.allocate(h * yRowStride + 4).apply {
            position(4) // non-zero buffer position to verify exact [position, limit) extraction
            for (i in 4 until limit()) put(i, ((i * 5 + 11) and 0xFF).toByte())
        }
        val chromaW = (w + 1) / 2
        val chromaH = (h + 1) / 2
        val uBuf = ByteBuffer.allocate(chromaH * uRowStride).apply {
            for (i in 0 until limit()) put(i, ((i * 3 + 70) and 0xFF).toByte())
        }
        val vBuf = ByteBuffer.allocate(chromaH * vRowStride).apply {
            for (i in 0 until limit()) put(i, ((i * 11 + 140) and 0xFF).toByte())
        }

        val yPlane = DeviceFrameCapture.extractRawPlane(yBuf, "Y", w, h, yRowStride, yPixelStride)
        val uPlane = DeviceFrameCapture.extractRawPlane(uBuf, "U", chromaW, chromaH, uRowStride, uPixelStride)
        val vPlane = DeviceFrameCapture.extractRawPlane(vBuf, "V", chromaW, chromaH, vRowStride, vPixelStride)

        return RawRgbPlaneData(
            width = w,
            height = h,
            rowStride = yRowStride,
            pixelStride = yPixelStride,
            pixelFormat = "YUV_420_888_FULL_YUV",
            convertedFromYuv = false,
            rawBytes = yPlane.rawBytes,
            yPlane = yPlane,
            uPlane = uPlane,
            vPlane = vPlane,
            yIncludesRowPadding = yPlane.includesRowPadding,
            yBufferPosition = yPlane.bufferPosition,
            yBufferLimit = yPlane.bufferLimit
        )
    }

    private fun makeRawDepth(w: Int = 8, h: Int = 6, rowStride: Int = 20, pixelStride: Int = 2): RawDepth16Data {
        val buf = ByteBuffer.allocate(h * rowStride).order(ByteOrder.LITTLE_ENDIAN)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val mm = 1200 + y * 90 + x * 17
                buf.putShort(y * rowStride + x * pixelStride, mm.toShort())
            }
        }
        return DeviceFrameCapture.extractLosslessDepth16(buf, w, h, rowStride, pixelStride, ByteOrder.LITTLE_ENDIAN)
    }

    private fun makeCapturedFrame(
        validationSid: String = "s8d1_1",
        arSid: Long = 5001L,
        seq: Long = 1L,
        rgb: RawRgbPlaneData = makeFullYuvRgb(),
        depth: RawDepth16Data = makeRawDepth()
    ): CapturedDeviceFrame = CapturedDeviceFrame(
        validationSessionId = validationSid,
        sourceFrameId = seq,
        arCoreSessionId = arSid,
        frameSequence = seq,
        captureTimestampMs = 1_700_000_000_000L + seq,
        trackingState = "TRACKING",
        frameTimestampNs = CapturedField.acquired(10_000_000_000L + seq * 33_000_000L),
        rgbTimestampNs = CapturedField.acquired(10_001_000_000L + seq * 33_000_000L),
        depthTimestampNs = CapturedField.acquired(10_003_000_000L + seq * 33_000_000L),
        rgbImage = CapturedField.acquired(rgb),
        depth16Image = CapturedField.acquired(depth),
        cameraPose = CapturedField.acquired(
            CapturedPose(0.1f, 0.2f, 0.3f, 0f, 0f, 0f, 1f, floatArrayOf(
                1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0.1f, 0.2f, 0.3f, 1f
            ))
        ),
        cameraIntrinsics = CapturedField.acquired(CapturedIntrinsics(500f, 500f, 320f, 240f, 640, 480, "cameraIntrinsics")),
        imageIntrinsics = CapturedField.acquired(CapturedIntrinsics(500f, 500f, 320f, 240f, 640, 480, "imageIntrinsics")),
        textureIntrinsics = CapturedField.acquired(CapturedIntrinsics(125f, 125f, 80f, 60f, 160, 120, "textureIntrinsics")),
        rgbResolution = rgb.width to rgb.height,
        depthResolution = depth.width to depth.height,
        rgbRowStride = rgb.rowStride,
        rgbPixelStride = rgb.pixelStride,
        depthRowStride = depth.rowStride,
        depthPixelStride = depth.pixelStride,
        arCoreTransformSample = ArCoreTransformSample(640, 480, 0f to 0f, 1f to 0f, 0f to 1f, 1f to 1f),
        verificationTag = CaptureVerificationTag.DEVICE_CAPTURED_UNVERIFIED
    )

    // 1. Debug Launcher Manifest 등록
    @Test
    fun t01_debugManifest_registersStandaloneLauncherAndFileProvider() {
        val appDir = resolveAppDir()
        val debugManifest = File(appDir, "src/debug/AndroidManifest.xml").readText()
        assertTrue(debugManifest.contains("com.onnode.depthpoc.devicevalidation.DeviceValidationDebugActivity"))
        assertTrue(debugManifest.contains("""android:exported="true""""))
        assertTrue(debugManifest.contains("""android:label="OnNode Device Validation""""))
        assertTrue(debugManifest.contains("android.intent.action.MAIN"))
        assertTrue(debugManifest.contains("android.intent.category.LAUNCHER"))
        assertTrue(debugManifest.contains("androidx.core.content.FileProvider"))
        assertTrue(debugManifest.contains(".debugvalidation.fileprovider"))
        assertTrue(File(appDir, "src/debug/res/xml/debug_validation_file_paths.xml").exists())
    }

    // 2. Release APK에 Debug Activity 미포함
    @Test
    fun t02_releaseManifestAndMainSource_excludeDebugLauncherAndProvider() {
        val appDir = resolveAppDir()
        val mainManifest = File(appDir, "src/main/AndroidManifest.xml").readText()
        assertFalse("Main manifest must NOT contain Debug Activity", mainManifest.contains("DeviceValidationDebugActivity"))
        assertFalse("Main manifest must NOT contain Debug FileProvider", mainManifest.contains("debugvalidation.fileprovider"))
        assertTrue("MainActivity launcher preserved", mainManifest.contains(".ui.MainActivity"))
        // Verify Debug Activity source file exists ONLY in src/debug/, not in src/main/
        assertFalse(File(appDir, "src/main/java/com/onnode/depthpoc/devicevalidation/DeviceValidationDebugActivity.kt").exists())
        assertTrue(File(appDir, "src/debug/java/com/onnode/depthpoc/devicevalidation/DeviceValidationDebugActivity.kt").exists())
    }

    // 3. Debug Activity 독립 실행 경로 (독립 ARCore Session 초기화 성공)
    @Test
    fun t03_independentArCoreController_initializesAndResumesSession() {
        val bridge = FakeArCoreBridge()
        val ctrl = DiagnosticArCoreSessionController(bridge)
        val snap = ctrl.onResume()
        assertEquals(DiagnosticArCoreState.SESSION_RESUMED, snap.state)
        assertTrue(snap.depthSupported)
        assertEquals(5001L, snap.activeSessionId)
        assertEquals(1, bridge.createCalls)
        assertEquals(1, bridge.resumeCalls)
        assertNull(snap.lastError)
    }

    // 4. Camera Permission 거부 처리 및 재허용 복구
    @Test
    fun t04_cameraPermissionDenied_blocksSessionUntilGranted() {
        val bridge = FakeArCoreBridge(cameraPermGranted = false)
        val ctrl = DiagnosticArCoreSessionController(bridge)

        val s1 = ctrl.onResume()
        assertEquals(DiagnosticArCoreState.PERMISSION_REQUIRED, s1.state)
        assertEquals(0, bridge.createCalls)

        val s2 = ctrl.onCameraPermissionResult(false)
        assertEquals(DiagnosticArCoreState.PERMISSION_DENIED, s2.state)
        assertNotNull(s2.lastError)
        assertEquals(0, bridge.createCalls)

        bridge.cameraPermGranted = true
        val s3 = ctrl.onCameraPermissionResult(true)
        assertEquals(DiagnosticArCoreState.SESSION_RESUMED, s3.state)
        assertEquals(1, bridge.createCalls)
    }

    // 5. ARCore 미지원 처리
    @Test
    fun t05_arCoreUnsupported_handledSafelyWithoutCrash() {
        val bridge = FakeArCoreBridge(availability = ArAvailabilityProbe.UNSUPPORTED_DEVICE)
        val ctrl = DiagnosticArCoreSessionController(bridge)
        val snap = ctrl.onResume()
        assertEquals(DiagnosticArCoreState.ARCORE_UNSUPPORTED, snap.state)
        assertFalse(snap.depthSupported)
        assertNotNull(snap.lastError)
        assertEquals(0, bridge.createCalls)
    }

    // 6. ARCore Session 생성 실패 처리
    @Test
    fun t06_arCoreSessionCreationFailure_recordsErrorWithoutCrash() {
        val bridge = FakeArCoreBridge(
            createResult = DiagnosticSessionCreateResult(
                ok = false, depthModeSupported = false, arCoreSessionId = -1L,
                errorCode = "UnavailableArcoreNotInstalledException", errorMessage = "ARCore APK missing"
            )
        )
        val ctrl = DiagnosticArCoreSessionController(bridge)
        val snap = ctrl.onResume()
        assertEquals(DiagnosticArCoreState.SESSION_ERROR, snap.state)
        assertTrue(snap.lastError!!.contains("UnavailableArcoreNotInstalledException"))
        assertEquals(0, bridge.resumeCalls)
    }

    // 7. Session 중복 생성 방지
    @Test
    fun t07_duplicateSessionCreation_preventedAcrossRepeatedResumes() {
        val bridge = FakeArCoreBridge()
        val ctrl = DiagnosticArCoreSessionController(bridge)
        ctrl.onResume()
        ctrl.onResume()
        ctrl.onPause()
        ctrl.onResume()
        assertEquals(1, bridge.createCalls)
        assertEquals(1, ctrl.snapshot().sessionCreatedCount)
        assertEquals(DiagnosticArCoreState.SESSION_RESUMED, ctrl.state)
    }

    // 8. Activity Pause / Resume 처리
    @Test
    fun t08_activityPauseAndResume_transitionsSessionStateProperly() {
        val bridge = FakeArCoreBridge()
        val ctrl = DiagnosticArCoreSessionController(bridge)
        ctrl.onResume()
        assertEquals(DiagnosticArCoreState.SESSION_RESUMED, ctrl.state)

        val paused = ctrl.onPause()
        assertEquals(DiagnosticArCoreState.SESSION_PAUSED, paused.state)
        assertEquals(1, bridge.pauseCalls)

        val resumed = ctrl.onResume()
        assertEquals(DiagnosticArCoreState.SESSION_RESUMED, resumed.state)
        assertEquals(2, bridge.resumeCalls)
    }

    // 9. Session Close 처리
    @Test
    fun t09_sessionCloseOnDestroy_releasesSessionAndClearsState() {
        val bridge = FakeArCoreBridge()
        val ctrl = DiagnosticArCoreSessionController(bridge)
        ctrl.onResume()
        val closed = ctrl.onDestroy()
        assertEquals(DiagnosticArCoreState.SESSION_CLOSED, closed.state)
        assertEquals(-1L, closed.activeSessionId)
        assertFalse(bridge.hasActiveSession())
        assertEquals(1, bridge.closeCalls)
    }

    // 10. OpenCV Native Self-Test 결과 기록 (12단계 PASS)
    @Test
    fun t10_openCvSelfTest_recordsAll12StepsAndDeviceMetadata() {
        val fakeOps = object : OpenCvSelfTestOperations {
            override fun initLocal() = true to null
            override fun coreVersion() = "4.10.0"
            override fun runMatCreateAndRelease() = true
            override fun runGaussianBlur() = true
            override fun runCanny() = true
            override fun runFindContours() = 3
            override fun runApproxPolyDp() = true
            override fun runRepeatedIterations(count: Int) = count
            override fun runFourCornerDetection() = true to "backend=OPENCV status=DETECTED corners=4"
        }
        val report = DeviceOpenCvSelfTest.run(
            ops = fakeOps,
            deviceModel = "Samsung SM-S928N",
            androidVersion = "Android 14 (SDK 34)",
            supportedAbis = "arm64-v8a"
        )
        assertEquals(SelfTestStatus.PASS, report.overallStatus)
        assertEquals("4.10.0", report.openCvVersion)
        assertTrue(report.nativeLoadSuccess)
        assertEquals(12, report.steps.size)
        assertTrue(report.steps.all { it.status == SelfTestStatus.PASS })
        assertNull(report.exceptionMessage)
        assertTrue(report.totalElapsedMs >= 0.0)
        assertEquals("Samsung SM-S928N", report.deviceModel)
    }

    // 11. OpenCV Native 실패 처리 (FAIL & UNSUPPORTED, 크래시 없음)
    @Test
    fun t11_openCvSelfTest_handlesNativeFailureAndUnsatisfiedLinkSafely() {
        val failOps = object : OpenCvSelfTestOperations {
            override fun initLocal() = false to "UnsatisfiedLinkError: libopencv_java4.so not found"
            override fun coreVersion() = ""
            override fun runMatCreateAndRelease() = false
            override fun runGaussianBlur() = false
            override fun runCanny() = false
            override fun runFindContours() = 0
            override fun runApproxPolyDp() = false
            override fun runRepeatedIterations(count: Int) = 0
            override fun runFourCornerDetection() = false to "unavailable"
        }
        val rep = DeviceOpenCvSelfTest.run(ops = failOps)
        assertEquals(SelfTestStatus.UNSUPPORTED, rep.overallStatus)
        assertFalse(rep.nativeLoadSuccess)
        assertNotNull(rep.exceptionMessage)
        assertEquals(12, rep.steps.size)
        assertEquals(SelfTestStatus.NOT_RUN, OpenCvSelfTestReport.notRun().overallStatus)
    }

    // 12. Y Plane 저장 및 복원
    @Test
    fun t12_yPlane_losslessStorageAndExactByteRestore() {
        val dir = tmp.newFolder("t12")
        val st = DeviceCaptureStorage(dir)
        assertTrue(st.openSession("yuv_y").ok)
        val f = makeCapturedFrame(validationSid = "yuv_y", seq = 1L)
        assertTrue(st.writeFrame(f).ok)

        val yFile = File(st.sessionDirectory(), "rgb/frame_000001_y.bin")
        assertTrue(yFile.exists())
        assertArrayEquals(f.rgbImage.value!!.yPlane!!.rawBytes, yFile.readBytes())
        assertEquals(4, f.rgbImage.value!!.yBufferPosition)
    }

    // 13. U Plane 저장 및 복원
    @Test
    fun t13_uPlane_losslessStorageAndExactByteRestore() {
        val dir = tmp.newFolder("t13")
        val st = DeviceCaptureStorage(dir)
        assertTrue(st.openSession("yuv_u").ok)
        val f = makeCapturedFrame(validationSid = "yuv_u", seq = 1L)
        assertTrue(st.writeFrame(f).ok)

        val uFile = File(st.sessionDirectory(), "rgb/frame_000001_u.bin")
        assertTrue(uFile.exists())
        assertArrayEquals(f.rgbImage.value!!.uPlane!!.rawBytes, uFile.readBytes())
    }

    // 14. V Plane 저장 및 복원
    @Test
    fun t14_vPlane_losslessStorageAndExactByteRestore() {
        val dir = tmp.newFolder("t14")
        val st = DeviceCaptureStorage(dir)
        assertTrue(st.openSession("yuv_v").ok)
        val f = makeCapturedFrame(validationSid = "yuv_v", seq = 1L)
        assertTrue(st.writeFrame(f).ok)

        val vFile = File(st.sessionDirectory(), "rgb/frame_000001_v.bin")
        assertTrue(vFile.exists())
        assertArrayEquals(f.rgbImage.value!!.vPlane!!.rawBytes, vFile.readBytes())
    }

    // 15. Plane별 Stride 및 Padding 메타데이터 보존 (Full YUV 표기 정직성 포함)
    @Test
    fun t15_perPlaneStridesAndPaddingMetadata_preservedInFramesJsonl() {
        val dir = tmp.newFolder("t15")
        val st = DeviceCaptureStorage(dir)
        assertTrue(st.openSession("strides").ok)
        val rgb = makeFullYuvRgb(
            w = 16, h = 12,
            yRowStride = 24, yPixelStride = 1,
            uRowStride = 20, uPixelStride = 2,
            vRowStride = 22, vPixelStride = 2
        )
        assertTrue(rgb.hasFullYuv420Planes)
        val f = makeCapturedFrame(validationSid = "strides", seq = 1L, rgb = rgb)
        assertTrue(st.writeFrame(f).ok)

        val line = File(st.sessionDirectory(), "frames.jsonl").readText()
        assertTrue(line.contains(""""rgb_pixel_format":"YUV_420_888_FULL_YUV""""))
        assertTrue(line.contains(""""rgb_full_yuv_preserved":true"""))
        assertTrue(line.contains(""""row_stride":24"""))
        assertTrue(line.contains(""""row_stride":20"""))
        assertTrue(line.contains(""""row_stride":22"""))
        assertTrue(line.contains(""""pixel_stride":2"""))
        assertTrue(line.contains(""""includes_row_padding":true"""))
        assertTrue(line.contains(""""file":"rgb/frame_000001_y.bin""""))
        assertTrue(line.contains(""""file":"rgb/frame_000001_u.bin""""))
        assertTrue(line.contains(""""file":"rgb/frame_000001_v.bin""""))
    }

    // 16. Depth16 무손실 저장 회귀
    @Test
    fun t16_depth16_lossless16BitStorageRegression() {
        val dir = tmp.newFolder("t16")
        val st = DeviceCaptureStorage(dir)
        assertTrue(st.openSession("d16").ok)
        val depth = makeRawDepth(w = 8, h = 6, rowStride = 20, pixelStride = 2)
        val f = makeCapturedFrame(validationSid = "d16", seq = 1L, depth = depth)
        assertTrue(st.writeFrame(f).ok)

        val dFile = File(st.sessionDirectory(), "depth16/frame_000001.depth16.bin")
        val raw = dFile.readBytes()
        assertEquals(8 * 6 * 2, raw.size)
        val reloaded = RawDepth16Data(8, 6, 20, 2, "DEPTH16_UINT16_MM_LE", raw, depth.validPixelCount, 48)
        for (y in 0 until 6) {
            for (x in 0 until 8) {
                assertEquals(1200 + y * 90 + x * 17, reloaded.readDepthMmAt(x, y))
            }
        }
    }

    // 17. Ground Truth 입력 검증 및 W <= L 정규화
    @Test
    fun t17_groundTruthInputValidation_enforcesPositiveValuesAndNormalizesWL() {
        // Valid with swapped W > L -> normalized to W <= L
        val okRes = GroundTruthValidator.validateAndNormalize(
            boxId = "BOX-M-01",
            boxType = "MEDIUM",
            widthMmRaw = "420.5",
            lengthMmRaw = "310.0",
            heightMmRaw = "250.0",
            measurementMethod = "TAPE_MEASURE",
            repeatCountRaw = "3",
            notes = "corrugated cardboard"
        )
        assertTrue(okRes.ok)
        assertNotNull(okRes.record)
        assertEquals(310.0f, okRes.record!!.widthMm!!, 1e-4f)
        assertEquals(420.5f, okRes.record!!.lengthMm!!, 1e-4f)
        assertEquals(250.0f, okRes.record!!.heightMm!!, 1e-4f)
        assertEquals(3, okRes.record!!.measurementRepeatCount)

        // Invalid: negative, zero, blank method, repeat < 1, non-numeric
        val badRes = GroundTruthValidator.validateAndNormalize(
            boxId = "",
            boxType = "",
            widthMmRaw = "-10",
            lengthMmRaw = "0",
            heightMmRaw = "abc",
            measurementMethod = "  ",
            repeatCountRaw = "0"
        )
        assertFalse(badRes.ok)
        assertNull(badRes.record)
        assertTrue(badRes.errors.size >= 6)
    }

    // 18. Ground Truth JSON 저장 (USER_PROVIDED 및 NOT_PROVIDED)
    @Test
    fun t18_groundTruthJsonStorage_writesValidatedRecordAndRefreshesChecksums() {
        val dir = tmp.newFolder("t18")
        val st = DeviceCaptureStorage(dir)
        assertTrue(st.openSession("gt1").ok)
        val gt = GroundTruthValidator.validateAndNormalize(
            "BOX-L-02", "LARGE", "600", "450", "380", "TAPE_MEASURE", "4", "3-sided"
        ).record!!
        assertTrue(st.finalizeSession("Galaxy", "Android 14", "arm64-v8a", 5001L, "4.10.0", groundTruth = null).ok)
        assertTrue(File(st.sessionDirectory(), "ground_truth.json").readText().contains("NOT_PROVIDED"))

        assertTrue(st.writeGroundTruth(gt).ok)
        val gtText = File(st.sessionDirectory(), "ground_truth.json").readText()
        assertTrue(gtText.contains("USER_PROVIDED"))
        assertTrue(gtText.contains("BOX-L-02"))
        assertTrue(gtText.contains("450.0"))
        assertTrue(gtText.contains("600.0"))
        val (validSha, errs) = DeviceCaptureStorage.verifyAllChecksums(st.sessionDirectory()!!)
        assertTrue("Checksums must remain valid after GT update: $errs", validSha)
    }

    // 19. ZIP Export 및 SHA-256 무결성 검증 (Y/U/V + Depth16 + GT + checksums 포함)
    @Test
    fun t19_zipExport_containsFullYuvDepthGroundTruthAndPassesVerification() {
        val dir = tmp.newFolder("t19")
        val outDir = tmp.newFolder("t19_out")
        val st = DeviceCaptureStorage(dir)
        assertTrue(st.openSession("z8d1").ok)
        assertTrue(st.writeFrame(makeCapturedFrame(validationSid = "z8d1", seq = 1L)).ok)
        val gt = GroundTruthValidator.validateAndNormalize(
            "BOX-S-01", "SMALL", "200", "250", "150", "TAPE_MEASURE", "3"
        ).record!!
        assertTrue(st.finalizeSession("Galaxy", "Android 14", "arm64-v8a", 5001L, "4.10.0", groundTruth = gt).ok)

        val exp = DeviceCaptureExporter.exportSessionToZip(st.sessionDirectory()!!, "z8d1", outDir)
        assertTrue(exp.ok)
        assertNotNull(exp.zipFile)
        assertNotNull(exp.zipSha256)

        val verify = DeviceCaptureExporter.verifyExportedZip(exp.zipFile!!, "z8d1", exp.zipSha256)
        assertTrue("ZIP verify failed: ${verify.errorMessage}", verify.ok)

        ZipFile(exp.zipFile!!).use { zf ->
            val names = zf.entries().toList().map { it.name }.toSet()
            assertTrue("session_z8d1/manifest.json" in names)
            assertTrue("session_z8d1/frames.jsonl" in names)
            assertTrue("session_z8d1/ground_truth.json" in names)
            assertTrue("session_z8d1/checksums.sha256" in names)
            assertTrue("session_z8d1/rgb/frame_000001_y.bin" in names)
            assertTrue("session_z8d1/rgb/frame_000001_u.bin" in names)
            assertTrue("session_z8d1/rgb/frame_000001_v.bin" in names)
            assertTrue("session_z8d1/depth16/frame_000001.depth16.bin" in names)
        }

        // Wrong SHA must fail verification
        val badVerify = DeviceCaptureExporter.verifyExportedZip(exp.zipFile!!, "z8d1", "0".repeat(64))
        assertFalse(badVerify.ok)
    }

    // 20. Sharesheet URI 접근 권한 검증 (FLAG_GRANT_READ_URI_PERMISSION + content:// Authority + 실패 처리)
    @Test
    fun t20_shareHelper_setsReadUriPermissionAndHandlesErrors() {
        val dummyZip = tmp.newFile("onnode_8d_session_s1.zip").apply { writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04)) }

        var capturedAuthority = ""
        val okSpec = DeviceExportShareHelper.buildShareSpec(
            packageName = "com.onnode.depthpoc",
            zipFile = dummyZip,
            uriStringResolver = { auth, f ->
                capturedAuthority = auth
                "content://$auth/phase8d_exports/${f.name}"
            }
        )
        assertTrue("Expected okSpec: ${okSpec.errorMessage}", okSpec.ok)
        assertEquals("com.onnode.depthpoc.debugvalidation.fileprovider", capturedAuthority)
        assertEquals("com.onnode.depthpoc.debugvalidation.fileprovider", okSpec.authority)
        assertEquals("application/zip", okSpec.mimeType)
        assertTrue(okSpec.readPermissionGrantedFlag)
        assertTrue((okSpec.requestedFlags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)
        assertTrue(okSpec.uriString!!.startsWith("content://com.onnode.depthpoc.debugvalidation.fileprovider/"))

        // Reject raw file:// URI exposure
        val fileUriSpec = DeviceExportShareHelper.buildShareSpec(
            packageName = "com.onnode.depthpoc",
            zipFile = dummyZip,
            uriStringResolver = { _, f -> "file://${f.absolutePath}" }
        )
        assertFalse(fileUriSpec.ok)
        assertEquals("UNSAFE_OR_MISMATCHED_URI", fileUriSpec.errorCode)

        // Missing file must fail cleanly
        val missingSpec = DeviceExportShareHelper.buildShareSpec(
            packageName = "com.onnode.depthpoc",
            zipFile = File(tmp.root, "does_not_exist.zip"),
            uriStringResolver = { auth, f -> "content://$auth/phase8d_exports/${f.name}" }
        )
        assertFalse(missingSpec.ok)
        assertEquals("ZIP_FILE_INVALID", missingSpec.errorCode)

        // FileProvider exception must fail cleanly
        val errSpec = DeviceExportShareHelper.buildShareSpec(
            packageName = "com.onnode.depthpoc",
            zipFile = dummyZip,
            uriStringResolver = { _, _ -> throw IllegalArgumentException("unconfigured path") }
        )
        assertFalse(errSpec.ok)
        assertEquals("SHARE_URI_ERROR", errSpec.errorCode)
    }

    // 21. Capture Stop 후 프레임 유입 차단
    @Test
    fun t21_captureStop_blocksAllSubsequentFrames() {
        val session = DeviceValidationSession()
        val sid = session.prepareSession(5001L)
        assertTrue(session.startCapture())
        assertTrue(session.acceptFrame(makeCapturedFrame(validationSid = sid, arSid = 5001L, seq = 1L)).first)
        assertTrue(session.stopCapture())
        assertFalse(session.acceptFrame(makeCapturedFrame(validationSid = sid, arSid = 5001L, seq = 2L)).first)
        session.markCompleted()
        assertFalse(session.acceptFrame(makeCapturedFrame(validationSid = sid, arSid = 5001L, seq = 3L)).first)
        assertEquals(1L, session.capturedFrameCount)
        assertEquals(2L, session.rejectedFrameCount)
    }

    // 22. Session 변경 시 데이터 혼합 방지
    @Test
    fun t22_sessionChange_preventsCrossSessionContamination() {
        val session = DeviceValidationSession()
        val sid = session.prepareSession(5001L)
        assertTrue(session.startCapture())
        assertTrue(session.acceptFrame(makeCapturedFrame(validationSid = sid, arSid = 5001L, seq = 1L)).first)
        assertFalse(session.acceptFrame(makeCapturedFrame(validationSid = sid, arSid = 5002L, seq = 2L)).first)
        assertFalse(session.acceptFrame(makeCapturedFrame(validationSid = "other_sid", arSid = 5001L, seq = 3L)).first)
        assertEquals(1L, session.capturedFrameCount)
        assertEquals(2L, session.rejectedFrameCount)
    }

    // 23. Storage Limit 초과 처리 (부분 파일 미잔존 확인)
    @Test
    fun t23_storageLimitExceeded_blocksWriteWithoutPartialFiles() {
        val dir = tmp.newFolder("t23")
        val st = DeviceCaptureStorage(dir, maxStorageBytes = 5000L)
        assertTrue(st.openSession("cap").ok)
        val f1 = makeCapturedFrame(validationSid = "cap", seq = 1L, rgb = makeFullYuvRgb(w = 64, h = 48, yRowStride = 64))
        val res = st.writeFrame(f1)
        assertFalse(res.ok)
        assertEquals("STORAGE_LIMIT_EXCEEDED", res.errorCode)
        assertFalse(File(st.sessionDirectory(), "rgb/frame_000001_y.bin").exists())
        assertFalse(File(st.sessionDirectory(), "rgb/frame_000001_u.bin").exists())
        assertFalse(File(st.sessionDirectory(), "rgb/frame_000001_v.bin").exists())
    }

    // 24. 기존 DEVICE_UNVERIFIED 차단 유지
    @Test
    fun t24_deviceUnverified_blockingPolicyRemainsEnforced() {
        val f = makeCapturedFrame()
        assertEquals(CaptureVerificationTag.DEVICE_CAPTURED_UNVERIFIED, f.verificationTag)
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
            trackingState = "TRACKING",
            sourceFrameId = 1L,
            inputVerificationState = f.toMultiFrameVerificationState()
        )
        val valRes = MultiFrameInputValidator.validate(pkt, 1L, 0L, 0L)
        assertFalse(valRes.valid)
        assertEquals(MultiFrameValidationFailure.COORDINATE_UNVERIFIED, valRes.failure)
    }

    // 25. 기존 READY 정책 회귀
    @Test
    fun t25_existingReadyPolicy_remainsUnchanged() {
        val engine = MeasurementEngine()
        engine.startNewSession()
        val out = engine.measure()
        assertNotEquals(MeasurementStatus.MEASUREMENT_READY, out.status)
        assertNull(out.dimensions)
        assertFalse(engine.canPersistFinalDimensions(out))
    }

    // 26. Reset 및 Stale Worker 회귀
    @Test
    fun t26_resetAndStaleWorker_regression() {
        val dv = DeviceValidationSession()
        val sid = dv.prepareSession(5001L)
        dv.startCapture()
        dv.acceptFrame(makeCapturedFrame(validationSid = sid, arSid = 5001L, seq = 1L))
        dv.reset()
        assertEquals(ValidationSessionState.IDLE, dv.state)
        assertEquals(0L, dv.capturedFrameCount)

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
            val stalePkt = PerFrameRgbdPacket(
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
            worker.submit(stalePkt) { staleCalls.incrementAndGet() }
            worker.reset(newSessionId = 2L)
            latchRelease.countDown()
            Thread.sleep(100)
            assertEquals(0, staleCalls.get())
        } finally {
            worker.shutdown()
        }
    }
}
