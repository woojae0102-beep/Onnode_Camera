package com.onnode.depthpoc.fusion

import com.google.gson.Gson
import com.onnode.depthpoc.corner.CornerDetectionResult
import com.onnode.depthpoc.corner.CornerDetectionStatus
import com.onnode.depthpoc.corner.DetectedCorner
import com.onnode.depthpoc.corner.DetectedRectangle
import com.onnode.depthpoc.data.MeasurementResult
import com.onnode.depthpoc.data.TestConditionDto
import com.onnode.depthpoc.measure.BoxDimensionCalculator
import com.onnode.depthpoc.measure.BoxDimensions
import com.onnode.depthpoc.measure.CameraIntrinsicsMm
import com.onnode.depthpoc.measure.ConfidenceBreakdown
import com.onnode.depthpoc.measure.MeasurementConfig
import com.onnode.depthpoc.measure.MeasurementMathTest
import com.onnode.depthpoc.measure.MeasurementOutcome
import com.onnode.depthpoc.measure.MeasurementSessionPhase
import com.onnode.depthpoc.measure.MeasurementStatus
import com.onnode.depthpoc.measure.Point3f
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * PHASE 8-B.1 — Audit & Hardening synthetic unit tests covering all 18 verification items.
 *
 * NOTE: Every test here uses synthetic geometry/buffers ONLY — NOT real Galaxy device validation.
 */
class RgbdHardeningAuditTest {

    private fun kRgb(w: Int = 640, h: Int = 480) = CameraIntrinsicsMm(
        fx = 500f, fy = 500f, cx = w / 2f, cy = h / 2f,
        imageWidth = w, imageHeight = h, scaledToDepthImage = false, source = "imageIntrinsics"
    )

    private fun kDepth(w: Int = 160, h: Int = 120, scaled: Boolean = true) = CameraIntrinsicsMm(
        fx = 125f, fy = 125f, cx = w / 2f, cy = h / 2f,
        imageWidth = w, imageHeight = h, scaledToDepthImage = scaled, source = "textureIntrinsics"
    )

    private fun packet(
        sessionId: Long = 1L,
        rgbSessionId: Long = sessionId,
        depthSessionId: Long = sessionId,
        seq: Long = 10L,
        frameTs: Long = 10_000_000_000L,
        rgbTs: Long = 10_000_000_000L,
        depthTs: Long = 10_005_000_000L,
        rgbFrameId: Long = seq,
        depthFrameId: Long = seq,
        rgbW: Int = 640,
        rgbH: Int = 480,
        depthW: Int = 160,
        depthH: Int = 120,
        depthMm: ShortArray? = ShortArray(depthW * depthH) { 1000.toShort() },
        rgbK: CameraIntrinsicsMm? = kRgb(rgbW, rgbH),
        depthK: CameraIntrinsicsMm? = kDepth(depthW, depthH),
        transform: RgbImageTransformMeta = RgbImageTransformMeta(),
        arSample: ArCoreTransformSample? = null
    ) = RgbDepthFramePacket(
        sessionId = sessionId,
        rgbSessionId = rgbSessionId,
        depthSessionId = depthSessionId,
        frameSequence = seq,
        frameTimestampNs = frameTs,
        rgbImageTimestampNs = rgbTs,
        depthImageTimestampNs = depthTs,
        rgbFrameId = rgbFrameId,
        depthFrameId = depthFrameId,
        rgbWidth = rgbW,
        rgbHeight = rgbH,
        depthWidth = depthW,
        depthHeight = depthH,
        depthMmRowMajor = depthMm,
        rgbIntrinsics = rgbK,
        depthIntrinsics = depthK,
        rgbTransform = transform,
        arCoreTransformSample = arSample
    )

    private fun rgbResult(
        sessionId: Long = 1L,
        status: CornerDetectionStatus = CornerDetectionStatus.DETECTED,
        corners: List<Pair<Float, Float>> = listOf(160f to 120f, 480f to 120f, 480f to 360f, 160f to 360f)
    ): CornerDetectionResult {
        val rect = if (status == CornerDetectionStatus.DETECTED) {
            DetectedRectangle(
                corners = corners.map { DetectedCorner(it.first, it.second, 0.9f) },
                confidence = 0.88f,
                boundingArea = 76800.0,
                sourceFrameTimestamp = 10_000_000_000L,
                imageTimestampNs = 10_000_000_000L,
                imageWidth = 640,
                imageHeight = 480
            )
        } else null
        return CornerDetectionResult(
            detectionStatus = status,
            detectedRectangles = listOfNotNull(rect),
            selectedRectangle = rect,
            rejectionReason = if (rect == null) "failed" else null,
            processingTimeMs = 4.0,
            backendUsed = "PURE_KOTLIN",
            sessionId = sessionId,
            sourceFrameTimestamp = 10_000_000_000L,
            imageTimestampNs = 10_000_000_000L,
            imageWidth = 640,
            imageHeight = 480
        )
    }

    private fun depthOutcome(
        ready: Boolean,
        sessionId: Long = 1L,
        wMm: Float = 310f,
        lMm: Float = 420f,
        hMm: Float = 260f,
        alignmentStatus: String = "ACCUMULATED_WORLD"
    ): MeasurementOutcome {
        val dims = if (ready) {
            BoxDimensions(
                widthMm = wMm, lengthMm = lMm, heightMm = hMm,
                cbm = BoxDimensionCalculator.cbmFromMm(wMm, lMm, hMm),
                heightAxisResolved = true, orientationNote = "depth_engine",
                extentsM = floatArrayOf(wMm / 1000f, lMm / 1000f, hMm / 1000f)
            )
        } else null
        return MeasurementOutcome(
            status = if (ready) MeasurementStatus.MEASUREMENT_READY else MeasurementStatus.ACCUMULATING,
            dimensions = dims,
            candidateDimensions = null,
            confidence = ConfidenceBreakdown(if (ready) 0.84f else 0.25f, emptyMap(), "depth"),
            frameCount = 6,
            validFrameCount = 6,
            pointCloudCount = 640,
            boxPointCount = 320,
            planeCount = if (ready) 3 else 1,
            boxDetected = ready,
            intrinsics = kDepth(),
            depthValidRatio = 0.88f,
            dimensionVariance = 0.015f,
            planeSummaries = emptyList(),
            alignmentStatus = alignmentStatus,
            processingTimeMs = 12.0,
            errorCode = "NONE",
            failureReason = if (ready) null else "accumulating",
            sessionId = sessionId,
            sessionPhase = if (ready) MeasurementSessionPhase.READY else MeasurementSessionPhase.COLLECTING
        )
    }

    /** Synthesizes 2 faces: top + front (horizontal + vertical). */
    private fun synthTopAndFrontPlanes(w: Float = 0.30f, l: Float = 0.40f, h: Float = 0.25f): List<Point3f> {
        val pts = ArrayList<Point3f>()
        val n = 18
        // Top face: y = h, x in [0, w], z in [0, l]
        for (i in 0..n) for (j in 0..n) {
            pts.add(Point3f(w * i / n, h, l * j / n))
        }
        // Front face: z = 0, x in [0, w], y in [0, h]
        for (i in 0..n) for (j in 0..n) {
            pts.add(Point3f(w * i / n, h * j / n, 0f))
        }
        return pts
    }

    /** Synthesizes 2 vertical faces: front + side (no top face). */
    private fun synthTwoVerticalPlanes(w: Float = 0.30f, l: Float = 0.40f, h: Float = 0.25f): List<Point3f> {
        val pts = ArrayList<Point3f>()
        val n = 18
        // Front face: z = 0, x in [0, w], y in [0, h]
        for (i in 0..n) for (j in 0..n) {
            pts.add(Point3f(w * i / n, h * j / n, 0f))
        }
        // Side face: x = w, y in [0, h], z in [0, l]
        for (i in 0..n) for (j in 0..n) {
            pts.add(Point3f(w, h * i / n, l * j / n))
        }
        return pts
    }

    // 1. RGB / Depth Mapping 경계 조건 + ARCore vs Intrinsics 비교 + DEVICE_UNVERIFIED 유지
    @Test
    fun t01_mapping_boundaryConditions_andDualPathComparison_andDeviceUnverified() {
        val outCorners = listOf(
            DetectedCorner(-40f, 100f, 0.9f),
            DetectedCorner(400f, 100f, 0.9f),
            DetectedCorner(400f, 300f, 0.9f),
            DetectedCorner(-40f, 300f, 0.9f)
        )
        val oob = RgbdCoordinateMapper.mapRgbCornersToDepth(outCorners, packet())
        assertFalse(oob.ok)
        assertEquals(CoordinateMappingStatus.OUT_OF_BOUNDS, oob.status)
        assertEquals(MappingVerificationState.DEVICE_UNVERIFIED, oob.comparison.verificationState)

        // Both ARCore affine sample (shifted by +2px in Depth X) and Pinhole Intrinsics present
        val sample = ArCoreTransformSample(
            imageWidth = 640,
            imageHeight = 480,
            texNormTopLeft = (2f / 160f) to 0f,
            texNormTopRight = (1f + 2f / 160f) to 0f,
            texNormBottomLeft = (2f / 160f) to 1f,
            texNormBottomRight = (1f + 2f / 160f) to 1f
        )
        val corners = listOf(
            DetectedCorner(160f, 120f, 0.9f),
            DetectedCorner(480f, 120f, 0.9f),
            DetectedCorner(480f, 360f, 0.9f),
            DetectedCorner(160f, 360f, 0.9f)
        )
        val dual = RgbdCoordinateMapper.mapRgbCornersToDepth(corners, packet(arSample = sample))
        assertTrue(dual.ok)
        assertEquals(CoordinateMappingStatus.MAPPED_ARCORE_2D_TRANSFORM, dual.status)
        assertNotNull(dual.comparison.arcoreMappedCoordinates)
        assertNotNull(dual.comparison.intrinsicsMappedCoordinates)
        assertEquals(2.0f, dual.comparison.mappingDifferencePixels!!, 0.05f)
        assertEquals(MappingVerificationState.DEVICE_UNVERIFIED, dual.comparison.verificationState)

        // When strict device verification is required, DEVICE_UNVERIFIED must fail cleanly
        val strict = RgbdCoordinateMapper.mapRgbCornersToDepth(
            corners, packet(arSample = sample),
            verificationState = MappingVerificationState.DEVICE_UNVERIFIED,
            requireDeviceVerification = true
        )
        assertFalse(strict.ok)
        assertEquals(CoordinateMappingStatus.DEVICE_UNVERIFIED, strict.status)
    }

    // 2. RGB / Depth 해상도 차이 + 미스케일 depthIntrinsics 자동 스케일링
    @Test
    fun t02_mapping_resolutionDifference_andDepthIntrinsicsScaling() {
        val pkt = packet(
            rgbW = 1280, rgbH = 720, depthW = 160, depthH = 90,
            rgbK = CameraIntrinsicsMm(1000f, 1000f, 640f, 360f, 1280, 720, false),
            depthK = CameraIntrinsicsMm(1000f, 1000f, 640f, 360f, 1280, 720, false) // unscaled texture size
        )
        val corners = listOf(
            DetectedCorner(320f, 180f, 0.9f),
            DetectedCorner(960f, 180f, 0.9f),
            DetectedCorner(960f, 540f, 0.9f),
            DetectedCorner(320f, 540f, 0.9f)
        )
        val res = RgbdCoordinateMapper.mapRgbCornersToDepth(corners, pkt)
        assertTrue(res.ok)
        assertEquals(40f, res.depthCorners[0].first, 1e-2f)
        assertEquals(22.5f, res.depthCorners[0].second, 1e-2f)

        // Verify GeometryEstimator scales unscaled texture intrinsics cleanly to 160x90
        val scaledK = RgbdGeometryEstimator.resolveDepthIntrinsics(pkt.depthIntrinsics!!, 160, 90)
        assertNotNull(scaledK)
        assertTrue(scaledK!!.scaledToDepthImage)
        assertEquals(125f, scaledK.fx, 1e-3f)
        assertEquals(80f, scaledK.cx, 1e-3f)
        assertEquals(45f, scaledK.cy, 1e-3f)
    }

    // 3. Intrinsics 누락 / 비정상 Principal Point
    @Test
    fun t03_mapping_rejectsMissingOrInvalidIntrinsics() {
        val corners = listOf(
            DetectedCorner(100f, 100f, 0.9f),
            DetectedCorner(300f, 100f, 0.9f),
            DetectedCorner(300f, 250f, 0.9f),
            DetectedCorner(100f, 250f, 0.9f)
        )
        val nullRes = RgbdCoordinateMapper.mapRgbCornersToDepth(corners, packet(rgbK = null))
        assertFalse(nullRes.ok)
        assertEquals(CoordinateMappingStatus.INTRINSICS_MISSING, nullRes.status)

        val badPrincipal = CameraIntrinsicsMm(500f, 500f, 999f, 240f, 640, 480, false)
        val badRes = RgbdCoordinateMapper.mapRgbCornersToDepth(corners, packet(rgbK = badPrincipal))
        assertFalse(badRes.ok)
        assertEquals(CoordinateMappingStatus.INTRINSICS_MISSING, badRes.status)
    }

    // 4. Aspect Ratio 불일치
    @Test
    fun t04_mapping_rejectsAspectRatioMismatch() {
        val corners = listOf(
            DetectedCorner(160f, 120f, 0.9f),
            DetectedCorner(480f, 120f, 0.9f),
            DetectedCorner(480f, 360f, 0.9f),
            DetectedCorner(160f, 360f, 0.9f)
        )
        // 16:9 intrinsics supplied for 4:3 RGB image -> > 8% aspect mismatch
        val k16x9 = CameraIntrinsicsMm(1000f, 1000f, 640f, 360f, 1280, 720, false)
        val res = RgbdCoordinateMapper.mapRgbCornersToDepth(corners, packet(rgbK = k16x9))
        assertFalse(res.ok)
        assertEquals(CoordinateMappingStatus.ASPECT_MISMATCH, res.status)
    }

    // 5. Rotation 및 Crop (+ 잘못된 Transform 거부)
    @Test
    fun t05_mapping_rotationCrop_andRejectsInvalidTransform() {
        val (u270, v270) = RgbdCoordinateMapper.undoRgbTransform(
            x = 100f, y = 200f, rawW = 640, rawH = 480,
            transform = RgbImageTransformMeta(rotationDegrees = 270)
        )
        assertEquals(439f, u270, 1e-3f)
        assertEquals(100f, v270, 1e-3f)

        val corners = listOf(
            DetectedCorner(100f, 100f, 0.9f),
            DetectedCorner(200f, 100f, 0.9f),
            DetectedCorner(200f, 200f, 0.9f),
            DetectedCorner(100f, 200f, 0.9f)
        )
        val badScale = RgbdCoordinateMapper.mapRgbCornersToDepth(
            corners, packet(transform = RgbImageTransformMeta(scaleX = 0f, scaleY = 1f))
        )
        assertFalse(badScale.ok)
        assertEquals(CoordinateMappingStatus.INVALID_TRANSFORM, badScale.status)
    }

    // 6. Frame ID 불일치
    @Test
    fun t06_sync_rejectsFrameIdMismatch() {
        val res = RgbdFrameSynchronizer.verify(packet(rgbFrameId = 100L, depthFrameId = 101L))
        assertFalse(res.synchronized)
        assertEquals(SynchronizationStatus.FRAME_ID_MISMATCH, res.status)
    }

    // 7. Timestamp 불일치 (Depth-Frame skew + Stale frame + Non-monotonic sequence)
    @Test
    fun t07_sync_rejectsDepthFrameSkew_andStaleFrame_andNonMonotonicSeq() {
        // Depth-frame skew > 50ms even if rgb-depth skew <= 50ms (e.g., frame=0, rgb=35ms, depth=75ms)
        val resSkew = RgbdFrameSynchronizer.verify(
            packet(frameTs = 10_000_000_000L, rgbTs = 10_035_000_000L, depthTs = 10_075_000_000L)
        )
        assertFalse(resSkew.synchronized)
        assertEquals(SynchronizationStatus.DEPTH_FRAME_SKEW_EXCEEDED, resSkew.status)

        // Stale frame age > 500ms
        val resOld = RgbdFrameSynchronizer.verify(
            packet = packet(frameTs = 10_000_000_000L, rgbTs = 10_000_000_000L, depthTs = 10_000_000_000L),
            latestFrameTimestampNs = 11_000_000_000L
        )
        assertFalse(resOld.synchronized)
        assertEquals(SynchronizationStatus.STALE_FRAME, resOld.status)

        // Non-monotonic sequence
        val resSeq = RgbdFrameSynchronizer.verify(
            packet = packet(seq = 10L),
            lastAcceptedFrameSequence = 10L
        )
        assertFalse(resSeq.synchronized)
        assertEquals(SynchronizationStatus.STALE_FRAME, resSeq.status)
    }

    // 8. Session 변경 시 이전 세션 RGB-D 및 이전 세션 Depth 모두 거부
    @Test
    fun t08_sync_andAdapter_rejectCrossSessionData() {
        val oldPkt = packet(sessionId = 1L)
        val oldRgb = rgbResult(sessionId = 1L)
        val oldDepthReady = depthOutcome(ready = true, sessionId = 1L)

        // Active session advanced to 2
        val res = RgbdMeasurementAdapter.fuseWithFallback(
            packet = oldPkt,
            rgbDetection = oldRgb,
            activeSessionId = 2L,
            depthFallbackProvider = { oldDepthReady }
        )
        assertEquals(SynchronizationStatus.SESSION_MISMATCH, res.synchronizationStatus)
        assertTrue(res.depthFallbackInvoked)
        assertFalse("stale session depth READY must NOT leak into session 2", res.ready)
        assertNull(res.estimatedDimensions)
        assertFalse(res.lwhComputed)
    }

    // 9. Reset 이후 Stale Worker 결과 거부
    @Test
    fun t09_postReset_staleWorkerResultRejected() {
        // Worker finishes late with sessionId=3 while active session was reset to 4
        val res = RgbdMeasurementAdapter.fuseWithFallback(
            packet = packet(sessionId = 3L, seq = 99L),
            rgbDetection = rgbResult(sessionId = 3L),
            activeSessionId = 4L,
            depthFallbackProvider = { depthOutcome(ready = false, sessionId = 4L) }
        )
        assertEquals(SynchronizationStatus.SESSION_MISMATCH, res.synchronizationStatus)
        assertFalse(res.ready)
        assertNull(res.estimatedDimensions)
        assertFalse(res.lwhComputed)
    }

    // 10. Background Depth 혼입 (외부 링이 없는 경계 ROI에서도 이봉 갭 감지)
    @Test
    fun t10_depthSampling_detectsBimodalBackgroundMixWithoutOuterRing() {
        val w = 160; val h = 120
        val grid = ShortArray(w * h) { 0 } // outer ring invalid/unavailable
        // Fill ROI: 60% foreground box at 850mm, 40% far background wall at 1850mm (1000mm empty gap)
        for (y in 20..100) {
            for (x in 20..140) {
                grid[y * w + x] = if (x < 92) 850.toShort() else 1850.toShort()
            }
        }
        val roi = listOf(20f to 20f, 140f to 20f, 140f to 100f, 20f to 100f)
        val res = RgbdDepthSampler.sampleBoxRegion(roi, grid, w, h)
        assertFalse("bimodal background mix must be rejected", res.ok)
        assertEquals(DepthSamplingStatus.BACKGROUND_CONTAMINATED, res.status)
        assertTrue(res.multiSurfaceDetected)
    }

    // 11. 단일 평면 Geometry
    @Test
    fun t11_geometry_singlePlaneRejectedAsInsufficient() {
        val pts = ArrayList<Point3f>()
        for (i in 0..24) for (j in 0..24) {
            pts.add(Point3f(i * 0.01f, j * 0.01f, 1.0f)) // front face only
        }
        val res = RgbdGeometryEstimator.estimateFromWorldPoints(pts, validDepthRatio = 0.9f)
        assertFalse(res.ok)
        assertEquals(GeometryEstimationStatus.INSUFFICIENT_GEOMETRY, res.status)
        assertEquals(SurfaceObservationType.SINGLE_PLANE, res.surfaceObservationType)
        assertNull(res.dimensions)
    }

    // 12. 두 평면 Geometry (앞면+상단 vs 앞면+측면 구분)
    @Test
    fun t12_geometry_twoPlanes_distinguishesTopAndSide_vs_TwoVerticalWalls() {
        val prevConf = MeasurementConfig.minConfidenceForReady
        MeasurementConfig.minConfidenceForReady = 0.40f
        try {
            val topAndFront = synthTopAndFrontPlanes()
            val resTop = RgbdGeometryEstimator.estimateFromWorldPoints(
                topAndFront, validDepthRatio = 0.9f, accumulatedFrameCount = 5
            )
            assertTrue("reason=${resTop.reason}", resTop.ok)
            assertEquals(GeometryEstimationStatus.GEOMETRY_READY, resTop.status)
            assertEquals(SurfaceObservationType.TOP_AND_SIDE_PLANES, resTop.surfaceObservationType)
            assertTrue(resTop.topPlaneDetected)

            val twoVert = synthTwoVerticalPlanes()
            val resVertStrict = RgbdGeometryEstimator.estimateFromWorldPoints(
                twoVert, validDepthRatio = 0.9f, accumulatedFrameCount = 5,
                requireTopPlaneForTwoPlanes = true
            )
            assertFalse("two vertical planes without top rejected in strict mode", resVertStrict.ok)
            assertEquals(GeometryEstimationStatus.INSUFFICIENT_GEOMETRY, resVertStrict.status)
            assertEquals(SurfaceObservationType.TWO_VERTICAL_PLANES, resVertStrict.surfaceObservationType)
            assertFalse(resVertStrict.topPlaneDetected)
        } finally {
            MeasurementConfig.minConfidenceForReady = prevConf
        }
    }

    // 13. 세 평면 Geometry (앞면 + 측면 + 상단)
    @Test
    fun t13_geometry_threePlanes_ready() {
        val prevConf = MeasurementConfig.minConfidenceForReady
        MeasurementConfig.minConfidenceForReady = 0.40f
        try {
            val pts = MeasurementMathTest.synthesizeBoxPoints(
                0.30f, 0.40f, 0.25f, yawRad = 0.15f, noise = 0.001f, rng = Random(99), assignUv = true
            )
            val res = RgbdGeometryEstimator.estimateFromWorldPoints(
                pts, validDepthRatio = 0.92f, accumulatedFrameCount = 5
            )
            assertTrue("reason=${res.reason}", res.ok)
            assertEquals(GeometryEstimationStatus.GEOMETRY_READY, res.status)
            assertEquals(SurfaceObservationType.THREE_ORTHOGONAL_PLANES, res.surfaceObservationType)
            assertTrue(res.planeCount >= 3)
            assertTrue(res.topPlaneDetected)
        } finally {
            MeasurementConfig.minConfidenceForReady = prevConf
        }
    }

    // 14. Height Axis 불확정 (정육면체 대각선이 world +Y가 되도록 회전: 모든 축의 |y| = 1/sqrt(3) ≈ 0.577 < 0.65)
    @Test
    fun t14_geometry_tiltedBox_heightAxisUnresolved() {
        val raw = MeasurementMathTest.synthesizeBoxPoints(
            0.30f, 0.40f, 0.25f, yawRad = 0f, noise = 0f, rng = Random(3), assignUv = true
        )
        val s2 = kotlin.math.sqrt(2.0).toFloat()
        val s3 = kotlin.math.sqrt(3.0).toFloat()
        val s6 = kotlin.math.sqrt(6.0).toFloat()
        // Orthonormal rotation matrix whose Y row is (1/sqrt3, 1/sqrt3, 1/sqrt3) => max |axis.y| ≈ 0.577 < 0.65
        val tilted = raw.map { p ->
            val rx = p.x / s2 - p.y / s2
            val ry = (p.x + p.y + p.z) / s3
            val rz = (-p.x - p.y + 2f * p.z) / s6
            Point3f(rx, ry, rz)
        }
        val res = RgbdGeometryEstimator.estimateFromWorldPoints(
            tilted, validDepthRatio = 0.9f, accumulatedFrameCount = 5
        )
        assertFalse("tilted box must fail height axis resolution", res.ok)
        assertEquals(GeometryEstimationStatus.HEIGHT_AXIS_UNRESOLVED, res.status)
        assertNull(res.dimensions)
    }

    // 15. Depth Fallback 실제 호출 입증 (모든 실패 분기에서 provider 실행 확인)
    @Test
    fun t15_adapter_actuallyInvokesDepthFallbackProviderOnEveryFailureBranch() {
        val calls = AtomicInteger(0)
        val depthReady = depthOutcome(ready = true, sessionId = 1L)
        val provider: () -> MeasurementOutcome? = {
            calls.incrementAndGet()
            depthReady
        }

        // Branch 1: OpenCV unavailable
        val r1 = RgbdMeasurementAdapter.fuseWithFallback(
            packet(), rgbResult(), openCvReady = false, activeSessionId = 1L, depthFallbackProvider = provider
        )
        assertTrue(r1.depthFallbackInvoked)
        assertEquals(1, calls.get())

        // Branch 2: RGB detection failed
        val r2 = RgbdMeasurementAdapter.fuseWithFallback(
            packet(), rgbResult(status = CornerDetectionStatus.NO_CANDIDATE), activeSessionId = 1L, depthFallbackProvider = provider
        )
        assertTrue(r2.depthFallbackInvoked)
        assertEquals(2, calls.get())

        // Branch 3: Frame sync failed
        val r3 = RgbdMeasurementAdapter.fuseWithFallback(
            packet(rgbFrameId = 1L, depthFrameId = 2L), rgbResult(), activeSessionId = 1L, depthFallbackProvider = provider
        )
        assertTrue(r3.depthFallbackInvoked)
        assertEquals(3, calls.get())

        // Branch 4: Coordinate mapping failed
        val r4 = RgbdMeasurementAdapter.fuseWithFallback(
            packet(rgbK = null), rgbResult(), activeSessionId = 1L, depthFallbackProvider = provider
        )
        assertTrue(r4.depthFallbackInvoked)
        assertEquals(4, calls.get())

        // Branch 5: Depth sampling failed (all invalid)
        val r5 = RgbdMeasurementAdapter.fuseWithFallback(
            packet(depthMm = ShortArray(160 * 120) { 0 }), rgbResult(), activeSessionId = 1L, depthFallbackProvider = provider
        )
        assertTrue(r5.depthFallbackInvoked)
        assertEquals(GeometryEstimationStatus.INVALID_DEPTH, r5.geometryStatus)
        assertEquals(5, calls.get())

        // Branch 6: Geometry estimation failed (single flat plane)
        val flat = List(400) { i -> Point3f((i % 20) * 0.01f, (i / 20) * 0.01f, 1.0f) }
        val r6 = RgbdMeasurementAdapter.fuseWithFallback(
            packet(), rgbResult(), overrideWorldPoints = flat, activeSessionId = 1L, depthFallbackProvider = provider
        )
        assertTrue(r6.depthFallbackInvoked)
        assertEquals(GeometryEstimationStatus.INSUFFICIENT_GEOMETRY, r6.geometryStatus)
        assertEquals(6, calls.get())

        // Branch 7: Confidence below gate
        val prevConf = MeasurementConfig.minConfidenceForReady
        MeasurementConfig.minConfidenceForReady = 0.99f
        try {
            val boxPts = MeasurementMathTest.synthesizeBoxPoints(0.30f, 0.40f, 0.25f, 0f, 0f, Random(5), assignUv = true)
            val r7 = RgbdMeasurementAdapter.fuseWithFallback(
                packet(), rgbResult(), overrideWorldPoints = boxPts, activeSessionId = 1L, depthFallbackProvider = provider
            )
            assertTrue(r7.depthFallbackInvoked)
            assertEquals(GeometryEstimationStatus.LOW_CONFIDENCE, r7.geometryStatus)
            assertEquals(7, calls.get())
        } finally {
            MeasurementConfig.minConfidenceForReady = prevConf
        }
    }

    // 16. Fallback 결과 보존 (기존 Depth READY 치수/신뢰도/평면수 원형 그대로 반환)
    @Test
    fun t16_adapter_fallbackPreservesExistingDepthReadyOutcomeWithoutAlteration() {
        val original = depthOutcome(ready = true, sessionId = 7L, wMm = 315f, lMm = 425f, hMm = 265f)
        val res = RgbdMeasurementAdapter.fuseWithFallback(
            packet = packet(sessionId = 7L, rgbK = null), // force mapping failure
            rgbDetection = rgbResult(sessionId = 7L),
            activeSessionId = 7L,
            depthFallbackProvider = { original }
        )
        assertEquals(MeasurementMethod.DEPTH_FALLBACK, res.measurementMethod)
        assertTrue(res.ready)
        assertTrue(res.lwhComputed)
        assertEquals(315f, res.estimatedDimensions!!.widthMm, 1e-4f)
        assertEquals(425f, res.estimatedDimensions!!.lengthMm, 1e-4f)
        assertEquals(265f, res.estimatedDimensions!!.heightMm, 1e-4f)
        assertEquals(original.dimensions!!.cbm, res.estimatedDimensions!!.cbm, 1e-9)
        assertEquals(original.confidence!!.score, res.confidence, 1e-4f)
        assertEquals(original.planeCount, res.planeCount)
    }

    // 17. READY 데이터 무결성 (비정상 CBM / 0 치수 거부)
    @Test
    fun t17_readyInvariant_rejectsInconsistentCbmOrZeroDims() {
        val badDims = BoxDimensions(
            widthMm = 300f, lengthMm = 400f, heightMm = 250f,
            cbm = 999.0, // inconsistent with 0.03 m^3
            heightAxisResolved = true, orientationNote = "bad",
            extentsM = floatArrayOf(0.3f, 0.4f, 0.25f)
        )
        val diag = RgbdDiagnostics(
            sessionId = 1L, rgbFrameId = 1L, depthFrameId = 1L,
            rgbFrameTimestamp = 1L, depthFrameTimestamp = 1L, frameTimestamp = 1L,
            timestampDifferenceNs = 0L, frameSequence = 1L,
            rgbResolution = "640x480", depthResolution = "160x120",
            cameraIntrinsics = kDepth(), mappingStatus = CoordinateMappingStatus.MAPPED_INTRINSICS_RAY,
            validDepthPixelCount = 100, invalidDepthPixelCount = 0, outlierRatio = 0f,
            medianDepthMm = 1000f, depthStdDevMm = 5f,
            geometryStatus = GeometryEstimationStatus.GEOMETRY_READY,
            fusionProcessingTimeMs = 2.0, confidence = 0.8f, failureReason = null
        )
        var threw = false
        try {
            RgbdFusionResult(
                measurementMethod = MeasurementMethod.RGBD_FUSED,
                rgbDetectionStatus = CornerDetectionStatus.DETECTED,
                depthSamplingStatus = DepthSamplingStatus.SUFFICIENT,
                synchronizationStatus = SynchronizationStatus.SYNCHRONIZED_SAME_FRAME,
                geometryStatus = GeometryEstimationStatus.GEOMETRY_READY,
                confidence = 0.8f, validPointCount = 200, outlierRatio = 0f,
                estimatedDimensions = badDims, ready = true, lwhComputed = true,
                planeCount = 3, topPlaneDetected = true, depthFallbackUsed = false,
                failureReason = null, diagnostics = diag
            )
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("inconsistent CBM on READY result must throw", threw)
    }

    // 18. JSON Contract 하위 호환성 (기존 소비자가 rgbd_fusion_metadata 없이 역직렬화 가능)
    data class LegacyContractConsumer(
        val test_id: String,
        val platform: String,
        val lwh_computed: Boolean,
        val width_mm: Float?,
        val length_mm: Float?,
        val height_mm: Float?,
        val cbm: Double?
    )

    @Test
    fun t18_jsonContract_backwardCompatibleWithLegacyConsumer() {
        val fusion = RgbdMeasurementAdapter.fuseWithFallback(
            packet = packet(rgbFrameId = 1L, depthFrameId = 2L),
            rgbDetection = rgbResult(),
            activeSessionId = 1L,
            depthFallbackProvider = { depthOutcome(ready = false, sessionId = 1L) }
        )
        val result = MeasurementResult(
            test_id = "android-compat-test",
            manufacturer = "Samsung",
            device_model = "Synthetic",
            os_version = "Android 14",
            sdk_version = "ARCore-1.47.0",
            depth_provider = "ARCORE_DEPTH",
            depth_mode = "AUTOMATIC",
            depth_supported = true,
            depth_available = true,
            depth_width = 160,
            depth_height = 120,
            timestamp = "2026-12-10T00:00:00.000Z",
            tracking_state = "TRACKING",
            camera_pose = null,
            camera_intrinsics = null,
            valid_pixel_ratio = 0.85f,
            confidence_metadata = null,
            frame_acquisition_success_count = 10,
            frame_acquisition_failure_count = 0,
            processing_time_ms = 12.0,
            error_code = "NONE",
            test_condition = TestConditionDto(scenario = "PHASE8B1_COMPAT"),
            lwh_computed = false,
            width_mm = null,
            length_mm = null,
            height_mm = null,
            cbm = null,
            rgbd_fusion_metadata = fusion.toMetadataMap()
        )
        val gson = Gson()
        val json = gson.toJson(result)
        assertTrue(json.contains("\"rgbd_fusion_metadata\""))
        assertTrue(json.contains("\"mapping_verification_state\""))
        assertTrue(json.contains("\"depth_fallback_invoked\""))

        // Legacy consumer that does NOT know about rgbd_fusion_metadata must parse cleanly
        val parsed = gson.fromJson(json, LegacyContractConsumer::class.java)
        assertEquals("android-compat-test", parsed.test_id)
        assertEquals("ANDROID", parsed.platform)
        assertFalse(parsed.lwh_computed)
        assertNull(parsed.width_mm)
        assertNull(parsed.length_mm)
        assertNull(parsed.height_mm)
        assertNull(parsed.cbm)
    }
}
