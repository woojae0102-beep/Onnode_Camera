package com.onnode.depthpoc.corner

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.hypot

/**
 * PHASE 8-A.1 — Android Instrumentation Test verifying real OpenCV Native Runtime on device/emulator.
 *
 * Verifies:
 * 1. OpenCV Native Library loading
 * 2. OpenCV version
 * 3. Grayscale Mat creation
 * 4. GaussianBlur
 * 5. Canny edge detection
 * 6. Contour extraction
 * 7. Polygon approximation
 * 8. Mat release
 * 9. Repeated execution stability + 4-corner detection on OpenCV backend
 */
@RunWith(AndroidJUnit4::class)
class OpenCvNativeRuntimeTest {

    private fun makeBoxImage(w: Int, h: Int): ByteArray {
        val buf = ByteArray(w * h) { 35.toByte() }
        for (y in 50..190) {
            val row = y * w
            for (x in 80..240) {
                buf[row + x] = 210.toByte()
            }
        }
        return buf
    }

    @Test
    fun openCvNative_loadsAndReportsVersion() {
        val status = OpenCvRuntime.ensureInitialized()
        assertTrue("OpenCV init failed: ${status.initError}", status.initialized)
        assertTrue(status.nativeLibraryLoaded)
        assertEquals(CornerBackend.OPENCV, status.activeBackend)
        assertFalse(status.openCvVersion.isBlank())
        assertEquals(Core.VERSION, status.openCvVersion)
    }

    @Test
    fun openCvNative_pipelineStagesAndRelease() {
        val status = OpenCvRuntime.ensureInitialized()
        assertTrue("OpenCV must load", status.nativeLibraryLoaded)

        val w = 320
        val h = 240
        val luma = makeBoxImage(w, h)

        val gray = Mat(h, w, CvType.CV_8UC1)
        val blurred = Mat()
        val edges = Mat()
        val hierarchy = Mat()
        val contours = ArrayList<MatOfPoint>()
        try {
            gray.put(0, 0, luma)
            assertEquals(h, gray.rows())
            assertEquals(w, gray.cols())

            Imgproc.GaussianBlur(gray, blurred, Size(5.0, 5.0), 0.0)
            assertEquals(h, blurred.rows())

            Imgproc.Canny(blurred, edges, 40.0, 120.0)
            assertTrue("Canny should produce edge pixels", Core.countNonZero(edges) > 100)

            Imgproc.findContours(
                edges,
                contours,
                hierarchy,
                Imgproc.RETR_EXTERNAL,
                Imgproc.CHAIN_APPROX_SIMPLE
            )
            assertTrue("Expected contours", contours.isNotEmpty())

            var foundQuad = false
            for (c in contours) {
                if (Imgproc.contourArea(c) < 1000.0) continue
                val pts2f = MatOfPoint2f(*c.toArray())
                val approx = MatOfPoint2f()
                try {
                    val peri = Imgproc.arcLength(pts2f, true)
                    Imgproc.approxPolyDP(pts2f, approx, 0.02 * peri, true)
                    if (approx.toArray().size == 4) {
                        foundQuad = true
                        break
                    }
                } finally {
                    pts2f.release()
                    approx.release()
                }
            }
            assertTrue("Expected 4-vertex polygon approximation", foundQuad)
        } finally {
            contours.forEach { it.release() }
            hierarchy.release()
            edges.release()
            blurred.release()
            gray.release()
        }
    }

    @Test
    fun openCvBackend_detectsFourCorners_repeatedlyWithoutCrash() {
        val status = OpenCvRuntime.ensureInitialized()
        assertTrue("OpenCV must load", status.nativeLibraryLoaded)

        val w = 320
        val h = 240
        val luma = makeBoxImage(w, h)
        val expected = listOf(80f to 50f, 240f to 50f, 240f to 190f, 80f to 190f)

        repeat(20) { iter ->
            val snap = RgbFrameSnapshot(
                luma = luma,
                width = w,
                height = h,
                rotationDegrees = 0,
                frameTimestampNs = 1_000_000_000L + iter * 33_000_000L,
                imageTimestampNs = 1_000_000_000L + iter * 33_000_000L,
                sessionId = 1L
            )
            val res = BoxCornerDetector.detect(snap, forcePureKotlin = false)
            assertEquals("iter=$iter backend", CornerBackend.OPENCV.name, res.backendUsed)
            assertEquals("iter=$iter reason=${res.rejectionReason}", CornerDetectionStatus.DETECTED, res.detectionStatus)
            val rect = res.selectedRectangle
            assertNotNull(rect)
            assertEquals(4, rect!!.corners.size)
            for (i in 0 until 4) {
                val d = hypot(rect.corners[i].x - expected[i].first, rect.corners[i].y - expected[i].second)
                assertTrue("iter=$iter corner=$i dist=$d", d < 12f)
            }
        }
    }
}
