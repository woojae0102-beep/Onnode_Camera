package com.onnode.depthpoc.corner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * PHASE 8-A — Unit tests for independent RGB 2D box-face corner detection.
 *
 * Note: On Windows JVM unit tests, Android OpenCV native .so libraries are not loaded,
 * so [BoxCornerDetector] executes its pure-Kotlin Canny + Contour + Hull + RDP backend
 * sharing the exact same [QuadCandidateEvaluator], [CornerOrderNormalizer], and
 * [RgbCoordinateMapper] as the Android OpenCV backend.
 */
class RgbBoxCornerDetectionTest {

    private fun makeBlank(w: Int, h: Int, bg: Int = 40): ByteArray =
        ByteArray(w * h) { bg.toByte() }

    private fun drawFilledRect(
        buf: ByteArray,
        w: Int,
        h: Int,
        x0: Int,
        y0: Int,
        x1: Int,
        y1: Int,
        value: Int
    ) {
        val b = value.toByte()
        for (y in y0.coerceAtLeast(0)..y1.coerceAtMost(h - 1)) {
            val row = y * w
            for (x in x0.coerceAtLeast(0)..x1.coerceAtMost(w - 1)) {
                buf[row + x] = b
            }
        }
    }

    private fun drawFilledRotatedRect(
        buf: ByteArray,
        w: Int,
        h: Int,
        cx: Float,
        cy: Float,
        halfW: Float,
        halfH: Float,
        angleDeg: Float,
        value: Int
    ): List<Pair<Float, Float>> {
        val rad = Math.toRadians(angleDeg.toDouble())
        val c = cos(rad).toFloat()
        val s = sin(rad).toFloat()
        val b = value.toByte()
        for (y in 0 until h) {
            val dy = y - cy
            val row = y * w
            for (x in 0 until w) {
                val dx = x - cx
                val lx = dx * c + dy * s
                val ly = -dx * s + dy * c
                if (abs(lx) <= halfW && abs(ly) <= halfH) {
                    buf[row + x] = b
                }
            }
        }
        val local = listOf(
            -halfW to -halfH,
            halfW to -halfH,
            halfW to halfH,
            -halfW to halfH
        )
        return local.map { (lx, ly) ->
            val rx = cx + lx * c - ly * s
            val ry = cy + lx * s + ly * c
            rx to ry
        }
    }

    private fun drawFilledCircle(
        buf: ByteArray,
        w: Int,
        h: Int,
        cx: Float,
        cy: Float,
        radius: Float,
        value: Int
    ) {
        val r2 = radius * radius
        val b = value.toByte()
        for (y in 0 until h) {
            val dy = y - cy
            val row = y * w
            for (x in 0 until w) {
                val dx = x - cx
                if (dx * dx + dy * dy <= r2) {
                    buf[row + x] = b
                }
            }
        }
    }

    private fun drawFilledTriangle(
        buf: ByteArray,
        w: Int,
        h: Int,
        ax: Float, ay: Float,
        bx: Float, by: Float,
        cx: Float, cy: Float,
        value: Int
    ) {
        fun sign(px: Float, py: Float, x1: Float, y1: Float, x2: Float, y2: Float): Float =
            (px - x2) * (y1 - y2) - (x1 - x2) * (py - y2)
        val b = value.toByte()
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val d1 = sign(x.toFloat(), y.toFloat(), ax, ay, bx, by)
                val d2 = sign(x.toFloat(), y.toFloat(), bx, by, cx, cy)
                val d3 = sign(x.toFloat(), y.toFloat(), cx, cy, ax, ay)
                val hasNeg = (d1 < 0) || (d2 < 0) || (d3 < 0)
                val hasPos = (d1 > 0) || (d2 > 0) || (d3 > 0)
                if (!(hasNeg && hasPos)) {
                    buf[row + x] = b
                }
            }
        }
    }

    private fun snap(
        luma: ByteArray,
        w: Int,
        h: Int,
        rot: Int = 0,
        frameTs: Long = 1_000_000_000L,
        sessionId: Long = 1L
    ) = RgbFrameSnapshot(
        luma = luma,
        width = w,
        height = h,
        rotationDegrees = rot,
        frameTimestampNs = frameTs,
        imageTimestampNs = frameTs,
        sessionId = sessionId
    )

    @Test
    fun clearRectangle_detectsFourCornersAccurately() {
        val w = 320
        val h = 240
        val img = makeBlank(w, h, bg = 35)
        drawFilledRect(img, w, h, 80, 50, 240, 190, value = 210)

        val res = BoxCornerDetector.detect(snap(img, w, h), forcePureKotlin = true)
        assertEquals("reason=${res.rejectionReason}", CornerDetectionStatus.DETECTED, res.detectionStatus)
        val rect = res.selectedRectangle
        assertNotNull(rect)
        assertEquals(4, rect!!.corners.size)
        assertTrue("conf=${rect.confidence}", rect.confidence >= 0.6f)

        val expected = listOf(80f to 50f, 240f to 50f, 240f to 190f, 80f to 190f)
        for (i in 0 until 4) {
            val d = hypot(rect.corners[i].x - expected[i].first, rect.corners[i].y - expected[i].second)
            assertTrue("corner $i dist=$d", d < 12f)
        }
    }

    @Test
    fun tiltedRectangle_detectsFourCorners() {
        val w = 320
        val h = 240
        val img = makeBlank(w, h, bg = 30)
        val rawCorners = drawFilledRotatedRect(
            img, w, h, cx = 160f, cy = 120f, halfW = 70f, halfH = 50f, angleDeg = 22f, value = 215
        )
        val expected = CornerOrderNormalizer.normalize(rawCorners)

        val res = BoxCornerDetector.detect(snap(img, w, h), forcePureKotlin = true)
        assertEquals("reason=${res.rejectionReason}", CornerDetectionStatus.DETECTED, res.detectionStatus)
        val rect = res.selectedRectangle!!
        assertEquals(4, rect.corners.size)
        for (i in 0 until 4) {
            val d = hypot(rect.corners[i].x - expected[i].first, rect.corners[i].y - expected[i].second)
            assertTrue("tilted corner $i dist=$d", d < 15f)
        }
    }

    @Test
    fun differentSizeRectangles_bothSmallAndLargeDetected() {
        val w = 320
        val h = 240

        // Small box face (~8% of image area)
        val smallImg = makeBlank(w, h, bg = 35)
        drawFilledRect(smallImg, w, h, 120, 85, 205, 160, value = 220)
        val smallRes = BoxCornerDetector.detect(snap(smallImg, w, h), forcePureKotlin = true)
        assertEquals("small reason=${smallRes.rejectionReason}", CornerDetectionStatus.DETECTED, smallRes.detectionStatus)

        // Large box face (~55% of image area)
        val largeImg = makeBlank(w, h, bg = 35)
        drawFilledRect(largeImg, w, h, 35, 25, 285, 215, value = 220)
        val largeRes = BoxCornerDetector.detect(snap(largeImg, w, h), forcePureKotlin = true)
        assertEquals("large reason=${largeRes.rejectionReason}", CornerDetectionStatus.DETECTED, largeRes.detectionStatus)

        assertTrue(largeRes.selectedRectangle!!.boundingArea > smallRes.selectedRectangle!!.boundingArea * 3.0)
    }

    @Test
    fun lowContrastImage_rejectedAsLowContrast() {
        val w = 320
        val h = 240
        val img = makeBlank(w, h, bg = 120)
        // Very faint rectangle (delta = 4 gray levels)
        drawFilledRect(img, w, h, 80, 50, 240, 190, value = 124)

        val res = BoxCornerDetector.detect(snap(img, w, h), forcePureKotlin = true)
        assertEquals(CornerDetectionStatus.LOW_CONTRAST, res.detectionStatus)
        assertNull(res.selectedRectangle)
        assertNotNull(res.rejectionReason)
    }

    @Test
    fun nonRectangleShapes_circleAndTriangleRejected() {
        val w = 320
        val h = 240

        val circleImg = makeBlank(w, h, bg = 30)
        drawFilledCircle(circleImg, w, h, 160f, 120f, 70f, value = 220)
        val circleRes = BoxCornerDetector.detect(snap(circleImg, w, h), forcePureKotlin = true)
        assertFalse("circle must not be detected as box face", circleRes.detectionStatus == CornerDetectionStatus.DETECTED)
        assertNull(circleRes.selectedRectangle)

        val triImg = makeBlank(w, h, bg = 30)
        drawFilledTriangle(triImg, w, h, 160f, 35f, 255f, 200f, 65f, 200f, value = 220)
        val triRes = BoxCornerDetector.detect(snap(triImg, w, h), forcePureKotlin = true)
        assertFalse("triangle must not be detected as box face", triRes.detectionStatus == CornerDetectionStatus.DETECTED)
        assertNull(triRes.selectedRectangle)
    }

    @Test
    fun boxWithTapeAndPrintedLines_selectsOuterBoxFace() {
        val w = 320
        val h = 240
        val img = makeBlank(w, h, bg = 30)
        // Outer cardboard box face
        drawFilledRect(img, w, h, 60, 40, 260, 200, value = 195)
        // Horizontal packing tape across middle
        drawFilledRect(img, w, h, 60, 114, 260, 126, value = 120)
        // Small printed barcode / label block inside
        drawFilledRect(img, w, h, 180, 60, 235, 92, value = 65)

        val res = BoxCornerDetector.detect(snap(img, w, h), forcePureKotlin = true)
        assertEquals("reason=${res.rejectionReason}", CornerDetectionStatus.DETECTED, res.detectionStatus)
        val rect = res.selectedRectangle!!
        val expected = listOf(60f to 40f, 260f to 40f, 260f to 200f, 60f to 200f)
        for (i in 0 until 4) {
            val d = hypot(rect.corners[i].x - expected[i].first, rect.corners[i].y - expected[i].second)
            assertTrue("outer corner $i dist=$d (must not snap to tape/label)", d < 16f)
        }
    }

    @Test
    fun cornerOrderNormalizer_consistentClockwiseFromTopLeft() {
        val tl = 50f to 40f
        val tr = 200f to 45f
        val br = 195f to 180f
        val bl = 45f to 175f

        val permutations = listOf(
            listOf(tl, tr, br, bl),
            listOf(br, tl, bl, tr),
            listOf(bl, br, tr, tl),
            listOf(tr, bl, tl, br)
        )
        for (perm in permutations) {
            val norm = CornerOrderNormalizer.normalize(perm)
            assertEquals(tl, norm[0])
            assertEquals(tr, norm[1])
            assertEquals(br, norm[2])
            assertEquals(bl, norm[3])
        }
    }

    @Test
    fun imageRotationMapping_handles0_90_180_270() {
        // 100x200 image → 100x200 view (0/180) and 200x100 view (90/270)
        val (x0, y0) = RgbCoordinateMapper.imageToView(10f, 20f, 100, 200, 0, 100, 200)
        assertEquals(10f, x0, 1e-3f)
        assertEquals(20f, y0, 1e-3f)

        // 90° clockwise: (x, y) in WxH -> (H-1-y, x) in HxW
        val (x90, y90) = RgbCoordinateMapper.imageToView(10f, 20f, 100, 200, 90, 200, 100)
        assertEquals(179f, x90, 1e-3f)
        assertEquals(10f, y90, 1e-3f)

        // 180°: (W-1-x, H-1-y)
        val (x180, y180) = RgbCoordinateMapper.imageToView(10f, 20f, 100, 200, 180, 100, 200)
        assertEquals(89f, x180, 1e-3f)
        assertEquals(179f, y180, 1e-3f)

        // 270°: (y, W-1-x)
        val (x270, y270) = RgbCoordinateMapper.imageToView(10f, 20f, 100, 200, 270, 200, 100)
        assertEquals(20f, x270, 1e-3f)
        assertEquals(89f, y270, 1e-3f)
    }

    @Test
    fun worker_blocksStaleResultAfterSessionReset() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val delivered = AtomicInteger(0)

        val worker = CornerDetectionWorker(
            detector = { s ->
                entered.countDown()
                release.await(3, TimeUnit.SECONDS)
                CornerDetectionResult(
                    detectionStatus = CornerDetectionStatus.DETECTED,
                    detectedRectangles = emptyList(),
                    selectedRectangle = null,
                    rejectionReason = null,
                    processingTimeMs = 1.0,
                    backendUsed = "TEST",
                    sessionId = s.sessionId,
                    sourceFrameTimestamp = s.frameTimestampNs
                )
            }
        )
        try {
            worker.setActiveSession(1L)
            val s = snap(makeBlank(64, 64), 64, 64, sessionId = 1L)
            assertTrue(worker.submitIfIdle(s) { delivered.incrementAndGet() })
            assertTrue(entered.await(2, TimeUnit.SECONDS))

            // Session resets while worker is still running
            worker.invalidate(newSessionId = 2L)
            release.countDown()
            Thread.sleep(150)

            assertEquals("stale result must not be delivered", 0, delivered.get())
            assertNull("latestResult must remain null after reset", worker.latestResult)
            assertTrue("discardedStaleCount should increment", worker.discardedStaleCount >= 1)
        } finally {
            worker.shutdown()
        }
    }

    @Test
    fun worker_preventsDuplicateExecutionAndQueueBacklog() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executions = AtomicInteger(0)

        val worker = CornerDetectionWorker(
            detector = { s ->
                executions.incrementAndGet()
                entered.countDown()
                release.await(3, TimeUnit.SECONDS)
                CornerDetectionResult(
                    detectionStatus = CornerDetectionStatus.NO_CANDIDATE,
                    detectedRectangles = emptyList(),
                    selectedRectangle = null,
                    rejectionReason = "test",
                    processingTimeMs = 1.0,
                    backendUsed = "TEST",
                    sessionId = s.sessionId,
                    sourceFrameTimestamp = s.frameTimestampNs
                )
            }
        )
        try {
            worker.setActiveSession(10L)
            val s = snap(makeBlank(64, 64), 64, 64, sessionId = 10L)
            assertTrue(worker.submitIfIdle(s) {})
            assertTrue(entered.await(2, TimeUnit.SECONDS))

            // Rapid duplicate submissions while busy must all be dropped
            repeat(5) {
                assertFalse(worker.submitIfIdle(s) {})
            }
            assertEquals(5L, worker.droppedBusyCount)
            release.countDown()
            Thread.sleep(150)
            assertEquals(1, executions.get())
        } finally {
            worker.shutdown()
        }
    }

    @Test
    fun imageAcquisition_alwaysClosesOnSuccessAndException() {
        // 1. Success path with rowStride padding
        val closedOk = AtomicBoolean(false)
        val width = 4
        val height = 3
        val rowStride = 6 // 2 bytes padding per row
        val buf = ByteBuffer.allocate(rowStride * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                buf.put(y * rowStride + x, (y * 10 + x).toByte())
            }
        }
        val okRes = RgbImageAcquisition.acquireFromCloseable(
            frameTimestampNs = 999L,
            rotationDegrees = 90,
            sessionId = 5L
        ) {
            object : RgbImageAcquisition.CloseableLumaImage {
                override val width = width
                override val height = height
                override val timestampNs = 998L
                override val rowStride = rowStride
                override val pixelStride = 1
                override val buffer = buf
                override fun close() { closedOk.set(true) }
            }
        }
        assertTrue("image must be closed on success", closedOk.get())
        assertEquals("NONE", okRes.errorCode)
        assertNotNull(okRes.snapshot)
        assertEquals(90, okRes.snapshot!!.rotationDegrees)
        assertEquals(23, okRes.snapshot!!.luma[2 * width + 3].toInt() and 0xFF)

        // 2. Exception path (buffer too small throws IndexOutOfBounds)
        val closedErr = AtomicBoolean(false)
        val errRes = RgbImageAcquisition.acquireFromCloseable(
            frameTimestampNs = 999L,
            rotationDegrees = 0,
            sessionId = 5L
        ) {
            object : RgbImageAcquisition.CloseableLumaImage {
                override val width = 100
                override val height = 100
                override val timestampNs = 998L
                override val rowStride = 100
                override val pixelStride = 1
                override val buffer = ByteBuffer.allocate(4) // triggers failure
                override fun close() { closedErr.set(true) }
            }
        }
        assertTrue("image must be closed even on exception", closedErr.get())
        assertNull(errRes.snapshot)
        assertEquals("ACQUIRE_ERROR", errRes.errorCode)
    }

    @Test
    fun runtimeDiagnostics_neverReportsOpenCvWhenNotLoaded_andRecordsTimestampDiff() {
        val rt = OpenCvRuntime.ensureInitialized()
        if (!rt.nativeLibraryLoaded) {
            assertFalse(rt.initialized)
            assertEquals(CornerBackend.PURE_KOTLIN, rt.activeBackend)
            assertNotNull(rt.initError)
        }
        val w = 320
        val h = 240
        val img = makeBlank(w, h, bg = 35)
        drawFilledRect(img, w, h, 80, 50, 240, 190, value = 210)
        val s = RgbFrameSnapshot(
            luma = img,
            width = w,
            height = h,
            rotationDegrees = 90,
            frameTimestampNs = 2_000_000_000L,
            imageTimestampNs = 1_995_000_000L,
            sessionId = 3L
        )
        val res = BoxCornerDetector.detect(s, forcePureKotlin = true)
        assertEquals(CornerBackend.PURE_KOTLIN.name, res.backendUsed)
        assertEquals(5_000_000L, res.timestampDiffNs)
        assertTrue(res.timings.totalMs >= 0.0)
        assertTrue(res.timings.preprocessMs >= 0.0)
        assertTrue(res.timings.cannyMs >= 0.0)
        assertTrue(res.timings.contourMs >= 0.0)
    }
}
