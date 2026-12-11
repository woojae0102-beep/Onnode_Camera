package com.onnode.depthpoc.fusion

import com.onnode.depthpoc.corner.CornerDetectionResult
import com.onnode.depthpoc.corner.CornerDetectionStatus
import com.onnode.depthpoc.corner.DetectedCorner
import com.onnode.depthpoc.corner.DetectedRectangle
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
import kotlin.math.abs
import kotlin.random.Random

/**
 * PHASE 8-B — Synthetic unit tests for RGB-D Frame Synchronization, Coordinate Mapping,
 * Depth Sampling, 3D Geometry Estimation, MeasurementEngine Adapter, and Fallback.
 *
 * All tests use synthetic data — NOT real device accuracy claims.
 */
class RgbdGeometryFusionTest {

    private fun rgbIntrinsics(w: Int = 640, h: Int = 480) = CameraIntrinsicsMm(
        fx = 500f, fy = 500f, cx = w / 2f, cy = h / 2f,
        imageWidth = w, imageHeight = h, scaledToDepthImage = false, source = "imageIntrinsics"
    )

    private fun depthIntrinsics(w: Int = 160, h: Int = 120) = CameraIntrinsicsMm(
        fx = 125f, fy = 125f, cx = w / 2f, cy = h / 2f,
        imageWidth = w, imageHeight = h, scaledToDepthImage = true, source = "textureIntrinsics"
    )

    private fun makeDepthGrid(w: Int, h: Int, fillMm: Int = 1000): ShortArray =
        ShortArray(w * h) { fillMm.toShort() }

    private fun makePacket(
        sessionId: Long = 1L,
        rgbSessionId: Long = sessionId,
        depthSessionId: Long = sessionId,
        frameTs: Long = 5_000_000_000L,
        rgbTs: Long = 5_000_000_000L,
        depthTs: Long = 5_005_000_000L,
        rgbFrameId: Long = 10L,
        depthFrameId: Long = 10L,
        rgbW: Int = 640,
        rgbH: Int = 480,
        depthW: Int = 160,
        depthH: Int = 120,
        depthMm: ShortArray? = makeDepthGrid(depthW, depthH, 1000),
        kRgb: CameraIntrinsicsMm? = rgbIntrinsics(rgbW, rgbH),
        kDepth: CameraIntrinsicsMm? = depthIntrinsics(depthW, depthH),
        transform: RgbImageTransformMeta = RgbImageTransformMeta()
    ) = RgbDepthFramePacket(
        sessionId = sessionId,
        rgbSessionId = rgbSessionId,
        depthSessionId = depthSessionId,
        frameSequence = rgbFrameId,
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
        rgbIntrinsics = kRgb,
        depthIntrinsics = kDepth,
        rgbTransform = transform
    )

    private fun detectedRgb(
        sessionId: Long = 1L,
        corners: List<Pair<Float, Float>> = listOf(160f to 120f, 480f to 120f, 480f to 360f, 160f to 360f)
    ): CornerDetectionResult {
        val rect = DetectedRectangle(
            corners = corners.map { (x, y) -> DetectedCorner(x, y, 0.9f) },
            confidence = 0.88f,
            boundingArea = 76800.0,
            sourceFrameTimestamp = 5_000_000_000L,
            imageTimestampNs = 5_000_000_000L,
            imageWidth = 640,
            imageHeight = 480
        )
        return CornerDetectionResult(
            detectionStatus = CornerDetectionStatus.DETECTED,
            detectedRectangles = listOf(rect),
            selectedRectangle = rect,
            rejectionReason = null,
            processingTimeMs = 5.0,
            backendUsed = "PURE_KOTLIN",
            sessionId = sessionId,
            sourceFrameTimestamp = 5_000_000_000L,
            imageTimestampNs = 5_000_000_000L,
            imageWidth = 640,
            imageHeight = 480
        )
    }

    private fun depthOutcome(ready: Boolean, sessionId: Long = 1L): MeasurementOutcome {
        val dims = if (ready) {
            BoxDimensions(
                widthMm = 300f, lengthMm = 400f, heightMm = 250f,
                cbm = BoxDimensionCalculator.cbmFromMm(300f, 400f, 250f),
                heightAxisResolved = true, orientationNote = "test",
                extentsM = floatArrayOf(0.3f, 0.4f, 0.25f)
            )
        } else null
        return MeasurementOutcome(
            status = if (ready) MeasurementStatus.MEASUREMENT_READY else MeasurementStatus.ACCUMULATING,
            dimensions = dims,
            candidateDimensions = null,
            confidence = ConfidenceBreakdown(if (ready) 0.82f else 0.2f, emptyMap(), "test"),
            frameCount = 6,
            validFrameCount = 6,
            pointCloudCount = 500,
            boxPointCount = 250,
            planeCount = if (ready) 3 else 1,
            boxDetected = ready,
            intrinsics = depthIntrinsics(),
            depthValidRatio = 0.85f,
            dimensionVariance = 0.02f,
            planeSummaries = emptyList(),
            alignmentStatus = "ACCUMULATED_WORLD",
            processingTimeMs = 15.0,
            errorCode = "NONE",
            failureReason = if (ready) null else "accumulating",
            sessionId = sessionId,
            sessionPhase = if (ready) MeasurementSessionPhase.READY else MeasurementSessionPhase.COLLECTING
        )
    }

    // 1. RGB / Depth timestamp 불일치
    @Test
    fun sync_rejectsTimestampMismatch() {
        val packet = makePacket(
            frameTs = 5_000_000_000L,
            rgbTs = 5_000_000_000L,
            depthTs = 5_200_000_000L // 200ms > 50ms
        )
        val sync = RgbdFrameSynchronizer.verify(packet)
        assertFalse(sync.synchronized)
        assertEquals(SynchronizationStatus.TIMESTAMP_MISMATCH, sync.status)
    }

    // 2. Frame ID 불일치
    @Test
    fun sync_rejectsFrameIdMismatch_evenWithIdenticalTimestamps() {
        val packet = makePacket(
            rgbTs = 5_000_000_000L,
            depthTs = 5_000_000_000L,
            rgbFrameId = 10L,
            depthFrameId = 11L
        )
        val sync = RgbdFrameSynchronizer.verify(packet)
        assertFalse(sync.synchronized)
        assertEquals(SynchronizationStatus.FRAME_ID_MISMATCH, sync.status)
    }

    // 3. RGB / Depth 해상도 차이 + Intrinsics 기반 광선 매핑 (누락 시 단순 비율 거부)
    @Test
    fun mapping_handlesDifferentResolutionsViaIntrinsics_andRejectsMissingIntrinsics() {
        val packet = makePacket(rgbW = 640, rgbH = 480, depthW = 160, depthH = 120)
        val rgbCorners = listOf(
            DetectedCorner(160f, 120f, 0.9f),
            DetectedCorner(480f, 120f, 0.9f),
            DetectedCorner(480f, 360f, 0.9f),
            DetectedCorner(160f, 360f, 0.9f)
        )
        val mapped = RgbdCoordinateMapper.mapRgbCornersToDepth(rgbCorners, packet)
        assertTrue(mapped.ok)
        assertEquals(CoordinateMappingStatus.MAPPED_INTRINSICS_RAY, mapped.status)
        assertEquals(40f, mapped.depthCorners[0].first, 1e-2f)
        assertEquals(30f, mapped.depthCorners[0].second, 1e-2f)
        assertEquals(120f, mapped.depthCorners[2].first, 1e-2f)
        assertEquals(90f, mapped.depthCorners[2].second, 1e-2f)

        // Missing intrinsics must fail rather than doing naive ratio scaling
        val noIntrPacket = makePacket(kRgb = null, kDepth = null)
        val bad = RgbdCoordinateMapper.mapRgbCornersToDepth(rgbCorners, noIntrPacket)
        assertFalse(bad.ok)
        assertEquals(CoordinateMappingStatus.INTRINSICS_MISSING, bad.status)
    }

    // 4. Crop / Rotation 좌표 변환
    @Test
    fun mapping_undoesRotationAndCropTransform() {
        val (u90, v90) = RgbdCoordinateMapper.undoRgbTransform(
            x = 100f, y = 200f, rawW = 640, rawH = 480,
            transform = RgbImageTransformMeta(rotationDegrees = 90)
        )
        assertEquals(200f, u90, 1e-3f)
        assertEquals(379f, v90, 1e-3f)

        val (uCrop, vCrop) = RgbdCoordinateMapper.undoRgbTransform(
            x = 50f, y = 40f, rawW = 640, rawH = 480,
            transform = RgbImageTransformMeta(rotationDegrees = 0, cropLeft = 20f, cropTop = 10f, scaleX = 0.5f, scaleY = 0.5f)
        )
        assertEquals(120f, uCrop, 1e-3f)
        assertEquals(90f, vCrop, 1e-3f)
    }

    // 5. 유효하지 않은 Depth 값 필터링
    @Test
    fun depthSampling_filtersInvalidDepthValues() {
        val w = 160; val h = 120
        val grid = ShortArray(w * h) { 0 } // all invalid (0)
        val roi = listOf(40f to 30f, 120f to 30f, 120f to 90f, 40f to 90f)
        val res = RgbdDepthSampler.sampleBoxRegion(roi, grid, w, h)
        assertFalse(res.ok)
        assertEquals(DepthSamplingStatus.INVALID_DEPTH, res.status)
        assertEquals(0, res.validPixelCount)
        assertTrue(res.invalidPixelCount > 100)
    }

    // 6. Depth 이상치 제거 (Median + MAD)
    @Test
    fun depthSampling_removesSpikeOutliersViaMedianMad() {
        val w = 160; val h = 120
        val grid = makeDepthGrid(w, h, fillMm = 1000)
        // Inject 10% extreme spikes inside ROI
        var idx = 0
        for (y in 35..85) {
            for (x in 45..115) {
                if (idx % 10 == 0) grid[y * w + x] = 3800.toShort()
                idx++
            }
        }
        val roi = listOf(40f to 30f, 120f to 30f, 120f to 90f, 40f to 90f)
        val res = RgbdDepthSampler.sampleBoxRegion(roi, grid, w, h)
        assertTrue("reason=${res.reason}", res.ok)
        assertTrue("expected outliers detected", res.outlierCount > 50)
        assertEquals(1000f, res.medianDepthMm!!, 5f)
        assertTrue(res.inlierPixels.none { it.depthMm > 1500 })
    }

    // 7. Depth 데이터 부족
    @Test
    fun depthSampling_rejectsTooFewValidPixels() {
        val w = 160; val h = 120
        val grid = ShortArray(w * h) { 0 }
        // Only 15 valid pixels inside ROI
        for (i in 0 until 15) grid[(50 + i) * w + 70] = 1100.toShort()
        val roi = listOf(40f to 30f, 120f to 30f, 120f to 90f, 40f to 90f)
        val res = RgbdDepthSampler.sampleBoxRegion(roi, grid, w, h)
        assertFalse(res.ok)
        assertEquals(DepthSamplingStatus.INSUFFICIENT_DEPTH_PIXELS, res.status)
    }

    // 8. Plane Estimation 실패 / 단일 평면 INSUFFICIENT_GEOMETRY
    @Test
    fun geometry_rejectsSingleFlatPlaneAsInsufficientGeometry() {
        val flatPoints = ArrayList<Point3f>()
        for (i in 0..25) for (j in 0..25) {
            flatPoints.add(Point3f(i * 0.01f - 0.12f, 0.30f, j * 0.01f + 1.0f))
        }
        val res = RgbdGeometryEstimator.estimateFromWorldPoints(flatPoints, validDepthRatio = 0.9f)
        assertFalse("single plane must not fabricate 3D box", res.ok)
        assertEquals(GeometryEstimationStatus.INSUFFICIENT_GEOMETRY, res.status)
        assertNull(res.dimensions)
        assertTrue("top plane should be detected", res.topPlaneDetected)
    }

    // 9. PCA / OBB 계산 (합성 3D 박스)
    @Test
    fun geometry_estimates3dBoxDimensionsFromSyntheticMultiPlaneCloud() {
        val prevConf = MeasurementConfig.minConfidenceForReady
        MeasurementConfig.minConfidenceForReady = 0.40f
        try {
            val boxPts = MeasurementMathTest.synthesizeBoxPoints(
                widthM = 0.30f, lengthM = 0.40f, heightM = 0.25f,
                yawRad = 0.2f, noise = 0.001f, rng = Random(88), assignUv = true
            )
            val res = RgbdGeometryEstimator.estimateFromWorldPoints(
                boxPts, validDepthRatio = 0.9f, accumulatedFrameCount = MeasurementConfig.minFramesForMeasurement
            )
            assertTrue("reason=${res.reason}", res.ok)
            assertEquals(GeometryEstimationStatus.GEOMETRY_READY, res.status)
            assertNotNull(res.dimensions)
            val d = res.dimensions!!
            assertTrue("W=${d.widthMm}", abs(d.widthMm - 300f) < 40f)
            assertTrue("L=${d.lengthMm}", abs(d.lengthMm - 400f) < 40f)
            assertTrue("H=${d.heightMm}", abs(d.heightMm - 250f) < 40f)
            assertTrue(d.cbm > 0.0)
            assertTrue(res.planeCount >= 2)
        } finally {
            MeasurementConfig.minConfidenceForReady = prevConf
        }
    }

    // 10. 박스 외부 배경 혼입 감지
    @Test
    fun depthSampling_detectsExteriorBackgroundContamination() {
        val w = 160; val h = 120
        // Exterior floor/background at 2200mm
        val grid = makeDepthGrid(w, h, fillMm = 2200)
        // Box foreground occupies only half of ROI at 900mm; remaining half is background bleed
        for (y in 30..90) {
            for (x in 40..78) {
                grid[y * w + x] = 900.toShort()
            }
        }
        val roi = listOf(40f to 30f, 120f to 30f, 120f to 90f, 40f to 90f)
        val res = RgbdDepthSampler.sampleBoxRegion(roi, grid, w, h)
        assertFalse("heavy background bleed must fail sampling", res.ok)
        assertEquals(DepthSamplingStatus.BACKGROUND_CONTAMINATED, res.status)
    }

    // 11. RGB 검출 실패 -> Fallback
    @Test
    fun adapter_rgbDetectionFailure_fallsBackToDepthEngine() {
        val noRgb = CornerDetectionResult(
            detectionStatus = CornerDetectionStatus.NO_CANDIDATE,
            detectedRectangles = emptyList(),
            selectedRectangle = null,
            rejectionReason = "no_quad",
            processingTimeMs = 3.0,
            backendUsed = "PURE_KOTLIN",
            sessionId = 1L
        )
        val depthReady = depthOutcome(ready = true)
        val res = RgbdMeasurementAdapter.fuseWithFallback(makePacket(), noRgb, depthReady, openCvReady = true)
        assertEquals(MeasurementMethod.DEPTH_FALLBACK, res.measurementMethod)
        assertTrue(res.depthFallbackUsed)
        assertTrue("existing Depth READY preserved", res.ready)
        assertNotNull(res.estimatedDimensions)
    }

    // 12. Confidence 기준 미달 -> LOW_CONFIDENCE & Fallback
    @Test
    fun adapter_lowConfidence_rejectedAndFallsBack() {
        val prevConf = MeasurementConfig.minConfidenceForReady
        MeasurementConfig.minConfidenceForReady = 0.99f // unreachable gate
        try {
            val boxPts = MeasurementMathTest.synthesizeBoxPoints(
                0.30f, 0.40f, 0.25f, 0f, 0f, Random(7), assignUv = true
            )
            val res = RgbdMeasurementAdapter.fuseWithFallback(
                packet = makePacket(),
                rgbDetection = detectedRgb(),
                depthEngineOutcome = depthOutcome(ready = false),
                openCvReady = true,
                overrideWorldPoints = boxPts
            )
            assertEquals(GeometryEstimationStatus.LOW_CONFIDENCE, res.geometryStatus)
            assertTrue(res.depthFallbackUsed)
            assertFalse(res.ready)
            assertNull(res.estimatedDimensions)
            assertFalse(res.lwhComputed)
        } finally {
            MeasurementConfig.minConfidenceForReady = prevConf
        }
    }

    // 13. OpenCV 미로드 시 Fallback 동작
    @Test
    fun adapter_openCvUnavailable_fallsBackCleanly() {
        val res = RgbdMeasurementAdapter.fuseWithFallback(
            packet = makePacket(),
            rgbDetection = detectedRgb(),
            depthEngineOutcome = depthOutcome(ready = true),
            openCvReady = false
        )
        assertEquals(MeasurementMethod.DEPTH_FALLBACK, res.measurementMethod)
        assertTrue(res.depthFallbackUsed)
        assertTrue(res.ready)
        assertEquals(300f, res.estimatedDimensions!!.widthMm, 1e-3f)
    }

    // 14. READY 및 NOT READY 데이터 무결성
    @Test
    fun integrity_readyHasDimsAndLwhTrue_notReadyHasNullAndFalse() {
        // NOT READY case (sync fails + depth not ready)
        val badSync = makePacket(rgbFrameId = 1L, depthFrameId = 2L)
        val notReady = RgbdMeasurementAdapter.fuseWithFallback(
            packet = badSync,
            rgbDetection = detectedRgb(),
            depthEngineOutcome = depthOutcome(ready = false),
            openCvReady = true
        )
        assertFalse(notReady.ready)
        assertFalse(notReady.lwhComputed)
        assertNull(notReady.estimatedDimensions)
        val metaNotReady = notReady.toMetadataMap()
        assertEquals(false, metaNotReady["lwh_computed"])
        assertEquals(SynchronizationStatus.FRAME_ID_MISMATCH.name, metaNotReady["synchronization_status"])

        // READY case (full synthetic multi-plane fusion passes)
        val prevConf = MeasurementConfig.minConfidenceForReady
        MeasurementConfig.minConfidenceForReady = 0.40f
        try {
            val boxPts = MeasurementMathTest.synthesizeBoxPoints(
                0.30f, 0.40f, 0.25f, 0f, 0f, Random(15), assignUv = true
            )
            val ready = RgbdMeasurementAdapter.fuseWithFallback(
                packet = makePacket(),
                rgbDetection = detectedRgb(),
                depthEngineOutcome = depthOutcome(ready = false),
                openCvReady = true,
                overrideWorldPoints = boxPts,
                accumulatedFrameCount = MeasurementConfig.minFramesForMeasurement
            )
            assertTrue("reason=${ready.failureReason}", ready.ready)
            assertTrue(ready.lwhComputed)
            assertEquals(MeasurementMethod.RGBD_FUSED, ready.measurementMethod)
            assertFalse(ready.depthFallbackUsed)
            assertNotNull(ready.estimatedDimensions)
            assertTrue(ready.estimatedDimensions!!.cbm > 0.0)
            assertEquals(true, ready.toMetadataMap()["lwh_computed"])
        } finally {
            MeasurementConfig.minConfidenceForReady = prevConf
        }
    }
}
