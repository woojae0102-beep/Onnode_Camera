package com.onnode.depthpoc.devicevalidation

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.Log
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.ar.core.Frame
import com.onnode.depthpoc.corner.OpenCvRuntime
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * PHASE 8-D.1 — Standalone Galaxy Debug Diagnostics & Offline Raw Data Collection Activity.
 *
 * Launchable directly from the Galaxy App Drawer via "OnNode Device Validation" icon (no ADB needed).
 *
 * Strict isolation guarantees:
 * - Lives in `src/debug/` ONLY — never packaged into Release APK, never alters MainActivity or XML UI.
 * - Owns an independent [DiagnosticArCoreSessionController] + [AndroidDiagnosticArCoreBridge].
 * - Never displays production final dimensions or READY status.
 * - Never connects DEVICE_CAPTURED_UNVERIFIED captures to MeasurementEngine.
 */
class DeviceValidationDebugActivity : AppCompatActivity() {

    private lateinit var glSurface: GLSurfaceView
    private lateinit var txtStatus: TextView
    private lateinit var btnStart: Button
    private lateinit var btnStop: Button
    private lateinit var btnReset: Button
    private lateinit var btnOpenCvTest: Button
    private lateinit var btnGroundTruth: Button
    private lateinit var btnExport: Button
    private lateinit var btnShare: Button
    private lateinit var btnPerm: Button

    private lateinit var arBridge: AndroidDiagnosticArCoreBridge
    private lateinit var arController: DiagnosticArCoreSessionController
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var validationSession = DeviceValidationSession()
    @Volatile private var poseDiagnostic = DevicePoseDiagnostic()
    private val capturePipeline = DiagnosticCapturePipeline(
        maxQueueCapacity = DiagnosticCapturePipeline.DEFAULT_MAX_QUEUE_CAPACITY,
        maxCapturedFrames = DiagnosticCapturePipeline.DEFAULT_MAX_CAPTURED_FRAMES
    )
    private val testExecutor = Executors.newSingleThreadExecutor()
    private val frameSeqCounter = AtomicLong(0L)
    @Volatile private var activeGeneration: Long = 0L
    @Volatile private var activityDestroyed: Boolean = false

    @Volatile private var storage: DeviceCaptureStorage? = null
    @Volatile private var currentGroundTruth: GroundTruthBoxRecord? = null
    @Volatile private var selfTestReport: OpenCvSelfTestReport = OpenCvSelfTestReport.notRun()
    @Volatile private var selfTestRunning: Boolean = false

    @Volatile private var lastArSnapshot: DiagnosticArCoreSnapshot? = null
    @Volatile private var lastArRuntimeError: String? = null
    @Volatile private var lastTracking: String = "NOT_TESTED"
    @Volatile private var lastRgbStatus: String = "NOT_CAPTURED"
    @Volatile private var lastDepthStatus: String = "NOT_CAPTURED"
    @Volatile private var lastRgbTsText: String = "N/A"
    @Volatile private var lastDepthTsText: String = "N/A"
    @Volatile private var lastSkewText: String = "N/A"
    @Volatile private var lastMappingText: String = "NOT_RUN"
    @Volatile private var lastPoseText: String = "NOT_RUN"
    @Volatile private var lastExportFile: File? = null
    @Volatile private var lastExportSha: String? = null
    @Volatile private var lastExportStatus: String = "NONE"
    @Volatile private var lastShareStatus: String = "NONE"

    private var frameThrottle = 0
    private var availabilityRetryCount = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#11161C"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // Camera preview surface (top ~35%)
        glSurface = GLSurfaceView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                0.35f
            )
            preserveEGLContextOnPause = true
            setEGLContextClientVersion(2)
        }
        root.addView(glSurface)

        // Row 1: Capture Start / Stop / Reset
        val row1 = makeButtonRow()
        btnStart = makeBtn("Capture Start") { startCaptureSession() }
        btnStop = makeBtn("Capture Stop", enabled = false) { stopCaptureSession() }
        btnReset = makeBtn("Reset") { resetCaptureSession() }
        row1.addView(btnStart)
        row1.addView(btnStop)
        row1.addView(btnReset)
        root.addView(row1)

        // Row 2: OpenCV Self-Test / Ground Truth / Permission
        val row2 = makeButtonRow()
        btnOpenCvTest = makeBtn("OpenCV Test") { runOpenCvSelfTest() }
        btnGroundTruth = makeBtn("Ground Truth") { showGroundTruthDialog() }
        btnPerm = makeBtn("Camera Perm") { requestCameraPermission() }
        row2.addView(btnOpenCvTest)
        row2.addView(btnGroundTruth)
        row2.addView(btnPerm)
        root.addView(row2)

        // Row 3: Export ZIP / Share ZIP
        val row3 = makeButtonRow()
        btnExport = makeBtn("Export ZIP", enabled = false) { exportZip() }
        btnShare = makeBtn("Share ZIP", enabled = false) { shareLastZip() }
        row3.addView(btnExport)
        row3.addView(btnShare)
        root.addView(row3)

        // Diagnostics status panel (bottom ~65%)
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                0.65f
            )
        }
        txtStatus = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 11.5f
            setPadding(20, 12, 20, 24)
        }
        scroll.addView(txtStatus)
        root.addView(scroll)
        setContentView(root)

        // Initialize OpenCV status passively (self-test stays NOT_RUN until user triggers)
        OpenCvRuntime.ensureInitialized()

        // Independent ARCore bridge + controller (zero coupling to MainActivity / ArCoreSessionManager)
        arBridge = AndroidDiagnosticArCoreBridge(
            activity = this,
            onLiveFrame = { frame, arSid -> handleLiveArFrame(frame, arSid) },
            onRuntimeError = { err ->
                lastArRuntimeError = err
                refreshStatusUi()
            }
        )
        arController = DiagnosticArCoreSessionController(
            bridge = arBridge,
            onStateChanged = { snap ->
                lastArSnapshot = snap
                if (snap.state == DiagnosticArCoreState.CHECKING_AVAILABILITY && availabilityRetryCount < 10) {
                    availabilityRetryCount++
                    mainHandler.postDelayed({ arController.onResume() }, 300L)
                }
                refreshStatusUi()
            }
        )
        glSurface.setRenderer(arBridge)
        glSurface.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestCameraPermission()
        }
        refreshStatusUi()
    }

    private fun makeButtonRow(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(10, 4, 10, 4)
    }

    private fun makeBtn(label: String, enabled: Boolean = true, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 11f
            isAllCaps = false
            isEnabled = enabled
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(4, 2, 4, 2)
            }
            setOnClickListener { onClick() }
        }

    private fun requestCameraPermission() {
        ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), REQ_CAMERA_PERM)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA_PERM) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            arController.onCameraPermissionResult(granted)
            if (granted) {
                glSurface.onResume()
            } else {
                Toast.makeText(this, "Camera permission denied. Tap 'Camera Perm' to retry.", Toast.LENGTH_LONG).show()
            }
            refreshStatusUi()
        }
    }

    private fun runOpenCvSelfTest() {
        if (selfTestRunning) return
        selfTestRunning = true
        btnOpenCvTest.isEnabled = false
        selfTestReport = selfTestReport.copy(overallStatus = SelfTestStatus.RUNNING)
        refreshStatusUi()

        testExecutor.execute {
            if (activityDestroyed) return@execute
            val report = DeviceOpenCvSelfTest.run(
                ops = AndroidOpenCvSelfTestOperations(),
                onProgress = { _, _ -> if (!activityDestroyed) refreshStatusUi() }
            )
            selfTestReport = report
            selfTestRunning = false
            if (!activityDestroyed) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    btnOpenCvTest.isEnabled = true
                    Toast.makeText(
                        this,
                        "OpenCV Self-Test: ${report.overallStatus.name} (${"%.1f".format(report.totalElapsedMs)} ms)",
                        Toast.LENGTH_SHORT
                    ).show()
                    refreshStatusUi()
                }
            }
        }
    }

    private fun startCaptureSession() {
        val snap = arController.snapshot()
        if (snap.state != DiagnosticArCoreState.SESSION_RESUMED || snap.activeSessionId <= 0L) {
            Toast.makeText(
                this,
                "ARCore not ready (${snap.state.name}). Check Camera Permission & ARCore status.",
                Toast.LENGTH_LONG
            ).show()
            refreshStatusUi()
            return
        }

        frameSeqCounter.set(0L)
        val newSession = DeviceValidationSession()
        val newPoseDiag = DevicePoseDiagnostic()
        lastExportFile = null
        lastExportSha = null
        lastExportStatus = "NONE"
        lastShareStatus = "NONE"

        val sid = newSession.prepareSession(snap.activeSessionId)
        val rootDir = File(getExternalFilesDir(null) ?: filesDir, "phase8d-captures")
        val st = DeviceCaptureStorage(rootDir)
        val openRes = st.openSession(sid)
        if (!openRes.ok) {
            newSession.markFailed(openRes.errorMessage ?: openRes.errorCode)
            validationSession = newSession
            Toast.makeText(this, "Capture open failed: ${openRes.errorCode}", Toast.LENGTH_LONG).show()
            refreshStatusUi()
            return
        }
        currentGroundTruth?.let { gt ->
            if (gt.isProvidedAndValid()) st.writeGroundTruth(gt)
        }
        validationSession = newSession
        poseDiagnostic = newPoseDiag
        storage = st
        newSession.startCapture()
        activeGeneration = capturePipeline.beginSession(newSession, st, newPoseDiag)
        btnStart.isEnabled = false
        btnStop.isEnabled = true
        btnExport.isEnabled = false
        btnShare.isEnabled = false
        refreshStatusUi()
        Log.i(TAG, "PHASE 8-D.1.2 capture started session=$sid arCoreSid=${snap.activeSessionId} gen=$activeGeneration")
    }

    private fun stopCaptureSession() {
        val stoppingSid = validationSession.sessionId
        val cv = OpenCvRuntime.currentStatus()
        val stopped = capturePipeline.stopAndFinalize(
            deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}",
            androidVersion = "Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})",
            abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "UNKNOWN",
            openCvVersion = cv.openCvVersion,
            groundTruth = currentGroundTruth,
            notes = "PHASE 8-D.1.2 standalone debug capture (DEVICE_CAPTURED_UNVERIFIED)"
        ) { ok, _ ->
            if (!activityDestroyed) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (validationSession.sessionId == stoppingSid) {
                        btnStart.isEnabled = true
                        btnStop.isEnabled = false
                        btnExport.isEnabled = ok && capturePipeline.isExportAllowed(stoppingSid)
                    }
                    refreshStatusUi()
                }
            }
        }
        if (stopped) {
            btnStop.isEnabled = false
            btnExport.isEnabled = false
            refreshStatusUi()
        }
    }

    private fun resetCaptureSession() {
        capturePipeline.resetAndInvalidate()
        activeGeneration = capturePipeline.currentGeneration()
        validationSession = DeviceValidationSession()
        poseDiagnostic = DevicePoseDiagnostic()
        frameSeqCounter.set(0L)
        storage = null
        lastRgbStatus = "NOT_CAPTURED"
        lastDepthStatus = "NOT_CAPTURED"
        lastRgbTsText = "N/A"
        lastDepthTsText = "N/A"
        lastSkewText = "N/A"
        lastMappingText = "NOT_RUN"
        lastPoseText = "NOT_RUN"
        lastExportFile = null
        lastExportSha = null
        lastExportStatus = "NONE"
        lastShareStatus = "NONE"
        btnStart.isEnabled = true
        btnStop.isEnabled = false
        btnExport.isEnabled = false
        btnShare.isEnabled = false
        refreshStatusUi()
    }

    private fun showGroundTruthDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 20, 36, 12)
        }
        val prev = currentGroundTruth
        fun addInput(hintText: String, initial: String, numeric: Boolean = false): EditText {
            val et = EditText(this).apply {
                hint = hintText
                setText(initial)
                inputType = if (numeric) {
                    InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                } else {
                    InputType.TYPE_CLASS_TEXT
                }
            }
            container.addView(et)
            return et
        }

        val etBoxId = addInput("Box ID (e.g. BOX-S-01)", prev?.boxId ?: "")
        val etBoxType = addInput("Box Type (SMALL / MEDIUM / LARGE)", prev?.boxType ?: "")
        val etW = addInput("Width (mm, horizontal)", prev?.widthMm?.toString() ?: "", numeric = true)
        val etL = addInput("Length (mm, horizontal)", prev?.lengthMm?.toString() ?: "", numeric = true)
        val etH = addInput("Height (mm, World +Y vertical)", prev?.heightMm?.toString() ?: "", numeric = true)
        val etMethod = addInput("Measurement Method (e.g. TAPE_MEASURE)", prev?.measurementMethod ?: "")
        val etRepeat = addInput("Repeat Count (>= 1)", prev?.measurementRepeatCount?.toString() ?: "", numeric = true)
        val etNotes = addInput("Notes (optional)", prev?.notes ?: "")

        val scroll = ScrollView(this).apply { addView(container) }
        AlertDialog.Builder(this)
            .setTitle("Ground Truth Input (User Tape-Measure Only)")
            .setMessage("W/L are normalized to W <= L; H = vertical (+Y). No auto-estimated values are generated.")
            .setView(scroll)
            .setPositiveButton("Save") { _, _ ->
                val res = GroundTruthValidator.validateAndNormalize(
                    boxId = etBoxId.text.toString(),
                    boxType = etBoxType.text.toString(),
                    widthMmRaw = etW.text.toString(),
                    lengthMmRaw = etL.text.toString(),
                    heightMmRaw = etH.text.toString(),
                    measurementMethod = etMethod.text.toString(),
                    repeatCountRaw = etRepeat.text.toString(),
                    notes = etNotes.text.toString()
                )
                if (!res.ok || res.record == null) {
                    Toast.makeText(
                        this,
                        "Ground Truth invalid: ${res.errors.joinToString("; ")}",
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    currentGroundTruth = res.record
                    val st = storage
                    if (st != null) {
                        capturePipeline.runControlTask {
                            st.writeGroundTruth(res.record)
                            refreshStatusUi()
                        }
                    }
                    Toast.makeText(
                        this,
                        "Saved GT ${res.record.boxId}: W=${res.record.widthMm} L=${res.record.lengthMm} H=${res.record.heightMm} mm",
                        Toast.LENGTH_LONG
                    ).show()
                    refreshStatusUi()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun exportZip() {
        val sid = validationSession.sessionId
        if (sid.isBlank() || !capturePipeline.isExportAllowed(sid)) {
            lastExportStatus = "BLOCKED: Finalization not complete"
            Toast.makeText(this, lastExportStatus, Toast.LENGTH_LONG).show()
            refreshStatusUi()
            return
        }
        btnExport.isEnabled = false
        btnShare.isEnabled = false
        lastExportStatus = "EXPORTING..."
        refreshStatusUi()

        val outDir = File(getExternalFilesDir(null) ?: cacheDir, "phase8d-exports")
        capturePipeline.exportSession(
            sessionId = sid,
            outputDir = outDir
        ) { res, verify ->
            if (res.ok && res.zipFile != null && verify != null) {
                if (verify.ok) {
                    lastExportFile = res.zipFile
                    lastExportSha = res.zipSha256
                    lastExportStatus = "OK: ${res.zipFile.name} (${res.totalBytes} B, ${res.entryCount} files, verifiedInner=${verify.verifiedInnerFileCount}, zipSha256=${res.zipSha256?.take(12)}...)"
                } else {
                    lastExportFile = null
                    lastExportSha = null
                    lastExportStatus = "VERIFY_FAIL: ${verify.errorMessage}"
                }
            } else {
                lastExportFile = null
                lastExportSha = null
                lastExportStatus = "FAIL(${res.errorCode}): ${res.errorMessage}"
            }
            if (!activityDestroyed) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    btnExport.isEnabled = capturePipeline.isExportAllowed(validationSession.sessionId)
                    btnShare.isEnabled = lastExportFile != null
                    Toast.makeText(this, lastExportStatus, Toast.LENGTH_LONG).show()
                    refreshStatusUi()
                }
            }
        }
    }

    private fun shareLastZip() {
        val zipFile = lastExportFile
        if (zipFile == null || !zipFile.exists()) {
            lastShareStatus = "FAIL: No exported ZIP available"
            Toast.makeText(this, lastShareStatus, Toast.LENGTH_LONG).show()
            refreshStatusUi()
            return
        }
        val shareRes = DeviceExportShareHelper.buildShareIntent(
            context = this,
            zipFile = zipFile,
            sessionId = validationSession.sessionId,
            zipSha256 = lastExportSha
        )
        if (!shareRes.ok || shareRes.chooserIntent == null) {
            lastShareStatus = "FAIL(${shareRes.errorCode}): ${shareRes.errorMessage}"
            Toast.makeText(this, lastShareStatus, Toast.LENGTH_LONG).show()
            refreshStatusUi()
            return
        }
        try {
            startActivity(shareRes.chooserIntent)
            lastShareStatus = "SHARESHEET_OPENED (${zipFile.name})"
        } catch (e: Exception) {
            lastShareStatus = "SHARE_LAUNCH_FAIL: ${e.message ?: e.javaClass.simpleName}"
            Toast.makeText(this, lastShareStatus, Toast.LENGTH_LONG).show()
        }
        refreshStatusUi()
    }

    private fun handleLiveArFrame(frame: Frame, arCoreSessionId: Long) {
        lastTracking = try { frame.camera.trackingState.name } catch (_: Exception) { "UNKNOWN" }

        if (validationSession.state != ValidationSessionState.CAPTURING) {
            if (++frameThrottle >= 15) {
                frameThrottle = 0
                refreshStatusUi()
            }
            return
        }

        // Throttle raw capture (~5 fps); bounded queue handles backpressure & logs explicit drops
        if (++frameThrottle < 6) return
        frameThrottle = 0

        val gen = activeGeneration
        val seq = frameSeqCounter.incrementAndGet()
        // Runs on GL thread: deep-copies Y/U/V + Depth16 bytes and ALWAYS closes Images before returning
        val captured = DeviceFrameCapture.captureFromArCoreFrame(
            frame = frame,
            validationSessionId = validationSession.sessionId,
            arCoreSessionId = arCoreSessionId,
            frameSequence = seq
        )
        // Offload ALL diagnostics, disk I/O, JSONL append, and SHA-256 to bounded single storage worker
        val acceptedIntoQueue = capturePipeline.submitFrame(
            frame = captured,
            expectedGeneration = gen,
            onProcessed = { ev ->
                val rgbVal = ev.frame.rgbImage.value
                lastRgbStatus = if (ev.frame.rgbImage.isAcquiredAndValid && rgbVal != null) {
                    val mode = if (rgbVal.hasFullYuv420Planes) "FULL_YUV(Y+U+V)" else "Y_ONLY"
                    "OK ${rgbVal.width}x${rgbVal.height} $mode"
                } else {
                    "${ev.frame.rgbImage.status.name} (${ev.frame.rgbImage.errorDetail ?: "N/A"})"
                }

                val depthVal = ev.frame.depth16Image.value
                lastDepthStatus = if (ev.frame.depth16Image.isAcquiredAndValid && depthVal != null) {
                    "OK ${depthVal.width}x${depthVal.height} valid=${depthVal.validPixelCount}/${depthVal.totalPixelCount}"
                } else {
                    "${ev.frame.depth16Image.status.name} (${ev.frame.depth16Image.errorDetail ?: "N/A"})"
                }

                val rTs = ev.frame.rgbTimestampNs.value
                val dTs = ev.frame.depthTimestampNs.value
                lastRgbTsText = rTs?.toString() ?: ev.frame.rgbTimestampNs.status.name
                lastDepthTsText = dTs?.toString() ?: ev.frame.depthTimestampNs.status.name
                lastSkewText = if (rTs != null && dTs != null && rTs > 0 && dTs > 0) {
                    "${"%.2f".format(abs(rTs - dTs) / 1e6)} ms"
                } else {
                    "UNAVAILABLE"
                }

                lastMappingText = "valid=${ev.alignmentReport.validMappingCount}/${ev.alignmentReport.validMappingCount + ev.alignmentReport.invalidMappingCount} " +
                    "diff=${ev.alignmentReport.meanDifferencePixels?.let { "%.2fpx".format(it) } ?: "N/A"} " +
                    "X=${ev.alignmentReport.xAxisDirectionSame} Y=${ev.alignmentReport.yAxisDirectionSame}"
                lastPoseText = "valid=${ev.poseRecord.poseValid} dPos=${ev.poseRecord.translationDeltaM?.let { "%.3fm".format(it) } ?: "N/A"} " +
                    "dRot=${ev.poseRecord.rotationDeltaDeg?.let { "%.1f°".format(it) } ?: "N/A"}"
                refreshStatusUi()
            },
            onError = { err ->
                Log.w(TAG, "Capture worker frame issue: $err")
                refreshStatusUi()
            }
        )
        if (!acceptedIntoQueue) {
            refreshStatusUi()
        }
    }

    private fun refreshStatusUi() {
        if (activityDestroyed) return
        val cv = OpenCvRuntime.currentStatus()
        val ar = lastArSnapshot ?: arController.snapshot()
        val gt = currentGroundTruth
        val st = selfTestReport
        val pStats = capturePipeline.stats()
        val storedBytes = storage?.totalBytesWritten() ?: 0L
        val capBytes = storage?.maxStorageBytes ?: DeviceCaptureStorage.DEFAULT_MAX_STORAGE_BYTES

        val text = buildString {
            appendLine("=== PHASE 8-D.1.1 STANDALONE DEVICE VALIDATION (NO FINAL DIMENSIONS) ===")
            appendLine("Verification Tag: ${CaptureVerificationTag.DEVICE_CAPTURED_UNVERIFIED.name}")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}) | ABI: ${Build.SUPPORTED_ABIS.joinToString(",")}")
            appendLine("Camera Permission: ${if (ar.cameraPermissionGranted) "GRANTED" else "NOT_GRANTED"}")
            appendLine("ARCore State: ${ar.state.name} | Avail=${ar.availability.name} | DepthSupported=${ar.depthSupported} | SessionID=${ar.activeSessionId}")
            if (ar.lastError != null) appendLine("ARCore Error: ${ar.lastError}")
            if (lastArRuntimeError != null) appendLine("ARCore Runtime: $lastArRuntimeError")
            appendLine("OpenCV Native: loaded=${cv.nativeLibraryLoaded} ver=${cv.openCvVersion} backend=${cv.activeBackend.name} err=${cv.initError ?: "NONE"}")
            appendLine("OpenCV Self-Test: ${st.overallStatus.name} | total=${"%.1f".format(st.totalElapsedMs)} ms | steps=${st.steps.count { it.status == SelfTestStatus.PASS }}/${st.steps.size}")
            if (st.steps.isNotEmpty()) {
                for (step in st.steps) {
                    appendLine("  [${step.status.name}] ${step.stepIndex}. ${step.name}: ${step.detail} (${"%.2f".format(step.elapsedMs)}ms)")
                }
            }
            if (st.exceptionMessage != null) appendLine("  Self-Test Exception: ${st.exceptionMessage}")
            appendLine("Capture Session: id=${validationSession.sessionId.ifBlank { "NONE" }} state=${validationSession.state.name} gen=${pStats.activeGeneration}")
            appendLine("Tracking: $lastTracking | Frames: ok=${validationSession.capturedFrameCount}/${capturePipeline.maxCapturedFrames} rej=${validationSession.rejectedFrameCount} lost=${validationSession.trackingLostFrameCount}")
            appendLine("Worker Queue: queued=${pStats.queuedTasks}/${pStats.queueCapacity} | Drops: queueFull=${pStats.droppedQueueFull} staleOrStopped=${pStats.droppedStaleOrStopped} maxCap=${pStats.droppedMaxFramesReached}")
            appendLine("RGB Capture: $lastRgbStatus | ts=$lastRgbTsText")
            appendLine("Depth16 Capture: $lastDepthStatus | ts=$lastDepthTsText")
            appendLine("RGB-Depth Skew: $lastSkewText")
            appendLine("Mapping Diag: $lastMappingText")
            appendLine("Pose Diag: $lastPoseText")
            appendLine("Storage: ${"%.2f".format(storedBytes / (1024.0 * 1024.0))} MB / ${capBytes / (1024L * 1024L)} MB")
            appendLine("Ground Truth: ${if (gt != null) "${gt.boxId} (${gt.boxType}) W=${gt.widthMm} L=${gt.lengthMm} H=${gt.heightMm}mm [${gt.measurementMethod} x${gt.measurementRepeatCount}]" else "NOT_PROVIDED"}")
            appendLine("Export ZIP: $lastExportStatus")
            appendLine("Share ZIP: $lastShareStatus")
            if (validationSession.failureReason != null) {
                appendLine("Session Failure: ${validationSession.failureReason}")
            }
        }
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                txtStatus.text = text
            }
        }
    }

    override fun onResume() {
        super.onResume()
        availabilityRetryCount = 0
        val snap = arController.onResume()
        if (snap.state == DiagnosticArCoreState.SESSION_RESUMED) {
            glSurface.onResume()
        }
        refreshStatusUi()
    }

    override fun onPause() {
        // If capture is active when backgrounded, cleanly stop & finalize to avoid timestamp jumps or partial files
        if (validationSession.state == ValidationSessionState.CAPTURING) {
            stopCaptureSession()
        }
        glSurface.onPause()
        arController.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        activityDestroyed = true
        mainHandler.removeCallbacksAndMessages(null)
        arController.onDestroy()
        capturePipeline.shutdownAndAwait(1500L)
        testExecutor.shutdown()
        try {
            if (!testExecutor.awaitTermination(500L, TimeUnit.MILLISECONDS)) {
                testExecutor.shutdownNow()
            }
        } catch (_: InterruptedException) {
            testExecutor.shutdownNow()
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "Phase8D1DebugDiag"
        private const val REQ_CAMERA_PERM = 2001
    }
}
