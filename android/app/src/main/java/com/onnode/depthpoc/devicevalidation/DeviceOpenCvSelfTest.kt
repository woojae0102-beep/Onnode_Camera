package com.onnode.depthpoc.devicevalidation

import android.os.Build
import com.onnode.depthpoc.corner.BoxCornerDetector
import com.onnode.depthpoc.corner.CornerBackend
import com.onnode.depthpoc.corner.CornerDetectionStatus
import com.onnode.depthpoc.corner.OpenCvRuntime
import com.onnode.depthpoc.corner.RgbFrameSnapshot
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

/**
 * PHASE 8-D.1 — On-device OpenCV Native Self-Test for standalone Debug diagnostics (no ADB required).
 *
 * Honesty notice:
 * - This is an in-app native runtime self-test.
 * - It does NOT replace Android Instrumentation Tests (`OpenCvNativeRuntimeTest`, `DeviceOpenCvValidationTest`).
 * - Untested / unexecuted states remain strictly [SelfTestStatus.NOT_RUN].
 */
enum class SelfTestStatus {
    NOT_RUN,
    RUNNING,
    PASS,
    FAIL,
    UNSUPPORTED
}

data class SelfTestStepResult(
    val stepIndex: Int,
    val name: String,
    val status: SelfTestStatus,
    val elapsedMs: Double,
    val detail: String
)

data class OpenCvSelfTestReport(
    val overallStatus: SelfTestStatus,
    val deviceModel: String,
    val androidVersion: String,
    val supportedAbis: String,
    val openCvVersion: String?,
    val nativeLoadSuccess: Boolean,
    val steps: List<SelfTestStepResult>,
    val totalElapsedMs: Double,
    val exceptionMessage: String?,
    val note: String = "In-app Native Self-Test (does NOT replace Android Instrumentation Tests)"
) {
    companion object {
        fun notRun(
            deviceModel: String = safeDeviceModel(),
            androidVersion: String = safeAndroidVersion(),
            supportedAbis: String = safeSupportedAbis()
        ): OpenCvSelfTestReport = OpenCvSelfTestReport(
            overallStatus = SelfTestStatus.NOT_RUN,
            deviceModel = deviceModel,
            androidVersion = androidVersion,
            supportedAbis = supportedAbis,
            openCvVersion = null,
            nativeLoadSuccess = false,
            steps = emptyList(),
            totalElapsedMs = 0.0,
            exceptionMessage = null
        )

        fun safeDeviceModel(): String = try {
            "${Build.MANUFACTURER ?: "UNKNOWN"} ${Build.MODEL ?: "UNKNOWN"}".trim()
        } catch (_: Throwable) {
            "JVM_TEST_HOST"
        }

        fun safeAndroidVersion(): String = try {
            val rel = Build.VERSION.RELEASE ?: "UNKNOWN"
            "Android $rel (SDK ${Build.VERSION.SDK_INT})"
        } catch (_: Throwable) {
            "JVM_HOST"
        }

        fun safeSupportedAbis(): String = try {
            Build.SUPPORTED_ABIS?.joinToString(",")?.ifBlank { "UNKNOWN" } ?: "UNKNOWN"
        } catch (_: Throwable) {
            "JVM_HOST"
        }
    }
}

/** Injectable OpenCV native operations interface so self-test PASS/FAIL/UNSUPPORTED flows are unit-testable. */
interface OpenCvSelfTestOperations {
    fun initLocal(): Pair<Boolean, String?> // (loaded, error)
    fun coreVersion(): String
    fun runMatCreateAndRelease(): Boolean
    fun runGaussianBlur(): Boolean
    fun runCanny(): Boolean
    fun runFindContours(): Int // contours found
    fun runApproxPolyDp(): Boolean // quad found
    fun runRepeatedIterations(count: Int): Int // completed iterations
    fun runFourCornerDetection(): Pair<Boolean, String> // (4 corners detected via OPENCV, detail)
}

object DeviceOpenCvSelfTest {

    fun run(
        ops: OpenCvSelfTestOperations = AndroidOpenCvSelfTestOperations(),
        deviceModel: String = OpenCvSelfTestReport.safeDeviceModel(),
        androidVersion: String = OpenCvSelfTestReport.safeAndroidVersion(),
        supportedAbis: String = OpenCvSelfTestReport.safeSupportedAbis(),
        onProgress: (SelfTestStatus, String) -> Unit = { _, _ -> }
    ): OpenCvSelfTestReport {
        onProgress(SelfTestStatus.RUNNING, "Running OpenCV Native Self-Test...")
        val totalStart = System.nanoTime()
        val steps = ArrayList<SelfTestStepResult>()
        var openCvVersion: String? = null
        var nativeLoaded = false
        var exceptionMessage: String? = null

        fun recordStep(index: Int, name: String, block: () -> Pair<SelfTestStatus, String>): SelfTestStatus {
            val t0 = System.nanoTime()
            return try {
                val (st, detail) = block()
                val ms = (System.nanoTime() - t0) / 1e6
                steps.add(SelfTestStepResult(index, name, st, ms, detail))
                st
            } catch (t: Throwable) {
                val ms = (System.nanoTime() - t0) / 1e6
                val msg = "${t.javaClass.simpleName}: ${t.message}"
                if (exceptionMessage == null) exceptionMessage = msg
                val st = if (t is UnsatisfiedLinkError) SelfTestStatus.UNSUPPORTED else SelfTestStatus.FAIL
                steps.add(SelfTestStepResult(index, name, st, ms, msg))
                st
            }
        }

        // 1. OpenCVLoader.initLocal()
        val s1 = recordStep(1, "OpenCVLoader.initLocal()") {
            val (ok, err) = ops.initLocal()
            nativeLoaded = ok
            if (ok) {
                SelfTestStatus.PASS to "initLocal succeeded"
            } else {
                if (exceptionMessage == null && err != null) exceptionMessage = err
                val status = if (err?.contains("UnsatisfiedLinkError", ignoreCase = true) == true) {
                    SelfTestStatus.UNSUPPORTED
                } else {
                    SelfTestStatus.FAIL
                }
                status to (err ?: "initLocal returned false")
            }
        }

        // 2. OpenCV Core Version
        recordStep(2, "OpenCV Core Version") {
            if (!nativeLoaded) {
                SelfTestStatus.FAIL to "skipped: native library not loaded"
            } else {
                val v = ops.coreVersion()
                openCvVersion = v
                if (v.isNotBlank()) SelfTestStatus.PASS to "Core.VERSION=$v" else SelfTestStatus.FAIL to "empty version"
            }
        }

        // 3. Native Library Load Check
        recordStep(3, "Native Library Load") {
            if (nativeLoaded) SelfTestStatus.PASS to "loaded=true" else s1 to "loaded=false"
        }

        if (nativeLoaded) {
            // 4. Mat create & release
            recordStep(4, "Mat Create & Release") {
                if (ops.runMatCreateAndRelease()) SelfTestStatus.PASS to "Mat alloc/put/release OK"
                else SelfTestStatus.FAIL to "Mat alloc/release returned false"
            }
            // 5. GaussianBlur
            recordStep(5, "GaussianBlur") {
                if (ops.runGaussianBlur()) SelfTestStatus.PASS to "GaussianBlur 5x5 OK"
                else SelfTestStatus.FAIL to "GaussianBlur failed"
            }
            // 6. Canny
            recordStep(6, "Canny") {
                if (ops.runCanny()) SelfTestStatus.PASS to "Canny(40,120) OK"
                else SelfTestStatus.FAIL to "Canny failed"
            }
            // 7. findContours
            recordStep(7, "findContours") {
                val c = ops.runFindContours()
                if (c > 0) SelfTestStatus.PASS to "contours=$c" else SelfTestStatus.FAIL to "contours=0"
            }
            // 8. approxPolyDP
            recordStep(8, "approxPolyDP") {
                if (ops.runApproxPolyDp()) SelfTestStatus.PASS to "4-vertex quad approximated"
                else SelfTestStatus.FAIL to "quad approximation not found"
            }
            // 9. 20 iterations
            recordStep(9, "20-Iteration Stability") {
                val completed = ops.runRepeatedIterations(20)
                if (completed == 20) SelfTestStatus.PASS to "20/20 iterations passed"
                else SelfTestStatus.FAIL to "$completed/20 iterations passed"
            }
            // 10. 4-Corner Detection
            recordStep(10, "4-Corner Detection") {
                val (ok, detail) = ops.runFourCornerDetection()
                if (ok) SelfTestStatus.PASS to detail else SelfTestStatus.FAIL to detail
            }
        } else {
            val skipStatus = if (s1 == SelfTestStatus.UNSUPPORTED) SelfTestStatus.UNSUPPORTED else SelfTestStatus.FAIL
            for ((idx, name) in listOf(
                4 to "Mat Create & Release",
                5 to "GaussianBlur",
                6 to "Canny",
                7 to "findContours",
                8 to "approxPolyDP",
                9 to "20-Iteration Stability",
                10 to "4-Corner Detection"
            )) {
                steps.add(SelfTestStepResult(idx, name, skipStatus, 0.0, "skipped: native OpenCV unavailable"))
            }
        }

        val totalMs = (System.nanoTime() - totalStart) / 1e6

        // 11. Timing Summary
        steps.add(
            SelfTestStepResult(
                11,
                "Step Timings",
                if (nativeLoaded) SelfTestStatus.PASS else s1,
                totalMs,
                "totalElapsedMs=${"%.2f".format(totalMs)}"
            )
        )

        // 12. In-Process Runtime Exception Check (explicitly distinguished from OS-level process crash proof)
        val noCaughtException = exceptionMessage == null
        steps.add(
            SelfTestStepResult(
                12,
                "In-Process Runtime Exception Check",
                if (noCaughtException && nativeLoaded) SelfTestStatus.PASS else if (s1 == SelfTestStatus.UNSUPPORTED) SelfTestStatus.UNSUPPORTED else SelfTestStatus.FAIL,
                0.0,
                if (noCaughtException) {
                    "caughtException=NONE (in-process Java/JNI check only; does NOT prove native SIGSEGV immunity or box accuracy)"
                } else {
                    "caughtException=$exceptionMessage"
                }
            )
        )

        val overall = when {
            steps.all { it.status == SelfTestStatus.PASS } -> SelfTestStatus.PASS
            steps.any { it.status == SelfTestStatus.UNSUPPORTED } -> SelfTestStatus.UNSUPPORTED
            else -> SelfTestStatus.FAIL
        }

        onProgress(overall, "OpenCV Self-Test finished: ${overall.name}")
        return OpenCvSelfTestReport(
            overallStatus = overall,
            deviceModel = deviceModel,
            androidVersion = androidVersion,
            supportedAbis = supportedAbis,
            openCvVersion = openCvVersion,
            nativeLoadSuccess = nativeLoaded,
            steps = steps,
            totalElapsedMs = totalMs,
            exceptionMessage = exceptionMessage
        )
    }
}

/** Real Android device implementation invoking org.opencv native JNI + BoxCornerDetector. */
class AndroidOpenCvSelfTestOperations : OpenCvSelfTestOperations {

    private val width = 320
    private val height = 240
    private val syntheticLuma: ByteArray by lazy {
        ByteArray(width * height) { 32.toByte() }.also { buf ->
            for (y in 48..192) {
                val row = y * width
                for (x in 76..244) {
                    buf[row + x] = 212.toByte()
                }
            }
        }
    }

    override fun initLocal(): Pair<Boolean, String?> {
        val status = OpenCvRuntime.ensureInitialized()
        return status.nativeLibraryLoaded to status.initError
    }

    override fun coreVersion(): String = Core.VERSION

    override fun runMatCreateAndRelease(): Boolean {
        var m: Mat? = null
        return try {
            m = Mat(height, width, CvType.CV_8UC1)
            m.put(0, 0, syntheticLuma)
            m.rows() == height && m.cols() == width
        } finally {
            m?.release()
        }
    }

    override fun runGaussianBlur(): Boolean {
        var src: Mat? = null
        var dst: Mat? = null
        return try {
            src = Mat(height, width, CvType.CV_8UC1)
            dst = Mat()
            src.put(0, 0, syntheticLuma)
            Imgproc.GaussianBlur(src, dst, Size(5.0, 5.0), 0.0)
            !dst.empty()
        } finally {
            dst?.release(); src?.release()
        }
    }

    override fun runCanny(): Boolean {
        var src: Mat? = null
        var blur: Mat? = null
        var edges: Mat? = null
        return try {
            src = Mat(height, width, CvType.CV_8UC1)
            blur = Mat()
            edges = Mat()
            src.put(0, 0, syntheticLuma)
            Imgproc.GaussianBlur(src, blur, Size(5.0, 5.0), 0.0)
            Imgproc.Canny(blur, edges, 40.0, 120.0)
            Core.countNonZero(edges) > 0
        } finally {
            edges?.release(); blur?.release(); src?.release()
        }
    }

    override fun runFindContours(): Int {
        var src: Mat? = null
        var blur: Mat? = null
        var edges: Mat? = null
        var hierarchy: Mat? = null
        val contours = ArrayList<MatOfPoint>()
        return try {
            src = Mat(height, width, CvType.CV_8UC1)
            blur = Mat()
            edges = Mat()
            hierarchy = Mat()
            src.put(0, 0, syntheticLuma)
            Imgproc.GaussianBlur(src, blur, Size(5.0, 5.0), 0.0)
            Imgproc.Canny(blur, edges, 40.0, 120.0)
            Imgproc.findContours(edges, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
            contours.size
        } finally {
            contours.forEach { it.release() }
            hierarchy?.release(); edges?.release(); blur?.release(); src?.release()
        }
    }

    override fun runApproxPolyDp(): Boolean {
        var src: Mat? = null
        var blur: Mat? = null
        var edges: Mat? = null
        var hierarchy: Mat? = null
        val contours = ArrayList<MatOfPoint>()
        return try {
            src = Mat(height, width, CvType.CV_8UC1)
            blur = Mat()
            edges = Mat()
            hierarchy = Mat()
            src.put(0, 0, syntheticLuma)
            Imgproc.GaussianBlur(src, blur, Size(5.0, 5.0), 0.0)
            Imgproc.Canny(blur, edges, 40.0, 120.0)
            Imgproc.findContours(edges, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
            var foundQuad = false
            for (c in contours) {
                if (Imgproc.contourArea(c) < 1000.0) continue
                var p2f: MatOfPoint2f? = null
                var approx: MatOfPoint2f? = null
                try {
                    p2f = MatOfPoint2f(*c.toArray())
                    approx = MatOfPoint2f()
                    Imgproc.approxPolyDP(p2f, approx, 0.02 * Imgproc.arcLength(p2f, true), true)
                    if (approx.toArray().size == 4) foundQuad = true
                } finally {
                    approx?.release(); p2f?.release()
                }
            }
            foundQuad
        } finally {
            contours.forEach { it.release() }
            hierarchy?.release(); edges?.release(); blur?.release(); src?.release()
        }
    }

    override fun runRepeatedIterations(count: Int): Int {
        var passed = 0
        repeat(count) {
            if (runApproxPolyDp()) passed++
        }
        return passed
    }

    override fun runFourCornerDetection(): Pair<Boolean, String> {
        val det = BoxCornerDetector.detect(
            RgbFrameSnapshot(
                luma = syntheticLuma,
                width = width,
                height = height,
                rotationDegrees = 0,
                frameTimestampNs = 1_000_000_000L,
                imageTimestampNs = 1_000_000_000L,
                sessionId = 1L
            ),
            forcePureKotlin = false
        )
        val ok = det.backendUsed == CornerBackend.OPENCV.name &&
            det.detectionStatus == CornerDetectionStatus.DETECTED &&
            det.selectedRectangle?.corners?.size == 4
        return ok to "backend=${det.backendUsed} status=${det.detectionStatus.name} corners=${det.selectedRectangle?.corners?.size ?: 0}"
    }
}
