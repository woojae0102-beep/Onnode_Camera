package com.onnode.depthpoc.ar

import android.app.Activity
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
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
 * Owns ARCore Session lifecycle. Enables Depth Mode only when supported.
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
    private var cameraTextureId = -1
    var successCount = 0
        private set
    var failureCount = 0
        private set
    var lastReport: CapabilityReport? = null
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
            // Keep checking next resume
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
        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        cameraTextureId = textures[0]
        // ARCore camera frames require EXTERNAL_OES target
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTextureId)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_S,
            GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_T,
            GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR
        )
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES20.glViewport(0, 0, width, height)
        session?.setDisplayGeometry(activity.windowManager.defaultDisplay.rotation, width, height)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
        val s = session ?: return
        try {
            if (cameraTextureId >= 0) {
                s.setCameraTextureName(cameraTextureId)
            }
            val frame = s.update()
            val cam = frame.camera
            if (cam.trackingState == TrackingState.STOPPED) {
                failureCount++
                return
            }
            if (!depthEnabled) {
                // Still report pose/tracking without claiming depth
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
        }
    }

    fun isDepthEnabled(): Boolean = depthEnabled
}
