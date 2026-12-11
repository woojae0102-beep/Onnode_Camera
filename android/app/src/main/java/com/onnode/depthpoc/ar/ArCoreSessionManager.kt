package com.onnode.depthpoc.ar

import android.app.Activity
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.util.Log
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Frame
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.CameraNotAvailableException
import com.google.ar.core.exceptions.UnavailableException
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * Owns ARCore Session lifecycle + camera background draw + single session.update() path.
 */
class ArCoreSessionManager(
    private val activity: Activity,
    private val onCapability: (CapabilityReport) -> Unit,
    private val onFrame: (DepthAcquisition.AcquisitionResult, Frame) -> Unit,
    private val onError: (String) -> Unit
) : GLSurfaceView.Renderer {

    private var session: Session? = null
    private var installRequested = false
    private var depthEnabled = false
    private val backgroundRenderer = BackgroundRenderer()
    private var viewportWidth = 0
    private var viewportHeight = 0

    var successCount = 0
        private set
    var failureCount = 0
        private set
    var lastReport: CapabilityReport? = null
        private set
    var lastBackgroundError: String? = null
        private set

    fun onResume(surface: GLSurfaceView) {
        tryEnsureSession()
        session?.let {
            try {
                it.resume()
                surface.onResume()
            } catch (e: CameraNotAvailableException) {
                onError("CameraNotAvailable: ${e.message}")
            }
        }
    }

    fun onPause(surface: GLSurfaceView) {
        surface.onPause()
        session?.pause()
    }

    fun close() {
        session?.close()
        session = null
    }

    private fun tryEnsureSession() {
        if (session != null) return

        val availability = ArCoreApk.getInstance().checkAvailability(activity)
        if (availability.isTransient) {
            return
        }

        when (ArCoreApk.getInstance().requestInstall(activity, !installRequested)) {
            ArCoreApk.InstallStatus.INSTALL_REQUESTED -> {
                installRequested = true
                val report = CapabilityDetector.buildReport(activity, null).let {
                    it.copy(flags = it.flags + CapabilityFlag.ARCORE_INSTALL_REQUIRED)
                }
                lastReport = report
                onCapability(report)
                return
            }
            ArCoreApk.InstallStatus.INSTALLED -> Unit
        }

        try {
            val s = Session(activity)
            val config = Config(s)
            val depthOk = CapabilityDetector.checkDepthSupport(s)
            if (depthOk) {
                config.depthMode = Config.DepthMode.AUTOMATIC
                depthEnabled = true
            } else {
                config.depthMode = Config.DepthMode.DISABLED
                depthEnabled = false
            }
            config.updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
            s.configure(config)
            session = s

            val report = CapabilityDetector.buildReport(activity, s)
            lastReport = report
            onCapability(report)
        } catch (e: UnavailableException) {
            lastReport = CapabilityReport(
                flags = setOf(CapabilityFlag.ARCORE_UNSUPPORTED, CapabilityFlag.SESSION_ERROR),
                arCoreAvailability = "UNAVAILABLE",
                depthModeSupported = false,
                notes = e.message ?: "UnavailableException"
            )
            onCapability(lastReport!!)
            onError("Session unavailable: ${e.message}")
        } catch (e: Exception) {
            lastReport = CapabilityReport(
                flags = setOf(CapabilityFlag.SESSION_ERROR),
                arCoreAvailability = "ERROR",
                depthModeSupported = false,
                notes = e.message ?: e.javaClass.simpleName
            )
            onCapability(lastReport!!)
            onError("Session error: ${e.message}")
        }
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0.06f, 0.08f, 0.1f, 1f)
        backgroundRenderer.createOnGlThread()
        lastBackgroundError = backgroundRenderer.lastError
        if (lastBackgroundError != null) {
            Log.e(TAG, "BackgroundRenderer init: $lastBackgroundError")
            onError("Camera GL init: $lastBackgroundError")
        }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewportWidth = width
        viewportHeight = height
        GLES20.glViewport(0, 0, width, height)
        @Suppress("DEPRECATION")
        session?.setDisplayGeometry(activity.windowManager.defaultDisplay.rotation, width, height)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
        val s = session ?: return
        try {
            val tex = backgroundRenderer.cameraTextureId()
            if (tex >= 0) {
                s.setCameraTextureName(tex)
            }
            // Single update path for camera draw + measurement
            val frame = s.update()
            backgroundRenderer.draw(frame)
            lastBackgroundError = backgroundRenderer.lastError

            val cam = frame.camera
            if (cam.trackingState == TrackingState.STOPPED) {
                failureCount++
                return
            }
            if (!depthEnabled) {
                val empty = DepthAcquisition.AcquisitionResult(
                    stats = DepthFrameStats(
                        width = 0,
                        height = 0,
                        pixelFormat = "N/A",
                        rowStride = 0,
                        pixelStride = 0,
                        timestampNs = 0L,
                        trackingState = cam.trackingState.name,
                        validPixelRatio = 0f,
                        processingTimeMs = 0.0,
                        cameraPose = null,
                        depthAvailable = false,
                        errorCode = "DEPTH_UNSUPPORTED",
                        frameTimestampNs = frame.timestamp,
                        depthTimestampNs = 0L
                    ),
                    vizArgb = null,
                    depthMmSample = null,
                    depthMmGrid = null
                )
                failureCount++
                onFrame(empty, frame)
                return
            }

            val result = DepthAcquisition.acquire(frame, includeDiagnostics = false)
            if (result.stats.depthAvailable) successCount++ else failureCount++
            onFrame(result, frame)
        } catch (e: Exception) {
            failureCount++
            onError("Frame update: ${e.message}")
            Log.e(TAG, "onDrawFrame", e)
        }
    }

    fun isDepthEnabled(): Boolean = depthEnabled

    companion object {
        private const val TAG = "ArCoreSessionManager"
    }
}
