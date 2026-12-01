package com.onnode.depthpoc.ui

import android.Manifest
import android.content.pm.PackageManager
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.widget.Button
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
import com.onnode.depthpoc.data.MeasurementResultWriter
import com.onnode.depthpoc.measure.MeasurementEngine
import com.onnode.depthpoc.measure.MeasurementStatus
import java.util.concurrent.Executors

/**
 * PoC host: camera/GL surface + depth overlay + contract JSON export.
 * PHASE 6: measurement engine accumulates frames; Save runs dimension estimate.
 * Layout/colors unchanged — status TextViews only.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var glSurface: GLSurfaceView
    private lateinit var depthOverlay: DepthOverlayView
    private lateinit var txtCapability: TextView
    private lateinit var txtTracking: TextView
    private lateinit var txtDepth: TextView
    private lateinit var txtStats: TextView
    private lateinit var btnSave: Button

    private var sessionManager: ArCoreSessionManager? = null
    private var lastStats: DepthFrameStats? = null
    private var lastCapability: CapabilityReport? = null
    private val writer by lazy { MeasurementResultWriter(this) }
    private val measurementEngine = MeasurementEngine()
    private val saveExecutor = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        glSurface = findViewById(R.id.glSurface)
        depthOverlay = findViewById(R.id.depthOverlay)
        txtCapability = findViewById(R.id.txtCapability)
        txtTracking = findViewById(R.id.txtTracking)
        txtDepth = findViewById(R.id.txtDepth)
        txtStats = findViewById(R.id.txtStats)
        btnSave = findViewById(R.id.btnSave)

        glSurface.preserveEGLContextOnPause = true
        glSurface.setEGLContextClientVersion(2)

        sessionManager = ArCoreSessionManager(
            activity = this,
            onCapability = { report ->
                lastCapability = report
                runOnUiThread {
                    txtCapability.text = formatCapability(report)
                }
            },
            onFrame = { result, frame ->
                handleFrame(result, frame)
            },
            onError = { msg ->
                runOnUiThread {
                    txtDepth.text = "Depth 데이터: 오류 — $msg (성공 아님)"
                }
            }
        )
        glSurface.setRenderer(sessionManager)
        glSurface.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY

        btnSave.setOnClickListener { saveResult() }

        ensureCameraPermission()
    }

    private fun formatCapability(report: CapabilityReport): String {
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

    private fun handleFrame(
        result: DepthAcquisition.AcquisitionResult,
        frame: com.google.ar.core.Frame
    ) {
        lastStats = result.stats
        val sm = sessionManager ?: return
        val s = result.stats

        if (s.trackingState != "TRACKING") {
            measurementEngine.onTrackingInvalid(s.trackingState)
        } else if (s.depthAvailable && result.depthMmGrid != null && s.width > 0 && s.height > 0) {
            measurementEngine.ingest(
                frame = frame,
                depthWidth = s.width,
                depthHeight = s.height,
                depthMmRowMajor = result.depthMmGrid,
                trackingState = s.trackingState,
                frameTimestampNs = s.frameTimestampNs,
                depthTimestampNs = s.depthTimestampNs
            )
        }

        val depthLine = if (s.depthAvailable) {
            "Depth 데이터: 획득 성공 (${s.width}x${s.height}, 유효비율 ${"%.1f".format(s.validPixelRatio * 100)}%)"
        } else {
            "Depth 데이터: 미획득 — 성공 아님 (${s.errorCode})"
        }
        val measLine =
            "측정: ${measurementEngine.lastStatus.name} / 누적프레임 ${measurementEngine.acceptedFrames()}"
        val overlayStatus = if (s.depthAvailable) {
            getString(R.string.overlay_available)
        } else {
            getString(R.string.overlay_unavailable)
        }
        runOnUiThread {
            txtTracking.text = formatTracking(s.trackingState)
            txtDepth.text = depthLine
            txtStats.text =
                "획득: ok=${sm.successCount} fail=${sm.failureCount} | $measLine"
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
        btnSave.isEnabled = false
        saveExecutor.execute {
            val outcome = try {
                measurementEngine.measure()
            } catch (_: Exception) {
                null
            }
            // Persist final dims only for current valid READY session (no stale session reuse)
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
            val depthOk = lastStats?.depthAvailable == true
            val result = writer.build(
                stats = lastStats,
                capability = lastCapability,
                successCount = sm.successCount,
                failureCount = sm.failureCount,
                depthModeEnabled = sm.isDepthEnabled(),
                scenario = "CAPABILITY_PROBE",
                notes = "PHASE6 markerless estimate. Not Package-final. marker_attached=false.",
                measurement = gated
            )
            val file = writer.writeToAppFiles(result)
            runOnUiThread {
                btnSave.isEnabled = true
                val dims = gated?.dimensions
                val msg = when {
                    gated?.status == MeasurementStatus.MEASUREMENT_READY && dims != null ->
                        "측정 추정 저장 (품질점수≠정확도): " +
                            "W=${"%.0f".format(dims.widthMm)} L=${"%.0f".format(dims.lengthMm)} " +
                            "H=${"%.0f".format(dims.heightMm)} mm CBM=${"%.4f".format(dims.cbm)}\n${file.name}"
                    gated != null ->
                        "저장됨 — 측정상태 ${gated.status.name} (치수 미확정/주의)\n${file.absolutePath}"
                    depthOk ->
                        getString(R.string.toast_saved_ok_depth, file.absolutePath)
                    else ->
                        getString(R.string.toast_saved_no_depth, file.absolutePath)
                }
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                txtStats.text =
                    "측정결과: ${gated?.status?.name ?: "N/A"} conf=${"%.2f".format(gated?.confidence?.score ?: 0f)}"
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
        if (requestCode == REQ_CAMERA &&
            grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED
        ) {
            txtDepth.text = "Depth 데이터: 카메라 권한 거부 — 성공 아님"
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

    override fun onDestroy() {
        sessionManager?.close()
        sessionManager = null
        measurementEngine.reset()
        saveExecutor.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val REQ_CAMERA = 1001
    }
}
