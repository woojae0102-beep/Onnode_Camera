package com.onnode.depthpoc.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.util.Log
import android.view.Surface
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.onnode.depthpoc.R
import com.onnode.depthpoc.ar.ArCoreSessionManager
import com.onnode.depthpoc.ar.CapabilityFlag
import com.onnode.depthpoc.ar.CapabilityReport
import com.onnode.depthpoc.ar.DepthAcquisition
import com.onnode.depthpoc.ar.DepthFrameStats
import com.onnode.depthpoc.ar.FrameDiagnostics
import com.onnode.depthpoc.corner.CornerDetectionResult
import com.onnode.depthpoc.corner.CornerDetectionWorker
import com.onnode.depthpoc.corner.OpenCvRuntime
import com.onnode.depthpoc.corner.RgbImageAcquisition
import com.onnode.depthpoc.data.MeasurementResultWriter
import com.onnode.depthpoc.fusion.MappingVerificationState
import com.onnode.depthpoc.fusion.RgbDepthFramePacket
import com.onnode.depthpoc.fusion.RgbdCoordinateMapper
import com.onnode.depthpoc.fusion.RgbdFusionResult
import com.onnode.depthpoc.fusion.RgbdMeasurementAdapter
import com.onnode.depthpoc.measure.CameraIntrinsicsMm
import com.onnode.depthpoc.measure.DepthPointCloudGenerator
import com.onnode.depthpoc.measure.MeasurementConfig
import com.onnode.depthpoc.measure.MeasurementEngine
import com.onnode.depthpoc.measure.MeasurementOutcome
import com.onnode.depthpoc.measure.MeasurementStatus
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Host: camera GL background + depth overlay + measurement engine on the same Frame path.
 * Layout/colors preserved — user guide/dims vs debug panel; READY dims in cm only.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var glSurface: GLSurfaceView
    private lateinit var depthOverlay: DepthOverlayView
    private lateinit var cornerDebugOverlay: CornerDebugOverlayView
    private lateinit var txtDisclaimer: TextView
    private lateinit var txtUserGuide: TextView
    private lateinit var txtProgress: TextView
    private lateinit var txtDims: TextView
    private lateinit var debugPanel: LinearLayout
    private lateinit var txtCapability: TextView
    private lateinit var txtTracking: TextView
    private lateinit var txtDepth: TextView
    private lateinit var txtStats: TextView
    private lateinit var txtCornerDebug: TextView
    private lateinit var btnSave: Button
    private lateinit var btnReset: Button
    private lateinit var btnToggleDebug: Button

    private var sessionManager: ArCoreSessionManager? = null
    private var lastStats: DepthFrameStats? = null
    private var lastCapability: CapabilityReport? = null
    private var cameraPermissionDenied = false
    private var lastSessionError: String? = null
    private var debugVisible = false
    private val writer by lazy { MeasurementResultWriter(this) }
    private val measurementEngine = MeasurementEngine()
    private val worker = Executors.newSingleThreadExecutor()
    private val measureBusy = AtomicBoolean(false)
    private var framesSinceMeasure = 0
    @Volatile private var lastDisplayedOutcome: MeasurementOutcome? = null

    // PHASE 8-A / 8-A.1 / 8-B: Independent RGB corner + RGB-D fusion diagnostics (does not alter Depth/Engine)
    private val cornerWorker = CornerDetectionWorker()
    private var framesSinceCorner = 0
    private var cornerFrameInterval = CORNER_FRAME_INTERVAL
    private var backCameraSensorOrientation = 90
    private var frameSeqCounter = 0L
    @Volatile private var lastAcceptedRgbdSeq = 0L
    @Volatile private var latestGlFrameTimestampNs = 0L
    @Volatile private var lastCornerAcquireOutcome: RgbImageAcquisition.AcquireOutcome? = null
    @Volatile private var lastRgbdFusionResult: RgbdFusionResult? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        glSurface = findViewById(R.id.glSurface)
        depthOverlay = findViewById(R.id.depthOverlay)
        cornerDebugOverlay = findViewById(R.id.cornerDebugOverlay)
        txtDisclaimer = findViewById(R.id.txtDisclaimer)
        txtUserGuide = findViewById(R.id.txtUserGuide)
        txtProgress = findViewById(R.id.txtProgress)
        txtDims = findViewById(R.id.txtDims)
        debugPanel = findViewById(R.id.debugPanel)
        txtCapability = findViewById(R.id.txtCapability)
        txtTracking = findViewById(R.id.txtTracking)
        txtDepth = findViewById(R.id.txtDepth)
        txtStats = findViewById(R.id.txtStats)
        txtCornerDebug = findViewById(R.id.txtCornerDebug)
        btnSave = findViewById(R.id.btnSave)
        btnReset = findViewById(R.id.btnReset)
        btnToggleDebug = findViewById(R.id.btnToggleDebug)

        backCameraSensorOrientation = resolveBackCameraSensorOrientation()

        txtDisclaimer.text = getString(R.string.phase7b_disclaimer)
        debugPanel.visibility = View.GONE
        btnSave.isEnabled = false

        glSurface.preserveEGLContextOnPause = true
        glSurface.setEGLContextClientVersion(2)

        sessionManager = ArCoreSessionManager(
            activity = this,
            onCapability = { report ->
                lastCapability = report
                lastSessionError = null
                runOnUiThread {
                    txtCapability.text = formatCapabilityDebug(report)
                    refreshUserUi(lastStats)
                }
            },
            onFrame = { result, frame ->
                handleFrame(result, frame)
            },
            onError = { msg ->
                lastSessionError = msg
                runOnUiThread {
                    txtDepth.text = "Depth 데이터: 오류 — $msg (성공 아님)"
                    txtUserGuide.text = UserStatusMapper.fromSessionError(msg)
                    btnSave.isEnabled = false
                }
            }
        )
        glSurface.setRenderer(sessionManager)
        glSurface.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY

        btnSave.setOnClickListener { saveResult() }
        btnReset.setOnClickListener { resetMeasurement() }
        btnToggleDebug.setOnClickListener { toggleDebug() }

        ensureCameraPermission()
        val cvStatus = OpenCvRuntime.ensureInitialized()
        Log.i(
            TAG,
            "OpenCV init loaded=${cvStatus.nativeLibraryLoaded} ver=${cvStatus.openCvVersion} " +
                "backend=${cvStatus.activeBackend} ms=${"%.1f".format(cvStatus.initDurationMs)} " +
                "err=${cvStatus.initError ?: "NONE"}"
        )
        txtCornerDebug.text = formatCornerDebug(null)
        val sid = measurementEngine.startNewSession()
        cornerWorker.setActiveSession(sid)
        Log.i(TAG, "MainActivity start algo=${MeasurementConfig.ALGORITHM_VERSION}")
    }

    private fun toggleDebug() {
        debugVisible = !debugVisible
        debugPanel.visibility = if (debugVisible) View.VISIBLE else View.GONE
        btnToggleDebug.setText(
            if (debugVisible) R.string.debug_hide else R.string.debug_show
        )
    }

    private fun resetMeasurement() {
        val newSid = measurementEngine.startNewSession()
        lastDisplayedOutcome = null
        lastRgbdFusionResult = null
        lastAcceptedRgbdSeq = 0L
        latestGlFrameTimestampNs = 0L
        framesSinceMeasure = 0
        framesSinceCorner = 0
        cornerWorker.invalidate(newSid)
        FrameDiagnostics.clear()
        runOnUiThread {
            cornerDebugOverlay.clear()
            txtCornerDebug.text = getString(R.string.label_corner_wait)
            txtDims.text = getString(R.string.user_dims_pending)
            txtProgress.text = UserStatusMapper.progressHint(
                0, MeasurementConfig.minFramesForMeasurement, 0
            )
            txtUserGuide.text = "박스의 여러 면을 천천히 비춰주세요"
            btnSave.isEnabled = false
            Toast.makeText(this, R.string.toast_reset_done, Toast.LENGTH_SHORT).show()
            refreshUserUi(lastStats)
        }
        Log.i(TAG, "measurement reset session=${measurementEngine.currentSessionId()}")
    }

    private fun formatCapabilityDebug(report: CapabilityReport): String {
        val arcore = when {
            CapabilityFlag.ARCORE_SUPPORTED in report.flags -> "지원"
            CapabilityFlag.ARCORE_INSTALL_REQUIRED in report.flags -> "설치 필요"
            CapabilityFlag.ARCORE_UNSUPPORTED in report.flags -> "미지원"
            else -> "확인 중 (${report.arCoreAvailability})"
        }
        val depthApi = when {
            report.depthModeSupported -> "지원"
            CapabilityFlag.DEPTH_UNSUPPORTED in report.flags -> "미지원"
            CapabilityFlag.ARCORE_INSTALL_REQUIRED in report.flags -> "ARCore 설치 후 확인"
            else -> "미확인"
        }
        return "ARCore 지원: $arcore\nDepth API 지원: $depthApi"
    }

    private fun formatTracking(raw: String): String {
        val label = when (raw) {
            "TRACKING" -> "정상 (TRACKING)"
            "PAUSED" -> "일시정지 (PAUSED) — 성공 아님"
            "STOPPED" -> "중지 (STOPPED) — 성공 아님"
            else -> "$raw — 확인 필요"
        }
        return "Tracking 상태: $label"
    }

    private fun capabilityBlocker(): String? {
        if (cameraPermissionDenied) return UserStatusMapper.fromCameraPermissionDenied()
        lastSessionError?.let { return UserStatusMapper.fromSessionError(it) }
        return UserStatusMapper.fromCapability(lastCapability)
    }

    private fun liveIsCurrent(live: MeasurementOutcome?): Boolean {
        return live != null &&
            live.sessionId == measurementEngine.currentSessionId() &&
            live.alignmentStatus != "STALE_SESSION"
    }

    private fun refreshUserUi(stats: DepthFrameStats?) {
        val live = lastDisplayedOutcome
        val current = liveIsCurrent(live)
        val readyLines = DimensionDisplay.readyDisplayOrNull(
            outcome = if (current) live else null,
            currentSessionId = measurementEngine.currentSessionId(),
            sessionValid = measurementEngine.sessionValid
        )
        val guide = UserStatusMapper.userGuide(
            trackingState = stats?.trackingState,
            depthAvailable = stats?.depthAvailable == true,
            engineStatus = measurementEngine.lastStatus,
            live = live,
            liveIsCurrentSession = current,
            capabilityBlocker = capabilityBlocker()
        )
        txtUserGuide.text = guide
        txtProgress.text = UserStatusMapper.progressHint(
            acceptedFrames = measurementEngine.acceptedFrames(),
            minFrames = MeasurementConfig.minFramesForMeasurement,
            pointHint = measurementEngine.lastIngestPointCount
        )
        txtDims.text = readyLines?.userSummary() ?: getString(R.string.user_dims_pending)
        val persistable = readyLines != null && live != null &&
            measurementEngine.canPersistFinalDimensions(live)
        btnSave.isEnabled = persistable
    }

    private fun handleFrame(
        result: DepthAcquisition.AcquisitionResult,
        frame: com.google.ar.core.Frame
    ) {
        lastStats = result.stats
        val sm = sessionManager ?: return
        val s = result.stats
        var accepted = false

        if (s.trackingState != "TRACKING") {
            measurementEngine.onTrackingInvalid(s.trackingState)
            if (!measurementEngine.sessionValid) {
                lastDisplayedOutcome = null
            }
            cornerWorker.invalidate(-1L)
            lastRgbdFusionResult = null
            lastAcceptedRgbdSeq = 0L
            runOnUiThread { cornerDebugOverlay.clear() }
        } else if (s.depthAvailable && result.depthMmGrid != null && s.width > 0 && s.height > 0) {
            val before = measurementEngine.acceptedFrames()
            measurementEngine.ingest(
                frame = frame,
                depthWidth = s.width,
                depthHeight = s.height,
                depthMmRowMajor = result.depthMmGrid,
                trackingState = s.trackingState,
                frameTimestampNs = s.frameTimestampNs,
                depthTimestampNs = s.depthTimestampNs
            )
            accepted = measurementEngine.acceptedFrames() > before
        }

        FrameDiagnostics.record(
            frameTimestampNs = s.frameTimestampNs,
            depthTimestampNs = s.depthTimestampNs,
            trackingState = s.trackingState,
            depthAvailable = s.depthAvailable,
            depthWidth = s.width,
            depthHeight = s.height,
            validRatio = s.validPixelRatio,
            depthAccepted = accepted,
            timestampDecision = measurementEngine.lastTimestampDecision,
            rejectionReason = measurementEngine.lastTimestampReason,
            pointCountHint = measurementEngine.acceptedFrames(),
            measureStatus = measurementEngine.lastStatus.name
        )

        // PHASE 8-A / 8-A.1 / 8-B / 8-B.1: Independent RGB corner + RGB-D fusion (throttled, off GL thread)
        if (s.frameTimestampNs > latestGlFrameTimestampNs) {
            latestGlFrameTimestampNs = s.frameTimestampNs
        }
        if (s.trackingState == "TRACKING") {
            val curSid = measurementEngine.currentSessionId()
            cornerWorker.setActiveSession(curSid)
            framesSinceCorner++
            if (framesSinceCorner >= cornerFrameInterval && !cornerWorker.isBusy()) {
                framesSinceCorner = 0
                val acq = RgbImageAcquisition.acquire(
                    frame = frame,
                    rotationDegrees = computeCameraImageRotationDegrees(),
                    sessionId = curSid
                )
                lastCornerAcquireOutcome = acq
                val snap = acq.snapshot
                if (snap != null) {
                    cornerFrameInterval = CORNER_FRAME_INTERVAL
                    val fid = ++frameSeqCounter
                    val rgbdPacket = buildRgbdPacketOnGl(frame, s, result.depthMmGrid, snap, curSid, fid)
                    cornerWorker.submitIfIdle(snap) { cornerRes ->
                        val activeSid = measurementEngine.currentSessionId()
                        val fusion = RgbdMeasurementAdapter.fuseWithFallback(
                            packet = rgbdPacket,
                            rgbDetection = cornerRes,
                            depthEngineOutcome = null,
                            openCvReady = OpenCvRuntime.currentStatus().nativeLibraryLoaded,
                            activeSessionId = activeSid,
                            lastAcceptedFrameSequence = lastAcceptedRgbdSeq,
                            latestFrameTimestampNs = latestGlFrameTimestampNs,
                            depthFallbackProvider = {
                                lastDisplayedOutcome?.takeIf { liveIsCurrent(it) }
                            },
                            mappingVerificationState = MappingVerificationState.DEVICE_UNVERIFIED
                        )
                        if (cornerRes.sessionId == measurementEngine.currentSessionId()) {
                            if (rgbdPacket != null && rgbdPacket.frameSequence > lastAcceptedRgbdSeq) {
                                lastAcceptedRgbdSeq = rgbdPacket.frameSequence
                            }
                            lastRgbdFusionResult = fusion
                        }
                        runOnUiThread {
                            if (cornerRes.sessionId == measurementEngine.currentSessionId()) {
                                cornerDebugOverlay.updateResult(cornerRes)
                                txtCornerDebug.text = formatCornerDebug(cornerRes)
                            }
                        }
                    }
                } else {
                    if (acq.resourceExhausted) {
                        // Do not blindly retry faster on ResourceExhaustedException — back off interval
                        cornerFrameInterval = (cornerFrameInterval * 2).coerceAtMost(30)
                        Log.w(TAG, "RGB acquire ResourceExhausted; backing off interval=$cornerFrameInterval")
                    }
                    runOnUiThread {
                        txtCornerDebug.text = formatCornerDebug(cornerWorker.latestResult)
                    }
                }
            }
        }

        framesSinceMeasure++
        if (measurementEngine.acceptedFrames() >= MeasurementConfig.minFramesForMeasurement &&
            framesSinceMeasure >= 8 &&
            measureBusy.compareAndSet(false, true)
        ) {
            framesSinceMeasure = 0
            worker.execute {
                try {
                    val out = measurementEngine.measure()
                    if (out.sessionId == measurementEngine.currentSessionId() &&
                        out.alignmentStatus != "STALE_SESSION"
                    ) {
                        lastDisplayedOutcome = out
                    } else {
                        Log.w(
                            TAG,
                            "discard stale measure session=${out.sessionId} " +
                                "current=${measurementEngine.currentSessionId()} " +
                                "align=${out.alignmentStatus}"
                        )
                    }
                    Log.i(
                        TAG,
                        "measure status=${out.status} points=${out.pointCloudCount} " +
                            "planes=${out.planeCount} dims=${out.dimensions != null} " +
                            "session=${out.sessionId}"
                    )
                } catch (e: Exception) {
                    Log.e(TAG, "measure failed", e)
                } finally {
                    measureBusy.set(false)
                }
            }
        }

        val live = lastDisplayedOutcome
        val current = liveIsCurrent(live)
        val skewMs = if (s.frameTimestampNs > 0 && s.depthTimestampNs > 0) {
            kotlin.math.abs(s.frameTimestampNs - s.depthTimestampNs) / 1_000_000.0
        } else {
            Double.NaN
        }
        val bgErr = sm.lastBackgroundError ?: "ok"
        val debugDepth = if (s.depthAvailable) {
            "Depth: ok ${s.width}x${s.height} valid=${"%.1f".format(s.validPixelRatio * 100)}% " +
                "frameTs=${s.frameTimestampNs} depthTs=${s.depthTimestampNs} " +
                "skewMs=${if (skewMs.isNaN()) "N/A" else "%.2f".format(skewMs)} " +
                "ts=${measurementEngine.lastTimestampDecision}"
        } else {
            "Depth: 미획득 (${s.errorCode})"
        }
        val debugMeas =
            "status=${measurementEngine.lastStatus.name} " +
                "reason=${live?.failureReason ?: measurementEngine.lastTimestampReason ?: "N/A"} " +
                "frames=${measurementEngine.acceptedFrames()} " +
                "pts=${measurementEngine.pointCount()} " +
                "ingestPts=${measurementEngine.lastIngestPointCount} " +
                "planes=${live?.planeCount ?: "N/A"} " +
                "conf=${live?.confidence?.score?.let { "%.2f".format(it) } ?: "N/A"} " +
                "session=${measurementEngine.currentSessionId()} " +
                "valid=${measurementEngine.sessionValid} " +
                "ready=${current && live?.status == MeasurementStatus.MEASUREMENT_READY} " +
                "ms=${live?.processingTimeMs?.let { "%.1f".format(it) } ?: "N/A"} " +
                "bg=$bgErr " +
                "acq ok=${sm.successCount}/fail=${sm.failureCount}"

        val overlayStatus = if (s.depthAvailable) {
            getString(R.string.overlay_available)
        } else {
            getString(R.string.overlay_unavailable)
        }
        runOnUiThread {
            txtTracking.text = formatTracking(s.trackingState)
            txtDepth.text = debugDepth
            txtStats.text = debugMeas
            refreshUserUi(s)
            depthOverlay.updateDepth(
                s.width,
                s.height,
                result.vizArgb,
                overlayStatus
            )
        }
    }

    private fun saveResult() {
        val sm = sessionManager ?: return
        val preview = lastDisplayedOutcome
        if (preview == null || !measurementEngine.canPersistFinalDimensions(preview)) {
            Toast.makeText(this, R.string.toast_save_blocked, Toast.LENGTH_SHORT).show()
            btnSave.isEnabled = false
            return
        }
        btnSave.isEnabled = false
        worker.execute {
            val outcome = try {
                measurementEngine.measure()
            } catch (_: Exception) {
                null
            }
            if (outcome != null &&
                outcome.sessionId == measurementEngine.currentSessionId() &&
                outcome.alignmentStatus != "STALE_SESSION"
            ) {
                lastDisplayedOutcome = outcome
            }
            val persistable = outcome != null && measurementEngine.canPersistFinalDimensions(outcome)
            val gated = if (outcome != null && !persistable &&
                outcome.status == MeasurementStatus.MEASUREMENT_READY
            ) {
                outcome.copy(
                    status = MeasurementStatus.SESSION_INVALID,
                    dimensions = null,
                    failureReason = "Save rejected: session mismatch or invalid",
                    errorCode = "UNKNOWN"
                )
            } else {
                outcome
            }
            if (!persistable) {
                runOnUiThread {
                    btnSave.isEnabled = false
                    Toast.makeText(
                        this,
                        gated?.failureReason ?: getString(R.string.toast_save_blocked),
                        Toast.LENGTH_LONG
                    ).show()
                    refreshUserUi(lastStats)
                }
                return@execute
            }
            val depthOk = lastStats?.depthAvailable == true
            val result = writer.build(
                stats = lastStats,
                capability = lastCapability,
                successCount = sm.successCount,
                failureCount = sm.failureCount,
                depthModeEnabled = sm.isDepthEnabled(),
                scenario = "USER_MEASURE_PHASE7B",
                notes = "PHASE7B user app. READY dims cm display. Not Package-final accuracy claim.",
                measurement = gated,
                rgbdFusion = lastRgbdFusionResult
            )
            val file = try {
                writer.writeToAppFiles(result)
            } catch (e: Exception) {
                runOnUiThread {
                    btnSave.isEnabled = measurementEngine.canPersistFinalDimensions(
                        lastDisplayedOutcome ?: return@runOnUiThread
                    )
                    Toast.makeText(this, "저장 실패: ${e.message}", Toast.LENGTH_LONG).show()
                }
                return@execute
            }
            runOnUiThread {
                val dims = gated?.dimensions
                val lines = DimensionDisplay.readyDisplayOrNull(
                    gated,
                    measurementEngine.currentSessionId(),
                    measurementEngine.sessionValid
                )
                val msg = when {
                    persistable && lines != null && dims != null ->
                        "측정 저장 완료\n${lines.userSummary()}\n${file.name}"
                    depthOk ->
                        getString(R.string.toast_saved_ok_depth, file.absolutePath)
                    else ->
                        getString(R.string.toast_saved_no_depth, file.absolutePath)
                }
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                refreshUserUi(lastStats)
            }
        }
    }

    private fun ensureCameraPermission() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.CAMERA),
                REQ_CAMERA
            )
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA) {
            if (grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED) {
                cameraPermissionDenied = true
                txtDepth.text = "Depth 데이터: 카메라 권한 거부 — 성공 아님"
                txtUserGuide.text = UserStatusMapper.fromCameraPermissionDenied()
                btnSave.isEnabled = false
            } else {
                cameraPermissionDenied = false
            }
        }
    }

    override fun onResume() {
        super.onResume()
        sessionManager?.onResume(glSurface)
    }

    override fun onPause() {
        sessionManager?.onPause(glSurface)
        super.onPause()
    }

    private fun formatCornerDebug(r: CornerDetectionResult?): String {
        val cv = OpenCvRuntime.currentStatus()
        val acq = lastCornerAcquireOutcome
        val cvLine = "OpenCV: ver=${cv.openCvVersion} init=${cv.initialized} native=${cv.nativeLibraryLoaded} " +
            "backend=${cv.activeBackend.name} initMs=${"%.1f".format(cv.initDurationMs)} " +
            "err=${cv.initError ?: "NONE"}"
        val acqLine = if (acq != null) {
            val diffMs = if (acq.timestampDiffNs >= 0L) "%.2f".format(acq.timestampDiffNs / 1e6) else "N/A"
            "RGB Acq: seq=${acq.frameSequence} ok=${acq.snapshot != null} err=${acq.errorCode} " +
                "frameTs=${acq.frameTimestampNs} imgTs=${acq.imageTimestampNs} " +
                "diffNs=${acq.timestampDiffNs}(${diffMs}ms) " +
                "acqMs=${"%.1f".format(acq.acquireDurationMs)} copyMs=${"%.1f".format(acq.copyDurationMs)}"
        } else {
            "RGB Acq: waiting"
        }
        if (r == null) {
            return "$cvLine\n$acqLine\nRGB Corner: waiting"
        }
        val rect = r.selectedRectangle
        val coords = if (rect != null && rect.corners.size == 4) {
            rect.corners.mapIndexed { idx, c -> "$idx:(${c.x.toInt()},${c.y.toInt()})" }.joinToString(" ")
        } else {
            "none"
        }
        val t = r.timings
        val detLine = "RGB Corner: ${r.detectionStatus.name} backend=${r.backendUsed} " +
            "conf=${rect?.confidence?.let { "%.2f".format(it) } ?: "N/A"} " +
            "img=${r.imageWidth}x${r.imageHeight}@${r.rotationDegrees}° " +
            "ms(pre=${"%.1f".format(t.preprocessMs)} canny=${"%.1f".format(t.cannyMs)} " +
            "cont=${"%.1f".format(t.contourMs)} tot=${"%.1f".format(t.totalMs)}) " +
            "intv=$cornerFrameInterval drop=${cornerWorker.droppedBusyCount} " +
            "stale=${cornerWorker.discardedStaleCount} reason=${r.rejectionReason ?: "NONE"} pts=[$coords]"
        val f = lastRgbdFusionResult
        val fusionLine = if (f != null) {
            val cmp = f.diagnostics.mappingComparison
            val diffPx = cmp?.mappingDifferencePixels?.let { "%.2fpx".format(it) } ?: "N/A"
            val verif = cmp?.verificationState?.name ?: MappingVerificationState.DEVICE_UNVERIFIED.name
            "RGB-D Fusion: method=${f.measurementMethod.name} sync=${f.synchronizationStatus.name} " +
                "map=${f.diagnostics.mappingStatus.name}($verif diff=$diffPx) " +
                "samp=${f.depthSamplingStatus.name} geom=${f.geometryStatus.name}(${f.diagnostics.surfaceObservationType.name}) " +
                "planes=${f.planeCount} top=${f.topPlaneDetected} " +
                "validPx=${f.diagnostics.validDepthPixelCount} out=${"%.2f".format(f.outlierRatio)} " +
                "ready=${f.ready} fb=${f.depthFallbackUsed}/inv=${f.depthFallbackInvoked} " +
                "ms=${"%.1f".format(f.diagnostics.fusionProcessingTimeMs)} " +
                "err=${f.failureReason ?: "NONE"}"
        } else {
            "RGB-D Fusion: waiting"
        }
        return "$cvLine\n$acqLine\n$detLine\n$fusionLine"
    }

    private fun buildRgbdPacketOnGl(
        frame: com.google.ar.core.Frame,
        stats: DepthFrameStats,
        depthGrid: ShortArray?,
        snap: com.onnode.depthpoc.corner.RgbFrameSnapshot,
        sessionId: Long,
        frameId: Long
    ): RgbDepthFramePacket? {
        if (!stats.depthAvailable || depthGrid == null || stats.width <= 0 || stats.height <= 0) {
            return null
        }
        return try {
            val cam = frame.camera
            val imgIntr = cam.imageIntrinsics
            val rgbK = CameraIntrinsicsMm(
                fx = imgIntr.focalLength[0],
                fy = imgIntr.focalLength[1],
                cx = imgIntr.principalPoint[0],
                cy = imgIntr.principalPoint[1],
                imageWidth = imgIntr.imageDimensions[0],
                imageHeight = imgIntr.imageDimensions[1],
                scaledToDepthImage = false,
                source = "imageIntrinsics"
            )
            val depthK = DepthPointCloudGenerator.scaleIntrinsicsToDepth(
                cam.textureIntrinsics, stats.width, stats.height
            ).intrinsics
            val poseMatrix = FloatArray(16)
            cam.pose.toMatrix(poseMatrix, 0)
            val arTransformSample = RgbdCoordinateMapper.captureArCoreTransformSample(
                frame, snap.width, snap.height
            )
            RgbDepthFramePacket(
                sessionId = sessionId,
                rgbSessionId = snap.sessionId,
                depthSessionId = sessionId,
                frameSequence = frameId,
                frameTimestampNs = stats.frameTimestampNs,
                rgbImageTimestampNs = snap.imageTimestampNs,
                depthImageTimestampNs = stats.depthTimestampNs,
                rgbFrameId = frameId,
                depthFrameId = frameId,
                rgbWidth = snap.width,
                rgbHeight = snap.height,
                depthWidth = stats.width,
                depthHeight = stats.height,
                depthMmRowMajor = depthGrid.copyOf(),
                rgbIntrinsics = rgbK,
                depthIntrinsics = depthK,
                cameraToWorldMatrix4x4 = poseMatrix,
                arCoreTransformSample = arTransformSample
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun resolveBackCameraSensorOrientation(): Int {
        return try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return 90
            for (id in cm.cameraIdList) {
                val chars = cm.getCameraCharacteristics(id)
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                if (facing == CameraCharacteristics.LENS_FACING_BACK) {
                    return chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                }
            }
            90
        } catch (_: Exception) {
            90
        }
    }

    private fun computeCameraImageRotationDegrees(): Int {
        @Suppress("DEPRECATION")
        val displayRot = when (windowManager.defaultDisplay.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        return RgbImageAcquisition.normalizeRotation(backCameraSensorOrientation - displayRot)
    }

    override fun onDestroy() {
        sessionManager?.close()
        sessionManager = null
        measurementEngine.reset()
        cornerWorker.shutdown()
        worker.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val REQ_CAMERA = 1001
        private const val CORNER_FRAME_INTERVAL = 6
        private const val TAG = "MainActivity"
    }
}
