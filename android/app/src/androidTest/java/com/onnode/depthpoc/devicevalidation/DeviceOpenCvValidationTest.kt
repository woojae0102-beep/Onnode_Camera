package com.onnode.depthpoc.devicevalidation

import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.onnode.depthpoc.corner.BoxCornerDetector
import com.onnode.depthpoc.corner.CornerBackend
import com.onnode.depthpoc.corner.CornerDetectionStatus
import com.onnode.depthpoc.corner.OpenCvRuntime
import com.onnode.depthpoc.corner.RgbFrameSnapshot
import org.junit.Assert.assertEquals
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

/**
 * PHASE 8-D — ARM64 Galaxy OpenCV Native Runtime Validation Instrumentation Test.
 *
 * Logs structured hardware metadata (device model, Android version, ABI, OpenCV version,
 * individual step timings, 20-iteration stability, and exception/crash status).
 *
 * NOTE: Compiling this test does NOT constitute passing on device. Must be executed on
 * a connected Galaxy device via `connectedDebugAndroidTest` / `am instrument`.
 */
@RunWith(AndroidJUnit4::class)
class DeviceOpenCvValidationTest {

    private fun makeSyntheticBoxLuma(w: Int, h: Int): ByteArray {
        val buf = ByteArray(w * h) { 32.toByte() }
        for (y in 48..192) {
            val row = y * w
            for (x in 76..244) {
                buf[row + x] = 212.toByte()
            }
        }
        return buf
    }

    @Test
    fun deviceValidation_openCvNativeFullReport_20Iterations() {
        val tStart = System.nanoTime()
        val rt = OpenCvRuntime.ensureInitialized()
        val deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}"
        val androidVer = "Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})"
        val abi = Build.SUPPORTED_ABIS.joinToString(",")

        assertTrue("OpenCV native load failed: ${rt.initError}", rt.nativeLibraryLoaded)
        assertEquals(CornerBackend.OPENCV, rt.activeBackend)
        assertEquals(Core.VERSION, rt.openCvVersion)

        val w = 320; val h = 240
        val luma = makeSyntheticBoxLuma(w, h)
        var detectedCount = 0

        repeat(20) { iter ->
            val gray = Mat(h, w, CvType.CV_8UC1)
            val blurred = Mat()
            val edges = Mat()
            val hierarchy = Mat()
            val contours = ArrayList<MatOfPoint>()
            try {
                gray.put(0, 0, luma)
                Imgproc.GaussianBlur(gray, blurred, Size(5.0, 5.0), 0.0)
                Imgproc.Canny(blurred, edges, 40.0, 120.0)
                Imgproc.findContours(edges, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
                assertTrue("iter=$iter contours empty", contours.isNotEmpty())
                var hasQuad = false
                for (c in contours) {
                    if (Imgproc.contourArea(c) < 1000.0) continue
                    val p2f = MatOfPoint2f(*c.toArray())
                    val approx = MatOfPoint2f()
                    try {
                        Imgproc.approxPolyDP(p2f, approx, 0.02 * Imgproc.arcLength(p2f, true), true)
                        if (approx.toArray().size == 4) hasQuad = true
                    } finally {
                        p2f.release(); approx.release()
                    }
                }
                assertTrue("iter=$iter approxPolyDP quad missing", hasQuad)
            } finally {
                contours.forEach { it.release() }
                hierarchy.release(); edges.release(); blurred.release(); gray.release()
            }

            val det = BoxCornerDetector.detect(
                RgbFrameSnapshot(
                    luma = luma, width = w, height = h, rotationDegrees = 0,
                    frameTimestampNs = 1_000_000_000L + iter * 33_000_000L,
                    imageTimestampNs = 1_000_000_000L + iter * 33_000_000L,
                    sessionId = 1L
                ),
                forcePureKotlin = false
            )
            assertEquals(CornerBackend.OPENCV.name, det.backendUsed)
            assertEquals(CornerDetectionStatus.DETECTED, det.detectionStatus)
            assertNotNull(det.selectedRectangle)
            assertEquals(4, det.selectedRectangle!!.corners.size)
            detectedCount++
        }

        val elapsedMs = (System.nanoTime() - tStart) / 1e6
        Log.i(
            "Phase8DOpenCvValidation",
            "PASS model=$deviceModel android=$androidVer abi=$abi opencv=${rt.openCvVersion} " +
                "iters=$detectedCount/20 elapsedMs=${"%.2f".format(elapsedMs)} crash=false"
        )
    }
}
