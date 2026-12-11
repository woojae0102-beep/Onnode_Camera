package com.onnode.depthpoc.multiframe

import com.onnode.depthpoc.corner.CornerDetectionResult
import com.onnode.depthpoc.corner.CornerDetectionStatus
import com.onnode.depthpoc.corner.DetectedCorner
import com.onnode.depthpoc.corner.DetectedRectangle
import com.onnode.depthpoc.fusion.CoordinateMappingStatus
import com.onnode.depthpoc.fusion.SynchronizationStatus
import com.onnode.depthpoc.measure.CameraIntrinsicsMm
import com.onnode.depthpoc.measure.MeasurementConfig
import com.onnode.depthpoc.measure.Point3f
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * PHASE 8-C — Synthetic unit tests (22 required scenarios) for the independent
 * Multi-Frame RGB-D Fusion & World Point Cloud Accumulation Engine.
 *
 * IMPORTANT: All inputs are SYNTHETIC_VERIFIED — NOT real Galaxy device accuracy validation.
 */
class MultiFrameRgbdFusionTest {

    // Canonical world box: x in [0, 0.30], y in [0, 0.25], z in [0, 0.40]
    private val boxW = 0.30f
    private val boxH = 0.25f
    private val boxL = 0.40f

    private val intrinsics = CameraIntrinsicsMm(
        fx = 500f, fy = 500f, cx = 320f, cy = 240f,
        imageWidth = 640, imageHeight = 480, scaledToDepthImage = false, source = "synthetic"
    )

    /** Generates points on a specific face of a world box translated by (ox, oy, oz). */
    private fun faceWorldPoints(
        face: String,
        ox: Float = 0f,
        oy: Float = 0f,
        oz: Float = 0f,
        w: Float = boxW,
        h: Float = boxH,
        l: Float = boxL,
        gridN: Int = 14
    ): List<Point3f> {
        val pts = ArrayList<Point3f>()
        for (i in 0..gridN) for (j in 0..gridN) {
            val u = i.toFloat() / gridN
            val v = j.toFloat() / gridN
            val p = when (face) {
                "FRONT" -> Point3f(ox + w * u, oy + h * v, oz + l)         // z = oz + l (faces +Z)
                "SIDE" -> Point3f(ox + w, oy + h * v, oz + l * u)          // x = ox + w (faces +X)
                "TOP" -> Point3f(ox + w * u, oy + h, oz + l * v)           // y = oy + h (faces +Y)
                "BACK" -> Point3f(ox + w * u, oy + h * v, oz)              // z = oz
                else -> Point3f(ox + w * u, oy + h * v, oz + l)
            }
            pts.add(p)
        }
        return pts
    }

    /** Projects world points into RGB image pixels to synthesize a consistent 2D RGB bounding quad. */
    private fun projectQuad(worldPts: List<Point3f>, pose: CameraPose4x4, sessionId: Long, ts: Long): CornerDetectionResult {
        var minU = Float.POSITIVE_INFINITY; var maxU = Float.NEGATIVE_INFINITY
        var minV = Float.POSITIVE_INFINITY; var maxV = Float.NEGATIVE_INFINITY
        for (p in worldPts) {
            val cam = pose.worldToCamera(p)
            val d = (-cam.z).coerceAtLeast(0.05f)
            val u = (cam.x * intrinsics.fx / d) + intrinsics.cx
            val v = intrinsics.cy - (cam.y * intrinsics.fy / d)
            if (u < minU) minU = u; if (u > maxU) maxU = u
            if (v < minV) minV = v; if (v > maxV) maxV = v
        }
        val corners = listOf(
            DetectedCorner(minU.coerceIn(0f, 639f), minV.coerceIn(0f, 479f), 0.9f),
            DetectedCorner(maxU.coerceIn(0f, 639f), minV.coerceIn(0f, 479f), 0.9f),
            DetectedCorner(maxU.coerceIn(0f, 639f), maxV.coerceIn(0f, 479f), 0.9f),
            DetectedCorner(minU.coerceIn(0f, 639f), maxV.coerceIn(0f, 479f), 0.9f)
        )
        val area = ((maxU - minU).coerceAtLeast(10f) * (maxV - minV).coerceAtLeast(10f)).toDouble()
        val rect = DetectedRectangle(
            corners = corners, confidence = 0.88f, boundingArea = area,
            sourceFrameTimestamp = ts, imageTimestampNs = ts, imageWidth = 640, imageHeight = 480
        )
        return CornerDetectionResult(
            detectionStatus = CornerDetectionStatus.DETECTED,
            detectedRectangles = listOf(rect),
            selectedRectangle = rect,
            rejectionReason = null,
            processingTimeMs = 4.0,
            backendUsed = "SYNTHETIC",
            sessionId = sessionId,
            sourceFrameTimestamp = ts,
            imageTimestampNs = ts,
            imageWidth = 640,
            imageHeight = 480
        )
    }

    /** Creates a PerFrameRgbdPacket from world-space visible points by inverse-transforming into camera-local. */
    private fun makePacketFromWorld(
        worldPts: List<Point3f>,
        pose: CameraPose4x4,
        sessionId: Long = 1L,
        seq: Long = 1L,
        tsNs: Long = seq * 100_000_000L,
        trackingState: String = "TRACKING",
        verificationState: InputVerificationState = InputVerificationState.SYNTHETIC_VERIFIED,
        mappingStatus: CoordinateMappingStatus = CoordinateMappingStatus.MAPPED_INTRINSICS_RAY,
        syncStatus: SynchronizationStatus = SynchronizationStatus.SYNCHRONIZED_SAME_FRAME
    ): PerFrameRgbdPacket {
        val camLocal = worldPts.map { pose.worldToCamera(it) }
        val rgbDet = projectQuad(worldPts, pose, sessionId, tsNs)
        return PerFrameRgbdPacket(
            sessionId = sessionId,
            frameSequence = seq,
            frameTimestampNs = tsNs,
            rgbImageTimestampNs = tsNs,
            depthImageTimestampNs = tsNs,
            cameraPose = pose,
            cameraIntrinsics = intrinsics,
            rgbResolution = 640 to 480,
            depthResolution = 160 to 120,
            pointCloud = camLocal,
            rgbDetection = rgbDet,
            depthSamplingResult = null,
            coordinateMappingStatus = mappingStatus,
            synchronizationStatus = syncStatus,
            trackingState = trackingState,
            sourceFrameId = seq,
            inputVerificationState = verificationState
        )
    }

    private val boxCenter = floatArrayOf(boxW / 2f, boxH / 2f, boxL / 2f)

    // 1. 동일 박스 정면 -> 측면 카메라 이동
    @Test
    fun t01_sameBox_frontToSideCameraMove() {
        val engine = MultiFrameRgbdFusionEngine()
        engine.startNewSession(1L)

        val poseFront = CameraPose4x4.lookAt(floatArrayOf(0.15f, 0.15f, 1.35f), boxCenter)
        val poseCorner = CameraPose4x4.lookAt(floatArrayOf(0.65f, 0.15f, 1.15f), boxCenter)
        val poseSide = CameraPose4x4.lookAt(floatArrayOf(1.10f, 0.15f, 0.70f), boxCenter)

        val frontPts = faceWorldPoints("FRONT")
        val cornerPts = faceWorldPoints("FRONT") + faceWorldPoints("SIDE")
        val sidePts = faceWorldPoints("SIDE")

        val c1 = engine.processFrame(makePacketFromWorld(frontPts, poseFront, seq = 1L))
        val c2 = engine.processFrame(makePacketFromWorld(cornerPts, poseCorner, seq = 2L))
        val c3 = engine.processFrame(makePacketFromWorld(sidePts, poseSide, seq = 3L))

        assertEquals(3, c3.acceptedFrameCount)
        assertEquals(0, c3.rejectedFrameCount)
        assertTrue("FRONT expected", SurfaceLabel.FRONT in c3.surfaceCoverage)
        assertTrue("SIDE expected", SurfaceLabel.SIDE in c3.surfaceCoverage)
        assertTrue(c3.planeCount >= 2)
    }

    // 2. 동일 박스 정면 -> 상단 카메라 이동
    @Test
    fun t02_sameBox_frontToTopCameraMove() {
        val engine = MultiFrameRgbdFusionEngine()
        engine.startNewSession(1L)

        val poseFront = CameraPose4x4.lookAt(floatArrayOf(0.15f, 0.20f, 1.35f), boxCenter)
        val poseHigh = CameraPose4x4.lookAt(floatArrayOf(0.15f, 0.65f, 1.15f), boxCenter)
        val poseTop = CameraPose4x4.lookAt(floatArrayOf(0.15f, 1.05f, 0.75f), boxCenter)

        val c1 = engine.processFrame(makePacketFromWorld(faceWorldPoints("FRONT"), poseFront, seq = 1L))
        val c2 = engine.processFrame(makePacketFromWorld(faceWorldPoints("FRONT") + faceWorldPoints("TOP"), poseHigh, seq = 2L))
        val c3 = engine.processFrame(makePacketFromWorld(faceWorldPoints("TOP") + faceWorldPoints("FRONT"), poseTop, seq = 3L))

        assertEquals(3, c3.acceptedFrameCount)
        assertTrue("TOP expected", SurfaceLabel.TOP in c3.surfaceCoverage)
        assertTrue("FRONT expected", SurfaceLabel.FRONT in c3.surfaceCoverage)
        assertTrue(c3.planeCount >= 2)
    }

    // 3. 동일 박스 3면 누적 (앞면 + 측면 + 상단) -> GEOMETRY_READY_CANDIDATE (최종 READY 아님)
    @Test
    fun t03_sameBox_threeSurfaceAccumulation_readyCandidate() {
        val prevConf = MeasurementConfig.minConfidenceForReady
        MeasurementConfig.minConfidenceForReady = 0.40f
        try {
            val engine = MultiFrameRgbdFusionEngine(MultiFrameConfig(requireThreeSurfacesForCandidate = true))
            engine.startNewSession(1L)

            val all3 = faceWorldPoints("FRONT") + faceWorldPoints("SIDE") + faceWorldPoints("TOP")
            val poses = listOf(
                CameraPose4x4.lookAt(floatArrayOf(0.55f, 0.45f, 1.25f), boxCenter),
                CameraPose4x4.lookAt(floatArrayOf(0.75f, 0.55f, 1.10f), boxCenter),
                CameraPose4x4.lookAt(floatArrayOf(0.85f, 0.65f, 0.95f), boxCenter),
                CameraPose4x4.lookAt(floatArrayOf(0.90f, 0.70f, 0.85f), boxCenter),
                CameraPose4x4.lookAt(floatArrayOf(0.80f, 0.75f, 0.95f), boxCenter)
            )
            var last: MultiFrameMeasurementCandidate? = null
            poses.forEachIndexed { idx, pose ->
                val pts = when (idx) {
                    0 -> faceWorldPoints("FRONT") + faceWorldPoints("TOP")
                    1 -> faceWorldPoints("FRONT") + faceWorldPoints("SIDE") + faceWorldPoints("TOP")
                    else -> all3
                }
                last = engine.processFrame(makePacketFromWorld(pts, pose, seq = (idx + 1).toLong()))
            }

            val cand = last!!
            assertEquals("reason=${cand.failureReason}", CandidateStatus.GEOMETRY_READY_CANDIDATE, cand.status)
            assertFalse("GEOMETRY_READY_CANDIDATE is NEVER production READY", cand.isProductionReady)
            assertEquals(InputVerificationState.SYNTHETIC_VERIFIED, cand.verificationState)
            assertTrue(setOf(SurfaceLabel.FRONT, SurfaceLabel.SIDE, SurfaceLabel.TOP).all { it in cand.surfaceCoverage })
            assertNotNull(cand.estimatedDimensions)
            val d = cand.estimatedDimensions!!
            assertTrue("W=${d.widthMm}", abs(d.widthMm - 300f) < 40f)
            assertTrue("L=${d.lengthMm}", abs(d.lengthMm - 400f) < 40f)
            assertTrue("H=${d.heightMm}", abs(d.heightMm - 250f) < 40f)
            assertTrue(cand.dimensionStability.stable)
        } finally {
            MeasurementConfig.minConfidenceForReady = prevConf
        }
    }

    // 4. 서로 다른 박스 혼합 차단 (기존 누적 보존)
    @Test
    fun t04_differentBox_rejectedAndExistingCloudPreserved() {
        val engine = MultiFrameRgbdFusionEngine()
        engine.startNewSession(1L)

        val pose1 = CameraPose4x4.lookAt(floatArrayOf(0.15f, 0.25f, 1.35f), boxCenter)
        val c1 = engine.processFrame(makePacketFromWorld(faceWorldPoints("FRONT") + faceWorldPoints("TOP"), pose1, seq = 1L))
        val voxelsAfterBox1 = engine.currentVoxelCount()
        assertTrue(voxelsAfterBox1 > 50)

        // Second completely different box located 1.2m away along +X
        val otherBoxPts = faceWorldPoints("FRONT", ox = 1.20f, oy = 0f, oz = 0f)
        val c2 = engine.processFrame(makePacketFromWorld(otherBoxPts, pose1, seq = 2L))

        assertEquals(CandidateStatus.ASSOCIATION_FAILED, c2.status)
        assertEquals(1, c2.acceptedFrameCount)
        assertEquals(1, c2.rejectedFrameCount)
        assertEquals("existing cloud must stay untouched", voxelsAfterBox1, engine.currentVoxelCount())
    }

    // 5. 동일 박스의 관측 중심 변화 허용 (정면 중심 vs 측면 중심은 ~25cm 다르지만 동일 3D 박스)
    @Test
    fun t05_sameBox_observedCentroidShiftAllowed() {
        val tracker = BoxInstanceTracker()
        val frontPts = faceWorldPoints("FRONT") // centroid ~ (0.15, 0.125, 0.40)
        val sidePts = faceWorldPoints("SIDE")   // centroid ~ (0.30, 0.125, 0.20) -> 25cm centroid shift!

        val poseFront = CameraPose4x4.lookAt(floatArrayOf(0.15f, 0.15f, 1.35f), boxCenter)
        val poseSide = CameraPose4x4.lookAt(floatArrayOf(0.75f, 0.15f, 1.15f), boxCenter)

        val a1 = tracker.associateAndUpdate(makePacketFromWorld(frontPts, poseFront, seq = 1L), frontPts)
        assertTrue(a1.associated && a1.initialized)

        val a2 = tracker.associateAndUpdate(makePacketFromWorld(sidePts, poseSide, seq = 2L), sidePts)
        assertTrue("centroid shift on same box should still associate: ${a2.reason}", a2.associated)
    }

    // 6. Camera Pose 회전 변환 정확성
    @Test
    fun t06_cameraPose_rotationTransformAccuracy() {
        val angle = Math.toRadians(90.0)
        val c = cos(angle).toFloat(); val s = sin(angle).toFloat()
        // +90 deg rotation around Y: +X -> -Z, +Z -> +X
        val pose = CameraPose4x4(
            floatArrayOf(
                c, 0f, -s, 0f,
                0f, 1f, 0f, 0f,
                s, 0f, c, 0f,
                0f, 0f, 0f, 1f
            )
        )
        assertTrue(pose.isValid())
        val world = pose.transformPoint(Point3f(1f, 0.5f, 0f))
        assertEquals(0f, world.x, 1e-4f)
        assertEquals(0.5f, world.y, 1e-4f)
        assertEquals(-1f, world.z, 1e-4f)
        // Round-trip inverse check
        val back = pose.worldToCamera(world)
        assertEquals(1f, back.x, 1e-4f)
        assertEquals(0.5f, back.y, 1e-4f)
        assertEquals(0f, back.z, 1e-4f)
    }

    // 7. Camera Pose Translation 변환 정확성
    @Test
    fun t07_cameraPose_translationTransformAccuracy() {
        val pose = CameraPose4x4(
            floatArrayOf(
                1f, 0f, 0f, 0f,
                0f, 1f, 0f, 0f,
                0f, 0f, 1f, 0f,
                0.5f, 1.2f, -0.8f, 1f
            )
        )
        assertTrue(pose.isValid())
        val world = pose.transformPoint(Point3f(0.1f, -0.2f, -1.0f))
        assertEquals(0.6f, world.x, 1e-5f)
        assertEquals(1.0f, world.y, 1e-5f)
        assertEquals(-1.8f, world.z, 1e-5f)
    }

    // 8. World Coordinate 일관성 (서로 다른 시점에서 동일 물리 점 투영/복원)
    @Test
    fun t08_worldCoordinate_multiViewpointConsistency() {
        val trueWorldPt = Point3f(0.25f, 0.18f, 0.35f)
        val poseA = CameraPose4x4.lookAt(floatArrayOf(0.15f, 0.30f, 1.40f), boxCenter)
        val poseB = CameraPose4x4.lookAt(floatArrayOf(1.20f, 0.60f, 0.90f), boxCenter)

        val localA = poseA.worldToCamera(trueWorldPt)
        val localB = poseB.worldToCamera(trueWorldPt)
        val worldA = poseA.transformPoint(localA)
        val worldB = poseB.transformPoint(localB)

        val dist = sqrt(
            (worldA.x - worldB.x) * (worldA.x - worldB.x) +
                (worldA.y - worldB.y) * (worldA.y - worldB.y) +
                (worldA.z - worldB.z) * (worldA.z - worldB.z)
        )
        assertTrue("multi-view world reconstruction mismatch=$dist", dist < 1e-4f)
    }

    // 9. Voxel 중복 제거 (동일 표면 중복 포인트 병합 + 서로 다른 표면 분리)
    @Test
    fun t09_voxelDeduplicator_mergesRedundantObservations() {
        val dedup = VoxelDeduplicator(MultiFrameConfig(voxelSizeM = 0.015f))
        val repeated = (1..20).map { i ->
            AccumulatedWorldPoint(
                sourceFrameSequence = i.toLong(),
                sourceTimestampNs = i * 100_000_000L,
                sourceSessionId = 1L,
                worldPosition = Point3f(0.101f + (i % 3) * 0.001f, 0.201f, 0.301f),
                surfaceLabel = SurfaceLabel.FRONT
            )
        }
        dedup.insert(repeated, 2_000_000_000L)
        assertEquals("20 overlapping same-surface points must collapse into 1 voxel", 1, dedup.size())
        val cell = dedup.snapshotCells().first()
        assertEquals(20, cell.hitCount)
        assertEquals(20, cell.sourceFrameCount)

        // Distinct surface label at the exact corner must NOT silently overwrite FRONT
        dedup.insert(
            listOf(
                AccumulatedWorldPoint(21L, 2_100_000_000L, 1L, Point3f(0.102f, 0.201f, 0.301f), surfaceLabel = SurfaceLabel.TOP)
            ),
            2_100_000_000L
        )
        assertEquals(2, dedup.size())
    }

    // 10. 유효 모서리 보존 (1프레임에서만 관측된 연결된 박스 모서리 삭제 금지)
    @Test
    fun t10_outlierFilter_preservesSingleFrameValidBoxEdge() {
        val dedup = VoxelDeduplicator(MultiFrameConfig(voxelSizeM = 0.015f))
        // Multi-frame main face (observed in frames 1..3)
        val face = faceWorldPoints("FRONT", gridN = 8).flatMap { pt ->
            listOf(
                AccumulatedWorldPoint(1L, 100L, 1L, pt, surfaceLabel = SurfaceLabel.FRONT),
                AccumulatedWorldPoint(2L, 200L, 1L, pt, surfaceLabel = SurfaceLabel.FRONT)
            )
        }
        // Single-frame valid edge right next to the face (within edgePreserveRadiusM = 0.035m)
        val singleFrameEdge = AccumulatedWorldPoint(
            sourceFrameSequence = 3L, sourceTimestampNs = 300L, sourceSessionId = 1L,
            worldPosition = Point3f(boxW + 0.015f, boxH * 0.5f, boxL),
            surfaceLabel = SurfaceLabel.SIDE
        )
        dedup.insert(face + singleFrameEdge, 300L)

        val res = MultiFrameOutlierFilter.filter(dedup.snapshotCells(), emptyList(), MultiFrameConfig())
        assertTrue("single-frame valid edge must be preserved", res.report.preservedSingleFrameEdgeCount >= 1)
        val keptEdge = res.keptPoints.any { abs(it.x - (boxW + 0.015f)) < 0.01f }
        assertTrue("valid box edge point must remain in keptPoints", keptEdge)
    }

    // 11. Outlier Filtering (공간적으로 고립된 부유 노이즈 제거)
    @Test
    fun t11_outlierFilter_removesIsolatedFloatingNoise() {
        val dedup = VoxelDeduplicator(MultiFrameConfig(voxelSizeM = 0.015f))
        val clean = faceWorldPoints("FRONT", gridN = 10).map { pt ->
            AccumulatedWorldPoint(1L, 100L, 1L, pt, surfaceLabel = SurfaceLabel.FRONT)
        }
        val noise = listOf(
            AccumulatedWorldPoint(1L, 100L, 1L, Point3f(2.5f, 2.5f, 2.5f), surfaceLabel = SurfaceLabel.UNKNOWN),
            AccumulatedWorldPoint(2L, 200L, 1L, Point3f(-1.8f, 1.5f, -1.2f), surfaceLabel = SurfaceLabel.UNKNOWN)
        )
        dedup.insert(clean + noise, 200L)

        val res = MultiFrameOutlierFilter.filter(dedup.snapshotCells(), emptyList(), MultiFrameConfig())
        assertEquals(2, res.report.removedSorCount)
        assertTrue(res.keptPoints.none { it.x > 1.0f || it.x < -1.0f })
    }

    // 12. Plane Fusion (동일 평면 병합 + TOP/FRONT/SIDE 분류)
    @Test
    fun t12_planeFusion_mergesMatchingPlanesAndClassifiesTopFrontSide() {
        val fusion = MultiViewPlaneFusion()
        fusion.fuseFramePlanes(faceWorldPoints("FRONT"))
        val afterFirst = fusion.currentPlanes().size
        // Same front plane observed again from second viewpoint -> should merge, not duplicate
        fusion.fuseFramePlanes(faceWorldPoints("FRONT"))
        assertEquals(afterFirst, fusion.currentPlanes().size)
        assertEquals(2, fusion.currentPlanes().first().sourceFrameCount)

        // Add TOP and SIDE planes
        fusion.fuseFramePlanes(faceWorldPoints("TOP"))
        fusion.fuseFramePlanes(faceWorldPoints("SIDE"))
        val labels = fusion.observedSurfaceLabels()
        assertTrue(SurfaceLabel.TOP in labels)
        assertTrue(SurfaceLabel.FRONT in labels)
        assertTrue(SurfaceLabel.SIDE in labels)
    }

    // 13. 불완전한 3축 경계 (단일 평면 / 얇은 축은 GEOMETRY_INCOMPLETE 반환)
    @Test
    fun t13_geometry_rejectsIncompleteThreeAxisBoundary() {
        val engine = MultiFrameRgbdFusionEngine()
        engine.startNewSession(1L)
        val poseFront = CameraPose4x4.lookAt(floatArrayOf(0.15f, 0.15f, 1.35f), boxCenter)

        var last: MultiFrameMeasurementCandidate? = null
        for (i in 1..4) {
            last = engine.processFrame(makePacketFromWorld(faceWorldPoints("FRONT"), poseFront, seq = i.toLong()))
        }
        assertEquals(CandidateStatus.GEOMETRY_INCOMPLETE, last!!.status)
        assertNull(last.estimatedDimensions)
    }

    // 14. Dimension Stability (불안정한 치수 변화 거부 vs 안정화 시 승인)
    @Test
    fun t14_dimensionStability_tracksCvDeltaAndRejectsUnstable() {
        val est = MultiFrameBoxGeometryEstimator(MultiFrameConfig(minStableFrames = 3, maxDimensionCv = 0.05f))
        val box1 = faceWorldPoints("FRONT", w = 0.30f, h = 0.25f, l = 0.40f) +
            faceWorldPoints("SIDE", w = 0.30f, h = 0.25f, l = 0.40f) +
            faceWorldPoints("TOP", w = 0.30f, h = 0.25f, l = 0.40f)
        val boxWild = faceWorldPoints("FRONT", w = 0.55f, h = 0.45f, l = 0.70f) +
            faceWorldPoints("SIDE", w = 0.55f, h = 0.45f, l = 0.70f) +
            faceWorldPoints("TOP", w = 0.55f, h = 0.45f, l = 0.70f)

        val pf = MultiViewPlaneFusion()
        val planes = pf.refineFromAccumulatedCloud(box1)
        est.estimate(box1, planes, 1, 1, 0, box1.size, box1.size)
        est.estimate(box1, planes, 2, 2, 0, box1.size, box1.size)
        val unstable = est.estimate(boxWild, planes, 3, 3, 0, boxWild.size, boxWild.size)

        assertFalse("large dimension jump must fail stability", unstable.stabilityReport.stable)
        assertTrue(unstable.stabilityReport.dimensionDeltaPerFrameMm > 100f)
        assertEquals(CandidateStatus.GEOMETRY_INCOMPLETE, unstable.status)
    }

    // 15. Tracking LOST -> 누적 즉시 폐기 및 중단
    @Test
    fun t15_trackingLost_invalidatesAccumulatedCloud() {
        val engine = MultiFrameRgbdFusionEngine()
        engine.startNewSession(1L)
        val pose = CameraPose4x4.lookAt(floatArrayOf(0.55f, 0.45f, 1.25f), boxCenter)
        val pts = faceWorldPoints("FRONT") + faceWorldPoints("TOP")

        engine.processFrame(makePacketFromWorld(pts, pose, seq = 1L))
        assertTrue(engine.currentVoxelCount() > 50)

        val lost = engine.processFrame(makePacketFromWorld(pts, pose, seq = 2L, trackingState = "PAUSED"))
        assertEquals(CandidateStatus.TRACKING_LOST, lost.status)
        assertEquals(0, engine.currentVoxelCount())
        assertNull(lost.estimatedDimensions)

        // Subsequent frame without explicit new session/reset remains rejected
        val after = engine.processFrame(makePacketFromWorld(pts, pose, seq = 3L, trackingState = "TRACKING"))
        assertEquals(CandidateStatus.TRACKING_LOST, after.status)
        assertEquals(0, engine.currentVoxelCount())
    }

    // 16. Reset -> 모든 내부 컴포넌트 초기화 & 이전 세션 패킷 거부
    @Test
    fun t16_reset_clearsAllComponentsAndRejectsOldSession() {
        val engine = MultiFrameRgbdFusionEngine()
        engine.startNewSession(1L)
        val pose = CameraPose4x4.lookAt(floatArrayOf(0.55f, 0.45f, 1.25f), boxCenter)
        val pts = faceWorldPoints("FRONT") + faceWorldPoints("TOP")

        engine.processFrame(makePacketFromWorld(pts, pose, sessionId = 1L, seq = 1L))
        assertTrue(engine.currentVoxelCount() > 50)

        engine.reset(newSessionId = 2L)
        assertEquals(0, engine.currentVoxelCount())
        assertEquals(2L, engine.currentSessionId())

        val oldSessionRes = engine.processFrame(makePacketFromWorld(pts, pose, sessionId = 1L, seq = 2L))
        assertEquals(CandidateStatus.SESSION_INVALID, oldSessionRes.status)
        assertEquals(MultiFrameValidationFailure.SESSION_MISMATCH, oldSessionRes.lastValidationFailure)
        assertEquals(0, engine.currentVoxelCount())
    }

    // 17. Session 변경 차단
    @Test
    fun t17_sessionChange_blocksOldSessionPackets() {
        val engine = MultiFrameRgbdFusionEngine()
        engine.startNewSession(10L)
        val pose = CameraPose4x4.lookAt(floatArrayOf(0.55f, 0.45f, 1.25f), boxCenter)
        val res = engine.processFrame(makePacketFromWorld(faceWorldPoints("FRONT"), pose, sessionId = 9L, seq = 1L))
        assertEquals(CandidateStatus.SESSION_INVALID, res.status)
        assertEquals(MultiFrameValidationFailure.SESSION_MISMATCH, res.lastValidationFailure)
    }

    // 18. Stale Worker 결과 폐기 (Reset 이전 제출된 작업이 늦게 완료되어도 콜백 차단)
    @Test
    fun t18_staleWorker_discardsPreResetInFlightResults() {
        val engine = MultiFrameRgbdFusionEngine()
        engine.startNewSession(1L)
        val blockStart = CountDownLatch(1)
        val releaseWorker = CountDownLatch(1)
        val delivered = AtomicInteger(0)

        val single = Executors.newSingleThreadExecutor()
        val worker = MultiFrameWorker(engine, single)
        try {
            // Block executor thread temporarily so queued packet becomes stale after reset
            single.execute {
                blockStart.countDown()
                releaseWorker.await(3, TimeUnit.SECONDS)
            }
            assertTrue(blockStart.await(2, TimeUnit.SECONDS))

            val pose = CameraPose4x4.lookAt(floatArrayOf(0.55f, 0.45f, 1.25f), boxCenter)
            val pktOld = makePacketFromWorld(faceWorldPoints("FRONT"), pose, sessionId = 1L, seq = 1L)
            assertTrue(worker.submit(pktOld) { delivered.incrementAndGet() })

            // Reset to session 2 before worker drains pktOld
            worker.reset(newSessionId = 2L)
            releaseWorker.countDown()

            // Submit valid session-2 packet and wait for its callback
            val doneNew = CountDownLatch(1)
            val pktNew = makePacketFromWorld(faceWorldPoints("FRONT"), pose, sessionId = 2L, seq = 1L)
            assertTrue(worker.submit(pktNew) { cand ->
                if (cand.sessionId == 2L) doneNew.countDown()
            })
            assertTrue(doneNew.await(3, TimeUnit.SECONDS))
            assertEquals("pre-reset callback must NEVER fire", 0, delivered.get())
        } finally {
            worker.shutdown()
        }
    }

    // 19. Memory 상한 (maxVoxels, maxFrames, maxPointsPerFrame)
    @Test
    fun t19_memoryCaps_enforcesMaxVoxelsMaxFramesMaxPointsPerFrame() {
        val cfg = MultiFrameConfig(
            voxelSizeM = 0.01f,
            maxVoxels = 120,
            maxPointsPerFrame = 80,
            maxFrames = 3
        )
        val acc = WorldPointCloudAccumulator(cfg)
        val dedup = VoxelDeduplicator(cfg)
        val pose = CameraPose4x4.lookAt(floatArrayOf(0.55f, 0.45f, 1.25f), boxCenter)

        // Input 225 points per frame -> capped to 80 per frame, max 3 frames kept
        val denseFace = faceWorldPoints("FRONT", gridN = 14) // 225 pts
        for (f in 1..5) {
            val pkt = makePacketFromWorld(denseFace, pose, seq = f.toLong(), tsNs = f * 100_000_000L)
            val wPts = acc.transformFrameToWorld(pkt)
            assertTrue("maxPointsPerFrame cap violated: ${wPts.size}", wPts.size <= 80)
            val committed = acc.appendFrame(pkt, wPts, SurfaceLabel.FRONT)
            dedup.insert(committed, pkt.frameTimestampNs)
        }
        assertTrue("maxFrames cap violated: ${acc.frameCount()}", acc.frameCount() <= 3)
        assertTrue("maxVoxels cap violated: ${dedup.size()}", dedup.size() <= 120)
    }

    // 20. Worker Queue 상한 (큐 초과 프레임 즉시 drop)
    @Test
    fun t20_workerQueueCap_dropsOverflowWithoutBlocking() {
        val engine = MultiFrameRgbdFusionEngine(MultiFrameConfig(maxWorkerQueueSize = 2))
        engine.startNewSession(1L)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val exec = Executors.newSingleThreadExecutor()
        val worker = MultiFrameWorker(engine, exec)
        try {
            exec.execute {
                started.countDown()
                release.await(3, TimeUnit.SECONDS)
            }
            assertTrue(started.await(2, TimeUnit.SECONDS))

            val pose = CameraPose4x4.lookAt(floatArrayOf(0.55f, 0.45f, 1.25f), boxCenter)
            val pts = faceWorldPoints("FRONT")
            val accepted1 = worker.submit(makePacketFromWorld(pts, pose, seq = 1L)) {}
            val accepted2 = worker.submit(makePacketFromWorld(pts, pose, seq = 2L)) {}
            val accepted3 = worker.submit(makePacketFromWorld(pts, pose, seq = 3L)) {}
            val accepted4 = worker.submit(makePacketFromWorld(pts, pose, seq = 4L)) {}

            assertTrue(accepted1)
            assertTrue(accepted2)
            assertFalse("queue size 2 must drop 3rd item", accepted3)
            assertFalse("queue size 2 must drop 4th item", accepted4)
            assertEquals(2L, worker.droppedQueueCount)
            release.countDown()
        } finally {
            worker.shutdown()
        }
    }

    // 21. DEVICE_UNVERIFIED 입력 엄격 거부
    @Test
    fun t21_deviceUnverifiedInput_strictlyRejected() {
        val engine = MultiFrameRgbdFusionEngine()
        engine.startNewSession(1L)
        val pose = CameraPose4x4.lookAt(floatArrayOf(0.55f, 0.45f, 1.25f), boxCenter)
        val pkt = makePacketFromWorld(
            faceWorldPoints("FRONT") + faceWorldPoints("SIDE") + faceWorldPoints("TOP"),
            pose,
            seq = 1L,
            verificationState = InputVerificationState.DEVICE_UNVERIFIED
        )
        val cand = engine.processFrame(pkt)
        assertEquals(MultiFrameValidationFailure.COORDINATE_UNVERIFIED, cand.lastValidationFailure)
        assertEquals(0, cand.acceptedFrameCount)
        assertEquals(1, cand.rejectedFrameCount)
        assertEquals(0, engine.currentVoxelCount())
        assertNull(cand.estimatedDimensions)
    }

    // 22. SYNTHETIC_VERIFIED 입력 정상 처리 + 실기기 READY 미승인 보장
    @Test
    fun t22_syntheticVerifiedInput_acceptedAndTaggedNotProductionReady() {
        val engine = MultiFrameRgbdFusionEngine()
        engine.startNewSession(1L)
        val pose = CameraPose4x4.lookAt(floatArrayOf(0.55f, 0.45f, 1.25f), boxCenter)
        val pkt = makePacketFromWorld(
            faceWorldPoints("FRONT") + faceWorldPoints("TOP"),
            pose,
            seq = 1L,
            verificationState = InputVerificationState.SYNTHETIC_VERIFIED
        )
        val cand = engine.processFrame(pkt)
        assertEquals(MultiFrameValidationFailure.NONE, cand.lastValidationFailure)
        assertEquals(1, cand.acceptedFrameCount)
        assertEquals(InputVerificationState.SYNTHETIC_VERIFIED, cand.verificationState)
        assertFalse("synthetic candidate must never claim production READY", cand.isProductionReady)
        assertNotNull(cand.performanceMetrics)
        assertTrue(cand.performanceMetrics!!.currentVoxelCount > 0)
    }
}
